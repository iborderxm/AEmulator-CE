/*
 * Hardware-decoding OMX shim for the guest's 32-bit codec process (AOSP 9).
 *
 * The shim subclasses the REAL AOSP soft-decoder base classes
 * (SimpleSoftOMXComponent -> SoftOMXComponent), compiled against headers
 * fetched from the matching AOSP tag and linked against the guest's own
 * libstagefright_omx.so so the C++ ABI (vtables, member layout) is exactly
 * the one the guest linker resolves. All OMX plumbing (state machine, buffer
 * management, parameter handling) is inherited; only the decode loop is
 * bridged to the host-side hardware decoder over common_codec.h protocol.
 */
#include "common_codec.h"

#include <OMX_Component.h>
#include <OMX_VideoExt.h>
#include <utils/Log.h>
#include <media/stagefright/omx/SoftVideoDecoderOMXComponent.h>
#include <utils/Log.h>

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define LOG_TAG "aemu-codec"

#ifndef NELEM
#define NELEM(x) ((int)(sizeof(x) / sizeof((x)[0])))
#endif

static void flog(const char *fmt, ...);

static void flog(const char *fmt, ...) {
    char b[512];
    struct timespec ts = {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int off = snprintf(b, sizeof(b), "[p%u %u.%03u] ",
            (unsigned)getpid(), (unsigned)ts.tv_sec, (unsigned)(ts.tv_nsec / 1000000));
    va_list ap; va_start(ap, fmt);
    vsnprintf(b + off, sizeof(b) - off, fmt, ap);
    va_end(ap);
    int fd = open("/data/local/tmp/aemu-codec.log", O_WRONLY | O_CREAT | O_APPEND, 0666);
    if (fd < 0) fd = open("/mnt/sdcard/aemu-codec.log", O_WRONLY | O_CREAT | O_APPEND, 0666);
    if (fd >= 0) { write(fd, b, strlen(b)); write(fd, "\n", 1); close(fd); }
}

/* fires as soon as the linker dlopen's this library, before any entry call */
__attribute__((constructor)) static void aemu_codec_loaded(void) {
    flog("LIBRARY LOADED");
}

/* ---------- wire protocol (see common_codec.h) ---------- */
struct Wire {
    int fd = -1;
    uint8_t *buf = nullptr;
    size_t n = 0, cap = 512 * 1024;

    bool connect(const char *path) {
        sockaddr_un a = {}; a.sun_family = AF_UNIX;
        strncpy(a.sun_path, path, sizeof(a.sun_path) - 1);
        fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0) return false;
        if (::connect(fd, (sockaddr *)&a, sizeof(a)) < 0) {
            flog("connect %s failed errno=%d", path, errno);
            close(fd); fd = -1; return false;
        }
        /* bound reads: a stalled emulated socket must not hang the OMX looper */
        struct timeval tv = { 0, 400000 };
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        buf = (uint8_t *)malloc(cap);
        return buf != nullptr;
    }
    void room(size_t k) { if (n + k > cap) flush(); }
    void put32(uint32_t v) { room(4); memcpy(buf + n, &v, 4); n += 4; }
    void put64(uint64_t v) { room(8); memcpy(buf + n, &v, 8); n += 8; }
    void begin(uint32_t op, uint32_t fixed, uint32_t total) { room(8 + fixed); put32(op); put32(total); }
    void blob(const void *p, uint32_t len) {
        put32(len); room(len + 4);
        memcpy(buf + n, p, len); n += len;
        uint32_t pad = (4 - (len & 3)) & 3;
        if (pad) { memset(buf + n, 0, pad); n += pad; }
    }
    void flush() {
        size_t off = 0;
        while (off < n) {
            /* chunked writes: the emulated socket layer stalls on large
             * single write() calls under sustained mixed traffic */
            size_t chunk = n - off > 4096 ? 4096 : n - off;
            ssize_t k = write(fd, buf + off, chunk);
            if (k < 0 && errno == EINTR) continue;
            /* under qemu a zero/negative short write must be retried, not
             * abandoned: an abandoned packet leaves the stream misaligned
             * forever (the host blocks reading a blob that never arrives) */
            if (k <= 0) { usleep(1000); continue; }
            off += k;
        }
        n = 0;
    }
    bool readFully(void *p, size_t len) {
        uint8_t *b = (uint8_t *)p; size_t off = 0;
        while (off < len) {
            ssize_t k = read(fd, b + off, len - off);
            if (k < 0 && errno == EINTR) continue;
            /* timeout (EAGAIN) or EOF: the emulated socket layer can drop
             * data under load; treat as a transport failure */
            if (k <= 0) return false;
            off += k;
        }
        return true;
    }
    void closeConn() { if (fd >= 0) { close(fd); fd = -1; } }
    ~Wire() { free(buf); closeConn(); }
};

struct Reply {
    uint8_t *body = nullptr;
    uint32_t n = 0;
    bool read(Wire &w) {
        uint32_t h[2];
        if (!w.readFully(h, 8)) return false;
        uint32_t total = h[1];
        if (total < 8 || total > 64u * 1024 * 1024) return false;
        n = total - 8;
        body = (uint8_t *)malloc(n ? n : 1);
        if (!body || !w.readFully(body, n)) { free(body); body = nullptr; return false; }
        return true;
    }
    uint32_t u32(uint32_t off) const { uint32_t v; memcpy(&v, body + off, 4); return v; }
    uint64_t u64(uint32_t off) const { uint64_t v; memcpy(&v, body + off, 8); return v; }
    ~Reply() { free(body); }
};

static bool attach(Wire &w, uint64_t handle) {
    w.begin(OP_CODEC_ATTACH, 8, 8 + 8); w.put64(handle); w.flush();
    Reply r;
    if (!r.read(w)) { flog("attach: no reply errno=%d", errno); return false; }
    if (r.u32(0) != 1) { flog("attach: rejected handle=%llu", (unsigned long long)handle); return false; }
    return true;
}

/* ---------- the bridge decoder ---------- */
namespace android {

static const CodecProfileLevel kProfileLevels[] = {
    { OMX_VIDEO_AVCProfileConstrainedBaseline, OMX_VIDEO_AVCLevel52 },
    { OMX_VIDEO_AVCProfileBaseline,            OMX_VIDEO_AVCLevel52 },
    { OMX_VIDEO_AVCProfileMain,                OMX_VIDEO_AVCLevel52 },
    { OMX_VIDEO_AVCProfileConstrainedHigh,     OMX_VIDEO_AVCLevel52 },
    { OMX_VIDEO_AVCProfileHigh,                OMX_VIDEO_AVCLevel52 },
};

struct AemuDecoder : public SoftVideoDecoderOMXComponent {
    static const size_t kNumBuffers = 8;
    static const uint32_t kInputBufSize = 768 * 1024;

    Wire mCtrl;             /* single connection: QUEUE polls + DEQUEUE frames */
    uint64_t mHostHandle = 0;
    bool mSignalledError = false;

    AemuDecoder(const char *name, const OMX_CALLBACKTYPE *callbacks,
                OMX_PTR appData, OMX_COMPONENTTYPE **component)
        : SoftVideoDecoderOMXComponent(
                name, "video_decoder.avc", OMX_VIDEO_CodingAVC,
                kProfileLevels, NELEM(kProfileLevels),
                320 /* width */, 240 /* height */, callbacks, appData, component) {
        initPorts(1 /* min in */, kNumBuffers, kInputBufSize,
                  1 /* min out */, kNumBuffers, "video/avc");
        ensureHost(); /* best effort; retried from onQueueFilled if it fails */
        flog("ctor done handle=%llu", (unsigned long long)mHostHandle);
    }

    ~AemuDecoder() {
        if (mHostHandle && mCtrl.fd >= 0) {
            mCtrl.begin(OP_CODEC_STOP, 8, 8 + 8);
            mCtrl.put64(mHostHandle); mCtrl.flush();
        }
        flog("dtor");
    }

    bool ensureHost() {
        if (mHostHandle) return true;
        if (mCtrl.fd < 0 && !mCtrl.connect(AEMU_CODEC_SOCKET)) return false;
        mCtrl.begin(OP_CODEC_HELLO, 4, 8 + 4);
        mCtrl.put32(AEMU_CODEC_PROTOCOL); mCtrl.flush();
        Reply r;
        if (!r.read(mCtrl) || r.u32(0) != AEMU_CODEC_PROTOCOL) {
            flog("hello failed");
            return false;
        }
        mCtrl.begin(OP_CODEC_CREATE, 4, 8 + 4);
        mCtrl.put32(0 /* AVC */); mCtrl.flush();
        if (!r.read(mCtrl) || r.u64(0) == 0) {
            flog("create failed");
            return false;
        }
        mHostHandle = r.u64(0);
        return true;
    }

    /* Re-open the control connection after a transport failure. Rebinds the
     * existing decoder instance (REATTACH) so resets don't leak instances. */
    bool attachCtrl() {
        if (mCtrl.fd < 0 && !mCtrl.connect(AEMU_CODEC_SOCKET)) return false;
        mCtrl.begin(OP_CODEC_HELLO, 4, 8 + 4);
        mCtrl.put32(AEMU_CODEC_PROTOCOL); mCtrl.flush();
        Reply r;
        if (!r.read(mCtrl) || r.u32(0) != AEMU_CODEC_PROTOCOL) return false;
        if (mHostHandle) {
            mCtrl.begin(OP_CODEC_REATTACH, 8, 8 + 8);
            mCtrl.put64(mHostHandle); mCtrl.flush();
            if (r.read(mCtrl) && r.u32(0) == 1) return true;
            /* instance gone on the host: fall through to CREATE */
            mHostHandle = 0;
        }
        mCtrl.begin(OP_CODEC_CREATE, 4, 8 + 4);
        mCtrl.put32(0); mCtrl.flush();
        if (!r.read(mCtrl) || r.u64(0) == 0) return false;
        mHostHandle = r.u64(0);
        return true;
    }

    bool sendQueue(OMX_BUFFERHEADERTYPE *inHeader, uint32_t flags, uint32_t *backlog) {
        if (mCtrl.fd < 0) return false;
        flog("q len=%u flags=%u hdr=%p", inHeader->nFilledLen, flags, (void *)inHeader);
        mCtrl.begin(OP_CODEC_QUEUE, 8 + 8 + 4,
                    8 + 8 + 8 + 4 + 4 + ((inHeader->nFilledLen + 3) & ~3u));
        mCtrl.put64(mHostHandle);
        mCtrl.put64((uint64_t)inHeader->nTimeStamp);
        mCtrl.put32(flags);
        mCtrl.blob(inHeader->pBuffer, inHeader->nFilledLen);
        mCtrl.flush();
        Reply r;
        if (!r.read(mCtrl)) return false;
        if (backlog && r.n >= 4) *backlog = r.u32(0);
        return true;
    }

    void detachHost() {
        if (mHostHandle && mCtrl.fd >= 0) {
            mCtrl.begin(OP_CODEC_STOP, 8, 8 + 8);
            mCtrl.put64(mHostHandle); mCtrl.flush();
        }
        mHostHandle = 0;
    }

    /* Copy a packed YU12 frame into the stride-aligned output buffer. */
    void copyFrame(OMX_BUFFERHEADERTYPE *out, const uint8_t *src,
                   uint32_t w, uint32_t h) {
        uint8_t *dst = out->pBuffer;
        uint32_t stride = outputBufferWidth();
        uint32_t oheight = outputBufferHeight();
        for (uint32_t i = 0; i < h; ++i) {
            memcpy(dst + i * stride, src + i * w, w);
        }
        src += w * h;
        uint8_t *chroma = dst + stride * oheight;
        uint32_t cw = (w + 1) / 2, ch = (h + 1) / 2;
        uint32_t cstride = stride / 2;
        for (int p = 0; p < 2; ++p) {
            for (uint32_t i = 0; i < ch; ++i) {
                memcpy(chroma + i * cstride, src + i * cw, cw);
            }
            src += cw * ch;
            chroma += cstride * ((oheight + 1) / 2);
        }
        out->nFilledLen = stride * oheight * 3 / 2;
    }

    void onQueueFilled(OMX_U32 portIndex) override {
        static unsigned qfCount = 0;
        if ((++qfCount & 0x3f) == 1) flog("onQueueFilled #%u port=%u", qfCount, portIndex);
        if (mSignalledError) return;
        if (mOutputPortSettingsChange != NONE) return;
        if (mSignalledError) return;
        if (mOutputPortSettingsChange != NONE) return;
        if (!ensureHost()) {
            flog("host unavailable");
            notify(OMX_EventError, OMX_ErrorUndefined, 0, NULL);
            mSignalledError = true;
            return;
        }

        List<BufferInfo *> &inQueue = getPortQueue(kInputPortIndex);
        List<BufferInfo *> &outQueue = getPortQueue(kOutputPortIndex);

        /* Feed every queued input to the host without blocking: input and
         * output share the single looper thread, so a blocking DEQUEUE here
         * would deadlock the decoder before it gets enough NALs. */
        while (!inQueue.empty()) {
            BufferInfo *inInfo = *inQueue.begin();
            OMX_BUFFERHEADERTYPE *inHeader = inInfo->mHeader;
            uint32_t flags = 0;
            if (inHeader->nFlags & OMX_BUFFERFLAG_CODECCONFIG) flags |= CODEC_FLAG_CFG;
            if (inHeader->nFlags & OMX_BUFFERFLAG_EOS) flags |= CODEC_FLAG_EOS;
            uint32_t backlog = 0;
            {
                if (!sendQueue(inHeader, flags, &backlog)) {
                    /* Transient resets happen on emulated unix sockets; reopen
                     * the control connection and resend once before failing. */
                    mCtrl.closeConn();
                    if (attachCtrl() && sendQueue(inHeader, flags, &backlog)) {
                        flog("ctrl recovered");
                    } else {
                        flog("queue reply failed errno=%d", errno);
                        notify(OMX_EventError, OMX_ErrorUndefined, 0, NULL);
                        mSignalledError = true;
                        return;
                    }
                }
            }
            /* Host-side input backlog backpressure: when the decoder thread
             * can't keep up, holding the input buffer here (instead of
             * EmptyBufferDone) makes ACodec pause the extractor; NALs are
             * never dropped, so the H.264 reference chain stays intact. */
            if (backlog > 32) usleep(5000);
            inInfo->mOwnedByUs = false;
            inQueue.erase(inQueue.begin());
            notifyEmptyBufferDone(inHeader);
        }
        if (outQueue.empty()) return;

        /* DEQUEUE poll on the control connection. The emulated unix socket
         * layer resets occasionally (mostly on 1MB frame replies); reconnect
         * and retry up to 10 times instead of killing playback. */
        auto dequeueOnce = [&](Reply &rr) -> bool {
            if (mCtrl.fd < 0) return false;
            mCtrl.begin(OP_CODEC_DEQUEUE, 8 + 4, 8 + 8 + 4);
            mCtrl.put64(mHostHandle);
            mCtrl.put32((uint32_t)(uintptr_t)*outQueue.begin());
            mCtrl.flush();
            bool ok = rr.read(mCtrl) && rr.n >= 4;
            if (!ok) mCtrl.closeConn();
            return ok;
        };
        /* Pull as many output frames as there are queued output buffers;
         * fetching only one per tick throttled the pipeline below the video
         * frame rate (the host then overflowed its input backlog and dropped
         * NALs). Bail out after a few consecutive NO_FRAME replies so the
         * looper stays responsive for control messages. */
        int noframes = 0;
        while (!outQueue.empty()) {
        Reply r;
        if (!dequeueOnce(r)) {
            bool ok = false;
            for (int i = 0; i < 10 && !ok; ++i) {
                usleep(50000);
                if (ensureHost() || attachCtrl()) ok = dequeueOnce(r);
            }
            if (!ok) {
                flog("dequeue failed errno=%d", errno);
                notify(OMX_EventError, OMX_ErrorUndefined, 0, NULL);
                mSignalledError = true;
                return;
            }
            flog("ctrl recovered");
        }

        uint32_t status = r.u32(4);
        BufferInfo *outInfo = *outQueue.begin();
        OMX_BUFFERHEADERTYPE *outHeader = outInfo->mHeader;

        if (status == CODEC_NO_FRAME) {
            /* Recycle one empty output buffer: ACodec re-queues it, giving us
             * the next poll tick. */
            outHeader->nFilledLen = 0;
            outInfo->mOwnedByUs = false;
            outQueue.erase(outQueue.begin());
            notifyFillBufferDone(outHeader);
            if (++noframes >= 3) return;
            usleep(2000);
            continue;
        }
        noframes = 0;

        if (status == CODEC_FRAME) {
            uint32_t w = r.u32(16), h = r.u32(20);
            uint32_t len = r.u32(24);
            const uint8_t *data = r.body + 28;
            if (w != mWidth || h != mHeight) {
                bool portWillReset = false;
                handlePortSettingsChange(&portWillReset, w, h);
                if (portWillReset) {
                    /* like SoftAVCDec: signal the client and pause output */
                    notify(OMX_EventPortSettingsChanged, kOutputPortIndex, 0, NULL);
                    mOutputPortSettingsChange = AWAITING_DISABLED;
                    return;
                }
            }
            uint32_t ysz = outputBufferWidth() * outputBufferHeight();
            if (len < w * h + 2 * ((w / 2) * (h / 2)) ||
                outHeader->nAllocLen < ysz * 3 / 2) {
                flog("frame size mismatch len=%u alloc=%u", len, outHeader->nAllocLen);
                outHeader->nFilledLen = 0;
            } else {
                copyFrame(outHeader, data, w, h);
                outHeader->nTimeStamp = (OMX_TICKS)r.u64(8);
            }
            outHeader->nOffset = 0;
            flog("frame status=%u %ux%u len=%u", status, w, h, len);
        } else if (status == CODEC_FORMAT_CHANGED) {
            uint32_t w = r.u32(16), h = r.u32(20);
            flog("fmt change %ux%u", w, h);
            bool portWillReset = false;
            handlePortSettingsChange(&portWillReset, w, h);
            if (portWillReset) {
                notify(OMX_EventPortSettingsChanged, kOutputPortIndex, 0, NULL);
                mOutputPortSettingsChange = AWAITING_DISABLED;
                return;
            }
            outHeader->nFilledLen = 0;
        } else if (status == CODEC_EOS) {
            outHeader->nFilledLen = 0;
            outHeader->nFlags |= OMX_BUFFERFLAG_EOS;
        } else {
            outHeader->nFilledLen = 0;
        }
        outInfo->mOwnedByUs = false;
        outQueue.erase(outQueue.begin());
        notifyFillBufferDone(outHeader);
        }
    }

    void onPortFlushCompleted(OMX_U32 portIndex) override {
        if (portIndex == kInputPortIndex && mHostHandle && mCtrl.fd >= 0) {
            mCtrl.begin(OP_CODEC_FLUSH, 8, 8 + 8);
            mCtrl.put64(mHostHandle); mCtrl.flush();
            Reply r; r.read(mCtrl);
        }
    }

    void onReset() override {
        flog("onReset");
        detachHost();
    }
};

}  // namespace android

android::SoftOMXComponent *createSoftOMXComponent(
        const char *name, const OMX_CALLBACKTYPE *callbacks,
        OMX_PTR appData, OMX_COMPONENTTYPE **component) {
    flog("entry %s", name ? name : "(null)");
    if (!name || strcmp(name, "OMX.google.h264.decoder")) return nullptr;
    return new android::AemuDecoder(name, callbacks, appData, component);
}

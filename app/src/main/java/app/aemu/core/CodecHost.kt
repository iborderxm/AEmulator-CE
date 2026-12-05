package app.aemu.core

import android.media.MediaCodec
import android.media.Image
import android.media.MediaFormat
import android.net.LocalSocket
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Host-side hardware video decoder for the guest's OMX shim (native/codecbridge).
 *
 * The guest's software decoder is replaced by a shim that forwards Annex-B
 * access units over /dev/socket/aemu_codec. This service runs MediaCodec on
 * the host SoC, repacks decoded frames into tight YU12 and sends them back.
 * See hardware_decode_design.md for the protocol and state machine.
 */
class CodecHost(private val paths: VmPaths, private val log: (String) -> Unit) {
    private val server = UnixServer(paths.socket("aemu_codec"), "codec") { c ->
        Session(c).run()
    }
    private val instances = ConcurrentHashMap<Long, Decoder>()
    private val nextHandle = AtomicLong(1)

    val running: Boolean get() = server.running

    fun start(): Boolean {
        val ok = server.start(log)
        log("codec host: ${if (ok) "listening" else "failed"} at ${paths.socket("aemu_codec")}")
        return ok
    }

    fun stop() {
        server.stop()
        for (d in instances.values) runCatching { d.close() }
        instances.clear()
        log("codec host: stopped")
    }

    private inner class Session(val sock: LocalSocket) {
        val input: InputStream = sock.inputStream
        val output: OutputStream = sock.outputStream
        var ctrl: Boolean = false
        var handle: Long = 0

        fun run() {
            try {
                runCatching()
            } catch (t: Throwable) {
                log("codec: session aborted: ${t.message}")
            }
            if (handle != 0L && !ctrl) instances[handle]?.frameClosed()
        }

        private fun runCatching() {
            log("codec: connection accepted")
            val first = readPacket() ?: return
            log("codec: first op ${first.op.toString(16)}")
            if (first.op != OP_HELLO && first.op != OP_ATTACH) return
            if (first.op == OP_HELLO) {
                ctrl = true
                reply32(first, if (first.u32(0).toInt() == PROTOCOL) PROTOCOL else 0)
            } else {
                ctrl = false
                handle = first.u64(0)
                if (!instances.containsKey(handle)) { reply32(first, 0); return }
                reply32(first, 1)
            }
            // (REATTACH is handled inside control() below, on the same stream)
            while (true) {
                val p = readPacket()
                if (p == null) { log("codec: frame session eof (ctrl=$ctrl handle=$handle)"); break }
                if (p.op == OP_DEQUEUE) {
                    // DEQUEUE is a poll answered immediately, so it is safe on
                    // the single control connection as well as on dedicated
                    // frame connections.
                    val h = p.u64(0)
                    val seq = p.u32(8)
                    instances[h]?.dequeue(this, seq)
                } else {
                    log("codec: ctrl op ${p.op.toString(16)}")
                    control(p)
                }
            }
        }

        private fun control(p: Packet) {
            when (p.op) {
                OP_CREATE -> {
                    val mime = p.u32(0)
                    val d = Decoder()
                    if (!d.open()) { reply32(p, 0); return }
                    handle = nextHandle.getAndIncrement()
                    instances[handle] = d
                    val b = ByteBuffer.allocate(12).order(LE)
                    b.putInt(handle.toInt()).putInt((handle ushr 32).toInt())
                    send(p, 12, b.array())
                    log("codec: created handle $handle")
                }
                OP_CONFIG -> {
                    val d = instances[p.u64(0)] ?: return
                    val csd = p.blob(8) ?: return
                    d.configure(csd)
                }
                OP_QUEUE -> {
                    val d = instances[p.u64(0)] ?: return
                    val pts = p.u64(8)
                    val flags = p.u32(16)
                    val nal = p.blob(20) ?: return
                    log("codec: q ${nal.size}B f=$flags")
                    val left = d.queue(nal, pts, flags)
                    val b = ByteBuffer.allocate(4).order(LE); b.putInt(left)
                    send(p, 4, b.array())
                }
                OP_FLUSH -> {
                    val d = instances[p.u64(0)] ?: return
                    d.flush()
                    val b = ByteBuffer.allocate(4).order(LE); b.putInt(1)
                    send(p, 4, b.array())
                }
                OP_STOP -> {
                    val h = p.u64(0)
                    instances.remove(h)?.close()
                    log("codec: stopped handle $h")
                }
                OP_REATTACH -> {
                    val h = p.u64(0)
                    reply32(p, if (instances.containsKey(h)) 1 else 0)
                }
            }
        }

        private fun reply32(p: Packet, value: Int) {
            val b = ByteBuffer.allocate(4).order(LE); b.putInt(value)
            send(p, 4, b.array())
        }

        fun send(p: Packet, fixed: Int, body: ByteArray) {
            val total = 8 + fixed
            val h = ByteBuffer.allocate(8).order(LE).putInt(p.op).putInt(total).array()
            synchronized(output) { output.write(h); output.write(body); output.flush() }
        }

        fun sendDequeue(seq: Int, status: Int, pts: Long, w: Int, h: Int, frame: ByteArray?) {
            val b = ByteBuffer.allocate(4 + 4 + 8 + 4 + 4 + 4 + (if (frame != null) 4 else 0)).order(LE)
            b.putInt(seq).putInt(status).putLong(pts).putInt(w).putInt(h)
            val payload = if (frame != null) {
                b.putInt(frame.size); b.array() + frame + ByteArray((4 - (frame.size and 3)) and 3)
            } else b.array()
            val total = 8 + payload.size
            val head = ByteBuffer.allocate(8).order(LE).putInt(OP_DEQUEUE).putInt(total).array()
            synchronized(output) { output.write(head); output.write(payload); output.flush() }
        }

        fun readPacket(): Packet? {
            val h = readFully(8) ?: return null
            val bb = ByteBuffer.wrap(h).order(LE)
            val op = bb.int
            val total = bb.int
            if (total < 8 || total > 64 * 1024 * 1024) {
                log("codec: BAD hdr op=${op.toString(16)} total=$total hex=${h.joinToString("") { "%02x".format(it) }}")
                return null
            }
            val body = readFully(total - 8) ?: return null
            log("codec: r op=${op.toString(16)} total=$total")
            return Packet(op, body)
        }

        private fun readFully(n: Int): ByteArray? {
            val b = ByteArray(n)
            var off = 0
            while (off < n) {
                val k = try { input.read(b, off, n - off) } catch (_: Throwable) { return null }
                if (k <= 0) return null
                off += k
            }
            return b
        }
    }

    inner class Packet(val op: Int, val body: ByteArray) {
        fun u32(off: Int): Int = ByteBuffer.wrap(body, off, 4).order(LE).int
        fun u64(off: Int): Long = ByteBuffer.wrap(body, off, 8).order(LE).long
        fun blob(off: Int): ByteArray? {
            if (off + 4 > body.size) return null
            val n = u32(off)
            if (n < 0 || off + 4 + n > body.size) return null
            return body.copyOfRange(off + 4, off + 4 + n)
        }
    }

    /** One host MediaCodec instance; decoder thread owns the codec and drains frames. */
    private inner class Decoder {
        @Volatile private var codec: MediaCodec? = null
        @Volatile private var closed = false
        private var width = 0
        private var height = 0
        private var eosPending = false
        private val ready = ArrayDeque<Evt>()
        private var frameThread: Thread? = null

        fun open(): Boolean = try {
            val list = MediaCodecListCompat.hardwareAvcDecoder()
            if (list == null) { log("codec: no hardware AVC decoder"); false } else {
                codec = MediaCodec.createByCodecName(list)
                true
            }
        } catch (e: Throwable) {
            log("codec: open failed: ${e.message}")
            false
        }

        fun configure(csd: ByteArray) {
            val c = codec ?: return
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(256 * 1024, csd.size + 4096))
            if (csd.isNotEmpty()) {
                val parts = splitAnnexB(csd)
                if (parts.size >= 2) {
                    fmt.setByteBuffer("csd-0", ByteBuffer.wrap(parts[0]))
                    fmt.setByteBuffer("csd-1", ByteBuffer.wrap(parts[1]))
                }
            }
            try {
                c.configure(fmt, null, null, 0); c.start()
                frameThread = Thread({ drain() }, "codec-drain").apply { isDaemon = true; start() }
                log("codec: started")
            } catch (e: Throwable) {
                log("codec: configure failed: ${e.message}")
            }
        }

        @Volatile private var started = false
        private var csdCache: ByteArray? = null
        private val pendingInput = ArrayDeque<Nal>()
        private var semiBailLogged = false
        private var rowScratch = ByteArray(0)

        /** reusable scratch row buffer (drain thread is single-owner) */
        private fun rowBuf(n: Int): ByteArray {
            if (rowScratch.size < n) rowScratch = ByteArray(n)
            return rowScratch
        }

        fun queue(nal: ByteArray, pts: Long, flags: Int): Int {
            // MediaCodec is touched only by the drain thread (single-owner
            // model): dequeueInputBuffer/dequeueOutputBuffer share an internal
            // lock, and a blocked holder stalled the guest for seconds.
            if ((flags and CODEC_FLAG_CFG) != 0) {
                csdCache = (csdCache ?: ByteArray(0)) + byteArrayOf(0, 0, 0, 1) + nal
                if (!started) {
                    // Hardware AVC decoders require csd-0 (SPS) + csd-1 (PPS);
                    // start only once both arrived. NALs keep queuing meanwhile.
                    val parts = splitAnnexB(csdCache!!)
                    if (parts.size >= 2 || csdCache!!.size > 1024) {
                        configure(csdCache!!); started = true; csdCache = null
                    }
                }
            }
            synchronized(pendingInput) {
                if (pendingInput.size >= 1024) {
                    pendingInput.pollFirst()
                    log("codec: input backlog overflow, dropped oldest NAL")
                }
                pendingInput.addLast(Nal(nal, pts, flags))
                // real backlog size: the shim throttles its input pump on
                // this so the queue never grows enough to overflow
                return pendingInput.size
            }
        }

        fun flush() {
            try { codec?.flush() } catch (_: Throwable) {}
            synchronized(ready) { ready.clear() }
            eosPending = false
        }

        fun dequeue(s: Session, seq: Int) {
            // Reply immediately: the guest's OMX looper is single-threaded and
            // must never block here (it also feeds input on the same thread).
            val e = synchronized(ready) { ready.pollFirst() }
            if (e == null) s.sendDequeue(seq, CODEC_NO_FRAME, 0, 0, 0, null)
            else try { s.sendDequeue(seq, e.status, e.pts, e.w, e.h, e.frame) }
            catch (t: Throwable) { log("codec: dequeue send failed: ${t.message}") }
        }

        fun frameClosed() { }

        private fun offer(status: Int, pts: Long, w: Int, h: Int, frame: ByteArray?) {
            synchronized(ready) {
                if (ready.size >= 16) ready.pollFirst()
                ready.addLast(Evt(status, pts, w, h, frame))
            }
        }

        private fun drain() {
            val info = MediaCodec.BufferInfo()
            while (!closed) {
                val c = codec ?: break
                // feed queued input first (never blocks long: all MediaCodec
                // calls happen on this thread only)
                // Pump as many pending NALs as MediaCodec accepts right now:
                // the codec's limited input-buffer pool is the natural
                // backpressure. Pumping only one per loop starved the decoder
                // (dequeueOutputBuffer sleeps up to 10ms per round) and the
                // queue overflow then dropped NALs, breaking the H.264
                // reference chain — jerky, stuttering video.
                while (true) {
                    val nal = synchronized(pendingInput) { pendingInput.pollFirst() } ?: break
                    try {
                        val i = c.dequeueInputBuffer(0)
                        if (i < 0) {
                            synchronized(pendingInput) { pendingInput.addFirst(nal) }
                            break
                        }
                        val buf = c.getInputBuffer(i)
                        if (buf != null && buf.capacity() >= nal.data.size) {
                            buf.clear(); buf.put(nal.data)
                            val f = if ((nal.flags and CODEC_FLAG_EOS) != 0)
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                            c.queueInputBuffer(i, 0, nal.data.size, nal.pts, f)
                            if (f != 0) eosPending = true
                            log("codec: fed NAL ${nal.data.size}B")
                        } else {
                            log("codec: input buffer too small for ${nal.data.size}B")
                        }
                    } catch (t: Throwable) {
                        log("codec: feed failed: ${t.message}")
                        synchronized(pendingInput) { pendingInput.addFirst(nal) }
                        break
                    }
                }
                // releaseOutputBuffer throws IllegalStateException if the
                // player stopped/released the codec underneath us (Alook's
                // floating player does that) — that must never kill the drain
                // thread, let alone the whole VM process
                val idx = try { c.dequeueOutputBuffer(info, 2_000) }
                catch (t: Throwable) { log("codec: dequeueOutput failed: ${t.message}"); break }
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) log("codec: out timeout")
                else if (idx >= 0) log("codec: out frame ${info.size}B flags=${info.flags}")
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = try { c.outputFormat } catch (_: Throwable) { break }
                    width = f.getInteger(MediaFormat.KEY_WIDTH)
                    height = f.getInteger(MediaFormat.KEY_HEIGHT)
                    offer(CODEC_FORMAT_CHANGED, 0, width, height, null)
                    continue
                }
                if (idx < 0) continue
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    eosPending = true
                    try { c.releaseOutputBuffer(idx, false) } catch (t: Throwable) { log("codec: release eos failed: ${t.message}"); break }
                    offer(CODEC_EOS, 0, 0, 0, null)
                    continue
                }
                val image = try { c.getOutputImage(idx) } catch (_: Throwable) { null }
                val frame = image?.let { img ->
                    // never let a bad frame kill the drain thread (and the whole
                    // VM process): drop the frame and keep decoding
                    try {
                        val planes = img.planes
                        val y = planes[0]; val u = planes[1]; val v = planes[2]
                        val w = img.width; val h = img.height
                        val cw = w / 2; val ch = h / 2
                        val out = ByteArray(w * h + cw * ch * 2)
                        // Image planes are often semi-planar (NV12): U and V share
                        // one buffer with pixelStride 2. Sample with pixelStride to
                        // produce tight planar YU12 for the guest.
                        copyPlane(y.buffer, y.rowStride, y.pixelStride, w, h, out, 0)
                        if (!copyChromaSemi(u, cw, ch, out, w * h, w * h + cw * ch)) {
                            copyPlane(u.buffer, u.rowStride, u.pixelStride, cw, ch, out, w * h)
                            copyPlane(v.buffer, v.rowStride, v.pixelStride, cw, ch, out, w * h + cw * ch)
                        }
                        out
                    } catch (t: Throwable) {
                        log("codec: frame copy failed: ${t.message}")
                        null
                    } finally {
                        runCatching { img.close() }
                    }
                }
                try { c.releaseOutputBuffer(idx, false) } catch (t: Throwable) { log("codec: release failed: ${t.message}"); break }
                val pts = info.presentationTimeUs
                if (frame != null) offer(CODEC_FRAME, pts, width, height, frame)
            }
        }

        fun close() { closed = true; try { codec?.stop() } catch (_: Throwable) {}; try { codec?.release() } catch (_: Throwable) {} }

        private fun splitAnnexB(b: ByteArray): List<ByteArray> {
            val out = ArrayList<ByteArray>()
            var start = -1
            for (i in 0 until b.size - 3) {
                val sc = (b[i].toInt() and 0xff) == 0 && (b[i + 1].toInt() and 0xff) == 0 &&
                        ((b[i + 2].toInt() and 0xff) == 1 || ((b[i + 2].toInt() and 0xff) == 0 && (b[i + 3].toInt() and 0xff) == 1))
                if (sc) { if (start >= 0) out.add(b.copyOfRange(start, i)); start = i }
            }
            if (start >= 0) out.add(b.copyOfRange(start, b.size))
            return out
        }

        /** Semi-planar (NV12) fast path: U and V interleave in one buffer with
         *  pixelStride 2; read shorts in bulk and de-interleave. */
        private fun copyChromaSemi(u: Image.Plane, cw: Int, ch: Int,
                                   dst: ByteArray, offU: Int, offV: Int): Boolean {
            if (u.pixelStride != 2 || u.rowStride % 2 != 0) return false
            val bb = u.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val base = bb.position() / 2
            val rowShorts = u.rowStride / 2
            // some decoders expose a backing buffer shorter than rowStride*ch
            // (aligned-height quirks); process row by row and black out the
            // rows that fall outside instead of throwing from the drain thread
            val capShorts = bb.capacity() / 2
            val sb = bb.asShortBuffer()
            val row = ShortArray(cw)
            for (y in 0 until ch) {
                val start = base + y * rowShorts
                if (start < 0 || start + cw > capShorts) {
                    java.util.Arrays.fill(dst, offU + y * cw, offU + (y + 1) * cw, 0)
                    java.util.Arrays.fill(dst, offV + y * cw, offV + (y + 1) * cw, 0)
                    if (!semiBailLogged) { semiBailLogged = true; log("codec: nv12 row out of range: y=$y start=$start cw=$cw capShorts=$capShorts") }
                    continue
                }
                sb.position(start)
                sb.get(row, 0, cw)
                var du = offU + y * cw
                var dv = offV + y * cw
                for (x in 0 until cw) {
                    val p = row[x].toInt()
                    dst[du++] = (p and 0xff).toByte()
                    dst[dv++] = ((p shr 8) and 0xff).toByte()
                }
            }
            return true
        }

        private fun copyPlane(src: ByteBuffer, rowStride: Int, pixelStride: Int,
                              w: Int, h: Int, dst: ByteArray, off: Int) {
            val base = src.position()   // Plane.getBuffer() starts at the plane's first pixel
            val cap = src.capacity()
            for (y in 0 until h) {
                val rowStart = base + y * rowStride
                if (rowStart < 0 || rowStart + w * pixelStride > cap) {
                    // row outside the backing buffer: emit black rather than crash
                    java.util.Arrays.fill(dst, off + y * w, off + (y + 1) * w, 0)
                    continue
                }
                src.position(rowStart)
                if (pixelStride == 1) {
                    src.get(dst, off + y * w, w)
                } else {
                    // bulk-read the row, then sample by pixelStride; a
                    // byte-at-a-time ByteBuffer walk is far too slow here
                    val need = (w - 1) * pixelStride + 1
                    val tmp = rowBuf(need)
                    src.get(tmp, 0, need)
                    var s = 0
                    for (x in 0 until w) {
                        dst[off + y * w + x] = tmp[s]
                        s += pixelStride
                    }
                }
            }
        }
    }

    private data class Evt(val status: Int, val pts: Long, val w: Int, val h: Int, val frame: ByteArray?)
    private data class Nal(val data: ByteArray, val pts: Long, val flags: Int)

    companion object {
        private val LE = ByteOrder.LITTLE_ENDIAN
        private const val PROTOCOL = 1
        private const val OP_HELLO = 0x6000
        private const val OP_CREATE = 0x6001
        private const val OP_ATTACH = 0x6002
        private const val OP_CONFIG = 0x6003
        private const val OP_QUEUE = 0x6004
        private const val OP_DEQUEUE = 0x6005
        private const val OP_FLUSH = 0x6006
        private const val OP_STOP = 0x6007
        private const val OP_INPUT_AVAIL = 0x6008
        private const val OP_REATTACH = 0x6009
        private const val CODEC_FLAG_CFG = 1
        private const val CODEC_FLAG_EOS = 2
        private const val CODEC_FRAME = 0
        private const val CODEC_FORMAT_CHANGED = 1
        private const val CODEC_EOS = 2
        private const val CODEC_NO_FRAME = 4

        object MediaCodecListCompat {
            fun hardwareAvcDecoder(): String? {
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
                val name = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS)
                    .findDecoderForFormat(fmt) ?: return null
                if (name.contains("google", true)) return null
                return name
            }
        }
    }
}

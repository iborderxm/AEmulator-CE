/* Wire protocol shared by the guest OMX shim and the host CodecHost service.
 * Its framing follows the GL bridge (native/glbridge/common.h): an 8-byte
 * little-endian header (op, total) followed by fixed fields and blobs.
 * A blob is u32 length + bytes padded to a multiple of four.
 *
 * Two connections per decoder instance:
 *   control (first packet HELLO): request/reply; INPUT_AVAIL is host->guest.
 *   frame   (first packet ATTACH): pipelined DEQUEUE requests (u32 seq).
 */
#ifndef AEMU_CODEC_COMMON_H
#define AEMU_CODEC_COMMON_H
#include <stdint.h>

#define AEMU_CODEC_PROTOCOL 1
#define AEMU_CODEC_SOCKET "/dev/socket/aemu_codec"

enum {
    OP_CODEC_HELLO = 0x6000,
    OP_CODEC_CREATE,          /* u32 mime -> u64 handle (0: error) */
    OP_CODEC_ATTACH,          /* u64 handle -> u32 ok (frame connection) */
    OP_CODEC_CONFIG,          /* u64 handle, blob csd */
    OP_CODEC_QUEUE,           /* u64 handle, u64 pts_us, u32 flags, blob NAL -> u32 credit_left */
    OP_CODEC_DEQUEUE,         /* u64 handle, u32 seq -> u32 seq, u32 status, u64 pts, u32 w, u32 h, blob YU12 */
    OP_CODEC_FLUSH,           /* u64 handle -> u32 ok */
    OP_CODEC_STOP,            /* u64 handle, control connection closes after this */
    OP_CODEC_INPUT_AVAIL,     /* u64 handle, u32 credit_delta (host -> guest, on control) */
    OP_CODEC_REATTACH = 0x6009, /* u64 handle -> u32 ok; rebind fresh connection */
    OP_CODEC_LAST
};

enum {
    CODEC_FLAG_CFG = 1,
    CODEC_FLAG_EOS = 2
};

enum {
    CODEC_FRAME = 0,
    CODEC_FORMAT_CHANGED = 1,
    CODEC_EOS = 2,
    CODEC_FLUSHED = 3,
    CODEC_NO_FRAME = 4   /* non-blocking poll: no output ready yet */
};

#endif

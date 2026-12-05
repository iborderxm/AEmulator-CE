#!/bin/sh
# Build the guest OMX shim for AOSP 8.1/9 (tags 27/28, 32-bit codec process).
#
# The shim subclasses the real AOSP base classes; the base-class symbols come
# from the guest's own libraries at runtime, so they are listed as DT_NEEDED
# via link-time references to copies pulled from the image:
#   tag 28 -> /tmp/aemu-link     (q9c9rx,  API 28)
#   tag 27 -> /tmp/aemu-link-27  (kwe2uk,  API 27)
set -e
TAG=${1:?usage: sh build.sh <kernel tag>}
case "$TAG" in
  27) LINK=/tmp/aemu-link-27 ;;
  28) LINK=/tmp/aemu-link ;;
  *) echo "unsupported tag $TAG (27/28 only)"; exit 1 ;;
esac
NDK=${NDK:-$ANDROID_NDK_HOME}
BIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"
[ -x "$BIN/clang++" ] || BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
cd "$(dirname "$0")"
D="../../app/src/main/assets/engines/n64-$TAG"
[ -d "$D" ] || { echo "missing engine dir $D"; exit 1; }
OUT="$D/system#lib#libstagefright_soft_avcdec.so"

for lib in libstagefright_omx libstagefright_foundation libmedia_omx libutils libcutils libc++; do
    [ -f "$LINK/$lib.so" ] || { echo "missing $LINK/$lib.so (pull from the image first)"; exit 1; }
done

"$BIN/clang++" --target=armv7a-linux-androideabi23 -std=gnu++11 -Os -fPIC -shared \
  -fno-exceptions -fno-rtti -fno-stack-protector -nostdlib++ \
  -Wl,-z,norelro -Wl,--build-id=none \
  -I. -Iomx -o "$OUT" codec_shim.cpp SimpleSoftOMXComponent.cpp SoftVideoDecoderOMXComponent.cpp \
  "$LINK/libstagefright_omx.so" "$LINK/libstagefright_foundation.so" \
  "$LINK/libmedia_omx.so" "$LINK/libutils.so" \
  "$LINK/libc++.so" "$LINK/liblog.so" -lc -lm -ldl

# do not strip: SoftOMXPlugin dlsym's the mangled createSoftOMXComponent name
ls -la "$OUT"

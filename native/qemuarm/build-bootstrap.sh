#!/bin/sh
# Host-side bootstrap for native/qemuarm.
#
# Fetches the four pinned, hash-verified baseline inputs (QEMU source archive,
# Alpine aarch64 minirootfs, main/community APKINDEX), builds a throwaway
# aarch64 Alpine chroot, and runs build-inner-bootstrap.sh inside it to
# discover the exact package set and emit dependencies.lock. The inner script
# then delegates to the audited build-inner.sh to compile the static qemu-arm
# binary and collect the corresponding source.
#
# This is a ONE-TIME generator. The produced dependencies.lock must be reviewed
# and committed; afterwards the pinned build-android.sh / qemu-arm.yml reproduce
# the environment offline. This script requires network access and an aarch64
# host; it is NOT part of the reproducible path.
set -eu
export LC_ALL=C TZ=UTC

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
OUT="${OUT:-$SCRIPT_DIR/../out/qemu-arm-bootstrap}"
CACHE="${CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/aemu-qemuarm}"
ALP="${ALP:-/tmp/aemu-qemuarm-alpine}"

fail() { printf 'error: %s\n' "$*" >&2; exit 1; }

if [ "$(uname -m)" != "aarch64" ]; then
	printf 'host arch %s is not aarch64; bootstrap requires an arm64 Linux runner\n' "$(uname -m)" >&2
	exit 2
fi
[ "$(id -u)" = "0" ] || fail "must run as root (use sudo)"
command -v curl >/dev/null || fail "curl not found"
command -v tar >/dev/null || fail "tar not found"

# --- Pinned baseline inputs (same values as build-inner-bootstrap.sh) ---
QEMU_VERSION=8.2.4
ALPINE_BRANCH=v3.20
CDN=https://dl-cdn.alpinelinux.org/alpine
QEMU_URL=https://download.qemu.org/qemu-8.2.4.tar.xz
QEMU_SHA256=ecf5537feab92641b99d7482f551f2195d3a5bd34acef9d52bfbff353a607397
ALPINE_ROOTFS=alpine-minirootfs-3.20.10-aarch64.tar.gz
ALPINE_ROOTFS_URL=$CDN/$ALPINE_BRANCH/releases/aarch64/$ALPINE_ROOTFS
ALPINE_ROOTFS_SHA256=61ac877fdbcee6914731bc22a4ed5668ea3470f201f97a7078931c48b71bbeec
ALPINE_MAIN_INDEX_URL=$CDN/$ALPINE_BRANCH/main/aarch64/APKINDEX.tar.gz
ALPINE_MAIN_INDEX_SHA256=c9a6f6d02d08fd53bb54b179edd89eb279dd7fe693d74ed098eb503df8e14c7c
ALPINE_COMMUNITY_INDEX_URL=$CDN/$ALPINE_BRANCH/community/aarch64/APKINDEX.tar.gz
ALPINE_COMMUNITY_INDEX_SHA256=2978db487b00dcd4fb62608056cbc84a0d0d9bfd3ab804cab52ca56ca08f0e0a

download() {
	url=$1; out=$2; expected=$3
	mkdir -p "$(dirname "$out")"
	if [ -f "$out" ]; then
		actual=$(sha256sum "$out" | awk '{print $1}')
		[ "$actual" = "$expected" ] && { printf 'cached %s\n' "$out"; return 0; }
	fi
	printf 'downloading %s\n' "$url"
	curl -fsSL --retry 3 --connect-timeout 20 -o "$out" "$url"
	actual=$(sha256sum "$out" | awk '{print $1}')
	[ "$actual" = "$expected" ] || fail "hash mismatch for $url (expected $expected, got $actual)"
}

printf '== fetch pinned baseline inputs ==\n'
mkdir -p "$CACHE"
download "$QEMU_URL" "$CACHE/qemu-$QEMU_VERSION.tar.xz" "$QEMU_SHA256"
download "$ALPINE_ROOTFS_URL" "$CACHE/$ALPINE_ROOTFS" "$ALPINE_ROOTFS_SHA256"
download "$ALPINE_MAIN_INDEX_URL" "$CACHE/APKINDEX-main.tar.gz" "$ALPINE_MAIN_INDEX_SHA256"
download "$ALPINE_COMMUNITY_INDEX_URL" "$CACHE/APKINDEX-community.tar.gz" "$ALPINE_COMMUNITY_INDEX_SHA256"

printf '== prepare aarch64 Alpine chroot at %s ==\n' "$ALP"
rm -rf "$ALP"; mkdir -p "$ALP"
tar -xzf "$CACHE/$ALPINE_ROOTFS" -C "$ALP"

# Cleanup mounts on exit.
cleanup() {
	umount -l "$ALP/proc" 2>/dev/null || true
	umount -l "$ALP/dev" 2>/dev/null || true
}
trap cleanup EXIT INT TERM

mount -t proc proc "$ALP/proc" 2>/dev/null || mount -t proc -o bind /proc "$ALP/proc"
mount --rbind /dev "$ALP/dev" 2>/dev/null || mount --bind /dev "$ALP/dev"
[ -f /etc/resolv.conf ] && cp -L /etc/resolv.conf "$ALP/etc/resolv.conf" || true

printf '== stage inputs and scripts into the chroot ==\n'
mkdir -p "$ALP/root/downloads" "$ALP/root/aemu"
cp "$CACHE/qemu-$QEMU_VERSION.tar.xz" "$ALP/root/downloads/"
cp "$CACHE/$ALPINE_ROOTFS" "$ALP/root/downloads/"
cp "$CACHE/APKINDEX-main.tar.gz" "$ALP/root/downloads/"
cp "$CACHE/APKINDEX-community.tar.gz" "$ALP/root/downloads/"
cp "$SCRIPT_DIR/build-android.sh" "$ALP/root/aemu/"
cp "$SCRIPT_DIR/build-inner-bootstrap.sh" "$ALP/root/aemu/"
cp "$SCRIPT_DIR/build-inner.sh" "$ALP/root/aemu/"
cp "$SCRIPT_DIR/verify-elf.py" "$ALP/root/aemu/"
[ -d "$SCRIPT_DIR/patches" ] && cp -r "$SCRIPT_DIR/patches" "$ALP/root/aemu/"
[ -d "$SCRIPT_DIR/licenses" ] && cp -r "$SCRIPT_DIR/licenses" "$ALP/root/aemu/"
[ -d "$SCRIPT_DIR/src" ] && cp -r "$SCRIPT_DIR/src" "$ALP/root/aemu/"

printf '== run bootstrap inside the chroot ==\n'
mkdir -p "$OUT"
BUILD_RUN_ID=${BUILD_RUN_ID:-bootstrap}
BUILD_RUN_ATTEMPT=${BUILD_RUN_ATTEMPT:-1}
SOURCE_COMMIT=${SOURCE_COMMIT:-release-$QEMU_VERSION}
# shellcheck disable=SC2086
chroot "$ALP" /usr/bin/env -i \
	HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
	LC_ALL=C TZ=UTC \
	BUILD_RUN_ID="$BUILD_RUN_ID" \
	BUILD_RUN_ATTEMPT="$BUILD_RUN_ATTEMPT" \
	SOURCE_COMMIT="$SOURCE_COMMIT" \
	QEMU_VERSION="$QEMU_VERSION" \
	QEMU_SHA256="$QEMU_SHA256" \
	ALPINE_ROOTFS="$ALPINE_ROOTFS" \
	ALPINE_ROOTFS_SHA256="$ALPINE_ROOTFS_SHA256" \
	APORTS_REPOSITORY="${APORTS_REPOSITORY:-https://github.com/alpinelinux/aports}" \
	QEMUARM_OFFLINE=0 \
	/bin/sh /root/aemu/build-inner-bootstrap.sh

printf '== copy outputs out of the chroot ==\n'
if [ ! -f "$ALP/root/out/libqemu_arm.so" ]; then
	fail "build did not produce /root/out/libqemu_arm.so"
fi
cp -a "$ALP/root/out/." "$OUT/"
# The bootstrap runs as root; make outputs readable (and the binary
# executable) by the invoking user so non-root CI steps can verify/upload.
chmod -R a+rX "$OUT"
[ -f "$OUT/libqemu_arm.so" ] && chmod a+rx "$OUT/libqemu_arm.so"
printf 'bootstrap outputs in %s\n' "$OUT"
ls -la "$OUT"

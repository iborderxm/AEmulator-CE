#!/usr/bin/env bash
# Build the Android arm64-host qemu-arm binary from the inputs pinned in
# dependencies.lock. Run on aarch64 Linux as root (CI uses sudo). The only
# optional environment inputs are output/work locations and CI attribution.
set -euo pipefail
export LC_ALL=C
export TZ=UTC

SCRIPT_DIR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT=$(cd -- "$SCRIPT_DIR/../.." && pwd)
LOCK="$SCRIPT_DIR/dependencies.lock"
OUT=${QEMUARM_OUTPUT_DIR:-"$SCRIPT_DIR/artifact"}
INPUT_DIR=${QEMUARM_INPUT_DIR:-}
OFFLINE=${QEMUARM_OFFLINE:-0}

fail() { printf 'error: %s\n' "$*" >&2; exit 1; }
[ "$(uname -m)" = "aarch64" ] || fail "an aarch64 Linux host is required; uname -m returned $(uname -m)"
[ "$(id -u)" = "0" ] || fail "run as root (for example, with sudo) to create the isolated Alpine chroot"
[ -f "$LOCK" ] || fail "missing $LOCK"
case "$OFFLINE" in 0|1) ;; *) fail "QEMUARM_OFFLINE must be 0 or 1" ;; esac
[ "$OFFLINE" = 0 ] || [ -n "$INPUT_DIR" ] || fail "offline mode requires QEMUARM_INPUT_DIR"
for command in curl tar sha256sum mount mountpoint umount chroot python3; do
    command -v "$command" >/dev/null 2>&1 || fail "missing host command: $command"
done

lock_value() {
    local key=$1 line
    while IFS= read -r line; do
        case "$line" in
            "$key="*) printf '%s\n' "${line#*=}"; return 0 ;;
        esac
    done < "$LOCK"
    fail "missing lock key $key"
}

QEMU_VERSION=$(lock_value QEMU_VERSION)
QEMU_URL=$(lock_value QEMU_URL)
QEMU_SHA256=$(lock_value QEMU_SHA256)
ALPINE_ROOTFS=$(lock_value ALPINE_ROOTFS)
ALPINE_ROOTFS_URL=$(lock_value ALPINE_ROOTFS_URL)
ALPINE_ROOTFS_SHA256=$(lock_value ALPINE_ROOTFS_SHA256)
ALPINE_MAIN_INDEX_URL=$(lock_value ALPINE_MAIN_INDEX_URL)
ALPINE_MAIN_INDEX_SHA256=$(lock_value ALPINE_MAIN_INDEX_SHA256)
ALPINE_COMMUNITY_INDEX_URL=$(lock_value ALPINE_COMMUNITY_INDEX_URL)
ALPINE_COMMUNITY_INDEX_SHA256=$(lock_value ALPINE_COMMUNITY_INDEX_SHA256)
PACKAGE_COUNT=$(lock_value PACKAGE_COUNT)
APORTS_REPOSITORY=$(lock_value APORTS_REPOSITORY)
[ "$QEMU_VERSION" = "8.2.4" ] || fail "Phase 1A is pinned to QEMU 8.2.4"
[ "$PACKAGE_COUNT" -gt 0 ] 2>/dev/null || fail "invalid PACKAGE_COUNT"
if [ -n "$INPUT_DIR" ]; then
    [ -d "$INPUT_DIR" ] || fail "QEMUARM_INPUT_DIR is not a directory: $INPUT_DIR"
    INPUT_DIR=$(cd -- "$INPUT_DIR" && pwd)
fi

mkdir -p "$OUT"
OUT=$(cd -- "$OUT" && pwd)
[ -z "$(ls -A "$OUT")" ] || fail "output directory must be empty: $OUT"
WORK=$(mktemp -d /var/tmp/aemu-qemuarm.XXXXXX)
ALP="$WORK/rootfs"
DOWNLOADS="$WORK/downloads"
KEEP_WORK=${QEMUARM_KEEP_WORK:-0}
cleanup() {
    local status=$?
    set +e
    if mountpoint -q "$ALP/proc" 2>/dev/null; then umount "$ALP/proc"; fi
    if mountpoint -q "$ALP/dev" 2>/dev/null; then umount "$ALP/dev"; fi
    if [ "$KEEP_WORK" = 1 ]; then
        printf 'build chroot retained at %s\n' "$WORK" >&2
    else
        rm -rf -- "$WORK"
    fi
    return "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -p "$ALP" "$DOWNLOADS"

fetch_locked() {
    local relative=$1 url=$2 expected=$3 source actual
    case "$relative" in
        ''|/*|*..*) fail "unsafe locked input path: $relative" ;;
    esac
    [[ "$expected" =~ ^[0-9a-f]{64}$ ]] || fail "invalid SHA-256 for $relative"
    local destination="$DOWNLOADS/$relative"
    mkdir -p "$(dirname -- "$destination")"
    if [ -n "$INPUT_DIR" ]; then
        source="$INPUT_DIR/$relative"
        [ -f "$source" ] || fail "locked input is absent from $INPUT_DIR: $relative"
        cp -- "$source" "$destination"
    else
        [ "$OFFLINE" = 0 ] || fail "offline mode attempted to fetch $relative"
        curl --fail --location --silent --show-error --retry 3 --retry-all-errors \
            --output "$destination" "$url"
    fi
    actual=$(sha256sum "$destination" | awk '{print $1}')
    [ "$actual" = "$expected" ] || fail "$relative SHA-256 mismatch: expected $expected, got $actual"
    printf 'verified %s  %s\n' "$actual" "$relative"
}

printf '== Fetch and verify immutable build inputs ==\n'
fetch_locked "qemu-$QEMU_VERSION.tar.xz" "$QEMU_URL" "$QEMU_SHA256"
fetch_locked "$ALPINE_ROOTFS" "$ALPINE_ROOTFS_URL" "$ALPINE_ROOTFS_SHA256"
fetch_locked "APKINDEX-main.tar.gz" "$ALPINE_MAIN_INDEX_URL" "$ALPINE_MAIN_INDEX_SHA256"
fetch_locked "APKINDEX-community.tar.gz" "$ALPINE_COMMUNITY_INDEX_URL" "$ALPINE_COMMUNITY_INDEX_SHA256"

count=0
while IFS=$'\t' read -r kind repo name version origin commit license sha256 url; do
    [ "$kind" = P ] || continue
    case "$repo" in main|community) ;; *) fail "invalid package repository: $repo" ;; esac
    [[ "$name" =~ ^[A-Za-z0-9._+-]+$ ]] || fail "unsafe package name: $name"
    [[ "$version" =~ ^[A-Za-z0-9._+-]+$ ]] || fail "unsafe package version: $version"
    [[ "$commit" =~ ^[0-9a-f]{40}$ ]] || fail "invalid aports commit for $name"
    expected_url="https://dl-cdn.alpinelinux.org/alpine/v3.20/$repo/aarch64/$name-$version.apk"
    [ "$url" = "$expected_url" ] || fail "unexpected package URL for $name: $url"
    fetch_locked "packages/$repo/$name-$version.apk" "$url" "$sha256"
    count=$((count + 1))
done < "$LOCK"
[ "$count" = "$PACKAGE_COUNT" ] || fail "lock contains $count packages, expected $PACKAGE_COUNT"

printf '== Create pinned Alpine chroot ==\n'
tar -xzf "$DOWNLOADS/$ALPINE_ROOTFS" -C "$ALP"
printf '%s\n' "$ALPINE_ROOTFS_SHA256" > "$ALP/.pinned-rootfs-sha256"
if [ -f /etc/resolv.conf ]; then cp -f /etc/resolv.conf "$ALP/etc/resolv.conf"; fi
mountpoint -q "$ALP/proc" || mount -t proc proc "$ALP/proc"
mountpoint -q "$ALP/dev" || mount --bind /dev "$ALP/dev"
mkdir -p "$ALP/root/aemu"
cp -a "$DOWNLOADS" "$ALP/root/downloads"
cp "$SCRIPT_DIR/build-android.sh" "$SCRIPT_DIR/build-inner.sh" "$SCRIPT_DIR/verify-elf.py" \
    "$SCRIPT_DIR/dependencies.lock" "$ALP/root/aemu/"
cp -a "$SCRIPT_DIR/patches" "$ALP/root/aemu/patches"
cp -a "$SCRIPT_DIR/licenses" "$ALP/root/aemu/licenses"
if [ -d "$SCRIPT_DIR/src" ]; then cp -a "$SCRIPT_DIR/src" "$ALP/root/aemu/src"; fi
if [ -d "$SCRIPT_DIR/alpine-sources" ]; then
    cp -a "$SCRIPT_DIR/alpine-sources" "$ALP/root/aemu/alpine-sources"
fi

SOURCE_COMMIT=${SOURCE_COMMIT:-}
if [ -z "$SOURCE_COMMIT" ] && command -v git >/dev/null 2>&1; then
    SOURCE_COMMIT=$(git -C "$REPO_ROOT" rev-parse HEAD 2>/dev/null || true)
fi
SOURCE_COMMIT=${SOURCE_COMMIT:-unknown}
BUILD_RUN_ID=${BUILD_RUN_ID:-local}
BUILD_RUN_ATTEMPT=${BUILD_RUN_ATTEMPT:-1}

printf '== Build, inspect, and collect corresponding sources ==\n'
chroot "$ALP" /usr/bin/env -i \
    PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    HOME=/root LC_ALL=C TZ=UTC \
    "QEMU_VERSION=$QEMU_VERSION" \
    "QEMU_SHA256=$QEMU_SHA256" \
    "ALPINE_ROOTFS=$ALPINE_ROOTFS" \
    "ALPINE_ROOTFS_SHA256=$ALPINE_ROOTFS_SHA256" \
    "APORTS_REPOSITORY=$APORTS_REPOSITORY" \
    "SOURCE_COMMIT=$SOURCE_COMMIT" \
    "BUILD_RUN_ID=$BUILD_RUN_ID" \
    "BUILD_RUN_ATTEMPT=$BUILD_RUN_ATTEMPT" \
    "QEMUARM_OFFLINE=$OFFLINE" \
    /bin/sh /root/aemu/build-inner.sh

cp -a "$ALP/root/out/." "$OUT/"
printf '== Recheck artifact outside the chroot ==\n'
python3 "$SCRIPT_DIR/verify-elf.py" "$OUT/libqemu_arm.so"
version_output=$("$OUT/libqemu_arm.so" --version)
printf '%s\n' "$version_output"
printf '%s\n' "$version_output" | grep -F 'qemu-arm version 8.2.4' >/dev/null || \
    fail "unexpected qemu-arm --version output"
(cd "$OUT" && sha256sum -c SHA256SUMS)
printf '== Artifact ready: %s ==\n' "$OUT"

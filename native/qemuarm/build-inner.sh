#!/bin/sh
# Executed only inside the fresh, pinned Alpine chroot created by build-android.sh.
set -eu
export LC_ALL=C
export TZ=UTC

AEMU=/root/aemu
DOWNLOADS=/root/downloads
OUT=/root/out
SOURCE_DIR="/root/qemu-$QEMU_VERSION"
BUILD_DIR="$SOURCE_DIR/build-static"
SOURCE_STAGE=/root/source-stage
TAB=$(printf '\t')

fail() { printf 'error: %s\n' "$*" >&2; exit 1; }
lock_value() {
    key=$1
    while IFS= read -r line; do
        case "$line" in
            "$key="*) printf '%s\n' "${line#*=}"; return 0 ;;
        esac
    done < "$AEMU/dependencies.lock"
    fail "missing lock key $key"
}

printf '== Install exact locked APK files without network access ==\n'
set -- /root/downloads/packages/*/*.apk
[ -f "$1" ] || fail "no locked APK files were copied into the chroot"
apk add --no-network --no-cache "$@"
# `apk info -v <name>` prints "name-version - description", which does not match
# the clean "name-version" lines the bootstrap recorded from `apk info -v` (no
# args). Snapshot the same clean listing and grep it to stay format-consistent.
apk info -v > /tmp/installed-verify
while IFS="$TAB" read -r kind repo name version origin commit license sha256 url; do
    [ "$kind" = P ] || continue
    grep -Fx "$name-$version" /tmp/installed-verify >/dev/null || \
        fail "installed package mismatch: expected $name-$version"
done < "$AEMU/dependencies.lock"

printf '== Verify and unpack pristine QEMU %s ==\n' "$QEMU_VERSION"
QEMU_ARCHIVE="$DOWNLOADS/qemu-$QEMU_VERSION.tar.xz"
printf '%s  %s\n' "$QEMU_SHA256" "$QEMU_ARCHIVE" | sha256sum -c -
tar -xJf "$QEMU_ARCHIVE" -C /root
[ -d "$SOURCE_DIR" ] || fail "QEMU archive did not create $SOURCE_DIR"
cd "$SOURCE_DIR"

# The series file is authoritative: an unlisted patch is an error, not an
# silently applied input. The initial series intentionally contains no patches.
while IFS= read -r patch_name; do
    case "$patch_name" in ''|'#'*) continue ;; esac
    case "$patch_name" in
        *[!A-Za-z0-9._-]*) fail "unsafe patch name in series: $patch_name" ;;
    esac
    [ -f "$AEMU/patches/$patch_name" ] || fail "listed patch is missing: $patch_name"
    printf 'apply %s\n' "$patch_name"
    patch -p1 --no-backup-if-mismatch -i "$AEMU/patches/$patch_name"
done < "$AEMU/patches/series"
for patch_path in "$AEMU"/patches/*.patch; do
    [ -e "$patch_path" ] || continue
    patch_name=${patch_path##*/}
    grep -Fx "$patch_name" "$AEMU/patches/series" >/dev/null || \
        fail "patch is not listed in series: $patch_name"
done
if [ -d "$AEMU/src" ]; then
    find "$AEMU/src" -mindepth 1 -maxdepth 1 -type f \
        -exec cp {} "$SOURCE_DIR/linux-user/" \;
fi

# Capture the actual patched source before creating any build outputs in it.
mkdir -p "$SOURCE_STAGE" "$OUT"
cp -a "$DOWNLOADS" "$SOURCE_STAGE/inputs"
cp "$AEMU/build-android.sh" "$AEMU/build-inner.sh" "$AEMU/verify-elf.py" \
    "$AEMU/dependencies.lock" "$SOURCE_STAGE/"
cp -a "$AEMU/patches" "$SOURCE_STAGE/patches"
cp -a "$AEMU/licenses" "$SOURCE_STAGE/licenses"
if [ -d "$AEMU/src" ]; then cp -a "$AEMU/src" "$SOURCE_STAGE/src"; fi
cp -a "$SOURCE_DIR" "$SOURCE_STAGE/qemu-$QEMU_VERSION"

printf '== Configure only static arm-linux-user ==\n'
mkdir -p "$BUILD_DIR"
cd "$BUILD_DIR"
set -- \
    --static \
    --target-list=arm-linux-user \
    --disable-system \
    --disable-tools \
    --disable-docs \
    --disable-guest-agent \
    --disable-werror \
    --without-default-features \
    --extra-cflags=-O2 \
    --extra-cflags=-D_LARGEFILE64_SOURCE \
    "--extra-ldflags=-Wl,-z,max-page-size=16384 -Wl,-Map=$OUT/qemu-arm.map"
printf '%s\n' "$@" > "$OUT/configure-flags.txt"
../configure "$@"
ninja qemu-arm
cp qemu-arm "$OUT/libqemu_arm.so"
strip "$OUT/libqemu_arm.so"
file "$OUT/libqemu_arm.so"
python3 "$AEMU/verify-elf.py" "$OUT/libqemu_arm.so"
version_output=$("$OUT/libqemu_arm.so" --version)
printf '%s\n' "$version_output"
printf '%s\n' "$version_output" | grep -F "qemu-arm version $QEMU_VERSION" >/dev/null || \
    fail "unexpected qemu-arm --version output"
[ -s "$OUT/qemu-arm.map" ] || fail "linker did not produce the required map"

printf '== Identify every non-QEMU linker input ==\n'
# The map embeds real input paths (always containing '/') plus ld bookkeeping
# lines such as "LOAD linker script ..."; only the former are linker inputs.
: > "$OUT/link-inputs-ignored.txt"
awk -v ignored="$OUT/link-inputs-ignored.txt" '
    $1 == "LOAD" {
        if ($2 ~ /\//) print $2
        else print $0 >> ignored
    }' "$OUT/qemu-arm.map" | sort -u > "$OUT/link-inputs-all.txt"
[ -s "$OUT/link-inputs-all.txt" ] || fail "link map contains no LOAD entries"
: > "$OUT/link-inputs.txt"
: > "$OUT/linked-packages.txt"
while IFS= read -r input; do
    case "$input" in
        /*) full=$input ;;
        *) full=$BUILD_DIR/$input ;;
    esac
    # The linker map records gcc -B paths containing "../.." and Alpine's
    # merged-/usr symlinks; `apk info --who-owns` only matches the real path.
    full=$(readlink -f "$full")
    [ -f "$full" ] || fail "linker input no longer exists: $input"
    case "$full" in
        "$SOURCE_DIR"/*)
            printf 'qemu\t%s\n' "$input" >> "$OUT/link-inputs.txt"
            continue
            ;;
        /usr/*|/lib/*) ;;
        *) fail "unrecognized linker input outside QEMU and Alpine: $full" ;;
    esac
    owner_line=$(apk info --who-owns "$full")
    [ "$(printf '%s\n' "$owner_line" | wc -l | tr -d ' ')" = 1 ] || \
        fail "multiple or missing APK owners for $full"
    owner=${owner_line##* }
    matched=0
    while IFS="$TAB" read -r kind repo name version origin commit license sha256 url; do
        [ "$kind" = P ] || continue
        if [ "$owner" = "$name-$version" ]; then
            case "$origin" in
                *[!A-Za-z0-9._+-]*) fail "unsafe source origin: $origin" ;;
            esac
            printf 'L\t%s\t%s\t%s\t%s\t%s\n' \
                "$repo" "$name" "$version" "$origin" "$commit" >> "$OUT/linked-packages.txt"
            matched=1
            break
        fi
    done < "$AEMU/dependencies.lock"
    [ "$matched" = 1 ] || fail "APK owner $owner is not in dependencies.lock"
    printf '%s\t%s\t%s\n' "$owner" "$full" "$commit" >> "$OUT/link-inputs.txt"
done < "$OUT/link-inputs-all.txt"
sort -u "$OUT/linked-packages.txt" > "$OUT/linked-packages.sorted"
mv "$OUT/linked-packages.sorted" "$OUT/linked-packages.txt"
[ -s "$OUT/linked-packages.txt" ] || fail "no Alpine static link inputs were identified"
awk -F '\t' '{ print $2 "|" $5 "|" $6 }' "$OUT/linked-packages.txt" | sort -u \
    > "$OUT/linked-origins.txt"

printf '== Collect licenses for actual linked packages ==\n'
mkdir -p "$OUT/licenses"
cp -a "$AEMU/licenses/." "$OUT/licenses/"
mkdir -p "$OUT/licenses/QEMU-upstream"
for license_file in LICENSE COPYING; do
    [ -f "$SOURCE_DIR/$license_file" ] || fail "QEMU license is missing: $license_file"
    cp "$SOURCE_DIR/$license_file" "$OUT/licenses/QEMU-upstream/$license_file"
done
if [ -f "$SOURCE_DIR/COPYING.LIB" ]; then
    cp "$SOURCE_DIR/COPYING.LIB" "$OUT/licenses/QEMU-upstream/COPYING.LIB"
fi
if [ -d "$SOURCE_DIR/licenses" ]; then
    cp -a "$SOURCE_DIR/licenses" "$OUT/licenses/QEMU-upstream/per-file-licenses"
fi
while IFS="$TAB" read -r kind repo name version origin commit; do
    [ "$kind" = L ] || continue
    apk info -L "$name" > /root/package-files.txt
    while IFS= read -r entry; do
        case "$entry" in ''|*' contains:'*) continue ;; esac
        clean=${entry#/}
        case "$clean" in ''|*..*) fail "unsafe package license path: $entry" ;; esac
        full="/$clean"
        case "$full" in
            /usr/share/licenses/*|*/COPYING*|*/COPYRIGHT*|*/LICENSE*|*/LICENCE*|*/NOTICE*) ;;
            *) continue ;;
        esac
        [ -f "$full" ] || continue
        destination="$OUT/licenses/alpine/$origin/packages/$name/$clean"
        mkdir -p "$(dirname "$destination")"
        cp -L "$full" "$destination"
    done < /root/package-files.txt
done < "$OUT/linked-packages.txt"

printf '== Fetch exact aports recipes and upstream source distfiles ==\n'
APORTS_GIT=/root/aports-git
SOURCE_WORK=/root/source-work
mkdir -p "$SOURCE_WORK"
if [ "$QEMUARM_OFFLINE" = 0 ]; then
    mkdir -p "$APORTS_GIT"
    git -C "$APORTS_GIT" init -q
    git -C "$APORTS_GIT" remote add origin "$APORTS_REPOSITORY"
fi
while IFS='|' read -r repo origin commit; do
    [ -n "$repo" ] || continue
    key="$repo--$origin"
    work="$SOURCE_WORK/$key"
    bundle="$SOURCE_STAGE/alpine-sources/$key"
    included="$AEMU/alpine-sources/$key"
    mkdir -p "$work/recipe" "$work/distfiles" "$bundle"
    printf '%s\n' "$commit" > "$work/aports-commit"
    if [ "$QEMUARM_OFFLINE" = 0 ]; then
        printf 'fetch %s at %s\n' "$origin" "$commit"
        git -C "$APORTS_GIT" -c protocol.version=2 fetch --depth=1 --filter=blob:none \
            origin "$commit"
        [ "$(git -C "$APORTS_GIT" rev-parse "$commit^{commit}")" = "$commit" ] || \
            fail "aports commit verification failed for $origin"
        git -C "$APORTS_GIT" archive "$commit" "$repo/$origin" | tar -x -C "$work/recipe"
    else
        [ -d "$included/recipe" ] || fail "offline source recipe is missing: $key"
        [ -d "$included/distfiles" ] || fail "offline source distfiles are missing: $key"
        [ "$(cat "$included/aports-commit")" = "$commit" ] || \
            fail "offline aports commit mismatch for $origin"
        cp -a "$included/recipe/." "$work/recipe/"
        cp -a "$included/distfiles/." "$work/distfiles/"
    fi
    package_dir="$work/recipe/$repo/$origin"
    [ -f "$package_dir/APKBUILD" ] || fail "aports recipe is incomplete for $origin"
    # abuild obtains exactly the recipe's source= inputs and verifies the
    # recipe checksums. A missing or changed distfile is a hard failure.
    (cd "$package_dir" && SRCDEST="$work/distfiles" abuild -F fetch)
    (cd "$package_dir" && SRCDEST="$work/distfiles" abuild -F unpack)

    if [ -d "$package_dir/src" ]; then
        (cd "$package_dir/src" && find . -maxdepth 4 -type f \
            \( -iname 'copying*' -o -iname 'copyright*' -o -iname 'license*' \
               -o -iname 'licence*' -o -iname 'notice*' \) -print) \
            > "$work/license-files.txt"
        if [ -s "$work/license-files.txt" ]; then
            mkdir -p "$OUT/licenses/alpine/$origin/upstream"
            (cd "$package_dir/src" && tar -cf - -T "$work/license-files.txt") | \
                tar -xf - -C "$OUT/licenses/alpine/$origin/upstream"
        fi
        rm -rf "$package_dir/src"
    fi
    cp -a "$work/recipe/." "$bundle/recipe/"
    cp -a "$work/distfiles/." "$bundle/distfiles/"
    cp "$work/aports-commit" "$bundle/aports-commit"
    [ -n "$(find "$OUT/licenses/alpine/$origin" -type f -print -quit 2>/dev/null)" ] || \
        fail "no license text collected for linked source origin $origin"
done < "$OUT/linked-origins.txt"

mkdir -p "$SOURCE_STAGE/build-metadata"
cp "$OUT/qemu-arm.map" "$OUT/configure-flags.txt" "$OUT/link-inputs.txt" \
    "$OUT/linked-packages.txt" "$SOURCE_STAGE/build-metadata/"
cp -a "$OUT/licenses/." "$SOURCE_STAGE/licenses/"

printf '== Create complete corresponding source archive ==\n'
tar -czf "$OUT/qemu-arm-sources.tar.gz" -C "$SOURCE_STAGE" .
SOURCE_SHA256=$(sha256sum "$OUT/qemu-arm-sources.tar.gz" | awk '{print $1}')
BINARY_SHA256=$(sha256sum "$OUT/libqemu_arm.so" | awk '{print $1}')
cp "$AEMU/dependencies.lock" "$OUT/dependencies.lock"

{
    printf 'AEmulator CE qemu-arm Phase 1A build manifest\n'
    printf 'built_utc=%s\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
    printf 'source_commit=%s\n' "$SOURCE_COMMIT"
    printf 'workflow_run_id=%s\n' "$BUILD_RUN_ID"
    printf 'workflow_run_attempt=%s\n' "$BUILD_RUN_ATTEMPT"
    printf 'host_arch=%s\n' "$(uname -m)"
    printf 'qemu_version=%s\n' "$QEMU_VERSION"
    printf 'qemu_archive_sha256=%s\n' "$QEMU_SHA256"
    printf 'alpine_rootfs=%s\n' "$ALPINE_ROOTFS"
    printf 'alpine_rootfs_sha256=%s\n' "$ALPINE_ROOTFS_SHA256"
    printf 'alpine_main_index_sha256=%s\n' "$(lock_value ALPINE_MAIN_INDEX_SHA256)"
    printf 'alpine_community_index_sha256=%s\n' "$(lock_value ALPINE_COMMUNITY_INDEX_SHA256)"
    printf 'aports_repository=%s\n' "$APORTS_REPOSITORY"
    printf 'repository_install=offline direct APK files; apk update is never run\n'
    printf 'source_scope=pristine and patched QEMU, all locked binary build inputs, and source recipes/distfiles for every non-QEMU linker input\n'
    printf 'binary_sha256=%s\n' "$BINARY_SHA256"
    printf 'source_archive_sha256=%s\n' "$SOURCE_SHA256"
    printf '\n== compiler and sysroot ==\n'
    gcc --version
    printf 'gcc_dumpmachine=%s\n' "$(gcc -dumpmachine)"
    printf 'gcc_print_sysroot=%s\n' "$(gcc -print-sysroot)"
    printf 'chroot_sysroot=/ (pinned Alpine minirootfs)\n'
    ld --version
    printf 'meson=%s\n' "$(meson --version)"
    printf 'ninja=%s\n' "$(ninja --version)"
    printf 'python=%s\n' "$(python3 --version 2>&1)"
    printf '\n== file identity ==\n'
    file "$OUT/libqemu_arm.so"
    printf '\n== configure arguments ==\n'
    cat "$OUT/configure-flags.txt"
    printf '\n== patches listed in series ==\n'
    grep -v '^#' "$AEMU/patches/series" | grep -v '^$' || true
    printf '\n== actual linked Alpine packages ==\n'
    cat "$OUT/linked-packages.txt"
    printf '\n== all installed package versions ==\n'
    apk info -v | sort
    printf '\n== build script and verifier hashes ==\n'
    sha256sum "$AEMU/build-android.sh" "$AEMU/build-inner.sh" "$AEMU/verify-elf.py" \
        "$AEMU/dependencies.lock"
    printf '\n== license hashes ==\n'
    (cd "$OUT" && find licenses -type f -exec sha256sum {} +)
} > "$OUT/BUILD-MANIFEST.txt"

(cd "$OUT" && find . -type f ! -name SHA256SUMS -exec sha256sum {} + | sort -k2 > SHA256SUMS)
printf '== qemu-arm artifact complete ==\n'
printf 'binary sha256: %s\nsource sha256: %s\n' "$BINARY_SHA256" "$SOURCE_SHA256"

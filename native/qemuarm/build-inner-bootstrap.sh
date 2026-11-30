#!/bin/sh
# One-time bootstrap that runs INSIDE a fresh aarch64 Alpine chroot.
#
# It discovers the exact package set and aports commit required to build a
# fully static arm-linux-user QEMU, writes native/qemuarm/dependencies.lock,
# and then hands off to the audited build-inner.sh to compile, audit the link
# inputs, and collect the corresponding source.
#
# Run ONCE to materialise the lock. After the generated lock is reviewed and
# committed, the pinned build-android.sh / qemu-arm.yml reproduce the identical
# environment offline without any network access. This script must never be
# part of the reproducible (pinned) path; it only bootstraps the lock.
set -eu
export LC_ALL=C TZ=UTC

AEMU=/root/aemu
DOWNLOADS=/root/downloads
OUT=/root/out
TAB=$(printf '\t')
fail() { printf 'error: %s\n' "$*" >&2; exit 1; }

# --- Pinned, hash-verified baseline inputs. Hashes are taken from official
#     sources (QEMU upstream, Alpine release checksums, the live APKINDEX) and
#     are identical to the values the pinned build uses. Only the package set
#     below is discovered; everything else is fixed. ---
QEMU_VERSION=8.2.4
ALPINE_BRANCH=v3.20
APORTS_BRANCH=3.20-stable
# Use the GitHub mirror: GitHub Actions runners are blocked by gitlab.alpinelinux.org
# with HTTP 418 on ls-remote/clone; the mirror tracks the same refs (verified).
APORTS_REPOSITORY=${APORTS_REPOSITORY:-https://github.com/alpinelinux/aports}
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

# Toolchain proven to build a static arm-linux-user QEMU on Alpine v3.20
# aarch64 (reference: SENSES qemu/build-android.sh). `samurai` provides the
# `ninja` command; do NOT substitute ninja-build, whose binary is not in PATH.
# git/ca-certificates/abuild are required by build-inner.sh's online source
# collection and are recorded in the lock so the offline path has them too.
TOOLCHAIN='build-base meson samurai pkgconf python3 py3-pip py3-setuptools py3-distlib bison flex linux-headers glib-dev glib-static zlib-static curl tar xz git ca-certificates abuild'

printf '== bootstrap: verify pinned baseline inputs ==\n'
check_hash() {
	actual=$(sha256sum "$1" | awk '{print $1}')
	[ "$actual" = "$2" ] || fail "$1 sha256 mismatch (expected $2, got $actual)"
	printf 'verified %s  %s\n' "$actual" "$1"
}
check_hash "$DOWNLOADS/qemu-$QEMU_VERSION.tar.xz" "$QEMU_SHA256"
check_hash "$DOWNLOADS/$ALPINE_ROOTFS" "$ALPINE_ROOTFS_SHA256"
check_hash "$DOWNLOADS/APKINDEX-main.tar.gz" "$ALPINE_MAIN_INDEX_SHA256"
check_hash "$DOWNLOADS/APKINDEX-community.tar.gz" "$ALPINE_COMMUNITY_INDEX_SHA256"

printf '== bootstrap: parse APKINDEX into a package lookup ==\n'
: > /tmp/pkgdb
for repo in main community; do
	d=/tmp/apkidx-$repo
	mkdir -p "$d"
	tar -xzf "$DOWNLOADS/APKINDEX-$repo.tar.gz" -C "$d"
	# Output: name-version \t name \t version \t origin \t license \t repo
	awk -v repo="$repo" '
		BEGIN { RS=""; FS="\n" }
		{
			p=""; v=""; o=""; l=""
			for (i = 1; i <= NF; i++) {
				k = substr($i, 1, 1); r = substr($i, 3)
				if (k == "P") p = r
				else if (k == "V") v = r
				else if (k == "o") o = r
				else if (k == "L") l = r
			}
			if (p != "") {
				if (o == "") o = p
				printf "%s-%s\t%s\t%s\t%s\t%s\t%s\n", p, v, p, v, o, l, repo
			}
		}
	' "$d/APKINDEX" >> /tmp/pkgdb
done
printf 'indexed packages: '; wc -l < /tmp/pkgdb
for need in gcc musl-dev glib-static zlib-static samurai; do
	awk -F'\t' -v n="$need" '$2 == n { found = 1; exit } END { exit !found }' /tmp/pkgdb \
		|| fail "required package '$need' not found in APKINDEX snapshot"
done

printf '== bootstrap: install build toolchain from network (only unpinned step) ==\n'
apk update -q
# Bring the minirootfs base set up to the pinned index versions. The minirootfs
# ships older base packages (e.g. apk-tools) whose versions are absent from the
# current index, so enumerate-installed would fail to resolve them otherwise.
apk upgrade -q -a
# shellcheck disable=SC2086
apk add -q $TOOLCHAIN

printf '== bootstrap: resolve the aports branch commit ==\n'
git -c protocol.version=2 ls-remote --heads "$APORTS_REPOSITORY" "$APORTS_BRANCH" > /tmp/lsremote
aports_commit=$(awk -v b="refs/heads/$APORTS_BRANCH" '$2 == b { print $1; found = 1 } END { if (!found) exit 1 }' /tmp/lsremote)
[ -n "$aports_commit" ] || fail "could not resolve $APORTS_REPOSITORY branch $APORTS_BRANCH"
printf 'aports %s = %s\n' "$APORTS_BRANCH" "$aports_commit"

printf '== bootstrap: enumerate installed packages, fetch APKs, hash them ==\n'
mkdir -p "$DOWNLOADS/packages/main" "$DOWNLOADS/packages/community"
apk info -v | sort -u > /tmp/installed
: > /tmp/lockbody
count=0
while IFS= read -r nv; do
	[ -n "$nv" ] || continue
	line=$(awk -F'\t' -v nv="$nv" '$1 == nv { print; exit }' /tmp/pkgdb)
	[ -n "$line" ] || fail "installed package '$nv' not present in APKINDEX snapshot"
	name=$(printf '%s' "$line" | cut -f2)
	version=$(printf '%s' "$line" | cut -f3)
	origin=$(printf '%s' "$line" | cut -f4)
	license=$(printf '%s' "$line" | cut -f5)
	repo=$(printf '%s' "$line" | cut -f6)
	apkfile="$DOWNLOADS/packages/$repo/$name-$version.apk"
	if [ ! -f "$apkfile" ]; then
		( cd "$DOWNLOADS/packages/$repo" && apk fetch -q "$name" ) \
			|| fail "apk fetch '$name' failed"
	fi
	[ -f "$apkfile" ] || fail "missing $apkfile after fetch"
	sha=$(sha256sum "$apkfile" | awk '{print $1}')
	url="$CDN/$ALPINE_BRANCH/$repo/aarch64/$name-$version.apk"
	printf 'P\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
		"$repo" "$name" "$version" "$origin" "$aports_commit" "$license" "$sha" "$url" \
		>> /tmp/lockbody
	count=$((count + 1))
done < /tmp/installed
printf 'packages recorded: %s\n' "$count"
[ "$count" -gt 0 ] || fail "no packages recorded"

printf '== bootstrap: write dependencies.lock ==\n'
LOCK="$AEMU/dependencies.lock"
{
	printf 'QEMU_VERSION=%s\n' "$QEMU_VERSION"
	printf 'QEMU_URL=%s\n' "$QEMU_URL"
	printf 'QEMU_SHA256=%s\n' "$QEMU_SHA256"
	printf 'ALPINE_ROOTFS=%s\n' "$ALPINE_ROOTFS"
	printf 'ALPINE_ROOTFS_URL=%s\n' "$ALPINE_ROOTFS_URL"
	printf 'ALPINE_ROOTFS_SHA256=%s\n' "$ALPINE_ROOTFS_SHA256"
	printf 'ALPINE_MAIN_INDEX_URL=%s\n' "$ALPINE_MAIN_INDEX_URL"
	printf 'ALPINE_MAIN_INDEX_SHA256=%s\n' "$ALPINE_MAIN_INDEX_SHA256"
	printf 'ALPINE_COMMUNITY_INDEX_URL=%s\n' "$ALPINE_COMMUNITY_INDEX_URL"
	printf 'ALPINE_COMMUNITY_INDEX_SHA256=%s\n' "$ALPINE_COMMUNITY_INDEX_SHA256"
	printf 'PACKAGE_COUNT=%s\n' "$count"
	printf 'APORTS_REPOSITORY=%s\n' "$APORTS_REPOSITORY"
	cat /tmp/lockbody
} > "$LOCK"
printf 'wrote %s (%s lines)\n' "$LOCK" "$(wc -l < "$LOCK")"

printf '== bootstrap: hand off to audited build-inner.sh ==\n'
# Re-export everything build-inner.sh expects. QEMUARM_OFFLINE=0 lets it fetch
# the aports recipes and upstream distfiles for the corresponding-source archive;
# the generated lock guarantees the installed package set is exact.
export QEMU_VERSION QEMU_SHA256 ALPINE_ROOTFS ALPINE_ROOTFS_SHA256 \
	APORTS_REPOSITORY QEMUARM_OFFLINE=0
exec /bin/sh "$AEMU/build-inner.sh"

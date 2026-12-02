package app.aemu.core.trim

import android.system.Os
import android.system.OsConstants
import app.aemu.core.GuestImage
import app.aemu.core.ImageStore
import app.aemu.core.VmPaths
import java.io.File

/** Files that go away together, e.g. one app directory plus its dalvik-cache entries. */
data class TrimTarget(val id: String, val files: List<File>, val bytes: Long)

data class TrimResult(val freed: Long = 0, val removed: Int = 0, val failed: List<String> = emptyList())

/** Everything the crop dialog offers: system data, apps and the Google bundle. */
data class TrimPlan(val system: List<SystemItem>, val apps: List<FirmwareApp>, val google: GoogleGroup?)

/**
 * Common execution layer for cropping an imported image: path checks, read-only bits, deletion,
 * statistics and the log. It must only be used while the machine is stopped — the guest keeps its
 * files open otherwise.
 */
class Trimmer(
    private val paths: VmPaths,
    private val img: GuestImage,
    private val log: (String) -> Unit = {},
) {
    val root: File get() = paths.root
    private val rootPath by lazy { runCatching { root.canonicalPath }.getOrDefault(root.absolutePath) }

    /** Scans both kinds of crop: system data and the firmware's own apps. */
    fun plan(): TrimPlan {
        val scan = AppTrim.scan(root)
        return TrimPlan(SystemTrim.plan(root, scan.apps) { size(it) }, scan.apps, scan.google)
    }

    fun size(files: List<File>): Long = files.sumOf { f ->
        if (!inside(f)) 0L else runCatching { ImageStore.du(f) }.getOrDefault(0L)
    }

    fun apply(
        targets: List<TrimTarget>,
        progress: (String) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ): TrimResult {
        // read the packages about to be removed (before their APKs are gone) so the split-permission
        // declarations referencing them can be pruned once the files are deleted
        val removedPkgs = collectPackages(targets)
        var freed = 0L
        var removed = 0
        val failed = ArrayList<String>()
        for (t in targets) {
            if (cancelled()) break
            var got = 0L
            var touched = false
            for (f in t.files) {
                if (cancelled()) break
                val rel = runCatching { f.relativeTo(root).path }.getOrDefault(f.name)
                if (!f.exists()) continue
                // a symlinked tree (a clone sharing another image) must never be touched
                if (!inside(f)) {
                    failed += rel
                    continue
                }
                progress(rel)
                val was = runCatching { ImageStore.du(f) }.getOrDefault(0L)
                val ok = runCatching { ImageStore.wipe(f) }.isSuccess && !f.exists()
                if (ok) {
                    freed += was
                    got += was
                    touched = true
                } else {
                    failed += rel
                }
            }
            if (touched) {
                removed++
                record("removed ${t.id}: ${got / (1L shl 20)} MB")
            }
        }
        if (removedPkgs.isNotEmpty()) pruneSplitPermissions(removedPkgs)
        if (freed > 0 || removed > 0) refreshSize()
        if (failed.isNotEmpty()) record("failed: ${failed.size} item(s)")
        return TrimResult(freed, removed, failed)
    }

    /** Recomputes the size shown on the machine card after files were removed. */
    fun refreshSize() {
        runCatching {
            ImageStore.update(paths.ctx, img.id) { it.copy(sizeBytes = ImageStore.du(paths.dir)) }
        }
    }

    private fun record(line: String) {
        log(line)
        runCatching {
            paths.bin.mkdirs()
            File(paths.bin, "trim.log").appendText(line + "\n")
        }
    }

    /** package names of the apps in [targets], read from their manifests before deletion. */
    private fun collectPackages(targets: List<TrimTarget>): Set<String> {
        val out = HashSet<String>()
        for (t in targets) for (f in t.files) {
            val apks = when {
                f.isDirectory -> AppTrim.orderedApks(AppTrim.apksOf(f))
                f.name.endsWith(".apk") -> listOf(f)
                else -> emptyList()
            }
            for (apk in apks) {
                val pkg = ApkManifest.read(apk)?.pkg ?: continue
                out += pkg
                break // one package per app directory is enough
            }
        }
        return out
    }

    /**
     * Removes `<split-permission>` declarations whose source permission was defined by one of the
     * just-removed packages. PackageManagerService aborts the boot with "Unknown source permission
     * ... in split permissions" when such a declaration outlives its provider — the Google bundle is
     * the common case (GMS defines com.google.android.gms.permission.ACTIVITY_RECOGNITION).
     */
    private fun pruneSplitPermissions(removedPkgs: Set<String>) {
        val seen = HashSet<String>()
        for (part in AppTrim.PARTS) {
            val dir = File(root, "$part/etc/permissions")
            val list = dir.listFiles() ?: continue
            for (f in list) {
                if (!f.isFile || !f.name.endsWith(".xml")) continue
                if (!inside(f)) continue
                // product and system/product may be two links to the same tree: handle each file once
                val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                if (!seen.add(canon)) continue
                val text = runCatching { f.readText() }.getOrNull() ?: continue
                val (out, dropped) = pruneSplitPermissionsXml(text, removedPkgs)
                if (dropped.isEmpty()) continue
                val rel = runCatching { f.relativeTo(root).path }.getOrDefault(f.name)
                if (!out.contains("<split-permission")) {
                    if (runCatching { ImageStore.wipe(f) }.isSuccess && !f.exists())
                        record("removed $rel: split-permission source package removed")
                } else if (out != text) {
                    if (runCatching { f.writeText(out) }.isSuccess)
                        record("pruned split-permission in $rel: ${dropped.joinToString()}")
                }
            }
        }
    }

    /** Targets must stay inside this image: a symlink may point at another container or at the host. */
    private fun inside(f: File): Boolean {
        val p = runCatching { f.canonicalPath }.getOrNull() ?: return false
        if (p != rootPath && !p.startsWith(rootPath + File.separator)) return false
        return !isLink(f)
    }

    private fun isLink(f: File): Boolean =
        runCatching { OsConstants.S_ISLNK(Os.lstat(f.path).st_mode) }.getOrDefault(false)
}

/**
 * Removes every `<split-permission>` whose source package is in [removedPkgs] from a permissions
 * XML document, returning the rewritten text plus the source permission names that were dropped.
 * Only declarations whose provider is known to be gone are touched; framework (`android`) and other
 * surviving packages are left alone. Free of Android types so it can be unit tested on the JVM.
 */
internal fun pruneSplitPermissionsXml(text: String, removedPkgs: Set<String>): Pair<String, List<String>> {
    if (removedPkgs.isEmpty() || !text.contains("<split-permission")) return text to emptyList()
    var out = text
    val dropped = ArrayList<String>()
    for (m in SPLIT_PERMISSION_NAME.findAll(text)) {
        val name = m.groupValues[1]
        val pkg = splitSourcePackage(name) ?: continue
        if (pkg in removedPkgs) {
            out = removeSplitElement(out, name)
            dropped += name
        }
    }
    return out to dropped
}

private val SPLIT_PERMISSION_NAME = Regex("<split-permission\\b[^>]*name=\"([^\"]+)\"")

/** the package defining a split source permission, e.g. com.google.android.gms for ...permission.ACTIVITY_RECOGNITION */
private fun splitSourcePackage(permission: String): String? {
    val i = permission.indexOf(".permission.")
    return if (i > 0) permission.substring(0, i) else null
}

private fun removeSplitElement(text: String, name: String): String {
    val q = Regex.escape(name)
    val paired = Regex("(?s)[\\t ]*<split-permission\\b[^>]*name=\"$q\"[^>]*>.*?</split-permission>[\\t ]*\\r?\\n?")
    val self = Regex("[\\t ]*<split-permission\\b[^>]*name=\"$q\"[^>]*/>[\\t ]*\\r?\\n?")
    return text.replace(paired, "").replace(self, "")
}

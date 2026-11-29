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

    /** Targets must stay inside this image: a symlink may point at another container or at the host. */
    private fun inside(f: File): Boolean {
        val p = runCatching { f.canonicalPath }.getOrNull() ?: return false
        if (p != rootPath && !p.startsWith(rootPath + File.separator)) return false
        return !isLink(f)
    }

    private fun isLink(f: File): Boolean =
        runCatching { OsConstants.S_ISLNK(Os.lstat(f.path).st_mode) }.getOrDefault(false)
}

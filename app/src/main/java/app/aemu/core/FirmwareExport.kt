package app.aemu.core

import android.system.Os
import android.system.OsConstants
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream

/** The user stopped an export; the partially written archive has already been deleted. */
class ExportCancelled : IOException("cancelled")

/**
 * Packs a guest tree into a .tar.gz the importer can read back. Entries keep their permission bits and
 * symlinks stay links (the tree is full of them: system/vendor -> /vendor and so on). The archive is the
 * tree as it is, so a cropped firmware exports cropped.
 */
class FirmwareExport(
    private val img: GuestImage,
    private val paths: VmPaths,
    private val onProgress: (String, Float) -> Unit,
    private val cancelled: () -> Boolean,
) {
    fun run(): File {
        val root = paths.root
        if (!root.isDirectory) throw IOException("image tree is missing")
        val total = ImageStore.du(root).coerceAtLeast(1L)
        val dir = File(File(android.os.Environment.getExternalStorageDirectory(), FirmwareFolder.HOME), "exports")
            .apply { mkdirs() }
        // APKs and oat files are already compressed, but the tree as a whole still shrinks by about a third
        val need = total * 6 / 10
        val free = dir.usableSpace
        if (free in 1 until need) throw IOException("not enough space: need ~${need shr 20} MB, free ${free shr 20} MB")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val safe = img.name.replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").take(40).ifBlank { "firmware" }
        val out = File(dir, "$safe-$stamp.tar.gz")
        var written = 0L
        var lastReport = 0L
        try {
            FileOutputStream(out).use { fos ->
                GZIPOutputStream(BufferedOutputStream(fos, 1 shl 20)).use { gz ->
                    TarArchiveOutputStream(gz).use { tar ->
                        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

                        fun report(rel: String) {
                            val now = System.currentTimeMillis()
                            if (now - lastReport < 120) return
                            lastReport = now
                            onProgress(rel, (written.toFloat() / total).coerceIn(0f, 0.99f))
                        }

                        fun add(f: File, rel: String) {
                            if (cancelled()) throw ExportCancelled()
                            val st = runCatching { Os.lstat(f.path) }.getOrNull() ?: return
                            val mode = st.st_mode and 0xFFF
                            val time = Date(st.st_mtime * 1000)
                            when {
                                OsConstants.S_ISLNK(st.st_mode) -> {
                                    var target = runCatching { Os.readlink(f.path) }.getOrNull() ?: return
                                    if (target.startsWith("/")) {
                                        // an absolute link into this very image (the guest made it at runtime):
                                        // store it relative, so the archive does not depend on where the image lives
                                        val rootCanon = runCatching { root.canonicalPath }.getOrNull()
                                        val real = runCatching { f.canonicalPath }.getOrNull()
                                        if (rootCanon != null && real != null && real != rootCanon &&
                                            real.startsWith("$rootCanon/") && File(real).exists()) {
                                            // the kernel resolves the link's parent directory first, so the target
                                            // is relative to the canonical parent, not to the logical one
                                            val base = runCatching { f.parentFile?.canonicalFile }.getOrNull() ?: root
                                            target = runCatching { File(real).relativeTo(base).path }
                                                .getOrElse { return }
                                        }
                                    }
                                    tar.putArchiveEntry(TarArchiveEntry(rel, TarConstants.LF_SYMLINK).apply {
                                        this.mode = mode
                                        modTime = time
                                        linkName = target
                                    })
                                    tar.closeArchiveEntry()
                                }
                                OsConstants.S_ISDIR(st.st_mode) -> {
                                    tar.putArchiveEntry(TarArchiveEntry("$rel/", TarConstants.LF_DIR).apply {
                                        this.mode = mode
                                        modTime = time
                                    })
                                    tar.closeArchiveEntry()
                                    f.listFiles()?.sortedBy { it.name }?.forEach { add(it, "$rel/${it.name}") }
                                }
                                OsConstants.S_ISREG(st.st_mode) -> {
                                    val size = f.length()
                                    tar.putArchiveEntry(TarArchiveEntry(rel, TarConstants.LF_NORMAL).apply {
                                        this.size = size
                                        this.mode = mode
                                        modTime = time
                                    })
                                    FileInputStream(f).use { it.copyTo(tar, 1 shl 16) }
                                    tar.closeArchiveEntry()
                                    written += size
                                    report(rel)
                                }
                                // device nodes, fifos and sockets are not part of a flashable tree
                            }
                        }

                        // Ownership rows and their stamp are keyed by the old tree's device/inode pairs. A reimport
                        // creates new inodes, so seedOwners must build both files again on the first boot.
                        val transient = setOf("dhd.owners", "dhd.owners.seeded")
                        // system goes first: the importer uses it to recognise a complete rootfs, and then
                        // accepts the remaining top-level entries regardless of their alphabetical position.
                        root.listFiles()?.sortedBy { if (it.name == "system") "" else it.name }
                            ?.filterNot { it.name in transient }?.forEach { add(it, it.name) }
                    }
                }
            }
        } catch (t: Throwable) {
            out.delete()
            throw t
        }
        onProgress("", 1f)
        return out
    }
}

package app.aemu.core.trim

import android.system.Os
import android.system.OsConstants
import java.io.File

/** How much a crop item can hurt: SAFE is preselected, CAUTION is not, EXPERIMENTAL is opt-in. */
enum class Risk { SAFE, CAUTION, EXPERIMENTAL }

/** One selectable group of firmware data. [id] is stable, the UI takes its label from it. */
data class SystemItem(
    val id: String,
    val risk: Risk,
    val bytes: Long,
    val targets: List<TrimTarget>,
    /** hint key shown under the label, e.g. "first_boot" */
    val note: String? = null,
)

/**
 * Data the running system does not use. 32-bit system services now run through qemu-arm, so a 32-bit library or
 * binary there may be a real dependency; only 32-bit apps, their caches and the secondary zygote stay out of scope.
 */
object SystemTrim {
    const val NOTE_FIRST_BOOT = "first_boot"

    fun plan(root: File, apps: List<FirmwareApp>, sizeOf: (List<File>) -> Long): List<SystemItem> {
        val out = ArrayList<SystemItem>()

        // ---- SAFE ----

        val only32 = apps.filter { it.only32 }
        if (only32.isNotEmpty()) {
            val targets = only32.map { TrimTarget("app:${it.rel}", it.files, it.totalBytes) }
            out += SystemItem("apps32", Risk.SAFE, targets.sumOf { it.bytes }, targets)
        }

        // framework/arm holds the 32-bit boot image; only safe when the 64-bit one is there as well
        val arm = File(root, "system/framework/arm")
        if (arm.isDirectory && File(root, "system/framework/arm64").isDirectory) {
            val bytes = sizeOf(listOf(arm))
            if (bytes > 0) out += SystemItem("framework_arm", Risk.SAFE, bytes,
                listOf(TrimTarget("framework/arm", listOf(arm), bytes)))
        }

        // the guest reports abilist32 empty, so the 32-bit dalvik cache is never read
        val dalvikArm = File(root, "data/dalvik-cache/arm")
        if (dalvikArm.isDirectory) {
            val bytes = sizeOf(listOf(dalvikArm))
            if (bytes > 0) out += SystemItem("dalvik_arm", Risk.SAFE, bytes,
                listOf(TrimTarget("dalvik-cache/arm", listOf(dalvikArm), bytes)))
        }

        // caches of apps that were removed (by this feature or by the import's 32-bit rule)
        val orphan = AppTrim.orphanCache(root)
        if (orphan.isNotEmpty()) {
            val bytes = sizeOf(orphan)
            if (bytes > 0) out += SystemItem("dalvik_orphan", Risk.SAFE, bytes,
                listOf(TrimTarget("dalvik-cache/orphan", orphan, bytes)))
        }

        // ---- CAUTION ----

        // precompiled 32-bit code of the apps: unusable, but its removal makes the first boot recompile
        val oatArm = ArrayList<File>()
        for (e in AppTrim.entries(root)) {
            if (!e.isDirectory) continue
            val d = File(e, "oat/arm")
            if (d.isDirectory) oatArm += d
        }
        // the framework's own 32-bit dexopt lives outside the app dirs
        val frameworkOat = File(root, "system/framework/oat/arm")
        if (frameworkOat.isDirectory && File(root, "system/framework/oat/arm64").isDirectory) oatArm += frameworkOat
        if (oatArm.isNotEmpty()) {
            val bytes = sizeOf(oatArm)
            if (bytes > 0) {
                // without a 64-bit copy there is nothing left to run directly, so the first boot compiles again
                val needsCompile = oatArm.any { !File(it.parentFile, "arm64").isDirectory }
                out += SystemItem("oat_arm", Risk.CAUTION, bytes,
                    listOf(TrimTarget("oat/arm", oatArm, bytes)),
                    if (needsCompile) NOTE_FIRST_BOOT else null)
            }
        }

        // 32-bit system libraries, and the *32 executables that would need them. Engine files (egl) stay.
        // A 32-bit audioserver/mediaserver and its dependencies (linker, libc, libbinder, codecs) live here and are
        // started through qemu-arm, so removing them can break boot or media services, not only 32-bit apps.
        val sysLib = File(root, "system/lib")
        val sysBin = File(root, "system/bin")
        val sysFiles = (elf32Files(sysLib) { it.name == "egl" || it.name.startsWith("aemu") } +
            elf32Files(sysBin).filter { it.name.endsWith("32") })
            .distinctBy { canonical(it) }
        if (sysFiles.isNotEmpty()) {
            val bytes = sizeOf(sysFiles)
            if (bytes > 0) out += SystemItem("system_lib", Risk.EXPERIMENTAL, bytes,
                listOf(TrimTarget("system/lib 32-bit", sysFiles, bytes)))
        }

        // 32-bit vendor libraries: their services can run through qemu-arm and load these in /vendor/lib
        val vendorFiles = (elf32Files(File(root, "vendor/lib")) + elf32Files(File(root, "system/vendor/lib")))
            .distinctBy { canonical(it) }
        if (vendorFiles.isNotEmpty()) {
            val bytes = sizeOf(vendorFiles)
            if (bytes > 0) out += SystemItem("vendor_lib", Risk.EXPERIMENTAL, bytes,
                listOf(TrimTarget("vendor/lib 32-bit", vendorFiles, bytes)))
        }

        // EXPERIMENTAL: 32-bit vendor service binaries; removing one disables the HAL or vendor service it runs
        val vendorBin = (elf32Files(File(root, "vendor/bin")) + elf32Files(File(root, "system/vendor/bin")))
            .distinctBy { canonical(it) }
        if (vendorBin.isNotEmpty()) {
            val bytes = sizeOf(vendorBin)
            if (bytes > 0) out += SystemItem("vendor_hal32", Risk.EXPERIMENTAL, bytes,
                listOf(TrimTarget("vendor/bin 32-bit", vendorBin, bytes)))
        }

        return out
    }

    /**
     * Regular ELFCLASS32 files under [dir], not following links. Only these are removed: the 64-bit
     * copies and every non-ELF file (configs, scripts, data) are left alone.
     */
    private fun elf32Files(dir: File, skip: (File) -> Boolean = { false }): List<File> {
        val out = ArrayList<File>()
        fun walk(d: File) {
            for (f in d.listFiles().orEmpty()) {
                if (skip(f) || isLink(f)) continue
                if (f.isDirectory) walk(f) else if (f.isFile && isElf32(f)) out += f
            }
        }
        if (dir.isDirectory && !isLink(dir)) walk(dir)
        return out
    }

    private fun isElf32(f: File): Boolean = runCatching {
        f.inputStream().use { input ->
            val b = ByteArray(5)
            var n = 0
            while (n < 5) {
                val r = input.read(b, n, 5 - n)
                if (r <= 0) break
                n += r
            }
            n == 5 && b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte() &&
                b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte() && b[4] == 1.toByte()
        }
    }.getOrDefault(false)

    private fun isLink(f: File): Boolean =
        runCatching { OsConstants.S_ISLNK(Os.lstat(f.path).st_mode) }.getOrDefault(false)

    private fun canonical(f: File): String = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
}

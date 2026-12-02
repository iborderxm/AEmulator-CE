package app.aemu.core.trim

import app.aemu.core.ImageStore
import java.io.File

/** A package preinstalled in one of the firmware partitions. */
data class FirmwareApp(
    /** package from AndroidManifest.xml; null when the manifest could not be read (such an app is protected) */
    val pkg: String?,
    /** literal android:label, or the directory name */
    val label: String,
    /** the app directory, or the single APK file */
    val dir: File,
    /** path relative to the image root, used as a stable key and in the log */
    val rel: String,
    val apks: List<File>,
    /** size of the app directory (APKs, oat, libs) */
    val bytes: Long,
    /** size of the matching data/dalvik-cache entries */
    val cacheBytes: Long,
    val cacheFiles: List<File>,
    /** native code, none of it for arm64: such an app can never start in this engine */
    val only32: Boolean,
    /** Bluetooth app: the virtual phone has neither hardware nor a HAL for it */
    val bluetooth: Boolean,
    /** the name hints at Bluetooth but the package does not (shown, not preselected) */
    val bluetoothHint: Boolean,
    /** optional bundle, currently only "play" for the store */
    val group: String?,
    /** libraries this app asks for (android:uses-library) */
    val usesLibraries: List<String> = emptyList(),
    /** library names this app provides to other packages */
    val providedLibraries: List<String> = emptyList(),
    /** android:sharedUserId, shared apps are coupled to each other */
    val sharedUserId: String? = null,
    /** how many other apps declare a uses-library of this package */
    val usedBy: Int = 0,
    /** how many other apps share this app's uid */
    val sharedWith: Int = 0,
    /** part of the Google bundle only: hidden from the individual list */
    val hidden: Boolean = false,
) {
    val totalBytes: Long get() = bytes + cacheBytes
    val files: List<File> get() = listOf(dir) + cacheFiles
}

/** What the apps view shows, plus the Google bundle that is removed as a whole. */
data class ScanResult(val apps: List<FirmwareApp>, val google: GoogleGroup?)

/** Members of the Google bundle and the files that remove them. */
data class GoogleGroup(val packages: List<String>, val bytes: Long, val targets: List<TrimTarget>)

/**
 * Enumerates the apps a firmware ships in its system partitions and decides what the engine can and
 * cannot use. The import path reuses [entries] / [isOnly32], so the same rule decides what is removed
 * automatically after import and what the user is offered to remove later.
 */
object AppTrim {
    const val GROUP_PLAY = "play"
    const val GROUP_GOOGLE = "google"

    /** partitions and the app subdirectories in them */
    internal val PARTS = listOf(
        "system", "system/product", "system/system_ext",
        "product", "system_ext", "vendor", "odm",
    )
    private val APP_DIRS = listOf("app", "priv-app")

    /** packages whose removal breaks boot, the desktop or the input/install path */
    private val CRITICAL = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.packageinstaller",
        "com.google.android.permissioncontroller",
        "com.android.webview",
        "com.google.android.webview",
        "com.android.shell",
        "com.android.documentsui",
        "com.google.android.gms",
        // shared libraries other packages may declare with <uses-library>; removing them kills the
        // next boot in PackageManagerService ("Missing required shared library")
        "com.google.android.ext.shared",
        "com.google.android.ext.services",
    )
    private val CRITICAL_PREFIX = listOf(
        "com.android.launcher",
        "com.google.android.apps.nexuslauncher",
        "com.android.phone",
        "com.android.telephony",
        "com.android.providers.",
        "com.android.inputmethod.",
    )

    /** Google services that only make sense together with the Play store */
    private val GOOGLE_BASE = setOf(
        "com.google.android.gsf",
        "com.google.android.partnersetup",
    )

    /**
     * the bundle P3 removes as a whole, GMS included.
     * ext.shared/ext.services are NOT here: other packages can require the shared libraries they provide,
     * and removing them makes system_server die with "Missing required shared library" on the next boot.
     */
    private val GOOGLE_GROUP = setOf(
        "com.android.vending",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.google.android.partnersetup",
    )

    /** App directories (or standalone APKs) of the system partitions, without duplicates from links. */
    fun entries(root: File): List<File> {
        val out = ArrayList<File>()
        val seen = HashSet<String>()
        for (part in PARTS) {
            val base = File(root, part)
            if (!base.isDirectory) continue
            for (sub in APP_DIRS) {
                val apps = File(base, sub)
                if (!apps.isDirectory) continue
                for (e in apps.listFiles().orEmpty()) {
                    val key = runCatching { e.canonicalPath }.getOrDefault(e.absolutePath)
                    if (!seen.add(key)) continue
                    if (e.isDirectory) { if (hasApk(e)) out += e } else if (e.name.endsWith(".apk")) out += e
                }
            }
        }
        return out
    }

    fun apksOf(entry: File): List<File> =
        if (entry.isDirectory) entry.walkTopDown().maxDepth(3).filter { it.isFile && it.name.endsWith(".apk") }.toList()
        else if (entry.name.endsWith(".apk")) listOf(entry) else emptyList()

    /** base.apk first, then by size: the package, the label and the icon live in the base APK */
    fun orderedApks(apks: List<File>): List<File> =
        apks.sortedWith(compareByDescending<File> { it.name == "base.apk" }.thenByDescending { it.length() })

    fun isOnly32(apks: List<File>): Boolean {
        var arm64 = false
        var native = false
        for (apk in apks) {
            val (a64, libs) = apkAbis(apk)
            if (a64) { arm64 = true; break }
            if (libs) native = true
        }
        return !arm64 && native
    }

    /** (has arm64 libraries, has native libraries of any ABI) of an APK, read from the names in its archive */
    fun apkAbis(apk: File): Pair<Boolean, Boolean> = runCatching {
        java.util.zip.ZipFile(apk).use { zip ->
            var arm64 = false
            var native = false
            for (e in zip.entries()) {
                val name = e.name
                if (!name.startsWith("lib/")) continue
                native = true
                if (name.startsWith("lib/arm64-v8a/")) { arm64 = true; break }
            }
            arm64 to native
        }
    }.getOrDefault(false to false)

    fun isCritical(pkg: String): Boolean =
        pkg in CRITICAL || CRITICAL_PREFIX.any { pkg.startsWith(it) }

    fun isBluetooth(pkg: String?): Boolean {
        val p = pkg?.lowercase() ?: return false
        return p.startsWith("com.android.bluetooth") || p.contains(".bluetooth")
    }

    fun scan(root: File): ScanResult {
        val dalvik = dalvikDirs(root)
        val all = entries(root).mapNotNull { e -> read(root, e, dalvik) }
        if (all.isEmpty()) return ScanResult(emptyList(), null)
        // uses-library names are not package names (android.ext.services vs com.google.android.ext.services):
        // count dependants through the names each provider declares in its own application/library element.
        val libUsers = HashMap<String, MutableSet<String>>()
        val uidUsers = HashMap<String, Int>()
        for (a in all) {
            for (l in a.usesLibraries) libUsers.getOrPut(l) { HashSet() } += a.rel
            a.sharedUserId?.takeIf { it.isNotEmpty() }?.let { uidUsers[it] = (uidUsers[it] ?: 0) + 1 }
        }
        val apps = all.map { a ->
            val byLib = a.providedLibraries.flatMap { libUsers[it].orEmpty() }.filter { it != a.rel }.toSet().size
            val byUid = a.sharedUserId?.takeIf { it.isNotEmpty() }?.let { (uidUsers[it] ?: 1) - 1 } ?: 0
            if (byLib == 0 && byUid == 0) a else a.copy(usedBy = byLib, sharedWith = byUid)
        }
        val members = apps.filter { it.pkg?.let { p -> p in GOOGLE_GROUP } == true }
        val google = if (members.isEmpty()) null else GoogleGroup(
            packages = members.mapNotNull { it.pkg }.distinct().sorted(),
            bytes = members.sumOf { it.totalBytes },
            targets = members.map { TrimTarget("google:${it.rel}", it.files, it.totalBytes) },
        )
        return ScanResult(apps.filterNot { it.hidden }, google)
    }

    /** data directories that belong to a package, both the legacy and the per-user layout */
    fun userDataDirs(root: File, pkg: String): List<File> {
        val out = ArrayList<File>()
        out += File(root, "data/data/$pkg")
        out += File(root, "data/user_de/0/$pkg")
        File(root, "data/user").listFiles()?.filter { it.isDirectory && it.name.all(Char::isDigit) }?.forEach { out += File(it, pkg) }
        return out
    }

    /** data/dalvik-cache itself and its per-architecture subdirectories */
    fun dalvikDirs(root: File): List<File> {
        val d = File(root, "data/dalvik-cache")
        if (!d.isDirectory) return emptyList()
        val out = ArrayList<File>()
        out += d
        d.listFiles()?.filter { it.isDirectory }?.let { out += it }
        return out
    }

    /** dalvik-cache entries whose source APK no longer exists */
    fun orphanCache(root: File): List<File> {
        val out = ArrayList<File>()
        for (d in dalvikDirs(root)) {
            for (f in d.listFiles().orEmpty()) {
                if (!f.isFile) continue
                val n = f.name
                val at = n.indexOf("@classes")
                if (at <= 0) continue
                val path = n.substring(0, at).split("@").joinToString("/")
                val part = path.substringBefore('/')
                if (part !in setOf("system", "product", "system_ext", "vendor", "odm")) continue
                if (!path.contains("/app/") && !path.contains("/priv-app/")) continue
                val candidates = listOf(path, path.removePrefix("system/")).distinct()
                if (candidates.none { File(root, it).exists() }) out += f
            }
        }
        return out
    }

    private fun read(root: File, e: File, dalvik: List<File>): FirmwareApp? {
        val apks = apksOf(e)
        if (apks.isEmpty()) return null
        val infos = orderedApks(apks).mapNotNull { ApkManifest.read(it) }
        val info = infos.firstOrNull { it.pkg != null && it.label != null }
            ?: infos.firstOrNull { it.pkg != null }
            ?: infos.firstOrNull()
        val pkg = info?.pkg
        // a manifest we cannot read is treated as critical; critical apps are not offered at all,
        // except the Google core that the group option removes
        if (pkg == null) return null
        val hidden = isCritical(pkg)
        if (hidden && pkg !in GOOGLE_GROUP) return null
        val name = e.name.removeSuffix(".apk")
        val cache = cacheFiles(root, e, dalvik)
        val bluetooth = isBluetooth(pkg)
        return FirmwareApp(
            pkg = pkg,
            label = info?.label?.takeIf { it.isNotBlank() } ?: name,
            dir = e,
            rel = runCatching { e.relativeTo(root).path }.getOrDefault(e.name),
            apks = apks,
            bytes = runCatching { ImageStore.du(e) }.getOrDefault(0L),
            cacheBytes = cache.sumOf { runCatching { it.length() }.getOrDefault(0L) },
            cacheFiles = cache,
            only32 = isOnly32(apks),
            bluetooth = bluetooth,
            bluetoothHint = !bluetooth && name.contains("bluetooth", true),
            group = when {
                pkg == "com.android.vending" -> GROUP_PLAY
                pkg in GOOGLE_BASE -> GROUP_GOOGLE
                else -> null
            },
            usesLibraries = info?.usesLibraries.orEmpty(),
            providedLibraries = info?.providedLibraries.orEmpty(),
            sharedUserId = info?.sharedUserId?.takeIf { it.isNotBlank() },
            hidden = hidden,
        )
    }

    private fun cacheFiles(root: File, e: File, dalvik: List<File>): List<File> {
        if (dalvik.isEmpty()) return emptyList()
        val rel = runCatching { e.relativeTo(root).path }.getOrDefault(e.name).replace('\\', '/')
        // Cache names encode the complete source path. Include the system/foo alias as well, since
        // PackageManager may have used either side of a partition link when it created the entry.
        val paths = listOf(rel, if (rel.startsWith("system/")) rel.removePrefix("system/") else "system/$rel").distinct()
        val markers = paths.map { it.replace('/', '@') + '@' }
        val out = ArrayList<File>()
        for (d in dalvik) {
            for (f in d.listFiles().orEmpty()) {
                if (!f.isFile) continue
                val n = f.name
                if (n.contains("@classes") && markers.any { n.startsWith(it) }) out += f
            }
        }
        return out
    }

    private fun hasApk(dir: File): Boolean = dir.listFiles().orEmpty().any { f ->
        (f.isFile && f.name.endsWith(".apk")) ||
            (f.isDirectory && f.listFiles().orEmpty().any { it.isFile && it.name.endsWith(".apk") })
    }
}

package app.aemu.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.aemu.R
import app.aemu.core.ExportCancelled
import app.aemu.core.FirmwareExport
import app.aemu.core.FirmwareFolder
import app.aemu.core.GuestImage
import app.aemu.core.ImageOperationLock
import app.aemu.core.ImageStore
import app.aemu.core.UnsupportedFirmwareException
import app.aemu.core.VmPaths
import app.aemu.core.VmSettings
import app.aemu.core.trim.AppTrim
import app.aemu.core.trim.FirmwareApp
import app.aemu.core.trim.GoogleGroup
import app.aemu.core.trim.SystemItem
import app.aemu.core.trim.TrimTarget
import app.aemu.core.trim.Trimmer
import app.aemu.importer.Importer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class ImportState(
    val active: Boolean = false,
    val file: String = "",
    val step: String = "",
    val progress: Float = -1f,
    val log: List<String> = emptyList(),
    val error: String? = null,
    val done: GuestImage? = null,
)

/** The crop dialog: the scanned plan, the current step and the outcome of the last run. */
data class TrimState(
    val open: Boolean = false,
    val imageId: String = "",
    val loading: Boolean = true,
    val running: Boolean = false,
    val system: List<SystemItem> = emptyList(),
    val apps: List<FirmwareApp> = emptyList(),
    /** the Google bundle that can be removed as a whole */
    val google: GoogleGroup? = null,
    val step: String = "",
    val error: String? = null,
    /** bytes freed by the last run, -1 before the first one */
    val freed: Long = -1,
    val failed: Int = 0,
    /** path of the exported list after a successful export */
    val report: String? = null,
    val reportError: Boolean = false,
)

/** Packing the guest tree into a .tar.gz for backup or moving to another device. */
data class ExportState(
    val open: Boolean = false,
    val imageId: String = "",
    val running: Boolean = false,
    val progress: Float = -1f,
    val step: String = "",
    val path: String? = null,
    val error: String? = null,
    val cancelled: Boolean = false,
)

/** One crop run: cancelling it and reporting its result are only valid while it is the current one. */
private class TrimRun { @Volatile var cancelled = false }

class LibraryModel(app: Application) : AndroidViewModel(app) {
    private val _images = MutableStateFlow<List<GuestImage>>(emptyList())
    val images: StateFlow<List<GuestImage>> = _images
    private val _import = MutableStateFlow(ImportState())
    val import: StateFlow<ImportState> = _import
    private val _trim = MutableStateFlow(TrimState())
    val trim: StateFlow<TrimState> = _trim
    private val _export = MutableStateFlow(ExportState())
    val export: StateFlow<ExportState> = _export
    /** a one-shot message the library screen shows as a toast */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice
    fun clearNotice() { _notice.value = null }
    @Volatile private var exportCancelled = false
    private var importer: Importer? = null
    @Volatile private var cloneCancelled = false
    /** the current scan or crop; only it may cancel itself and report its result */
    @Volatile private var trimRun: TrimRun? = null
    private var trimLock: ImageOperationLock? = null
    private var exportLock: ImageOperationLock? = null

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            _images.value = withContext(Dispatchers.IO) { ImageStore.list(getApplication()) }
        }
    }

    fun import(uri: Uri) {
        if (_import.value.active) return
        val ctx = getApplication<Application>()
        val name = runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "firmware"
        _import.value = ImportState(active = true, file = name, step = "Starting")
        viewModelScope.launch(Dispatchers.IO) {
            val log = ArrayList<String>()
            val imp = Importer(ctx,
                onProgress = { step, p -> _import.value = _import.value.copy(step = step, progress = if (p >= 0) p else _import.value.progress.takeIf { it >= 0 } ?: -1f) },
                log = { s -> log.add(s); _import.value = _import.value.copy(log = log.takeLast(50)) })
            importer = imp
            try {
                // умолчания из настроек приложения поверх того, что подобрал анализатор (экран, частоты)
                val raw = imp.import(uri, name)
                val d = app.aemu.AppPrefs.defaults(ctx)
                val img = raw.copy(settings = raw.settings.copy(gpu = d.gpu, jit = d.jit, netProxy = d.netProxy,
                    showNavBar = d.showNavBar, keepScreenOn = d.keepScreenOn, showLed = d.showLed))
                if (img != raw) ImageStore.save(ctx, img)
                _import.value = _import.value.copy(active = false, done = img, step = "Done", progress = 1f)
            } catch (t: Throwable) {
                val message = when (t) {
                    is UnsupportedFirmwareException -> if (t.api > 0) ctx.getString(R.string.unsupported_firmware_api, t.api)
                        else ctx.getString(R.string.unsupported_firmware_unknown)
                    else -> readableError(t.message ?: t.toString())
                }
                _import.value = _import.value.copy(active = false, error = message)
            } finally {
                importer = null
                refresh()
            }
        }
    }

    fun clone(src: GuestImage, name: String, copyData: Boolean, customSettings: app.aemu.core.VmSettings? = null) {
        if (_import.value.active) return
        val ctx = getApplication<Application>()
        cloneCancelled = false
        _import.value = ImportState(active = true, file = name, step = "Copying")
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val img = ImageStore.clone(ctx, src, name, copyData, customSettings, { cloneCancelled }) { s -> _import.value = _import.value.copy(step = "Copying $s") }
                _import.value = _import.value.copy(active = false, done = img, step = "Done", progress = 1f)
            } catch (t: Throwable) {
                _import.value = _import.value.copy(active = false, error = readableError(t.message ?: t.toString()))
            } finally { refresh() }
        }
    }

    fun cancelImport() { importer?.cancelled = true; cloneCancelled = true }

    /** a message the user can act on: the raw text a decompressor or file system throws is its own jargon */
    private fun readableError(raw: String): String {
        val r = raw.trim()
        return when {
            r.contains("invalid stored block lengths", true) || r.contains("incorrect header check", true) ||
                r.contains("invalid distance too far back", true) || r.contains("invalid code lengths set", true) ->
                "the file's compressed data is damaged or truncated — download it again (the archive fails to decompress: $r)"
            r.contains("not enough space", true) ->
                r
            r.contains("no Android system partition", true) ->
                "no Android system partition found: this file is not a firmware image, or its layout is one this version cannot read"
            r.contains("unknown file format", true) ->
                r
            r.startsWith("file failed to open") ->
                r
            else -> r
        }
    }

    /** A machine is running (they live in the :vm process); its files must not be changed under it. */
    fun vmRunning(): Boolean {
        val ctx = getApplication<Application>()
        val am = ctx.getSystemService(android.app.ActivityManager::class.java)
        return am.runningAppProcesses.orEmpty().any { it.processName == ctx.packageName + ":vm" }
    }
    /**
     * Whether this image itself is the one running. Every boot writes its pid into run/alive, so a machine left
     * behind by a crashed process (a stale marker) is told apart from a live one.
     */
    fun vmRunning(img: GuestImage): Boolean {
        val ctx = getApplication<Application>()
        val marker = java.io.File(app.aemu.core.VmPaths(ctx, img.id).bin, "alive")
        val pid = if (marker.isFile) runCatching { marker.readText().trim().toInt() }.getOrNull() else null
        if (pid != null && pid > 0 && java.io.File("/proc/$pid").isDirectory) {
            val cmd = runCatching { String(java.io.File("/proc/$pid/cmdline").readBytes(), Charsets.ISO_8859_1) }.getOrDefault("")
            if (cmd.isNotEmpty()) return true
        }
        return false
    }

    fun resetData(img: GuestImage) {
        viewModelScope.launch(Dispatchers.IO) {
            ImageStore.resetData(getApplication(), img.id)
            refresh()
        }
    }

    /** Scans what can be cropped in this image; the machine must be stopped, which the dialog checks. */
    fun openTrim(img: GuestImage) {
        if (_trim.value.open) return
        val run = TrimRun()
        _trim.value = TrimState(open = true, imageId = img.id, loading = true)
        val lock = ImageOperationLock(VmPaths(getApplication(), img.id))
        if (vmRunning(img) || !lock.tryAcquire()) {
            lock.close()
            _trim.value = _trim.value.copy(loading = false,
                error = getApplication<Application>().getString(app.aemu.R.string.image_busy))
            return
        }
        trimLock = lock
        trimRun = run
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val plan = Trimmer(VmPaths(ctx, img.id), img).plan()
                if (trimRun === run) {
                    _trim.value = _trim.value.copy(loading = false, system = plan.system, apps = plan.apps, google = plan.google)
                }
            } catch (t: Throwable) {
                if (trimRun === run) {
                    _trim.value = _trim.value.copy(loading = false, error = readableError(t.message ?: t.toString()))
                }
            }
        }
    }

    fun closeTrim() {
        trimRun?.cancelled = true
        trimRun = null
        trimLock?.close()
        trimLock = null
        _trim.value = TrimState()
    }

    fun cancelTrim() { trimRun?.cancelled = true }

    /** Removes the chosen system items and apps; with [removeData] their /data directories go too. */
    fun applyTrim(
        img: GuestImage,
        systemIds: Set<String>,
        appKeys: Set<String>,
        removeData: Boolean = false,
        google: Boolean = false,
    ) {
        val st = _trim.value
        if (st.running || trimLock == null) return
        val ctx = getApplication<Application>()
        val root = VmPaths(ctx, img.id).root
        val targets = ArrayList<TrimTarget>()
        st.system.filter { it.id in systemIds }.forEach { targets += it.targets }
        val group = if (google) st.google else null
        val groupPackages = group?.packages?.toSet().orEmpty()
        group?.targets?.let { targets += it }
        if (removeData && group != null) {
            val dirs = group.packages.flatMap { AppTrim.userDataDirs(root, it) }
            if (dirs.isNotEmpty()) targets += TrimTarget("google:data", dirs, 0)
        }
        // apps32 already covers the same directories and caches as the individual 32-bit rows
        val apps32Selected = st.system.any { it.id == "apps32" && it.id in systemIds }
        st.apps.filter { a ->
            a.rel in appKeys && !(apps32Selected && a.only32) && a.pkg?.let { p -> p in groupPackages } != true
        }.forEach { app ->
            val files = ArrayList(app.files)
            if (removeData && app.pkg != null) files += AppTrim.userDataDirs(root, app.pkg)
            targets += TrimTarget("app:${app.rel}", files, app.totalBytes)
        }
        if (targets.isEmpty()) return
        val run = TrimRun()
        trimRun = run
        _trim.value = st.copy(running = true, freed = -1, failed = 0, error = null, step = "")
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val tr = Trimmer(VmPaths(ctx, img.id), img)
                val res = tr.apply(targets, { s ->
                    if (trimRun === run) _trim.value = _trim.value.copy(step = s)
                }, { run.cancelled })
                val plan = tr.plan()
                if (trimRun === run) {
                    _trim.value = _trim.value.copy(running = false, step = "", freed = res.freed, failed = res.failed.size,
                        system = plan.system, apps = plan.apps, google = plan.google)
                    refresh()
                }
            } catch (t: Throwable) {
                if (trimRun === run) {
                    _trim.value = _trim.value.copy(running = false, step = "", error = readableError(t.message ?: t.toString()))
                }
            }
        }
    }

    /** Writes the current plan (packages, sizes, risk) to AEmulatorCE/trim on the shared storage. */
    fun exportTrimReport(img: GuestImage) {
        val st = _trim.value
        viewModelScope.launch(Dispatchers.IO) {
            val out = runCatching {
                val home = File(android.os.Environment.getExternalStorageDirectory(), FirmwareFolder.HOME)
                val dir = File(home, "trim").apply { mkdirs() }
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                val name = img.name.replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").take(40)
                val f = File(dir, "$name-$stamp.txt")
                f.writeText(buildString {
                    appendLine("# ${img.name} (API ${img.api})")
                    appendLine("# system")
                    for (i in st.system) appendLine("${i.risk}\t${i.id}\t${i.bytes}")
                    appendLine("# apps")
                    for (a in st.apps) appendLine("${a.pkg}\t${a.label}\t${a.totalBytes}\tonly32=${a.only32}")
                    st.google?.let { g ->
                        appendLine("# google group")
                        for (p in g.packages) appendLine(p)
                    }
                })
                f
            }
            out.onSuccess { _trim.value = _trim.value.copy(report = it.absolutePath, reportError = false) }
                .onFailure { _trim.value = _trim.value.copy(report = null, reportError = true) }
        }
    }

    /** Packs the guest tree into AEmulatorCE/exports; the dialog blocks until it is done or cancelled. */
    fun openExport(img: GuestImage) {
        if (_export.value.open) return
        exportCancelled = false
        _export.value = ExportState(open = true, imageId = img.id, running = true, progress = 0f, step = "Preparing")
        val lock = ImageOperationLock(VmPaths(getApplication(), img.id))
        if (vmRunning(img) || !lock.tryAcquire()) {
            lock.close()
            _export.value = _export.value.copy(running = false, progress = -1f, step = "",
                error = getApplication<Application>().getString(app.aemu.R.string.image_busy))
            return
        }
        exportLock = lock
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val file = FirmwareExport(img, VmPaths(ctx, img.id),
                    { step, p -> _export.value = _export.value.copy(step = step, progress = p) },
                    { exportCancelled }).run()
                _export.value = _export.value.copy(running = false, progress = 1f, path = file.absolutePath)
            } catch (e: ExportCancelled) {
                _export.value = _export.value.copy(running = false, cancelled = true)
            } catch (t: Throwable) {
                _export.value = _export.value.copy(running = false, error = readableError(t.message ?: t.toString()))
            }
        }
    }

    fun cancelExport() { exportCancelled = true }

    fun closeExport() {
        exportCancelled = true
        exportLock?.close()
        exportLock = null
        _export.value = ExportState()
    }

    fun dismissImport() { _import.value = ImportState() }

    /**
     * Removes the image and its memory card. The lock keeps a boot that started between the dialog's own
     * check and this call from writing into a tree that is being deleted.
     */
    fun delete(img: GuestImage) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val lock = ImageOperationLock(VmPaths(ctx, img.id))
            if (vmRunning(img) || !lock.tryAcquire()) {
                lock.close()
                _notice.value = ctx.getString(app.aemu.R.string.image_busy)
                return@launch
            }
            try {
                ImageStore.delete(ctx, img.id)
            } finally {
                lock.close()
            }
            refresh()
        }
    }

    fun rename(img: GuestImage, name: String) = update(img) { it.copy(name = name) }

    fun updateSettings(img: GuestImage, s: VmSettings) = update(img) { it.copy(settings = s) }

    private fun update(img: GuestImage, f: (GuestImage) -> GuestImage) {
        viewModelScope.launch(Dispatchers.IO) {
            ImageStore.update(getApplication(), img.id, f)
            refresh()
        }
    }
}

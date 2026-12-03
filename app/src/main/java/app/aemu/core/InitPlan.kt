package app.aemu.core

import java.io.File

/**
 * Разбор init*.rc прошивки и построение плана загрузки: какие службы и в каком порядке запускать
 * вместо init, какие сокеты им создать, какие переменные окружения и каталоги нужны.
 * Порядок — как у настоящего Android: servicemanager → surfaceflinger → … → zygote.
 */
object InitPlan {

    data class RcService(
        val name: String,
        val argv: List<String>,
        val sockets: MutableMap<String, String> = LinkedHashMap(),
        var user: String = "root",
        var group: String = "root",
        var oneshot: Boolean = false,
        var disabled: Boolean = false,
        var cls: String = "default",
    )

    data class Rc(
        val services: Map<String, RcService>,
        val exports: Map<String, String>,
        val dirs: List<String>,
        /** setprop из секций init/boot (не из триггеров по свойствам) */
        val setprops: Map<String, String> = emptyMap(),
    )

    /** Разбирает набор .rc-файлов (корень рамдиска и /system/etc/init, если есть). */
    /**
     * @param props свойства прошивки: export внутри «on property:x=y» / «on early_property:x=y» учитывается,
     *   только если условие выполняется, и перекрывает безусловные (так init применяет их позже, чем on init) —
     *   MIUI/MTK так задают BOOTCLASSPATH для user-сборки.
     */
    /**
     * 11+: init.rc and what it imports live in /system/etc/init/hw, all the zygote variants side by side; init takes
     * the one ro.zygote names. (Before that they are in the root directory, the right variant only.)
     */
    fun hwRcFiles(root: File, props: Map<String, String>): List<File> {
        val zygote = "init.${props["ro.zygote"] ?: "zygote64_32"}.rc"
        return File(root, "system/etc/init/hw").listFiles()
            ?.filter { it.isFile && it.name.endsWith(".rc") && (!it.name.startsWith("init.zygote") || it.name == zygote) }
            ?.sortedBy { if (it.name == "init.rc") "" else it.name } ?: emptyList()
    }

    fun parse(files: List<File>, props: Map<String, String> = emptyMap()): Rc {
        val services = LinkedHashMap<String, RcService>()
        val exports = LinkedHashMap<String, String>()
        val condExports = LinkedHashMap<String, String>()
        // режимы, в которые эмулятор не грузится: заводской, зарядка, восстановление
        val skip = Regex("""(?i)^(factory_init|meta_init|init[.]charging|init[.]recovery|lpm|FWUpgradeInit).*[.]rc$""")
        val dirs = ArrayList<String>()
        val setprops = LinkedHashMap<String, String>()
        for (f in files) {
            if (!f.isFile || skip.matches(f.name)) continue
            var cur: RcService? = null
            var propTrigger = false
            var condOk: Boolean? = null
            for (raw in f.readLines()) {
                val ln = raw.trim()
                if (ln.isEmpty() || ln.startsWith("#")) continue
                val t = ln.split(Regex("\\s+"))
                when (t[0]) {
                    "service" -> {
                        cur = if (t.size >= 3) RcService(t[1], t.drop(2)).also { services[t[1]] = it } else null
                    }
                    "on" -> {
                        cur = null
                        val conds = t.drop(1).filter { it.startsWith("property:") || it.startsWith("early_property:") }
                        propTrigger = conds.isNotEmpty()
                        condOk = if (conds.isEmpty()) null else conds.all { c ->
                            val kv = c.substringAfter(':'); val k = kv.substringBefore('='); val v = kv.substringAfter('=', "*")
                            props[k]?.let { v == "*" || it == v } ?: false
                        }
                    }
                    "import" -> cur = null
                    "setprop" -> if (cur == null && !propTrigger && t.size >= 3 && !t[2].startsWith("$")) setprops.putIfAbsent(t[1], t.drop(2).joinToString(" ").removeSurrounding("\""))   // init takes "" as an empty value (11: sys.shutdown.requested)
                    "export" -> if (t.size >= 3) when (condOk) {
                        null -> exports[t[1]] = t.drop(2).joinToString(" ")
                        true -> condExports[t[1]] = t.drop(2).joinToString(" ")
                        false -> {}
                    }
                    "mkdir" -> if (t.size >= 2) dirs.add(t[1])
                    // "<mode>", or "<mode>,<type>" for a socket that is not a stream one (tombstoned: seqpacket)
                    "socket" -> cur?.let { if (t.size >= 4) it.sockets[t[1]] = if (t[2] == "stream") t[3] else "${t[3]},${t[2]}" }
                    "user" -> cur?.let { if (t.size >= 2) it.user = t[1] }
                    "group" -> cur?.let { if (t.size >= 2) it.group = t[1] }
                    "oneshot" -> cur?.oneshot = true
                    "disabled" -> cur?.disabled = true
                    "class" -> cur?.let { if (t.size >= 2) it.cls = t[1] }
                }
            }
        }
        exports.putAll(condExports)
        return Rc(services, exports, dirs, setprops)
    }

    private val AID = mapOf(
        "root" to 0, "system" to 1000, "radio" to 1001, "bluetooth" to 1002, "graphics" to 1003,
        "input" to 1004, "audio" to 1005, "camera" to 1006, "log" to 1007, "compass" to 1008,
        "mount" to 1009, "wifi" to 1010, "adb" to 1011, "install" to 1012, "media" to 1013,
        "dhcp" to 1014, "sdcard_rw" to 1015, "vpn" to 1016, "keystore" to 1017, "usb" to 1018,
        "drm" to 1019, "mdnsr" to 1020, "gps" to 1021, "media_rw" to 1023, "shell" to 2000, "net_bt_admin" to 3001,
        "inet" to 3003, "nobody" to 9999,
    )

    /**
     * Порядок и правила запуска известных служб. Остальные службы init (вендорские демоны,
     * rild, vold, adbd, debuggerd…) не запускаем: их роль играет хост или они трогают железо.
     */
    private data class Rule(val name: String, val alt: List<String> = emptyList(), val waitSocket: String? = null,
                            val delayMs: Long = 0, val restart: Boolean = false, val minApi: Int = 0)

    private val ORDER = listOf(
        Rule("servicemanager", delayMs = 1500),
        Rule("hwservicemanager", delayMs = 800, minApi = 26),
        Rule("vndservicemanager", delayMs = 500, minApi = 26),
        Rule("surfaceflinger", delayMs = 2000),
        Rule("healthd", delayMs = 500, minApi = 19),
        Rule("keystore", delayMs = 300),
        Rule("installd", waitSocket = "installd"),
        Rule("netd", waitSocket = "netd"),
        Rule("drm", alt = listOf("drmserver"), delayMs = 500),
        Rule("media", alt = listOf("mediaserver"), delayMs = 1000, restart = true),
        Rule("zygote"),
        Rule("zygote_secondary", minApi = 21),
    )

    /** Scale down the fixed delays for modern images: the 2000ms after surfaceflinger was needed for Android 4.x
     *  when services really started one at a time and surfaceflinger had to paint before zygote could fork.
     *  On 8+ everything is a binder process and parallel start is fine. */
    private fun scaledDelay(delay: Long, api: Int): Long = if (api >= 30) delay / 4 else if (api >= 26) delay / 2 else delay

    /**
     * The HALs the vendor manifest promises. The engine installs its own manifest (the vendor side may belong to
     * someone else's device), and surfaceflinger, keystore and system_server wait for exactly those without a
     * timeout. Every other program under /vendor/bin/hw serves a HAL nothing asks for: it either duplicates a HAL
     * at a version the manifest does not name, or drives hardware this emulator has none of. Such a program is
     * not started at all: on vendor images a dozen of them abort at once and the watchdog starts each three more
     * times (the boot log of an API 30 AOSP image: 8 services, 4 attempts each).
     */
    private data class HalDecl(val name: String, val format: String, val version: Int?, val passthrough: Boolean)

    private data class HalId(val name: String, val version: Int?, val aidl: Boolean)

    private fun verInt(s: String?): Int? = s?.split('.')?.mapNotNull { it.toIntOrNull() }?.let {
        if (it.isEmpty()) null else it[0] * 100 + (it.getOrNull(1) ?: 0)
    }

    private fun halDecls(root: File): List<HalDecl> {
        val files = listOf(
            File(root, "vendor/etc/vintf/manifest.xml"),
            File(root, "vendor/manifest.xml"),
        ).filter { it.isFile } +
            // (up to 9 the board's fragments stay next to the engine's manifest, and 13+ keeps the odm ones: a HAL
            //  declared there is still one the framework waits for)
            listOf("vendor/etc/vintf/manifest", "odm/etc/vintf/manifest").flatMap { d ->
                File(root, d).listFiles()?.filter { it.isFile && it.name.endsWith(".xml") }.orEmpty()
            }
        if (files.isEmpty()) return emptyList()
        return files.flatMap { f ->
            val text = runCatching { f.readText() }.getOrNull() ?: return@flatMap emptyList<HalDecl>()
            Regex("""<hal\b([^>]*)>(.*?)</hal>""", RegexOption.DOT_MATCHES_ALL).findAll(text).mapNotNull { m ->
                val body = m.groupValues[2]
                val name = Regex("""<name>\s*([^<\s]+)\s*</name>""").find(body)?.groupValues?.get(1) ?: return@mapNotNull null
                val format = Regex("""format\s*=\s*"([a-z]+)"""").find(m.groupValues[1])?.groupValues?.get(1) ?: "hidl"
                val version = verInt(Regex("""<version>\s*([0-9.]+)\s*</version>""").find(body)?.groupValues?.get(1))
                val transport = Regex("""<transport[^>]*>\s*([a-z]+)\s*</transport>""").find(body)?.groupValues?.get(1)
                HalDecl(name, format, version, transport == "passthrough")
            }.toList()
        }
    }

    /** android.hardware.audio@2.0-service → (android.hardware.audio, 200); android.hardware.power-service.qti → (…, null) */
    private fun halId(bin: String): HalId? {
        val base = bin.substringAfterLast('/')
        Regex("""^(android\.hardware\.[A-Za-z0-9_.]+?)@(\d+)(?:[.](\d+))?-""").find(base)?.let { m ->
            return HalId(m.groupValues[1], m.groupValues[2].toInt() * 100 + (m.groupValues[3].toIntOrNull() ?: 0), aidl = false)
        }
        Regex("""^(android\.hardware\.[A-Za-z0-9_.]+?)(?:-service|\.service)[.-].*$""").find(base)?.let { m ->
            return HalId(m.groupValues[1], null, aidl = true)
        }
        return null
    }

    /** HALs the emulator runs although the manifest does not name them: the location HAL works against the host. */
    private val HAL_KEEP = setOf("android.hardware.gnss")

    private fun halWanted(bin: String, decls: List<HalDecl>): Boolean {
        val id = halId(bin) ?: return true
        if (id.name in HAL_KEEP) return true
        val same = decls.filter { it.name == id.name && it.format == (if (id.aidl) "aidl" else "hidl") }
        if (same.isEmpty()) return false
        if (id.aidl) return same.any { !it.passthrough }
        // a passthrough HAL is a library its client loads itself: no program to start
        if (same.all { it.passthrough }) return false
        val declared = same.filter { !it.passthrough }.mapNotNull { it.version }.maxOrNull()
        // a newer implementation of the same HAL is a duplicate: the framework asks for the declared version
        return declared == null || (id.version != null && id.version <= declared)
    }

    /** Строит план загрузки из разобранных rc-файлов; для отсутствующих служб берёт умолчания. */
    fun plan(rc: Rc, api: Int, root: File, log: ((String) -> Unit)? = null): List<GuestService> {
        val out = ArrayList<GuestService>()
        for (r in ORDER) {
            if (api in 1 until r.minApi) continue
            if (r.name == "zygote_secondary" && (rc.setprops["ro.zygote"] == "zygote64" || !File(root, "system/bin/app_process32").isFile)) continue
            val found = (listOf(r.name) + r.alt).firstNotNullOfOrNull { rc.services[it] }
            val ruleDelay = scaledDelay(r.delayMs, api)
            var def = found?.let { toService(it, r) } ?: defaults(r.name, api, root)?.let {
                it.copy(waitSocket = r.waitSocket, delayMs = ruleDelay, restart = r.restart)
            } ?: continue
            // 8.0+ installd is a binder service: there is no socket to wait for
            if (r.name == "installd" && api >= 26) def = def.copy(waitSocket = null, delayMs = scaledDelay(300, api))
            // 10+: netd is reached over binder too
            if (r.name == "netd" && api >= 29) def = def.copy(waitSocket = null, delayMs = scaledDelay(500, api))
            if (!File(root, def.argv.first().removePrefix("/")).isFile) continue
            out.add(def)
        }
        // вендорские демоны: system_server прошивок Samsung/HTC/LG ждёт их службы (tvout и т.п.)
        val known = ORDER.flatMap { listOf(it.name) + it.alt }.toSet() + setOf("surfaceflinger")
        // modern firmware: most vendor extras start in parallel, no need to sleep 200ms between each
        val extraDelay = if (api >= 30) 50L else if (api >= 26) 100L else 200L
        val halDelay = if (api >= 30) 30L else if (api >= 26) 50L else 100L
        // programs whose names halWanted cannot classify (vendor.qti.*, rlsservice…) would always start; a device's
        // list in Kernel64 keeps the ones that serve no hardware of this guest out of the plan
        val off = Kernel64.forApi(api).vendorServicesOff
        val extras = rc.services.values.filter { sv ->
            val bin = sv.argv.first()
            val base = bin.substringAfterLast('/')
            // init starts class charger only in the offline charging mode; the emulator always boots the system
            sv.cls != "charger" &&
            !sv.disabled && (!sv.oneshot || bin.substringBeforeLast('/').endsWith("/bin/hw")) && sv.name !in known && sv.name !in SKIP && sv.name !in off && base !in SKIP_BIN &&
                (base == "sensorhubservice" || SKIP_BIN.none { base == it || ((it.endsWith("_") || it.length >= 5) && base.startsWith(it)) }) && !base.endsWith(".sh") &&
                (bin.startsWith("/system/bin/") || bin.startsWith("/system/xbin/") || bin.startsWith("/vendor/bin/") || bin.startsWith("/apex/")) &&
                File(root, bin.removePrefix("/")).isFile
        }.map { sv -> GuestService(sv.name, sv.argv, sv.sockets.toMap(), delayMs = extraDelay, optional = true,
            uid = if (sv.name == "cameraserver") 1047 else 0, gid = if (sv.name == "cameraserver") 1047 else 0,
            onDemand = api >= 26 && sv.cls == "default") }
        if (off.isNotEmpty()) {
            val present = rc.services.values.map { it.name }.filter { it in off }
            if (present.isNotEmpty()) log?.invoke("vendor services off: " + present.joinToString(", "))
        }
        // Treble (8.0+): the HALs are programs of their own (/vendor/bin/hw), and surfaceflinger, keystore and
        // system_server wait for the ones the vendor manifest lists: they go up right after the service managers.
        val decls = halDecls(root)
        val (hw, other) = extras.partition { it.argv.first().substringBeforeLast('/').endsWith("/bin/hw") }
        val (hals, aside) = if (decls.isEmpty()) hw to emptyList()
                            else hw.partition { halWanted(it.argv.first(), decls) }
        if (aside.isNotEmpty()) log?.invoke("vendor HALs not in the manifest, not started: " + aside.joinToString(", ") { it.name })
        val sf = out.indexOfFirst { it.name == "surfaceflinger" }.let { if (it < 0) out.size else it }
        out.addAll(sf, hals.map { it.copy(delayMs = halDelay, optional = false) })
        val z = out.indexOfFirst { it.name == "zygote" }.let { if (it < 0) out.size else it }
        out.addAll(z, other)
        return out
    }

    /** Службы init, которые не запускаем: их роль играет хост, или они лезут в железо. */
    private val SKIP = setOf(
        // lpm: Samsung's charging screen of a phone that is off; started like a service it powers the guest off
        "lpm",
        // kpoc_charger: the same on MediaTek firmware (kernel power-off charging)
        "kpoc_charger",
        // mtkbt: MediaTek's Bluetooth stack daemon; without its chip it fills the log with thousands of lines a second
        "mtkbt",
        "ueventd", "vold", "rild", "ril-daemon", "adbd", "debuggerd", "debuggerd64", "console", "dbus", "bluetoothd",
        "btld", "wpa_supplicant", "p2p_supplicant", "dhcpcd", "racoon", "mtpd", "qemud", "goldfish-setup", "goldfish-logcat",
        "dumpstate", "flash_recovery", "recovery", "redbend_ua", "sreadaheadd", "lpmkey", "playlpm", "charger", "macloader",
        "mfgloader", "wlandutservice", "bt_dut_cmd", "bootanim", "samsungani", "playsound", "sdcard", "fuse_sdcard0",
        "healthd", "logd", "lmkd", "watchdogd", "ril-daemon1", "ril-daemon2", "fota", "gpsd", "sensors", "akmd",
        "rmt_storage", "qmuxd", "netmgrd", "thermald", "mpdecision", "thermal-engine", "time_daemon", "diag",
    )
    private val SKIP_BIN = setOf(
        "logwrapper", "sh", "rild", "vold", "wpa_supplicant", "dhcpcd", "bluetoothd", "hciattach", "btld", "adbd",
        "sdcard", "gpsd", "gps", "akmd", "orientationd", "geomagneticd", "sensor", "charging", "playlpm", "bootanimation",
        "rmt_storage", "qmuxd", "netmgrd", "thermald", "mpdecision", "thermal-engine", "fm_", "wifi", "wifi_", "gps_", "hostapd", "mediaserver",
        "drexe", "npsmobex", "immvibed", "cbd", "smdexe", "ddexe", "mdm_helper", "rilproxy",
        // Qualcomm: камера, TrustZone, модем — лезут в /dev своего железа и сыплют ошибками
        "mm-qcamera", "qcamerasvr", "qseecomd", "bridgemgrd", "irsc_util", "mm-pp-daemon", "ks", "qcks", "efsks",
        "sensors.qcom", "location-mq", "xtwifi", "quipc", "usf_", "adsprpcd", "subsystem_ramdump",
    )

    private fun toService(s: RcService, r: Rule): GuestService {
        val name = when (r.name) { "media" -> "mediaserver"; "drm" -> "drmserver"; else -> r.name }
        return GuestService(
            name = name,
            argv = s.argv,
            sockets = s.sockets.toMap(),
            // службы идут от «root» гостя, как в эталонном стенде: qemu подделывает uid только по запросу
            uid = 0,
            gid = 0,
            waitSocket = r.waitSocket,
            delayMs = r.delayMs,
            restart = r.restart,
        )
    }

    /** Умолчания для образов без init.rc (например, только /system из прошивки). */
    fun defaults(name: String, api: Int, root: File): GuestService? = when (name) {
        "servicemanager" -> GuestService("servicemanager", listOf("/system/bin/servicemanager"))
        "hwservicemanager" -> if (File(root, "system/bin/hwservicemanager").isFile)
            GuestService("hwservicemanager", listOf("/system/bin/hwservicemanager"), mapOf("hwservicemanager" to "0660")) else null
        "vndservicemanager" -> if (File(root, "system/bin/vndservicemanager").isFile)
            GuestService("vndservicemanager", listOf("/system/bin/vndservicemanager", "/dev/vndbinder")) else null
        "surfaceflinger" -> if (File(root, "system/bin/surfaceflinger").isFile)
            GuestService("surfaceflinger", listOf("/system/bin/surfaceflinger")) else null
        // (8.0+: in /system, with its service line in the ramdisk's init.rc a system-only image comes without)
        "healthd" -> listOf("/sbin/healthd", "/system/bin/healthd").firstOrNull { File(root, it.drop(1)).isFile }?.let { GuestService("healthd", listOf(it)) }
        // up to 4.2 keystore serves its own control socket and exits at once without it (4.3+: binder)
        "keystore" -> GuestService("keystore", listOf("/system/bin/keystore", "/data/misc/keystore"),
            if (api <= 17) mapOf("keystore" to "0666") else emptyMap())
        "installd" -> GuestService("installd", listOf("/system/bin/installd"), mapOf("installd" to "0600"))
        "netd" -> GuestService("netd", listOf("/system/bin/netd"),
            if (api >= 14) mapOf("netd" to "0660", "dnsproxyd" to "0660", "mdns" to "0660") else mapOf("netd" to "0660"))
        "media", "mediaserver" -> GuestService("mediaserver", listOf("/system/bin/mediaserver"))
        "drm", "drmserver" -> if (api >= 11) GuestService("drmserver", listOf("/system/bin/drmserver")) else null
        "zygote" -> {
            val app = when {
                File(root, "system/bin/app_process64").isFile -> "/system/bin/app_process64"
                File(root, "system/bin/app_process32").isFile && !File(root, "system/bin/app_process").isFile -> "/system/bin/app_process32"
                else -> "/system/bin/app_process"
            }
            // 10+: zygote takes a second socket from init, for its pool of spare app processes, and stops without it
            GuestService("zygote", listOf(app, "-Xzygote", "/system/bin", "--zygote", "--start-system-server") + (if (api >= 29) listOf("--socket-name=zygote") else emptyList()),
                mapOf("zygote" to "0666") + (if (api >= 29) mapOf("usap_pool_primary" to "0660") else emptyMap()))
        }
        "zygote_secondary" -> {
            val app = if (File(root, "system/bin/app_process32").isFile) "/system/bin/app_process32" else null
            if (app != null && File(root, "system/bin/app_process64").isFile) {
                GuestService("zygote_secondary", listOf(app, "-Xzygote", "/system/bin", "--zygote", "--socket-name=zygote_secondary"), mapOf("zygote_secondary" to "0666") + (if (api >= 29) mapOf("usap_pool_secondary" to "0660") else emptyMap()))
            } else null
        }
        else -> null
    }

    /** Служба, которую гость может попросить через ctl.start (например bootanim). */
    fun optional(name: String, img: GuestImage, root: File): GuestService? = when (name) {
        "bootanim", "bootanimation" -> if (File(root, "system/bin/bootanimation").isFile)
            GuestService("bootanim", listOf("/system/bin/bootanimation"), uid = 1003, gid = 1003) else null
        else -> null
    }

    /**
     * The service init would start when servicemanager is asked for a lazy AIDL interface ("interface aidl <name>" in
     * its .rc entry): artd of 14+, which system_server waits for at the first boot, or a skin's own daemon.
     */
    fun lazyAidl(iface: String, root: File): GuestService? {
        val dirs = listOf("system/etc/init", "system_ext/etc/init", "system/system_ext/etc/init", "product/etc/init", "system/product/etc/init").map { File(root, it) } +
            File(root, "apex").listFiles().orEmpty().map { File(it, "etc") }
        for (f in dirs.flatMap { d -> d.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".rc") }.sortedBy { it.name } }) {
            var name = ""; var argv = emptyList<String>()
            for (raw in runCatching { f.readLines() }.getOrDefault(emptyList())) {
                val t = raw.trim().split(Regex("\\s+"))
                if (t[0] == "service" && t.size >= 3) { name = t[1]; argv = t.drop(2) }
                else if (t[0] == "on") name = ""
                else if (t[0] == "interface" && t.size >= 3 && t[1] == "aidl" && t[2] == iface && name.isNotEmpty() &&
                    File(root, argv.first().removePrefix("/")).isFile) return GuestService(name, argv, uid = 0, gid = 0)
            }
        }
        return null
    }

    fun fallback(img: GuestImage, root: File): List<GuestService> =
        plan(Rc(emptyMap(), emptyMap(), emptyList()), img.api, root)
}

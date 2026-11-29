package app.aemu.core.trim

import java.io.File
import java.util.zip.ZipFile

/**
 * Reads the few fields of the binary AndroidManifest.xml we need: the package, the label (resolved
 * through resources.arsc when it is a resource), the shared user id and the declared libraries.
 * Only the string pool and the start elements are parsed; anything unreadable falls back to the
 * directory name, and the app is then treated as protected by the caller.
 */
object ApkManifest {
    data class Info(
        val pkg: String? = null,
        val label: String? = null,
        /** resource id of the label when the manifest uses @string/…; 0 when there is none */
        val labelRef: Int = 0,
        val sharedUserId: String? = null,
        val usesLibraries: List<String> = emptyList(),
        /** library names this application provides to other packages */
        val providedLibraries: List<String> = emptyList(),
        /** resource ids of android:icon / android:roundIcon */
        val iconRef: Int = 0,
        val roundIconRef: Int = 0,
    )

    fun read(apk: File): Info? = runCatching {
        ZipFile(apk).use { zip ->
            val entry = zip.getEntry("AndroidManifest.xml") ?: return@use null
            val info = zip.getInputStream(entry).use { parse(it.readBytes()) }
            if (info.label == null && info.labelRef != 0) {
                zip.getEntry("resources.arsc")?.let { e ->
                    zip.getInputStream(e).use { data -> info.copy(label = ResourceTable.resolve(data.readBytes(), info.labelRef)) }
                } ?: info
            } else info
        }
    }.getOrNull()

    /**
     * Raw bytes of the bitmap icon of an APK, or null. Adaptive XML icons are skipped: decoding them
     * would need the full resource pipeline, and the list still works without a picture.
     */
    fun icon(apk: File): ByteArray? = runCatching {
        ZipFile(apk).use { zip ->
            val entry = zip.getEntry("AndroidManifest.xml") ?: return@use null
            val info = zip.getInputStream(entry).use { parse(it.readBytes()) }
            val refs = listOf(info.iconRef, info.roundIconRef).filter { it != 0 }
            if (refs.isEmpty()) return@use null
            val arsc = zip.getEntry("resources.arsc") ?: return@use null
            val data = zip.getInputStream(arsc).use { it.readBytes() }
            // all configurations: the default one may name an adaptive-icon XML, a density one a bitmap
            val paths = refs.flatMap { ResourceTable.resolveAll(data, it) }.distinct()
            for (path in paths) {
                val lower = path.lowercase()
                if (!lower.endsWith(".png") && !lower.endsWith(".webp") && !lower.endsWith(".jpg")) continue
                val e = zip.getEntry(path) ?: continue
                return@use zip.getInputStream(e).use { it.readBytes() }
            }
            null
        }
    }.getOrNull()

    private class Attr(val raw: String?, val type: Int, val data: Int)

    private fun parse(data: ByteArray): Info {
        val strings = ArrayList<String>()
        var pkg: String? = null
        var label: String? = null
        var labelRef = 0
        var sharedUserId: String? = null
        var iconRef = 0
        var roundIconRef = 0
        val libs = ArrayList<String>()
        val providedLibs = ArrayList<String>()
        var pos = 0
        while (pos + 8 <= data.size) {
            val type = u16(data, pos)
            val headerSize = u16(data, pos + 2)
            val size = u32(data, pos + 4)
            if (size <= 0 || headerSize <= 0 || pos + size > data.size) break
            when (type) {
                // the outer RES_XML_TYPE chunk spans the whole file: descend into its children
                0x0003 -> { pos += headerSize; continue }
                0x0001 -> strings += stringPool(data, pos)
                0x0102 -> parseStart(data, pos, headerSize, strings) { element, attrs ->
                    when (element) {
                        "manifest" -> {
                            attrs["package"]?.raw?.let { pkg = it }
                            attrs["sharedUserId"]?.raw?.let { sharedUserId = it }
                        }
                        "application" -> attrs.let { a ->
                            a["label"]?.let { l ->
                                label = l.raw?.takeIf { it.isNotBlank() }
                                    ?: if (l.type == TYPE_STRING) strings.getOrNull(l.data) else null
                                if (label == null && l.type == TYPE_REFERENCE) labelRef = l.data
                            }
                            a["icon"]?.let { if (it.type == TYPE_REFERENCE) iconRef = it.data }
                            a["roundIcon"]?.let { if (it.type == TYPE_REFERENCE) roundIconRef = it.data }
                        }
                        "uses-library" -> attrs["name"]?.raw?.takeIf { it.isNotBlank() }?.let { libs += it }
                        "library" -> attrs["name"]?.raw?.takeIf { it.isNotBlank() }?.let { providedLibs += it }
                    }
                }
            }
            pos += size
        }
        return Info(pkg = pkg, label = label, labelRef = labelRef, sharedUserId = sharedUserId,
            usesLibraries = libs, providedLibraries = providedLibs, iconRef = iconRef, roundIconRef = roundIconRef)
    }

    private const val TYPE_REFERENCE = 0x01
    private const val TYPE_STRING = 0x03

    private fun parseStart(
        d: ByteArray,
        start: Int,
        headerSize: Int,
        strings: List<String>,
        onElement: (String, Map<String, Attr>) -> Unit,
    ) {
        val base = start + headerSize
        if (base + 16 > d.size) return
        val nameIdx = u32(d, base + 4)
        val attrStart = u16(d, base + 8)
        val attrSize = u16(d, base + 10)
        val attrCount = u16(d, base + 12)
        val element = strings.getOrNull(nameIdx) ?: return
        val step = attrSize.coerceAtLeast(20)
        val attrs = LinkedHashMap<String, Attr>()
        var p = base + attrStart
        for (i in 0 until attrCount) {
            if (p + step > d.size) break
            val name = strings.getOrNull(u32(d, p + 4))
            if (name != null && name !in attrs) {
                val rawIdx = u32(d, p + 8)
                val raw = if (rawIdx >= 0 && rawIdx < strings.size) strings[rawIdx] else null
                attrs[name] = Attr(raw, d[p + 15].toInt() and 0xff, u32(d, p + 16))
            }
            p += step
        }
        onElement(element, attrs)
    }

    /** Decodes a ResStringPool chunk; offsets are relative to the chunk start. */
    private fun stringPool(d: ByteArray, start: Int): List<String> {
        val headerSize = u16(d, start + 2)
        val count = u32(d, start + 8)
        val flags = u32(d, start + 16)
        val stringsStart = u32(d, start + 20)
        if (count <= 0 || count > 200_000 || stringsStart <= 0) return emptyList()
        val utf8 = (flags and 0x100) != 0
        val offs = start + headerSize
        val out = ArrayList<String>(count)
        for (i in 0 until count) {
            val at = offs + i * 4
            if (at + 4 > d.size) break
            out += readString(d, start + stringsStart + u32(d, at), utf8) ?: ""
        }
        return out
    }

    private fun readString(d: ByteArray, at: Int, utf8: Boolean): String? = runCatching {
        if (utf8) {
            var p = at
            var len = d[p++].toInt() and 0xff
            if (len and 0x80 != 0) { len = ((len and 0x7f) shl 8) or (d[p++].toInt() and 0xff) }
            var bytes = d[p++].toInt() and 0xff
            if (bytes and 0x80 != 0) { bytes = ((bytes and 0x7f) shl 8) or (d[p++].toInt() and 0xff) }
            if (bytes < 0 || p + bytes > d.size) null else String(d, p, bytes, Charsets.UTF_8)
        } else {
            var p = at
            var len = u16(d, p); p += 2
            if (len and 0x8000 != 0) { len = ((len and 0x7fff) shl 16) or u16(d, p); p += 2 }
            if (len < 0 || len > d.size || p + len * 2 > d.size) null else String(d, p, len * 2, Charsets.UTF_16LE)
        }
    }.getOrNull()

    /** Looks a string resource up in resources.arsc: the default configuration wins over a locale one. */
    private object ResourceTable {
        fun resolve(d: ByteArray, id: Int): String? = resolveAll(d, id).firstOrNull()

        /** Every configuration's value, the default locale first. */
        fun resolveAll(d: ByteArray, id: Int): List<String> {
            val pkgId = (id ushr 24) and 0xff
            val typeId = (id ushr 16) and 0xff
            val entryId = id and 0xffff
            if (pkgId == 0 || typeId == 0) return emptyList()
            var values: List<String> = emptyList()
            var pos = 0
            while (pos + 8 <= d.size) {
                val type = u16(d, pos)
                val hs = u16(d, pos + 2)
                val size = u32(d, pos + 4)
                if (size <= 0 || hs <= 0 || pos + size > d.size) break
                when (type) {
                    // the table header wraps the value string pool and the packages
                    0x0002 -> { pos += hs; continue }
                    0x0001 -> values = stringPool(d, pos)
                    0x0200 -> if ((u32(d, pos + 8) and 0xff) == pkgId) {
                        val found = packageStrings(d, pos, hs, size, typeId, entryId, values)
                        if (found.isNotEmpty()) return found
                    }
                }
                pos += size
            }
            return emptyList()
        }

        private fun packageStrings(
            d: ByteArray, start: Int, hs: Int, size: Int,
            typeId: Int, entryId: Int, values: List<String>,
        ): List<String> {
            val end = start + size
            var p = start + hs
            val def = ArrayList<String>()
            val other = ArrayList<String>()
            while (p + 8 <= end) {
                val type = u16(d, p)
                val chs = u16(d, p + 2)
                val csize = u32(d, p + 4)
                if (csize <= 0 || chs <= 0 || p + csize > end) break
                if (type == 0x0201 && (d[p + 8].toInt() and 0xff) == typeId) {
                    val s = entryString(d, p, chs, entryId, values)
                    if (s != null) {
                        // ResTable_type: header(8+4+4) + config; the locale word is at config+8
                        val locale = if (p + 32 <= d.size) u32(d, p + 28) else 0
                        if (locale == 0) def += s else other += s
                    }
                }
                p += csize
            }
            return def + other
        }

        private fun entryString(d: ByteArray, start: Int, hs: Int, entryId: Int, values: List<String>): String? = runCatching {
            val count = u32(d, start + 12)
            val entriesStart = u32(d, start + 16)
            val flags = d[start + 9].toInt() and 0xff
            if (count < 0 || count > 200_000 || entriesStart < 0 || start + entriesStart > d.size) return@runCatching null
            var offset = -1
            when {
                flags and 0x01 != 0 -> { // FLAG_SPARSE: (index, offset/4) pairs
                    var q = start + hs
                    for (i in 0 until count) {
                        if (q + 4 > d.size) break
                        if (u16(d, q) == entryId) { offset = u16(d, q + 2) * 4; break }
                        q += 4
                    }
                }
                flags and 0x02 != 0 -> { // FLAG_OFFSET16
                    if (entryId < count) {
                        val v = u16(d, start + hs + entryId * 2)
                        if (v != 0xffff) offset = v * 4
                    }
                }
                else -> if (entryId < count) {
                    val v = u32(d, start + hs + entryId * 4)
                    if (v != -1) offset = v
                }
            }
            if (offset < 0) return@runCatching null
            var e = start + entriesStart + offset
            if (e + 8 > d.size) return@runCatching null
            val entrySize = u16(d, e)
            if (u16(d, e + 2) and 0x0001 != 0) return@runCatching null // complex entry (bag)
            e += entrySize
            if (e + 8 > d.size) return@runCatching null
            if ((d[e + 3].toInt() and 0xff) != TYPE_STRING) return@runCatching null
            values.getOrNull(u32(d, e + 4))
        }.getOrNull()
    }

    private fun u16(d: ByteArray, off: Int): Int =
        (d[off].toInt() and 0xff) or ((d[off + 1].toInt() and 0xff) shl 8)

    private fun u32(d: ByteArray, off: Int): Int =
        (d[off].toInt() and 0xff) or ((d[off + 1].toInt() and 0xff) shl 8) or
            ((d[off + 2].toInt() and 0xff) shl 16) or ((d[off + 3].toInt() and 0xff) shl 24)
}

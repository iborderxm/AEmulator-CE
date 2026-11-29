package app.aemu.core

import java.io.IOException

/** The firmware versions accepted at import and at every boot entry point. */
object FirmwareSupport {
    const val MIN_API = 24
    const val MAX_API = 37

    fun isSupported(api: Int): Boolean = api in MIN_API..MAX_API

    fun requireSupported(api: Int) {
        if (!isSupported(api)) throw UnsupportedFirmwareException(api)
    }
}

class UnsupportedFirmwareException(val api: Int) : IOException(
    if (api > 0) "Unsupported Android API $api; supported firmware is Android 7.0–17 (API 24–37)"
    else "Unknown Android version; supported firmware is Android 7.0–17 (API 24–37)"
)

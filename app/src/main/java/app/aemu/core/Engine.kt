package app.aemu.core

/**
 * Набор движка: хостовые исполняемые файлы (лежат в nativeLibraryDir как lib*.so)
 * и гостевые файлы (arm64, копируются в дерево прошивки из assets/engines/<id>).
 *
 * N64 — arm64 firmware on an arm64 phone: the guest's own code runs natively (native/guest64), no translator.
 */
enum class Engine(
    val id: String,
    val title: String,
    val qemu: String,
    val binderd: String,
    val glserverd: String,
    val runner: String,
    /** гостевая реализация EGL/GLES: имя в assets → имя в /system/lib/egl */
    val guestGles: String,
) {
    N64(
        id = "n64",
        title = "Native arm64",
        qemu = "",      // per Android generation: see Kernel64
        binderd = "",
        glserverd = "",
        runner = "",
        guestGles = "",
    );

    companion object {
        fun forApi(@Suppress("UNUSED_PARAMETER") api: Int): Engine = N64
        fun byId(@Suppress("UNUSED_PARAMETER") id: String?): Engine = N64
    }
}

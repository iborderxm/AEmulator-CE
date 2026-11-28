#!/usr/bin/env python3
import os
import sys
import subprocess
import glob
import shutil
import tempfile

def find_ndk():
    candidates = [
        os.environ.get("ANDROID_NDK_HOME"),
        os.environ.get("NDK_HOME"),
    ]
    sdk = (os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
           or os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk"))
    if os.path.isdir(os.path.join(sdk, "ndk")):
        for d in sorted(os.listdir(os.path.join(sdk, "ndk")), reverse=True):
            candidates.append(os.path.join(sdk, "ndk", d))
    for c in candidates:
        if c and os.path.isdir(c):
            bin_dir = os.path.join(c, "toolchains", "llvm", "prebuilt", "windows-x86_64", "bin")
            if not os.path.isdir(bin_dir):
                bin_dir = os.path.join(c, "toolchains", "llvm", "prebuilt", "linux-x86_64", "bin")
            if os.path.isdir(bin_dir):
                return c, bin_dir
    raise RuntimeError("Could not find Android NDK")

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(REPO, "app", "src", "main", "assets", "engines")
BUILD_ENV = os.environ.copy()


def run(cmd, cwd=None, env=None):
    print(" ".join(cmd))
    res = subprocess.run(cmd, cwd=cwd, env=env)
    if res.returncode != 0:
        sys.exit(f"Failed with code {res.returncode}: {' '.join(cmd)}")


def sh_in(component, script="build.sh", *args, env_extra=None):
    """Run one of the component scripts from its own directory (they write through ../..)."""
    env = dict(BUILD_ENV)
    if env_extra:
        env.update(env_extra)
    cmd = ["sh", script, *args]
    print(f"[{component}] " + " ".join(cmd))
    res = subprocess.run(cmd, cwd=os.path.join(REPO, "native", component), env=env)
    if res.returncode != 0:
        sys.exit(f"Failed with code {res.returncode}: {component}/{script} {' '.join(args)}")

def main():
    ndk_dir, bin_dir = find_ndk()
    clang = os.path.join(bin_dir, "clang.exe" if os.name == "nt" else "clang")
    strip = os.path.join(bin_dir, "llvm-strip.exe" if os.name == "nt" else "llvm-strip")
    repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    assets = os.path.join(repo_root, "app", "src", "main", "assets", "engines")

    BUILD_ENV.update({"NDK": ndk_dir, "ANDROID_NDK_HOME": ndk_dir})
    if not shutil.which("python"):
        # the component scripts call "python gen.py"; a CI runner only has python3
        shim = tempfile.mkdtemp(prefix="aemu-python-")
        if os.name == "nt":
            with open(os.path.join(shim, "python.bat"), "w") as f:
                f.write(f'@"{sys.executable}" %*\n')
        else:
            os.symlink(sys.executable, os.path.join(shim, "python"))
        BUILD_ENV["PATH"] = shim + os.pathsep + BUILD_ENV.get("PATH", "")

    sysroot = os.path.join(ndk_dir, "toolchains", "llvm", "prebuilt", 
                           "windows-x86_64" if os.name == "nt" else "linux-x86_64", "sysroot")
    arm_lib = os.path.join(sysroot, "usr", "lib", "arm-linux-androideabi", "21")

    print(f"Using NDK Clang: {clang}")

    # The 32-bit guest components below (guest shim, HALs, the GL helpers, the 1.x translator pieces)
    # are no longer shipped: this build runs arm64 firmware natively. Their sources stay for reference
    # and are built only on request with --legacy.
    if "--legacy" not in sys.argv[1:]:
        print("=== 32-bit guest components are skipped (pass --legacy to build them) ===")
        if "--all" in sys.argv[1:]:
            build_all_native(clang, strip)
        return

    # 1. guestshim: libaemushim.so, aemu_true.so, librecshim.so
    shim_dir = os.path.join(repo_root, "native", "guestshim")
    common_dir = os.path.join(assets, "common")
    os.makedirs(common_dir, exist_ok=True)
    
    out_shim = os.path.join(common_dir, "libaemushim.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-fvisibility=hidden", "-fno-stack-protector", "-ffreestanding", "-fno-builtin",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--no-undefined", "-Wl,-soname,libaemushim.so",
         "-Wl,--build-id=none", "-o", out_shim, "aemushim.c", "crash.c", "-lc"], cwd=shim_dir)
    subprocess.run([strip, out_shim])

    out_true = os.path.join(common_dir, "aemu_true.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-nostdlib", "-static", "-Wl,--build-id=none",
         "-o", out_true, "true.S"], cwd=shim_dir)
    subprocess.run([strip, out_true])

    out_rec = os.path.join(common_dir, "librecshim.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-fvisibility=hidden", "-fno-stack-protector", "-ffreestanding", "-fno-builtin",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--no-undefined", "-Wl,-soname,librecshim.so",
         "-Wl,--build-id=none", "-o", out_rec, "recshim.c", "-lc"], cwd=shim_dir)
    subprocess.run([strip, out_rec])

    # ashmem: libashmemshim.so for the 32-bit engine
    kk_dir = os.path.join(assets, "kk")
    os.makedirs(kk_dir, exist_ok=True)
    out_ashmem_kk = os.path.join(kk_dir, "libashmemshim.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-fvisibility=hidden", "-fno-stack-protector", "-ffreestanding", "-fno-builtin",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--no-undefined", "-Wl,-soname,libashmemshim.so",
         "-Wl,--build-id=none", "-o", out_ashmem_kk, "ashmem.c", "-lc"], cwd=shim_dir)
    subprocess.run([strip, out_ashmem_kk])

    # 2. lightshal: lights.default.so
    lights_dir = os.path.join(repo_root, "native", "lightshal")
    out_lights = os.path.join(common_dir, "lights.default.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-ffreestanding", "-fno-builtin", "-fvisibility=hidden", "-fno-stack-protector",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--build-id=none", "-Wl,--no-undefined",
         "-Wl,-soname,lights.default.so", "-o", out_lights, "lights_hal.c", "-lc"], cwd=lights_dir)
    subprocess.run([strip, out_lights])

    # 3. sensorshal: sensors.default.so
    sensors_dir = os.path.join(repo_root, "native", "sensorshal")
    out_sensors = os.path.join(common_dir, "sensors.default.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-ffreestanding", "-fno-builtin", "-fvisibility=hidden", "-fno-stack-protector",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--build-id=none", "-Wl,--no-undefined",
         "-Wl,-soname,sensors.default.so", "-o", out_sensors, "sensors_hal.c", "-lc"], cwd=sensors_dir)
    subprocess.run([strip, out_sensors])

    # 4. camerahal: camera.default.so, libcamera.none.so
    camera_dir = os.path.join(repo_root, "native", "camerahal")
    out_camera = os.path.join(common_dir, "camera.default.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-ffreestanding", "-fno-builtin", "-fvisibility=hidden", "-fno-stack-protector",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--build-id=none", "-Wl,--no-undefined",
         "-Wl,-soname,camera.default.so", "-o", out_camera, "camera_hal.c", "-ldl", "-lc"], cwd=camera_dir)
    subprocess.run([strip, out_camera])

    out_cam_none = os.path.join(common_dir, "libcamera.none.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-ffreestanding", "-fno-builtin", "-fvisibility=hidden", "-fno-stack-protector",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--build-id=none", "-Wl,--no-undefined",
         "-Wl,-soname,libcamera.so", "-o", out_cam_none, "camera_gb_none.c"], cwd=camera_dir)
    subprocess.run([strip, out_cam_none])

    # 5. audiohal: audio.primary.*.so
    audio_dir = os.path.join(repo_root, "native", "audiohal")
    kk_dir = os.path.join(assets, "kk")
    os.makedirs(kk_dir, exist_ok=True)

    out_aosp = os.path.join(kk_dir, "audio.primary.aosp.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-mfloat-abi=softfp", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-ffreestanding", "-fno-builtin", "-fvisibility=hidden", "-fno-stack-protector",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--build-id=none", "-Wl,-soname,audio.primary.default.so",
         "-o", out_aosp, "audio_hal.c", "-lc"], cwd=audio_dir)
    subprocess.run([strip, out_aosp])

    out_ics = os.path.join(kk_dir, "audio.primary.ics.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-mfloat-abi=softfp", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-ffreestanding", "-fno-builtin", "-fvisibility=hidden", "-fno-stack-protector", "-DAEMU_ICS",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--build-id=none", "-Wl,-soname,audio.primary.default.so",
         "-o", out_ics, "audio_hal.c", "-lc"], cwd=audio_dir)
    subprocess.run([strip, out_ics])

    out_ics_qcom = os.path.join(kk_dir, "audio.primary.ics-qcom.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-mfloat-abi=softfp", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-ffreestanding", "-fno-builtin", "-fvisibility=hidden", "-fno-stack-protector", "-DAEMU_ICS", "-DAEMU_QCOM",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--build-id=none", "-Wl,-soname,audio.primary.default.so",
         "-o", out_ics_qcom, "audio_hal.c", "-lc"], cwd=audio_dir)
    subprocess.run([strip, out_ics_qcom])

    out_mtk = os.path.join(kk_dir, "audio.primary.mtk.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-mfloat-abi=softfp", "-Os", "-fPIC", "-shared",
         "-nostdlib", "-ffreestanding", "-fno-builtin", "-fvisibility=hidden", "-fno-stack-protector", "-DAEMU_MTK", '-DAEMU_PCM_DEV="/dev/aemu_pcm"',
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--build-id=none", "-Wl,-soname,libaudio.primary.default.so",
         "-o", out_mtk, "audio_hal.c", "-lc"], cwd=audio_dir)
    subprocess.run([strip, out_mtk])

    # 6. apwrap: audio_policy.wrap.so
    ap_dir = os.path.join(repo_root, "native", "apwrap")
    out_apwrap = os.path.join(kk_dir, "audio_policy.wrap.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-mthumb", "-Os", "-fPIC", "-shared", "-nostdlib",
         "-ffreestanding", "-fno-builtin", "-fvisibility=hidden", "-fno-stack-protector",
         "-Wl,--hash-style=sysv", "-Wl,-z,norelro", "-Wl,--build-id=none", "-Wl,-soname,audio_policy.default.so",
         "-o", out_apwrap, "apwrap.c", "tramp.S", "-ldl", "-lc", "-llog"], cwd=ap_dir)
    subprocess.run([strip, out_apwrap])

    # 7. glsplit: libGLES_split.so
    glsplit_dir = os.path.join(repo_root, "native", "glsplit")
    out_split = os.path.join(kk_dir, "libGLES_split.so")
    run([clang, "--target=armv7a-linux-androideabi21", "-march=armv7-a", "-Os", "-fPIC", "-shared", "-nostdlib",
         "-fvisibility=hidden", "-fno-stack-protector", "-ffreestanding", "-fno-builtin", "-Wl,--hash-style=sysv", "-Wl,-z,norelro",
         "-Wl,-soname,libGLES_split.so", "-Wl,--build-id=none", "-o", out_split, "split.c", "stubs.S",
         f"-L{arm_lib}", "-ldl", "-lc", "-llog"], cwd=glsplit_dir)
    subprocess.run([strip, out_split])

    print("=== All native guest components compiled successfully! ===")

    if "--all" in sys.argv[1:]:
        build_all_native(clang, strip)


def build_all_native(clang, strip):
    """Everything else under native/, in the order the pieces depend on each other."""
    legacy = "--legacy" in sys.argv[1:]
    native = os.path.join(REPO, "native")
    tags = sorted((d for d in os.listdir(os.path.join(native, "guest64"))
                   if d.isdigit() and os.path.isdir(os.path.join(native, "guest64", d))), key=int)

    def engine(tag, name):
        return os.path.join(ASSETS, "n64-" + tag, name)

    def has_asset(tag, prefix):
        """Guest paths are flattened to one directory per kernel, with '#' standing for '/'."""
        d = os.path.join(ASSETS, "n64-" + tag)
        return os.path.isdir(d) and any(f.startswith(prefix) for f in os.listdir(d))

    # only the kept armv7 shim (libaemushim/librecshim) and the host JNI library are shipped now;
    # the rest of the 32-bit pieces are rebuilt only with --legacy
    if legacy:
        for comp in ("guestshim", "sensorshal", "camerahal", "audiohal",
                     "apwrap", "hostjni", "glroute", "glsplit", "gles1fix"):
            sh_in(comp)
    else:
        # gles1fix patches the arm64 SwiftShader GLESv1 in the n64-22/23 guest sets, so it stays
        sh_in("guestshim", env_extra={"AEMU_CURRENT_ONLY": "1"})
        sh_in("hostjni")
        sh_in("gles1fix")

    # the arm64 engine: the static runner and the binder daemon per kernel
    for tag in tags:
        sh_in("guest64", "build.sh", tag)

    # lights: the arm64 module of every kernel; the armv7 one was built once above
    for tag in tags:
        if has_asset(tag, "system#lib64#hw#lights."):
            sh_in("lightshal", "build.sh", env_extra={"TAG": tag, "TAG_ONLY": "1"})

    # the GLES bridge: the host renderer once, the guest driver into every kernel that carries an egl directory
    sh_in("glbridge", "build.sh", *[t for t in tags if has_asset(t, "system#lib64#egl#")])

    # camera: the legacy HAL up to 8.1, the camera3 HAL from 9.0 (29 also gets MIUI's vendor tag table)
    for tag in tags:
        if int(tag) <= 27:
            sh_in("camerahal", "build.sh", env_extra={"TAG": tag})
        elif os.path.isfile(engine(tag, "system#lib64#hw#camera.default.so")):
            sh_in("camerahal", "build3.sh", tag, *(["camera_tags_29.h"] if tag == "29" else []))

    # gralloc: the wrapper over AOSP's module, 6.0's system-side copy, and 17's stable-C mapper
    for tag in tags:
        if os.path.isfile(engine(tag, "vendor#lib64#libgralloc_aosp.so")):
            sh_in("grallocwrap", "build.sh", tag)
    if os.path.isfile(engine("23", "system#lib64#libgralloc_aosp.so")):
        sh_in("grallocwrap", "build23.sh")
    if os.path.isdir(os.path.join(ASSETS, "n64-37")):
        sh_in("gralloc5", "build.sh", "37")

    # composer and power: the kernels whose vendor partition has a hw directory (they read the engine's gralloc)
    for tag in tags:
        if has_asset(tag, "vendor#lib64#hw#"):
            sh_in("hwchal", "build.sh", tag)
            sh_in("powerhal", "build.sh", tag)

    # the Java stubs (android.jar and d8 from the SDK)
    sh_in("gueststubs")

    print("=== Every component under native/ was rebuilt ===")


if __name__ == "__main__":
    main()

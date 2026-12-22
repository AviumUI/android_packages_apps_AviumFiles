# AviumFiles

Material 3 Expressive file manager for Android 10+ (API 29+), featuring multi-format archives (`.zip`, `.7z`, `.tar*`, `.wim`/`.esd`, `.iso`/`.udf`, `.rar`/`.rar5`, `payload.bin`, `.cab`, `.cpio` via bundled `ip7z/7zip` 26.06 + ZSTD JNI), built-in `super.img` viewer/extractor, and auto-detected privileged tools (`AviumMountManager`/`avium_blockd`, KernelSU, `su`, and non-root `StorageManager`).

## Standalone Build (Gradle + NDK)
Open this directory in Android Studio or run:
```bash
gradle assembleDebug   # or gradle assembleRelease
adb install -r build/outputs/apk/debug/AviumFiles-debug.apk
```

## AOSP / AviumUI Build (Soong)
```bash
m AviumFiles
adb install -r out/target/product/<device>/system_ext/priv-app/AviumFiles/AviumFiles.apk
```
`AviumFiles.apk` embeds `lib/arm64-v8a/libaviumfiles_archive.so` (linked against `c++_static` and public NDK `liblog`), so it can be installed directly onto any arm64 Android 10+ device.

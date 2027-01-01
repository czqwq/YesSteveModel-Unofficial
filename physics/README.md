# Standalone visual physics library

The regular jar build packages available libraries from `native/<platform>/`. The current prebuilt physics library is `native/windows-x86_64/ysmu_physics.dll`. The Rust library `ysmu_native` retains its existing codec and geometry ABI. The full upstream JNI library registers classes in a different Java package and cannot be substituted here.

## Rebuild prerequisites

Use the local Gradle wrapper offline with an existing user cache. The bridge requires a JDK, CMake, Ninja, and a C++23 toolchain with `std::format`. On Windows use the Visual Studio 2022 C++ tools for the target CPU with the CMake and Ninja components. On Linux and macOS use a system compiler and matching standard library. The Android target needs the Android NDK and its CMake toolchain. The build reads these local checkouts relative to the project root.

| Directory under tmp | Revision |
| --- | --- |
| YesSteveModel-Native-dev | 6d67a180ee4d8027008aa6f4202426449d8c6dda |
| JoltPhysics-5.7.0 | jrouwe/JoltPhysics cf16769bb0ede9c45d57d06068ff0689e9702f5c |
| yalantinglibs-0.6.1 | alibaba/yalantinglibs 8c1f2ea927a5a879046067a686599f825a370858 |

Apply the physics patches once to clean dependency sources, in the order shown below. The engine uses InitializePhysics with the Jolt default allocator. The full native library's mimalloc hooks and unrelated networking patches are omitted.

```powershell
foreach ($patch in 'platform-build','update-errors','0003-dynamics','0005-loaded-angle-and-inertia','0007-pyramid-hard-limits') {
    git -C tmp/JoltPhysics-5.7.0 apply --ignore-space-change "../YesSteveModel-Native-dev/third-party/jolt/patches/$patch.patch"
    if ($LASTEXITCODE) { throw $patch }
}
foreach ($patch in 'struct-pb-optional','struct-pb-enum-value-prefix','public-vector-resize') {
    git -C tmp/yalantinglibs-0.6.1 apply --ignore-space-change "../YesSteveModel-Native-dev/third-party/yalantinglibs/patches/$patch.patch"
    if ($LASTEXITCODE) { throw $patch }
}
.\gradlew.bat --offline -PysmuPhysics=build nativePlatformCheck portReviewCheck
```

For Linux and macOS, start with the same clean checkouts and run the following from the repository root.

```sh
set -e
for patch in platform-build update-errors 0003-dynamics 0005-loaded-angle-and-inertia 0007-pyramid-hard-limits
do
    git -C tmp/JoltPhysics-5.7.0 apply --ignore-space-change "../YesSteveModel-Native-dev/third-party/jolt/patches/$patch.patch"
done
for patch in struct-pb-optional struct-pb-enum-value-prefix public-vector-resize
do
    git -C tmp/yalantinglibs-0.6.1 apply --ignore-space-change "../YesSteveModel-Native-dev/third-party/yalantinglibs/patches/$patch.patch"
done
./gradlew --offline -PysmuPhysics=build nativePlatformCheck portReviewCheck
```

## Packaging and validation

`physicsBuild` produces the host library in `build/physics/`. Use `-PysmuPhysics=build` with `assemble` or the checks above to replace only the matching physics entry in the assembled JAR. Existing files in `native/` stay intact. The optional `-PysmuNative=build` separately rebuilds the host Rust library. An ordinary assembly needs neither toolchain.

| Target | Resource under assets/ysmu/native |
| --- | --- |
| Windows | `windows-<cpu>/ysmu_physics.dll` |
| GNU/Linux | `linux-<cpu>/libysmu_physics.so` |
| macOS | `macos-<cpu>/libysmu_physics.dylib` |
| Android | `android-aarch64/libysmu_physics.so` |

Desktop CPU tags are `x86_64` and `aarch64`. Use a matching host and JDK. For Android arm64, set `ANDROID_NDK_HOME` to an installed NDK and run the following after patching the dependencies. The output is `build/physics-android/libysmu_physics.so` for Android API 28. On the device, the launcher must supply `MOD_ANDROID_RUNTIME` for extraction.

```sh
./gradlew --offline -PysmuPhysics=android nativePlatformCheck
```

`nativePlatformCheck` compares the staged bytes with the release JAR, checks machine types, and loads available host libraries. `portReviewCheck` exercises the physics solver when present. A cross-build can validate the Android file in the JAR. Android execution still needs a device or emulator. The CMake build uses local toolchains and does not reproduce the official upstream Linux sysroot or customized C++ runtime.

The native solver, generated protobuf schema, and adapted compiled_spec.cc and bridge.cc are based on YesSteveModel-Native under Apache-2.0. The bridge uses standard JNI exports and a single closeable installation with four independent source worlds. The descriptor reader replaces the full library's Abseil statuses with C++ exceptions translated at the JNI boundary. License files for the bundled build are in src/main/resources/META-INF/ysmu-physics.

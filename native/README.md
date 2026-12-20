# 预分发原生库

每个平台一个目录（目录名与 `NativePlatform` 一致），`processResources` 会把这里的内容打进 jar 的
`assets/ysmu/native/<platform>/`，所以发布 jar 不需要 Rust；缺失的平台由 `NativeLoader` 自动回退 Java。
多平台产物在各自平台的原生 runner 上构建（不做交叉编译），产出的是未打包的 cdylib 原文件，按上表改回规范文件名即可。

| 平台目录 | 文件名 |
| --- | --- |
| `windows-x86_64` | `ysmu_native.dll` |
| `windows-aarch64` | `ysmu_native.dll` |
| `linux-x86_64` | `libysmu_native.so` |
| `linux-aarch64` | `libysmu_native.so` |
| `macos-x86_64` | `libysmu_native.dylib` |
| `macos-aarch64` | `libysmu_native.dylib` |

- 本机运行 `.\gradlew.bat --offline -PysmuNative=build processResources` 时，Cargo 构建的库只替换打包目录中的对应项，仓库预分发文件保持不变。
- 更新其他平台：换上对应平台的构建产物（同一份 Rust 源码构建，ABI 必须与 `NativeLoader.ABI_VERSION` 一致）。
- 修改原有 JNI 签名或内存布局时，在所有平台重编并同步提升两处 `ABI_VERSION`。仅新增可独立回退的可选入口时，按下述例外验证旧库。

独立物理库使用 `ysmu_physics`，当前预分发文件只有 `windows-x86_64/ysmu_physics.dll`。桌面平台通过 `-PysmuPhysics=build` 打包本机 CMake 产物，Android ARM64 通过 `-PysmuPhysics=android` 打包 NDK 产物。物理库缺失时停用视觉物理，其余模型功能仍然工作。详见 [物理库构建说明](../physics/README.md)。

`nativePlatformCheck` 核对发布 JAR 的库文件名、架构和打包字节，并在当前桌面平台验证 JNI 加载。Android Bionic 对应 `android-aarch64`，由启动器提供 `MOD_ANDROID_RUNTIME`。桌面 Linux ARM64 对应 `linux-aarch64`。

2026-12-12 的启动停顿修复更新了 Windows x86_64 产物（ABI 3，1,717,248 字节，
SHA256 7abeaa934de0695248fd9e9829873826eb8bd570923f5836b38a87f43d871f9c）。JNI 签名/布局未变，
本轮投影查询优化不改变 ABI。其余平台保留已有 ABI 3 产物，尚未包含本轮投影优化，未作本轮运行验证。
NativeLoader 会按上游 NativeLibUtil.java:348-360 比较提取文件与嵌入文件，替换内容不同的同版本旧库。
真实模型字节对照、启动采样及六模型 Capture 记录见 docs/NATIVE_MODEL_MIGRATION.md。

2026-12-20 的全局存储移植更新了 Windows x86_64 的 `ysmu_native.dll`，4,124,672 字节，SHA-256 为 `f9e2873037033e6d2edbd9929011f44a146307f743a54a87a53f7a0218a1ffb3`。
原先的 36 个 JNI 入口均保留。新增的 28 个可选入口支持偏好字段事务合并、漫游分页、消费者登记、缓存索引与清理。
这些入口按 `AGENTS.md` 中 2026-12-14 的兼容例外维持 ABI 3。旧库可用 `globalCacheCheck --args="--legacy <旧库绝对路径>"` 单独核对。
Windows ARM64、Linux 和 macOS 的五份预分发库尚未在各自平台重编，缺少这些入口时使用实例偏好和文件缓存。
两个 macOS 预分发库还缺少 Foundation 目录查询入口，配置绝对路径 `YSM_HOME` 可以直接选择全局模型根。
本次未验证其他平台的实际加载和存储。

Windows x86_64 的独立物理库包含设备分级入口 `nClassifyDevice`，由本项目 `physics/` 与原生上游 `6d67a18` 在本机构建。SHA-256 为 `51698920093e86b4bf405d5deb9313cfd400c272188321ccd9eab904cd59f997`。旧版库缺少该入口时回退到 UNKNOWN。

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

2026-12-22 更新 Windows x86_64 的 `ysmu_native.dll`，4,157,440 字节，SHA-256 为 `4c9c8e4275b78d0dacf68bd851a32d4ec366fa1da2cdd85e54b0959d63d7cd3e`。
原有 64 个导出入口全部保留。新增的可选入口 `lookupChunksNative` 和 `publishChunksNative` 在 ABI 3 下支持每页最多 64 条远端分块查询和事务写入。
依据上游 `StorageIndex.java:121–144` 和 `modules/storage/src/cache_remote.cc:99–125`，同页查询按请求顺序返回，写入失败时整页回滚。
用 `globalCacheCheck --args="--previous-chunks <旧库绝对路径>"` 核对 2026-12-20 的库，缺哪一个批量入口就单独回退到对应的逐条操作。逐条写入中途失败时，保留已经提交的文件。SQLite 操作失败时不重放事务。
用 `--legacy` 对照更早的 36 入口库，确认没有全局索引时实例缓存和偏好仍然可用。两份旧库均在独立 JVM 验证了加载字节。
本次 Rust 单测通过 101 项，两个计时辅助项按原设置忽略。`nativeParity` 通过 44 项。其他平台的分发文件未改动。

Windows x86_64 的独立物理库包含设备分级入口 `nClassifyDevice`，由本项目 `physics/` 与原生上游 `6d67a18` 在本机构建。SHA-256 为 `51698920093e86b4bf405d5deb9313cfd400c272188321ccd9eab904cd59f997`。旧版库缺少该入口时回退到 UNKNOWN。

2026-12-26 更新 Windows x86_64 的 `ysmu_native.dll`，4,270,592 字节，SHA-256 为 `c3b3badea0093d0dd7e62c6c0cd21ea3dfce0bd47352740eccf7f4e0d5d814df`。66 个旧导出完整保留，加入单区间和多段 BLAKE3 摘要及指定区间 zstd 压缩，共 69 个。现有签名和内存布局保持不变，按 `AGENTS.md` 的可选入口规则维持 ABI 3。上游依据为 `natives/Blake3.java:31–39,61–91`、`format/parser/ModelHashCanonicalizer.java:36–56`、`buffer/ArrayBuffer.java:61–71` 和 `natives/Zstd.java:18–29`。

| Windows x86_64 实测库 | 单区间摘要 | 分段摘要 | 区间压缩 | nativeBlake3Check 通过数 |
| --- | --- | --- | --- | ---: |
| 66 导出，`4c9c8e42…` | Java | Java | 复制可读区间后整数组压缩 | 220 |
| 67 导出，`40614947…` | 原生 | Java | 复制可读区间后整数组压缩 | 219 |
| 69 导出，`c3b3bade…` | 原生 | 原生 | 原生 | 216 |

使用 `nativeBlake3Check` 检查当前库，旧版分别追加 `--args="--legacy <旧库绝对路径>"` 和 `--args="--previous-segments <过渡库绝对路径>"`。独立 JVM 读取实际加载的库并报告 SHA-256。三项可选符号各自回退。原有整数组压缩入口和帧格式保持不变。本机 Rust 单测 107 项通过，两个计时辅助项按原设置忽略。Java 25 下 `nativeParity` 通过 52 项，失败、待查和跳过均为零。其他五个平台仍使用原预分发库。

Windows x86_64 的 `ysmu_native.dll` 新增可选的 `NativeFaces.emitGroupNative`，保留原有 69 个导出、ABI 3 和每面 25 个 float 的布局。其余五个平台继续使用逐 Cube 入口。用 `nativeModelCheck --args=--groups` 验证批量输出，用 `nativeModelCheck --args=--legacy-groups -PnativeModelLibrary=<旧库路径>` 单独验证回退。

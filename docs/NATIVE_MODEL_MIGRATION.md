# Native 模型资源所有权迁移

2026-12-12；本轮追加修复未提交。此文记录迁移实现及其验证边界。

## 上游依据

- 历史容器解析：tmp/YesSteveModel-Native-dev/modules/legacy/src/v3/container/decoder.cc:88–135,216–315,390–1743,1786–1852。
- 解析记录向资源投影：同目录 ../conversion/projector.cc:274–310,320–482,486–515,997–1017。
- 共享结果拥有者和视图：tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/natives/legacy/NativeLegacyImportResult.java:17–57。
- 异常交接时归还句柄：同项目 natives/NativeObject.java:49–62。
- 按动画名称绑定：同项目 client/animation/store/AnimationStore.java:139–228。上游的动画播放器与 Molang 求值仍在 Java；本次沿用这一边界。
- 材质分区：tmp/YesSteveModel-Native-dev/modules/gfx/src/bake/baked_model.cc:275–300,390–515,685–734；绘制朝向：renderer/render_state_impl.inc:35–62。

## 已实现的数据流

历史 .ysm 1–32 版和 YSMU baked sync 27–32 版在 Native 解码为有序资源记录，由不透明句柄持有。两种 wire 布局分别解析，保持同步协议自身的动画扩展字段、头像回退规则和 footer。上游的严格标签、UTF-8、重复键与字段/集合预算继续保留；未引入上游没有的总明文 128 MiB 限制，真实语料包含超过该大小的包。

NativeModel 直接投影宿主元数据，不经过 JSON。RawGeometry.bones 和 RawAnimationFile.animations 是持有同一拥有者的惰性视图。常规客户端几何构建直接使用 Native 资源句柄；桥接的可用性和面数检查也在 Native 完成，不为检查重新创建 Java 顶点树。服务器的 legacy JSON 互通和同步序列化仍可访问这些视图，访问结果不在视图中缓存。

Native 资源直接进入现有 Rust 几何烘焙器。返回 Java 的 layout 2 只包含动画骨骼、层级、定位点、立方体变换与数量摘要；不包含 GeoQuad/GeoVertex。Native 保存渲染几何，Java 骨骼继续使用现有动画引擎。此路径跳过 Java 序列化几何缓存，避免将无顶点的宿主视图写成完整缓存，或在回读时丢失句柄。普通 JSON/文件夹资源保留原有兼容路径。

StructuredAnimationBinder 只枚举 Native 中的名称，在 bind(name) 时投影该片段并交给原有 RawAnimationBuilder。依赖扫描只投影表达式字符串。播放器、控制器、Molang、事件与姿态合成继续按现有 Java 实现运行。

材质 alpha 分区、UV 量化、面朝向、法线和顶点变换在 Native 处理。宿主收到可复用的当前绘制顶点流，并保留连续绘制段内跨骨骼透明排序、Tessellator 提交、宿主 shader 接线和 GL 状态边界。第一人称手臂等直接 renderCube 入口也消费同一 Native 流。已有的整骨骼分组发射器继续工作；大网格索引扩宽到 u32，避免超过 64 个面后溢出。

1.7.10 的镜像绘制例外保持既有规则：镜像链不做 CPU 剔除，参见 .agent/phase45-mirrored-draw-face-culling.md。图像/声音的宿主格式验证、图片发布及音频探测仍需要 Java 字节数组；本次没有将平台 codec、GPU 提交或动画求值整体移到 Native。

## 所有权与失败处理

惰性资源视图和动画 binder 强引用 NativeModel，共享源拥有者不可在视图仍使用时被清理。拥有者不可达后由 Cleaner 归还；构造/投影失败立即归还。烘焙几何有独立句柄，源拥有者释放不使它失效；沿用几何发布、丢弃、连接清理和内置 default 钉住的已有释放路径。

同步 JNI 借用期间遵循上游 NativeObject.java:11–15 的拥有者保活约束：资源投影/烘焙是 NativeModel 实例 native 方法，以 JNI 接收者强引用保活；顶点流和临时透明度采样均显式传入 Pixels 拥有者作为 JNI 对象参数。try-with-resources 仍负责显式释放临时采样数据，JNI 对象参数负责调用期间的可达性。1.7.10 的 Java 8 目标无需依赖 Reference.reachabilityFence，也不增加旁路状态或全局引用。

纹理删除释放对应 Native alpha 数据及材质缓存；几何删除释放对应材质缓存。几何先从注册表撤销，再清派生缓存；并发材质烘焙在发布前重新检查注册表，不能复活已经释放的缓存。重复释放幂等；释放后调用拒绝访问。Java 包装对象采纳句柄失败时也归还句柄。

元数据投影按记录结构识别惰性载荷，不能仅按 bones/animations 字段名跳过用户的语言条目或同名资源。测试覆盖这些名称。

Native 不可用或 ABI 不匹配时，解码入口保留 Java 回退。已进入 Native 拥有者的畸形内容直接报错，不通过再次 Java 解析掩盖内容失败。已发布的 Native 几何在开关随后关闭时仍能完成绘制和释放。

完整游戏 Capture 找到同步协议与历史格式的边界错误：default、wine_fox/08_sta、wine_fox/15_kluonoa 的文件夹 SWEM 动画曾被 getAnimTypeFromKey 写成 0。按上游 conversion/projector.cc:486–515 补齐 SWEM 类型 8 的双向映射；Native 的 YSMU sync 分支按现有 YSMBinaryDeserializer.java:200–208 保留未知类型为 unknown_<type>，兼容已生成的类型 0 缓存。历史 .ysm 仍按 decoder.cc:1618–1623 拒绝无目标身份的类型，不能因宿主同步协议的兼容需要放宽历史格式。新增三个真实文件夹同步回归和 0/5/8/99 类型的 Java/Native 对照。

## 验证记录

- Native Rust 单测：40 passed，0 failed，2 ignored（既有忽略项）。新增大网格、alpha 分区、晚到烘焙不能复活缓存、同名元数据条目测试。
- NativeModelCheck 完整对照：64 个版本/export 夹具 + 14 个真实包，28 份身体/手臂几何，59,285,332 项检查，0 失败。逐字段比较历史解码及生产 sync 回读；比较未变换和变换后顶点、UV、法线、分区、镜像剔除和透明深度；每份主实体动画文件抽取最多 8 个名称比较编译结果/失败类型。
- 生命周期：分离的视图保持源拥有者存活；源释放后烘焙几何继续可用；纹理/几何重复释放与释放后拒绝访问。
- HistoricalBinaryCheck：1173 pass，14 个真实包，0 fail。真实格式覆盖 1、4、9、15、26、28。
- portReviewCheck：58 pass；handLoopCheck：62 pass；均 0 fail。
- 完整对照日志：tmp/native-model-migration/validation-11.log。该轮通用 nativeParity 曾因默认堆触发 Windows 提交内存不足，不能把整个 Gradle 命令标为成功；验证任务已增加堆上限，另轮重跑。

- validation-15-final-capture.log：完整 Native 对照 52,395,375 项，76 个模型/夹具、24 份几何，0 失败。
- validation-14-full-capture.log：通用 nativeParity 42 PASS、0 FAIL。
- validation-17-release-capture.log：JNI 生命周期/同步回归 2,556,643 项、0 失败；六模型完整 Capture 通过，110 张截图。
- validation-19-projection-after.log：本轮 Rust 40 passed、0 failed、2 ignored；两个真实模型的 legacy 几何/动画 JSON 和同步容器逐字节对照 36 项通过。
- validation-20-startup-capture.log：本轮完整对照 59,285,332 项、78 个模型/夹具、28 份几何，0 失败；历史检查 1173 pass、14 real、0 fail；spotlessApply、compileJava 和 runClient25 均成功。

本轮六模型为 LaPluma2.5.3、Endfield_Rossi_v1.1、幽兰戴尔2.1、芙宁娜v3.14中文配音、飞鸟马时oki_v3h、艾莲·乔1.4.0。Capture 的第一/第三人称与移动镜头各模型 7 张；头部单项共 24 PASS，成对范围共 12 PASS；表情、轮盘、设置和外部渲染 API 六模型通过；4 个模型声明的设置操作、2 个声明的 radio 操作通过，未声明项跳过；两个实际投射物夹具通过；GL 状态 9 PASS/0 FAIL。共 110 张截图，目录 tmp/native-model-migration/capture-startup-fix/screenshots；head_results.tsv 保存数值判定。已检查身体、手臂和 GUI 截图。全部六模型诊断为 Native 几何句柄非零且 javaQuadSlots=0。

## runClient25 启动停顿续查

实际用户实例 PID 41464 的四次线程采样保存在 tmp/native-model-migration/startup-thread-{1,2,3,4}.txt。主线程依次执行 NativeModel.valueNative → YSMBinarySerializer.writeGeometry、NativeModel.valueNative → RawYsmModelAdapter.createAnimationJson、legacy Deflater 压缩，最终进入 Minecraft.runGameLoop。其 YSMU 预初始化从 06:13:24 至 06:19:35；06:20:05 注册本地模型 47 个、失败 0。因此这是同步扫描/兼容缓存生成的长停顿，采样未显示死锁；键盘布局日志来自另一条事件线程。

修复投影中的逐节点 JNI 类型/方法查询：一个投影调用只解析一次 Boolean/Long/Float/ArrayList/LinkedHashMap 构造器和 add/put 方法，递归过程复用它们。类引用保留在最外层 JNI 局部帧，子帧只负责释放临时对象，不缓存全局类引用或额外资源图；拥有者仍按 JNI 接收者强引用保活。此处是 1.7.10 legacy 同步兼容导出的实现成本；上游 NativeLegacyImportResult.java:17-57 和 conversion/projector.cc:1130-1182 仍为资源所有权和批量投影的依据。

对照的是用户实际残留的旧 DLL（SHA256 4cc7209a…）和本轮 DLL；同一输入、同一 harness 各跑一次，单位 ms：

| 模型 | 步骤 | 旧 DLL | 本轮 DLL |
| --- | --- | ---: | ---: |
| LaPluma2.5.3 | Native 解码 | 375 | 370 |
| LaPluma2.5.3 | legacy 导出 | 4402 | 2916 |
| LaPluma2.5.3 | sync 导出 | 3401 | 1819 |
| 芙宁娜v3.14中文配音 | Native 解码 | 1845 | 1436 |
| 芙宁娜v3.14中文配音 | legacy 导出 | 29495 | 7121 |
| 芙宁娜v3.14中文配音 | sync 导出 | 20559 | 5318 |

日志为 validation-18-projection-before.log / validation-19-projection-after.log。这是导出步骤的一次墙钟采样，未做多轮统计，不换算整个启动或 FPS 提升。

NativeLoader 原先只检查提取目标是否存在，实际用户目录因此继续使用 4cc7209a…，而仓库预分发库已更新为 8ad4547a…。现按上游 NativeLibUtil.java:348-360 在加载前比较嵌入文件与磁盘文件的内容，内容变化时原子替换；保留平台/ABI/版本目录。JNI 签名和共享布局未变，ABI 仍为 3。

validation-20 的隔离目录预先放入旧 DLL，启动后实测自动更新为本轮 SHA256；并移开 model_index.json，保留已有载荷缓存，增加到 14 个真实包。YSMU 预初始化 06:39:23–06:41:06，约 103 秒；本地注册 38 个、失败 0，之后完成六模型 Capture。目录/重复模型和载荷缓存条件不同，不能把它与用户实例的约 6 分钟当作同条件启动性能对比。首次扫描仍在启动线程生成 legacy/sync 兼容缓存，故仍有明显停顿。

本轮 Windows x86_64 预分发库与打包资源一致：1,717,248 字节，SHA256 7abeaa934de0695248fd9e9829873826eb8bd570923f5836b38a87f43d871f9c。其余平台保持仓库已有 ABI 3 产物，本轮 JNI 投影优化尚未重建到这些产物，未作跨平台运行验证。

本次未进行相同模型目录和相同缓存条件下的完整加载性能对照，也未测量 Java/Native 总峰值内存或 FPS；上述完整对照与 Capture 证明实现一致性和所有权边界，不作为整体性能提升比例。

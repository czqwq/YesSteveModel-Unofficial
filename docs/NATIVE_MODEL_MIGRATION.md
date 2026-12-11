# Native 模型资源所有权迁移

2026-12-12；未提交。此文记录本次实现及其验证边界。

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
- NativeModelCheck 完整对照：64 个版本/export 夹具 + 12 个真实包，24 份身体/手臂几何，49,839,138 项检查，0 失败。逐字段比较历史解码及生产 sync 回读；比较未变换和变换后顶点、UV、法线、分区、镜像剔除和透明深度；每份主实体动画文件抽取最多 8 个名称比较编译结果/失败类型。
- 生命周期：分离的视图保持源拥有者存活；源释放后烘焙几何继续可用；纹理/几何重复释放与释放后拒绝访问。
- HistoricalBinaryCheck：1173 pass，12 个真实包，0 fail。真实格式覆盖 1、4、9、15、26、28。
- portReviewCheck：58 pass；handLoopCheck：62 pass；均 0 fail。
- 完整对照日志：tmp/native-model-migration/validation-11.log。该轮通用 nativeParity 曾因默认堆触发 Windows 提交内存不足，不能把整个 Gradle 命令标为成功；验证任务已增加堆上限，另轮重跑。

最终 parity、游戏 Capture、格式化编译和预分发产物记录将在本次验证结束后补充。

本次未测量迁移整体的加载耗时、Java/Native 总峰值内存或 FPS；上述结果证明实现一致性与所有权边界，不作为性能提升比例。

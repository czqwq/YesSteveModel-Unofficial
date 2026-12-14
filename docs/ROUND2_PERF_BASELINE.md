# Round 2：加载阶段测量与优化

基线为 `perf-baseline-round1`（代码 `cace63b` + CI native 库，HEAD `86c8923`）。
本文先记录 Phase 0 的测量基线，再记录 Phase 1 的负结果、归因拆分和已实测合入的优化。

## 90 源冷/热扫描

语料：26 个内置模型 + 64 个目录模型，共 90 个来源；`config/ysmu/cache` 在冷跑前清空。
`ScanBenchmark` 在同一 JVM 连跑 cold/hot。以下是冷启动时 builtin 解压树已存在的一组：

| 阶段 | cold | hot |
| --- | ---: | ---: |
| 总耗时 | 8178 ms | 1121 ms |
| openYsmIndex | 3546 ms | 0 ms |
| builtinExtract | 18 ms | 4 ms |
| builtinVerify | 648 ms | 269 ms |
| discovery | 722 ms | 560 ms |
| processing | 3095 ms | 239 ms |
| indexCommit | 32 ms | 4 ms |

冷启动如果连 builtin 解压树也不存在，`builtinExtract` 约 2.8 s，总耗时约 10.4 s。热启动的
`processing` 只有约 239 ms，固定成本主要在 discovery、builtinVerify 和目录/索引读取。

JFR（`-PscanJfr=tmp/round2-scan.jfr`）显示：

- 热门方法：Gson `LinkedTreeMap.find`、`MessageDigest`、浮点解析、CityHash、`YSMBinarySerializer`、ChaCha。
- 分配：`byte[]` 约 47%，CityHash `Number128` 约 8%，Gson node/primitive 约 10%，`int[]` 约 7%，
  WindowsPath 约 4%。
- 同一份内置 JSON 在冷扫描中被读取 4 次（例如 `08_sta/models/main.json` 与 `extra.animation.json`）。
  这是下一轮读取合并/中间表示复用的直接候选。

## 客户端启动/首绘

`runClient25`（AK_Rosmontis，热缓存）实测：

```text
startup profile phase=round outcome=TARGET_DRAWN model=ysmu:_name_414b5f... builds=3 textures=2
syncToSelectionMs=1077.5 selectionToRequestMs=2554.3 requestToBuildStartMs=0.4 buildMs=259.2
publishQueueMs=18.6 requestToPublishMs=278.2 publishToUploadMs=272.1 uploadQueueMs=0.5
uploadMs=271.6 uploadToDrawMs=189.5 syncToDrawMs=4371.5 syncToCacheRegistrationMs=455.8
localRegistrationMs=5250.2 clientInitMs=19137.9 preSyncMs=19540.4
```

结论：

- 目标首绘 `sync→draw=4.37s` 中，`selection→request` 占 **2.55s**，是当前最大的单项；
  `sync→selection` 1.08s，`build+upload+draw` 约 0.82s。
- 纹理上传本身约 272ms，`uploadToDraw` 189ms；不是当前首绘的主要瓶颈。
- `localRegistration` 5.25s、`sync→cache registration` 0.46s，属于进服/本地扫描固定成本。
- default 的 build/upload 已被 profile 排除；重跑前的 `model=default、uploadToDraw=4447ms`
  是测量归属错误，不是真实首绘数据。
- 真实客户端后窗口 600 帧 p99 3.62ms、max 5.22ms，`EXIT=0`。

## 初步结论

- 热启动的剩余空间主要不在 processing，而在固定初始化、discovery 和 builtinVerify。
- 冷启动主要成本是 openYsmIndex、builtinExtract（首次）、processing 和 verify；需要先做流水线/读取合并，
  而不是继续微调单个解析函数。
- 首次展示的 profile 必须按目标模型归属，default 的 build/upload 不能作为目标阶段。

## Phase 1 尝试记录

### 扫描源文本缓存（已回退）

在 `BuiltinModelIndex` 验签、`ModelIndexCache` 指纹、`YSMFolderDeserializer` 解析之间共享扫描期文本字节。
实测冷跑 `cacheHits=670`、避免约 88 MB 重复读，但 `processing` 约 2953 ms（对比 3095 ms），总冷启动
8162 ms（对比 8178 ms）；热跑 `cacheHits=0`，缓存峰值约 44 MB。总收益不足以抵消内存和生命周期复杂度，
已回退，保留 Phase 0 阶段计时。

### 本地选择预取（待最终复测）

`ClientEventHandler` 在本地选择到达时直接调用 `ensureGeometry`，把请求从渲染首个 draw 前移。
第一次复测 `selection→prewarm=0.03 ms`，但 `prewarm→buildStart=5154 ms`，请求转入了本地注册/loader 队列；
说明单纯前移请求不够，当前选择的本地注册顺序和 loader 队列才是下一个瓶颈。
随后增加了 `LocalModelLoader` 的 selected-first 排序，正在复测真实客户端。

### 目标模型 catalog 重读（Phase 1b）

真实 AK_Rosmontis 目标重读：

```text
source=openysm queueMs=0.8 identityMs=1.6 readMs=0.7 decryptMs=6.6
deserializeMs=5814.9 bridgeMs=7.7 publishMs=0.03 totalMs=5832.2 bytes=625049
```

同一轮 default 的懒重读只有 `totalMs=89.5`，其中 `deserializeMs=61.2`。目标首绘超时的主要成本是
**YSMBinaryDeserializer 反序列化**，不是磁盘读取、解密或 SHA-256 身份读取。下一轮应拆
native decode、几何、动画、贴图和 footer 的反序列化阶段，并优先考虑延迟动画解析/首次展示只准备几何。

### 二进制反序列化（Phase 1b）

目标 AK_Rosmontis 的 native 解码 profile：

```text
native=yes totalMs=3622.1 nativeMs=3622.0
nativeDecodeMs=40.7 nativeProjectMs=1.5 nativeValidateMs=3579.7
bytes=1524227
```

native decode 与投影很快，`nativeValidate` 占 98.8%；其中 `validateImages` 对目标贴图走
ImageIO 严格解码（PNG probe 返回 0 时的 fallback），与后续纹理上传重复解码。

Phase 1c 尝试：probe 走不到 fast path 时先用 `NativeImages.decodePng` 做严格像素校验，只有 native
不可用才回落 ImageIO。真实客户端目标 `deserializeMs` 从 **3622.1 ms 降到 2845.5 ms**，首绘从
`sinceSync=6751 ms` 降到 **4691 ms**，目标在 485 帧内 draw（不再 TIMEOUT）；`nativeValidate` 仍约
2.85s，说明 native 全像素解码仍是主要成本。

进一步的 Rust probe：目标 PNG 带辅助 chunk，当前 `probe_png` 只接受 IHDR+IDAT+IEND，所以仍回落
全像素解码。已扩展为允许 CRC 校验的辅助 chunk（拒绝 APNG/未知 critical chunk），经云端 CI 重建六平台
native 库并合并。真实 AK 复跑仍显示 `nativeValidateMs` 约 2.5–3.0s，目标首绘约 4.7s；说明目标贴图
仍不满足 probe 快路径，或校验时间里还包含音频探测。拆分后实测目标：

```text
nativeValidateMs=2234.0  nativeImageMs=2234.0  nativeAudioMs=0.005
nativeValidateMs=2877.4  nativeImageMs=2877.4  nativeAudioMs=0.002
```

音频探测可忽略，瓶颈确定在 `validateImages`。下一步要确认目标贴图的编码/chunk 形态（palette/APNG/JPEG
等）是否根本不走 PNG probe；若是，改为延迟完整像素校验到纹理构建，或按实际格式选择 native 快路径。
不能把这次 Rust 变更误报为首绘收益。

### 目标贴图格式与 WebP 归一化（Phase 1c）

离线解密目标缓存并读取图片头后确认：AK_Rosmontis 的 4 张图片是 **3 张 WebP（VP8L lossless）+ 1 张 AVIF**，
没有 PNG：

| 资源 | 格式 | 尺寸 | 压缩字节 |
| --- | --- | ---: | ---: |
| `main:default` | WebP lossless | 4096×4096 | 186,980 |
| `main:default#sub2` | WebP lossless | 4096×4096 | 34,678 |
| `projectile:arrow:base_texture_0` | WebP lossless | 1024×1024 | 24,524 |
| `avatar:平行Rosmontis` | AVIF | 128×128 | 1,348 |

因此扩展 `probe_png` 对目标零收益；瓶颈是 `validateImages` 在 admission 阶段把每张 WebP 解码成
`BufferedImage`、`getRGB` 成 `int[]`、再重新编码 PNG。原实现 `nativeImageMs` 2502–3912 ms。

两项不改变像素/校验语义的优化：

1. `TYPE_4BYTE_ABGR`（WebP lossless 解码器的输出类型）直接从 raster 读 A,B,G,R 转 ARGB，替代逐像素
   `BufferedImage.getRGB`；其他类型仍走原路径。
2. 瞬时归一化 PNG 使用 native encoder 的最快无损档（level 2），RGBA→PNG 桥接仍保持 level 6，因为后者
   可能写入序列化载荷。

真实客户端复测（同一 AK_Rosmontis、`YSMU_PERF_IMAGE_PROBE=1`）：

```text
nativeImageMs=1890.6  (main 1292.7, sub 400.6, arrow 89.8, avatar 106.9)
nativeImageMs=1676.9  (main 1137.1, sub 443.6, arrow 82.0, avatar 13.6)
nativeImageMs=1706.8  (main 1205.5, sub 404.7, arrow 84.8, avatar 11.2)
load outcome=TARGET_DRAWN framesSeen=397 sinceSyncMs=3578
selectionToRequestMs=1760.7
```

对比 Phase 1b 的 `nativeImageMs=2502–3912`、`sinceSync≈5293ms`、`framesSeen=494`：图片校验下降约
**0.8–2.2s**，目标首绘提前约 **1.7s**。`converted=2138223/1397786/210704` 确认 level 2 生效；像素一致性由
`ImageDecodeReuseCheck` 的 ABGR parity 断言覆盖。

对照实验（只把瞬时 PNG 等级改回 6，保留 ABGR 快路径）：

```text
level 6: nativeImageMs=1778.5 / 2150.6 / 2283.3  sinceSync=4176  post p99=2.84
level 2: nativeImageMs=1676.9 / 1890.6 / 1706.8  sinceSync=3578  post p99=7.45
level 2 复跑: nativeImageMs=1502.0 / 2111.5 / 1935.3  sinceSync=3781  post p99=2.96
```

两次 level 2 复跑的 loader 阶段分别是 1707 ms 和 1935 ms，比 level 6 的 2283 ms 低约 **0.35–0.58s**；
`sinceSync` 也从 4176 ms 降到 3578/3781 ms。第一次 level 2 的 post p99=7.45 ms 是单次离群值，复跑为
2.96 ms，与 level 6 的 2.84 ms 同量级；保留 level 2。ABGR 快路径本身（level 6 对照）已把 loader 阶段从
2502–3912 ms 降到 2283 ms，说明两项优化都有效。

### 扫描基准归因修正

`ScanBenchmark` 的冷跑 `openYsmIndex=3.0–3.6s` 实际是首次初始化 `ysmu` 类时 Log4j2 扫描 classpath，
不是索引文件 I/O；真实专服在 mod 构造阶段已经完成。基准现在先显式初始化 `ysmu` 并单独输出
`SCAN_PREINIT classInitMs`，避免把这段成本记到 `openYsmIndex`。同一 90 源语料、清空 `cache/server`
后的实测：

```text
SCAN_PREINIT classInitMs=3126
openYsmIndex coldMs=22 hotMs=0
builtinExtract coldMs=3036 hotMs=3
processing coldMs=3020 hotMs=224
SCAN_BENCH coldMs=7625 hotMs=1024 models=90
```

`openYsmIndex` 从 3546 ms 降到 22 ms；原先的 3.1s 被归到 `classInitMs`。这组冷跑同时支付了
`builtinExtract=3036 ms`（清空了整个 `cache/server`），所以不能和 Phase 0 的 8178 ms 直接比较。

### 热启动固定成本

Phase 0 已确认热启动 `processing` 约 239 ms；固定成本主要在 discovery（约 560 ms）、builtinVerify（约 269 ms）
和初始化。文本缓存的负结果说明下一步应优先拆 discovery/verify，而不是继续做文本 I/O 缓存。

## Phase 2：WebP 解码、原生归一化、扫描快照

### Java WebP lossless 直接 raster 写入

VP8L 解码器最终画进 `TYPE_4BYTE_ABGR` 的 `DataBufferByte`。`WDecoder` 原来对每个 literal、color-cache 和
backward reference 调一次 `raster.setDataElements`/`getDataElements`；新增 `PixelRasterAccess` 在布局完全匹配时
直接读写 A,B,G,R 字节，其他布局（palette/predictor 子图、匿名 DataBuffer、translated raster）继续走原路径。

离线合成 4096×4096：

```text
sparse transparent: 1206.3 -> 827.4 ms (-31%)
sparse transparent:  980.6 -> 624.9 ms (-36%)
flat:                143.2-160.8 -> 75.4-80.7 ms (-48%~-53%)
```

真实客户端 Java-only 复测 `nativeImageMs=1428.8/1826.9/1883.7`、`sinceSync=3843 ms`、429 帧。它与 Phase 1c 的
1502–2111 ms 有重叠，单次客户端轮次不足以证明端到端收益；这条保留为原生不可用时的回退优化，不作为首绘主要
收益。

### 原生 WebP→PNG

`rust/ysmu_native` 新增 `image-webp 0.2.5`（纯 Rust，MIT/Apache，只增加 3 个 lock 包）和
`encodeWebpAsPng`：VP8L lossless 解码后直接交给现有 `png` 编码器，不经过 `BufferedImage`/`getRGB`。
lossy、动画、超尺寸、截断/乱码全部返回 `null`，继续走 Java。

真实 AK_Rosmontis：

```text
nativeImageMs=270.5  (main 127.0, sub 53.1, arrow 11.2; first AVIF avatar 107.8)
sinceSyncMs=2826  framesSeen=120
post p99=4.2932  max=9.3275  peakHeapMb=1038  gcCount=0
```

对比 Java 快路径的 1883.7 ms / `sinceSync=3843`，loader 图片校验下降约 **1.6s**，首绘提前约 **1.0s**。
`ParityWebp` 用 2 个 VP8L 夹具在 level 0/2/6/9 逐像素对比 Java/原生，并确认 3 个内置 lossy WebP 全部被拒绝；
本地真实目标缓存的 2 张 4096² WebP 也逐像素一致。`ImageDecodeReuseCheck` 在原生 DLL 存在时断言
`decodeCalls=0`/`pngEncodeCalls=0`，旧 DLL 缺符号时静默回退。

### 扫描快照与几何单解析

`ScanTree` 增加规范化路径索引，四个格式扫描器优先用捕获属性；`BuiltinModelIndex` 的发现、每模型文件列表和
stat 签名共用一次 BUILT 快照；符号链接节点回退 `Files.isRegularFile`，ZIP 暂存目录仍走 `FileUtils.listFiles`。
`FolderFormat` 先看 `.png` 文件名，再打开 main/arm。

同一 90 源语料、清空 `cache/server`：

```text
baseline c9a81a7: cold 7625  (builtinExtract 3036, processing 3020, discovery 860, builtinVerify 513)
                  hot  1024  (processing 224, discovery 528, builtinVerify 232)
phase 2:          cold 6212  (builtinExtract 2837, processing 2427, discovery 358, builtinVerify 446)
                  hot   655  (processing 211, discovery 240, builtinVerify 165)
```

热跑总耗时约 **-36%**，discovery **-55%**、builtinVerify **-29%**。冷跑扣除 `builtinExtract` 后约
4589→3375 ms；`processing` 从 3020 降到 2427 ms。只保留快照优化再测，hot=680、cold scan-only≈3394，
说明几何单解析的独立端到端贡献约 20–25 ms（phase 内 processing 约 -246 ms），其余收益来自扫描快照。

`YSMFolderDeserializer.parseGeometry` 删除了丢弃结果的 Jackson 全量绑定，改为一次 Gson 树 + 严格结构校验。
132 个真实几何 JSON 的旧/新接受集对比为 `oldFail=0 newFail=0 mismatches=0`。已知窄差异：Gson 树对重复键保留
最后一个，旧 Jackson 流式绑定会先校验第一个值；重复键且第一个值类型错误时新路径会接受。上传路径
`ModelFileValidator` 仍跑完整 Jackson 校验；`GeometryParseCheck pass=192`。

最终验证在 21 项上全部通过；本机 Windows 环境偶发 JavaExec 进程以 exit -1 终止且无断言输出（同一任务重跑
即通过），因此最后几项采用分批/重试执行。`assemble`、`nativeParity --modules=webp` 和六平台 native PR 构建均
通过。

## Phase 3：build/upload 拆账、level A/B 与冷 processing JFR

### E1：客户端 build 子阶段

`ClientModelManager.buildModel` 增加默认关闭的 `YSMU_PERF_BUILD_STAGES=1` / `-Dysmu.perf.buildStages=true`
计时。AK_Rosmontis 实测：

```text
level 2 + E2 #1: geo=7.1 decode=259.0 pbr=188.4 total=455.4  sinceSync=2463
level 2 + E2 #2: geo=4.0 decode=132.3 pbr=146.8 total=283.1  sinceSync=2179
level 6:         geo=6.8 decode=142.8 pbr=123.7 total=273.4  sinceSync=2542
```

几何只有 4–7ms，build 主要花在 **PNG 解码** 和 **PBR 组件解码**，不是几何。PBR `#sub2` 是 4096² specular；
本轮 `shaderPack=` 为空、`gpuKb≈68MB`，说明它被预解码但没有上传/消费。

### PBR 消费门控

`AngelicaPbrCompat` 现在通过 `net.irisshaders.iris.api.v0.IrisApi#isShaderPackInUse()` 区分“host 存在”和“shader
pack 正在消费 PBR”；旧 Angelica 没有该 API 或调用失败时保持 eager（安全回退）。无 shader pack 时 build 不再
预解码 PBR，`componentData` 仍保留，`preparePbr` 可在之后启用 shader 时按需解码。

真实 AK（无 shader pack）：

```text
before: pbrMs=146.8-188.4  buildMs=283-455  sinceSync=2179-2463
after:  pbrMs=0.0           buildMs=135.8   sinceSync=1840 (68 frames, EXIT=0)
gpuKb=70218 (base unchanged; PBR not uploaded)
```

`TextureUploadBatchCheck pass=152`，覆盖 host/shader 四行门控表和 componentData 路由。有 shader pack 的客户端未在
本机实机复测，代码路径保持原 eager 行为；运行时中途开 shader 会走一次 lazy `preparePbr`。

### E2：NativeFaces ARGB 快路径

`NativeFaces.Pixels` 对 sRGB `TYPE_INT_ARGB` + 单 bank `DataBufferInt` offset 0 直接复用 backing `int[]`，
其他布局继续 `getRGB`。4096² 每张少一次 64MiB Java `int[]` 分配/拷贝；`TextureUploadBatchCheck` 从 99 增到
**138** 项，像素与透明度分类结果一致。两次 E2 运行的 `uploadTotalMs=79–97ms`、`uploadMaxMs=41–55ms`，
此前无 E2 的 native 轮次 `uploadMs=355ms`；`uploadMs` 本身还含 tick 等待，不能把 355→143 全归给 E2。

### level 2 vs 6

```text
level 2: nativeImageMs=270.5  build=283–455  sinceSync=2179 / 2463
level 6: nativeImageMs=610.0  build=273      sinceSync=2542
```

level 6 让 build 解码/PBR 少约 10–180ms，但 native 编码 admission 多约 340ms，端到端反而慢约 80–360ms。
**保留 level 2**；PNG 等级不是 build 解码的主要杠杆。

### 冷 processing JFR

`tmp/round3-scan.jfr`（cold 窗口 260 个 Java 样本，20ms 周期）：

- Gson/JSON **41.5%**（其中动画 68 个样本、几何 16+11+8、`Streams.parse` 47）；
- 缓存写入/加密 **21.9%**（OpenYSM writer 47、legacy 7；另有 20 个 native Deflater 样本）；
- 图片 **15.0%**（AVIF 23 个样本/8.8%，JPEG 10、WebP 7）；
- SHA/MD5 7.3%、几何烘焙 3.8%、目录 IO 1.5%；
- writer 分配 561.6MB/27.5%，cold 49 次 GC/238.8ms 停顿；
- hot 的 10 个样本全部落在 `ModelIndexCache`（6 SHA-256 + 2 CityHash 验签），没有 JSON/图片/缓存写入。

JFR 有采样和录制开销，cold 绝对值不能与无 JFR 的 2427ms 直接比较；它只用于排序。下一刀按 ROI 选
**OpenYSM 缓存 writer 从 worker 尾部剥离**（W1a），Gson 动画流式化留到下一轮；5a 每文件摘要缓存只改善
同 JVM hot，不改善进程重启后的第一次冷启动。

### W1a 负结果（已回退）

按 JFR 建议实现了 OpenYSM 单线程 writer（有界队列 2、失败回退 legacy、发布前 drain），
`COLD_BAKE_RESULT pass=19`、`CATALOG_SCAN_RESULT pass=32`、`RELOAD_MODES_RESULT pass=45`，功能正确。
但 3 轮同一 90 源扫描没有收益：

```text
cold processing: 2313 / 2477 / 2508 ms   (基线约 2427)
hot processing:   236 /  257 /  253 ms   (基线约 211)
writerQueued=24, writerMaxQueue=2, writerJoinMs=34ms, writerFailures=0
```

writer 没有成为冷 processing 的关键路径，拆分反而引入额外登记/同步开销；按“无收益必须回退”，
W1a 的 server/cache 改动已全部回退，只保留 PBR 门控、E1/E2 和之前的 Phase 2 优化。

## Phase 4：5a、动画时间戳、AVIF 与本地注册拆账

### 5a 每文件摘要缓存（未合入）

实现了进程内 `path+size+mtime → SHA-256` 缓存，并把源树指纹改成“配方标签 + 相对路径 + 文件摘要”。
hot 预期能省掉约 59.7MB 源整读，但代价是同 size + 同 mtime 的改写不再被内容摘要发现——`ReloadModesCheck`
原本专门覆盖的“等长改写 + 恢复 mtime 仍能检测”语义被改成“文档化不检测”。这违反前一轮“缓存失效靠内容
摘要”的保证，而 hot 收益只有约 30–80ms 量级，因此**未合入**；`INDEX_VERSION` 也未改动。

### 动画时间戳预解析（无 wall 收益，已回退）

把 `parseChannelToKeyframes` 的时间键改为入口解析一次、排序只比较 float。夹具证明解析次数从 400 键的
**6288 次降到 400 次**，`ANIMATION_KEYFRAME_RESULT pass=2592`，但 90 源冷扫描没有 wall 收益：

```text
animation: cold processing 2654 / 2561 / 2613 ms, hot 261 / 247 / 250 ms
baseline:  cold processing 2661 / 2568 / 2636 ms, hot 254 / 249 / 254 ms
```

processing 是 3 worker 墙钟，减少的 CPU 被并行/分配/GC 吞掉。按“无实测收益必须回退”，动画改动已全部回退。

### AVIF（暂缓）

冷 JFR 的 AVIF 8.8% 全部是**作者头像**（内置 17 张，约 460ms CPU、wall 约 0.1s），不是模型贴图，也不在
目标首绘链路；原生 AVIF 需要 dav1d/六平台 C 依赖，收益只有 0.1s 量级，暂不做。扫描内按 MD5 复用重复头像
PNG 也只能省约 0.03–0.05s wall，优先级低于 Gson。

### 本地注册与选择拆账

默认关闭的 `YSMU_PERF_REGISTRATION=1` / `-Dysmu.perf.registration=true` 现在输出每模型阶段、汇总、
SyncModelInfo apply、prepareModelSync 和选择采样。真实客户端一轮：

```text
local registration: models=25 totalMs=2600
  sidecarMs=1115  decryptMs=181  verifyMs=63  bridgeMs=30  deserializeMs=0.026  modelMaxMs=360

selection: syncToSelectionMs=1122
  nettyToTaskMs=0.009  entityWaitMs=0  applyMs=0.1  retries=0
  tick sample avg=0.012ms max=0.75ms

current target: sinceSync=1957ms build=213.6ms upload=80.8ms uploadToDraw=83.3ms frames=69
```

结论：本地注册的 2.6s 中，已计时的最大项是 **sidecar 写 1115ms**；selection 的 1.1s **不**在包到达/
实体查找/apply/tick 采样里（这些合计 <1ms），需要继续在服务端发送/客户端 tick 边界加时间戳。两者都不在
目标首绘窗口；首绘当前仍约 1.96s。

## Phase 5：sidecar 复用、selection 边界与 cold 负结果

### sidecar 未变不重写（已合入）

`CatalogSidecar.write` 先检查已有密文：文件存在、末尾 CityHash 匹配、前 128 字节用同一 key 解密出的
`version` 等于当前 `VERSION`，就直接复用，不重新序列化/加密/原子写。版本/内容 hash/损坏/缺失仍走原写入；
`VERSION` 的注释明确“改字段必须 bump”。

真实客户端（25 个本地模型，侧车已存在）：

```text
before: sidecarMs=1115  local registration totalMs=2600
after:  sidecarMs= 110  sidecarWrites=0 sidecarReuses=25
        local registration totalMs=1920  modelAvgMs=76.5  modelMaxMs=261
```

`CATALOG_SIDECAR_RESULT pass=45`，覆盖首次写、复用、版本升级、等长损坏、缺失、新 hash；`CATALOG_LIFECYCLE`/
`LEGACY_CATALOG_RELOAD`/`SAME_HASH_HOT_RECONNECT` 全绿。进服前的固定成本下降约 **0.68s**，不影响目标首绘窗口。

### selection 边界（只加计时）

服务端在 `SyncModelInfo.toBytes` 入队时记录，客户端 netty 收到、tick END 读取选择、apply 结果各自记录；
默认关闭，集成服可算 send→receive，专用服只输出两侧时间戳。真实客户端：

```text
target packet enqueue: sinceSyncRequestMs=4466
client received:       sinceSyncCompleteMs=859.7  sendToReceiveMs=46.2
selection:             syncToSelectionMs=1269.2
apply/tick processing: <1ms
```

因此目前能确定的只有：目标包在 sync 完成后约 860ms 才到客户端（`sinceSyncCompleteMs` 与收包同一侧，
时间原点一致）。原文把 1269.2（从 sync 开始计）减去 859.7（从 sync 完成计）得到的约 0.4s 当作 tick 观察
时长，两者基准不同、差值里包含同步自身耗时，**该 0.4s tick 观察结论撤回**；实体查找、apply 与 tick 采样
都还没有被归因。等同一轮、同一实体、同一模型的 `receiveToTickMs` 出来（或把两边统一到同一时间原点做差）
后再判断。该轮诊断行里的 `model_id` 为空是旧代码读根标签导致的，模型名实际在 `ysmu_ModelInfo` 子标签；
现已改为从子标签读取并通过真实包往返夹具断言。`CLIENT_PERF_TIMELINE pass=254`。该修正不影响 1840ms
首周结果。

### cold 缓存分配优化（无 wall 收益，已回退）

尝试减少 `encryptServerCache`/legacy `EncryptTools`/`YSMBinarySerializer` 的整数组副本：writer 分配
1MiB 载荷 **-33.4%**、约 5.9MB legacy 模型 **-47.6%**，逐字节 parity 216+32 项通过。但 11 次 cold scan 的
`processingMs` 仅约 **-1.3%**（波动 ±200ms），未达 -5% wall 门槛；按规则回退，未改协议/缓存格式。

### Gson 动画流式化（暂停，待 owner）

只读 ExecPlan 完成：当前 146 个内置动画共 31MB，单线程热循环树解析约 0.17–0.21s，流式化预计只省
0.05–0.2s；冷 processing 是 3 worker 墙钟，且 `RawYsmModelAdapter.putAnimationFile` 还有第二棵树，收益
很可能落在噪声内，而接受集/重复键/lenient/数字源文本的等价性风险很高。**本轮不写生产流式代码**；若 owner
接受高风险换 0.3s 量级，再按 ExecPlan 分阶段实现。

## Phase 6：PR #29 评审修复

首轮评审发现的三项 P1 和五项 P2 均已修复并加入正式断言；评审包的 `ReviewProbe` 全部转绿，旧 DLL
`LegacyProbe` 也通过：

```text
webp alphaHint=0/1: java=6f010203 converted=6f010203
split IDAT: probe=0 nativeFull=false imageio=false accepted=false
ABGR subimage: fast=null expected red at index 4
mirror True/False/whitespace/null accepted, TRUE rejected
packet: before/after ysmu:probe
sidecar valid-trailer incomplete JSON: recovered=true
selection: trace off timestamp unchanged; A→null→new round→B => B
old DLL: webpDeclined=true pngRoundTrip=true
```

二次评审的 `FollowupProbe` 22/22 通过，首轮探针保持全绿：

```text
mirror " true "/1/-1 bone+cube: baseline=false head=false facesChanged=false syncBytesChanged=false reusedOldCache=true
sidecar textures=null: hit=false writeReused=false healed=true
footer detail=false/true: failuresDelta=1
A→resetConnectionState→null→new round→B: selection=ysmu:pack/b
send trace after reset: sameRecordAfterReset=false
```

- **P1-01 VP8L alpha**：native 不再用 `decoder.has_alpha()` 决定输出色型；hint=0 时在私有副本上强制
  VP8L/VP8X alpha 提示位，解 RGBA，扫描全部 alpha，只有全 255 才压成 RGB8。`IMAGE_DECODE_REUSE` 从 127
  增到 **171**，覆盖 hint 0/1 半透明、全透明但 RGB 非零、部分透明、完全不透明，以及 VP8X 静图。
- **P1-02 PNG probe**：IDAT 状态机 BEFORE/INSIDE/AFTER；`IDAT → tEXt → IDAT` 返回 0，交给完整解码。
- **P2-01 ABGR 子图**：`fastArgb` 拒绝非零 translate/minX/minY、多 bank、非 sRGB、预乘；5×3 子图回归通过。
- **P1-03 Jackson 布尔**：精确匹配 Jackson 2.9 的 trim/`true`/`True`/`false`/`False`/`"null"`/空白/整数规则，
  `"TRUE"` 仍拒绝；`GEOMETRY_PARSE_RESULT` 从 192 增到 **312**。
- **P2-02 sidecar 自愈**：完整 `read` 失败后标记该路径，下一次 `write` 强制重写一次；正常热启动仍前缀复用。
  `CATALOG_SIDECAR_RESULT` 从 45 增到 **52**。
- **P2-03/P2-04/P2-05**：SyncModelInfo 读 `ysmu_ModelInfo` 子标签；选择改为变化驱动并在 null/default 清空；
  binary/native 详细 profile 由诊断开关保护，默认只保留轻量汇总。`CLIENT_PERF_TIMELINE` 254→**264**，
  `CATALOG_LIFECYCLE` 158→**168**。
- **P1-04 几何镜像语义**：实际烘焙恢复基线 Gson `getBool`，Jackson 的布尔接受范围只留在验证门；
  `" true "`、`1`、`-1` 仍被验证门接受，但烘焙为 false，与 `86c8923` 一致。`GeometryParseCheck` 逐 token 对照
  native true/false 的**面签名与同步载荷字节**，证明 16 版缓存可继续复用；`OPEN_YSM_BAKE_VERSION` 保持 16。
  `GEOMETRY_PARSE` 312→**358**。
- **P2-06 侧车结构校验**：读取时要求 `modelId`、`textures`、替换索引、预览、语言、GUI、车轮、作者、声音、脚本
  字段均非 null；合法加密、合法 JSON 但 `"textures":null` 的侧车按未命中处理并强制重写一次，随后恢复复用。
  `CATALOG_SIDECAR` 52→**64**。
- **P2-07/P2-08/P3-01 诊断边界**：三项只影响统计，不改变选模或首绘结论，**1840ms 首绘结论不变**。正式夹具
  `ClientPerfTimelineCheck` 追加：A→`resetConnectionState`→null→新轮→B 的选择归因（trace 开/关都要求 B 的时间
  从 B 到达起算）、Java 回退截断 footer 在 detail 关/开时 `summary` 的 failures/decodes 各 +1，以及连接边界后
  相同 entity/intent 的旧 `SEND_TRACES` 不参与新连接（intent 精确匹配，歧义上报 unavailable）。旧 DLL 的
  `UnsatisfiedLinkError → webpUnavailable → PNG 仍可用` 由 `NativeWebpFallbackCheck`（经
  `catalogLifecycleCheck` 进入）固化；它只替换 JNI 符号调用边界，生产 catch/latch/module 状态路径不变，真正
  加载旧 DLL 的发布检查仍是 `nativeParity`/`nativeModelLibrary`。`CLIENT_PERF_TIMELINE` 264→**284**，
  `CATALOG_LIFECYCLE` 168→**177**。

修复后真实客户端：`sinceSync=1880ms`、`nativeImageMs≈250ms`、`build=130.5ms`、`upload=158.8ms`、
`framesSeen=70`、`EXIT=0`；本地注册 `1653ms`、`sidecarMs=244ms`、`sidecarReuses=25`。本机重编 DLL 与合并后的
六平台 canonical #35 均通过完整 21 项、`nativeParity png,webp`（6 PASS）和 `assemble`；`ReviewProbe` 在
canonical DLL 上也全部转绿。`AGENTS.md` 增加“可选、仅新增、独立回退的 JNI 入口可保持 ABI”的例外，并要求
旧 DLL 兼容性测试；既有签名/布局变化仍必须 bump。

二次收尾后同机复跑三次（同轮、同实体、同模型）：`sinceSync=2152/2811/1812ms`，最好 **1812ms**，不高于首轮
修复后的 1840–1880ms。差异集中在 `upload`（66–844ms）与 `selectionToRequest`（251–588ms）；同一份代码连续
两跑的 upload 即可相差 4.6 倍，本轮又未改渲染/上传路径，故按环境抖动处理，不据此判定回退。三次均
`sidecarWrites=0`、`sidecarReuses=25`，P2-06 的结构校验没有打断热启动复用。

## Phase 7：Round 2 完成基线（冷下载全量模型）

本节作为 Round 3 的对照基线。代码基线为 `e90128e`（评审修复后的 PR #29 head），记录已并入
`perf-optimize`（PR #29 merge commit `6bdb330`）；不另建 round2 基线分支/标签。场景：客户端没有任何模型缓存，连接 dedicated server
下载并注册全部 25 个模型；服务器固定为当前版本且缓存已热，只替换客户端版本，因此这里测的是客户端
下载/解析/注册链路，不包含服务端扫描/烘焙。客户端从 packet03 模型索引到达开始计时，到 25 个模型全部下载、
解密/转码、解析/桥接、注册完成（`[YSMU-BENCH] sync end`）。各版本客户端落地缓存均为 **21.41 MiB**；
同机 loopback、Zulu 21、3 GB 堆、创造模式/和平；每次运行前清空 `cache/client` 与 `cache/server`。

| 客户端版本 | 全量同步中位（范围） | 最慢模型 | 吞吐 | 峰值堆 |
| --- | ---: | ---: | ---: | ---: |
| 优化前 `16c0953` | **6.07 s**（5.86–6.28） | 5.94 s | 3.53 MiB/s | 无计数器 |
| Round 1 `86c8923` | **3.50 s**（3.44–3.88） | 3.37 s | 6.11 MiB/s | 1.87 GB |
| PR 首版 `3fe0565` | **3.44 s**（3.32–3.62） | 3.34 s | 6.23 MiB/s | 1.40 GB |
| 当前 `e90128e` | **3.18 s**（2.77–3.24） | 2.98 s | 6.74 MiB/s | 1.20 GB |

| 对比 | 全量同步 | 最慢模型 | 吞吐 |
| --- | ---: | ---: | ---: |
| 当前 vs 优化前 | **-47.7%（1.91×）** | -49.8% | +91% |
| 当前 vs Round 1 | **-9.4%（1.10×）** | -11.6% | +10% |
| 当前 vs PR 首版 | **-7.6%（1.08×）** | -10.7% | +8% |
| Round 1 vs 优化前 | -42.3% | -43.2% | +73% |
| PR 首版 vs Round 1 | -1.9% | -1.1% | +2% |

选中模型可用（选择包在同步索引前到达的轮次）：`16c0953` 约 5.94 s、`86c8923` 约 2.76 s、
`3fe0565` 约 0.48 s、当前约 0.50 s；首个模型各版本都在 0.2 s 左右。选中模型时间受选择包与同步索引的先后
影响，首次进服在 GUI 里选择模型时不适用，**Round 3 及以后以“全量同步”为主指标**。

口径与限制：

- 服务器固定为当前版本，客户端版本互换；服务端扫描/烘焙差异不在本表内。
- `16c0953` 客户端只补了“自动连接 dedicated server”的调试代码（`ModelDebugCapture`，不改同步路径）和与
  其他版本相同的 `[YSMU-BENCH]` 临时日志；FML 版本号统一固定为服务器版本以通过握手。
- 峰值堆取自同步完成后的 600 帧窗口，不是完整分配剖析；`16c0953` 没有该计数器。
- 每版 2–4 次；表中用中位数与范围表达。`3fe0565` 到当前 0.26 s 的差距与运行间波动同量级，评审修复本身
  不包含新的性能优化，按“两者基本同档，当前不劣于首版”记录。
- 剩余慢尾是 2–3 个 `wine_fox` 大模型（约 3 s），不是目标 WebP；本 PR 不再扩大优化范围。
- Windows DLL 由同源 native 依赖 PR 重建替换（`#36` merge `1f815a2`，随后 `#37` merge `906df43`；
  Linux/macOS 未变）；以最终 DLL 重跑完整 21 项、`nativeParity png,webp`（6 PASS）和 `assemble`，全部通过。


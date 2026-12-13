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

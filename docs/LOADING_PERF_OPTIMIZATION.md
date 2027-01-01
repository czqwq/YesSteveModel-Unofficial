# 2026-12-13 加载性能第一轮：评审 00–16 实施记录

基线：`perf-optimize` / `6e4b158`（Windows x64、Zulu 21）。
本轮目标：减少 init 阶段模型贴图解析的重复工作，减少进服缓存模型的重复读取/转码，
并让当前玩家模型更早进入加载队列。

所有改动都保留原 Java 回退路径；任何缓存命中失败、指纹失败、图片无法解码时仍走旧路径。
本轮没有改线协议版本；新增客户端加密目录侧车（缺失/损坏时回退完整解析），没有接真实支付或公网。

## 已实施项

| 评审项 | 本轮状态 | 代码位置 | 行为 |
| --- | --- | --- | --- |
| 00 分段计时 | 部分完成 | `model/format/LoadingPerf.java`、`ModelIndexCache`、`LocalModelLoader`、`OpenYsmModelSyncClient` | 记录源文件整读数/字节、短头读、索引命中/未命中；reload 收尾输出 `[YSMU-PERF] reload ...`，本地注册输出 `cacheHits/serverReads/elapsedMs`，同步完成日志保留 loaded/downloaded/cacheHits |
| 01 同内容多 ID | 已完成（客户端合并） | `OpenYsmModelSyncClient.handlePacket03`、`ServerModelContext.aliases`、`parseAndQueueModel`、`finishModelGroup` | 同一 `(hash1,hash2)` 只缓存/下载一份；每个逻辑 ID 都有独立完成计数，不再出现先出现的 ID 永远 pending、许可不归还 |
| 02 旧轮归还许可不唤醒新轮 | 已完成 | `OpenYsmModelSyncClient` 的下载任务 finally | 归还 `DOWNLOAD_PARSE_SLOTS` 后推进 `currentProgress`，而不是已失效的旧 `progress` |
| 03 声音开关未进入缓存身份 | 已完成 | `ModelCacheWriter.hashSourceFor` | `sound=true/false` 进入 OpenYSM 缓存哈希；切换 `ACCEPT_SOUND_FX` 后不会复用旧载荷 |
| 04 现代 .ysm 重复整读 | 已完成 | `OpenYsmFormat` 短头分流、`YsmFormat` legacy 跳过、`MxcContainer.matchesPrefix` | 热启动有有效索引的现代 `.ysm`：1 次短头 + 1 次完整源读（指纹）；legacy 扫描器不再为它算指纹/解包 |
| 05 索引锁覆盖整读 | 已完成 + 量化 | `ModelIndexCache.hit/record/fingerprint`、`IndexLockScalingCheck` | 源指纹和缓存文件校验移出对象锁；锁内只查表、合并 `recorded` 与命中计数。400 模型 64 KiB：hit 1/2/4/8 线程 424/199/111/57 ms，record 187/107/58/38 ms，锁等待 0 ms（blockedCount 0–1） |
| 06a 本地缓存复用 | 已完成 | `LocalModelLoader`、`OpenYsmModelSyncClient.tryRegisterLocalModelFromClientCache` | 有效 `cache/client/0` 命中时零服务端缓存读取、零转码、零重写；本地命中路径不加类锁 |
| 06b/06c 转码内存与锁粒度 | 已完成 | `YsmCrypt.transcodeServerDataToClientCacheWithClear`、`OpenYsmModelSyncClient.registerLocalModel` | 转码直接返回清楚载荷，下载/本地重建不再“刚加密又解密”；本地重建路径移出类锁，只保留 generation 发布栅栏 |
| 07 头像/封面按需加载 | 已完成 | `ClientModelMetadataRegistry.ensureAvatar`、`ClientPackRegistry.icon`、`AuthorButton`、`PlayerModelScreen` | 同步/注册阶段只保留压缩字节；打开作者页/模型选择页时才解码上传，失败只尝试一次 |
| 08 重复图片解码/编码 | 已完成 | `ModelImageConverter.validateHistoricalImage(...,convert)`、`convertedPngData`、`RawYsmModelAdapter.rgbaPngFor`、`YSMBinarySerializer` | JPEG/WebP/AVIF 在校验时解码并立即转 PNG，只保留 `convertedPngData`，不保留 `BufferedImage`；合法 PNG 在探测成功/探测为 0 两条路径都逐字节直通且零编码；作者头像/extraAvatars 只校验、不保留像素；二进制 RGBA 主图/子图在序列化器与桥接间共享 PNG。`IMAGE_DECODE_REUSE_RESULT pass=84 fail=0` |
| 09 当前玩家优先 | 已完成（第一层） | `ClientEventHandler.onClientTick` 缓存选择、`OpenYsmModelSyncClient.prioritizeLocalPlayerModel` | packet 03 的缓存候选和下载请求把本地玩家当前模型稳定排到最前；选择未到达时顺序不变；未改服务端目录语义 |
| 11a 透明分类像素复制 | 已完成 | `NativeFaces.samplesTranslucent(long, Pixels)`、`ClientModelManager.samplesTranslucentTexel` | 一张图的多几何透明采样共用一个 `Pixels`，不再每个 native 几何新建 4·w·h 副本 |
| 11b 分批贴图上传 | 已完成 | `ClientModelManager.PENDING_TEXTURE_UPLOADS`、`uploadPendingTextures`、`shouldBatchTextures`、`BuildBudgetLease` | 单纹理同步上传；多纹理模型只有解码像素 ≥8M 才按 tick 预算排队（2 张/4M 像素每 tick），上传完最后一张才标记 ready；小纹理集保持同步。B3b 把构建预算租约延续到发布/分批上传终态，成功、失败、过期、清队列与断线都恰好释放一次。`TEXTURE_UPLOAD_BATCH_RESULT pass=99 fail=0` |
| 10 在途构建内存上限 | 已完成 | `ClientModelManager` 的 `OUTSTANDING_BUILDS`、`IN_FLIGHT_COMPRESSED_BYTES`、`IN_FLIGHT_PIXELS`、`BuildBudgetLease` | 排队 + 构建中的模型数限制 16；压缩字节预算 64 MiB、解码像素预算 512 MiB（PNG 只读 IHDR 估算）；超预算请求下一帧重试，单个超大模型可在队列为空时独占前进。预算不再在 worker 结束即归还，而是随 `BuiltModel` 持有到发布/分批上传终态，失败、过期、清队列与断线均结算且计数不为负 |
| 13 扫描/冷烘焙/启动 | 已完成 | `ModelScanWork.ScanTree`、`ModelCacheWriter` 冷烘焙统计、`ColdBakeCheck`、`StartupAsyncCheck`、`CommonProxy.preInit`、`CommonEventHandler` 登录栅栏 | 每根一次目录 capture；冷 reload 写 legacy/OpenYSM 客户端载荷缓存，热 reload 零重写，源字节变化只重建受影响模型。NativeLoader 在扫描派发前加载；专服 `startDedicatedReload` 立即返回，启动 async 允许源索引恢复（显式 `/ysm reload FULL` 仍关闭），扫描期间登录/入世界先挂起，发布后按当前连接对象重估选择、发授权、补同步；异步 reload 不清理旧缓存以保护 in-flight 传输，下一次同步启动再清理。客户端/集成服仍同步保护 `LocalModelLoader` |
| 14 default 准备/安装分离 | 基本完成 | `ClientModelManager.loadDefaultModel/loadDefaultModelData/installPreparedDefaultModel` | 后台线程只读解析/桥接并缓存内置 default；客户端 tick 重新登记、urgent 构建并发布，失败走原 refuse/回滚路径；资源重载复用解析缓存。动画准备仍可能在 tick 内 inline 回退 |
| 15 次级路径 | 基本完成 | `ClientModelManager.registerAll` 日志、`SyncModelFiles`、`OpenYsmModelSyncServer.PlayerSyncState`、`ClientModelManager.prepareModelSync`、`CACHE_VERIFICATIONS` | 逐模型注册明细降到 debug；legacy 求差改用 HashSet/LinkedHashSet；服务端 chunk 授权查找改为启动时构建的 hash 索引；客户端缓存目录枚举移入后台；已验签缓存按路径/长度/mtime 复用 MD5 结果；当前玩家模型音效在后台预暖。逐模型音效播放记账未改 |
| 16 目录/模型内容分离 | 加密目录侧车 v2（最终范围） | `CatalogSidecar`、`CATALOG_CONTENT`/`CATALOG_RELOADABLE`、legacy 缓存关联、source-scoped `PROJECTIONS` | 注册只建立目录投影，不 park 几何/动画；OpenYSM 与 legacy 加密缓存可重建的模型在同步后丢弃 `CATALOG_CONTENT`，第一次 `ensureGeometry` 才从客户端缓存后台重读并构建运行时几何。侧车 v2 保存完整贴图键表（含 projectile/vehicle 子实体）、子实体 match id、预览/语言/链接、作者、函数与声音名称，用本机稳定 local key 加密；后续同步只读侧车并延迟内容解析。缺少文件关联的来源仍保留载荷 |
| 12 解密/解压临时分配 | 已完成 | `ChaCha20Base.processBlock(byte[],int)`、`XChaCha20.processBytes(...,out,outOffset)`、`YsmCrypt` 原地 MT19937 XOR/区间解密、`YsmZstd.decompressOwned` | 每个 XChaCha20 实例复用 `workingState`/`keystream`，不再每 64 字节分配 clone 和 byte[64]；解密把 XOR/ChaCha 写进调用方独占数组，`decryptYsmFile`/`read` 省掉整段中间副本；公共入口仍保证不修改调用方数组。1 MiB/20 轮直接区间写分配 792 字节，`processBytes` 1,049,384 字节，`decryptYsmFile` 5,274,632 字节 |

### 评审 16 范围裁决（2026-12-13）

Owner 选择：**加密目录侧车作为评审 16 的最终范围**，packet 03 保持现有的
`hash1/hash2/modelId/customSkin/format` 索引，不扩协议、不 bump `NETWORK_PROTOCOL`。

理由：

- 1.7.10 的 S3F custom payload 只有 32 KB；完整目录包含语言表、函数体和声音名称，25 个模型就可能超过上限，
  扩 packet 03 必然要引入分块目录协议、旧客户端兼容和“目录完成/内容完成”重定义。
- 侧车 v2 已覆盖目录消费者需要的全部字段：贴图键表（含子实体）、projectile/vehicle match id、预览、语言、
  链接、GUI 图片、轮盘声明、作者、函数体和声音名称；`CATALOG_SIDECAR_RESULT pass=23 fail=0`。
- 受限模型未获授权时不会出现在 packet 03 中，侧车不会绕过服务端授权；换来源仍清空投影。
- 真实 dedicated server 同会话重连已验证：第二次同步 `downloaded=0`、`cacheHits=25`、
  `catalogSidecars=25`。

影响：不实现协议级“目录完成/内容完成”拆分；客户端目录以侧车/完整解析为准。若以后模型库规模或协议需求
变化，再单独立项分块目录协议。

## 关键实现说明

### 04：热启动只让正确扫描器读源

旧路径对一个小写现代 `.ysm` 的逻辑读取：

1. OpenYSM 扫描器先 `readAllBytes` 识别格式；
2. OpenYSM 源指纹整读；
3. legacy 扫描器为同一文件再算一次源指纹；
4. legacy 解包器再整读一次才发现不是 YSGP。

现在：

1. `OpenYsmFormat` 只读 16 字节短头识别 MXC/OpenYSM；
2. `ModelIndexCache.restoreIfHit` 命中时只由指纹整读一次；
3. `YsmFormat` 在读 legacy 源之前先问 `OpenYsmFormat.isModernBinaryFile`，现代容器直接跳过；
4. 未命中才由解析器再整读一次（冷启动 2 次，热启动 1 次）。

`LoadingPerfCheck` 的夹具断言热启动 `sourceFullReads == 1`、`sourceHeaderReads == 1`，
并单独断言真正以 `YSGP` 开头的 legacy 文件仍会被 legacy 扫描器整读。

### 05：索引锁外做 I/O

`hit` 先算源指纹、再校验缓存文件，最后才在 `synchronized (this)` 内读取 `entries`、更新 `recorded/restored`。
`record` 同样在锁外算指纹。`fingerprints` 改为 `ConcurrentHashMap`，`complete` 只保护完成集合。
这样 3 个工作线程不会因为一个机械盘上的大模型把其他线程的指纹/校验串行化。

### 06a：本地缓存只读命中

`LocalModelLoader` 在读取 `cache/server` 前先调用
`OpenYsmModelSyncClient.tryRegisterLocalModelFromClientCache(info)`：

- 用本地 server key 派生 `clientKey`，按 hash 对计算 `cache/client/0` 文件名；
- `YSMClientCache.readVerifiedFileContent` 做有界读取和 CityHash 签名校验；
- `YsmCrypt.read` 用本地 key 解密；
- 解析/登记走原来的 `parseAndRegisterModel`，仍带 generation 栅栏。

有效命中时 `serverReads` 不增加、不调用 `transcodeServerDataToClientCache`、不写盘。
缓存缺失/损坏/解密失败才回退到旧路径。客户端缓存写入同时改为同目录临时文件 + 原子替换。

### 07：头像/封面延迟上传

`ClientModelMetadataRegistry.acceptStructuredAuthors` 现在只保存 `avatarData`，
`AuthorButton.drawButton` 调 `ensureAvatar`；`ClientPackRegistry.accept` 只登记 pack，
`PlayerModelScreen` 构造文件夹按钮时调 `icon(pack)`。

不打开信息页/模型选择页时，这两类图片零解码、零 GL 上传。首次打开页面会支付一次解码/上传，
这是把启动成本移到实际使用处，不是消除；下一轮需要单独测首次翻页耗时。

### 05：索引锁线程扩展量化

`IndexLockScalingCheck` 准备 400 个 64 KiB 源文件和对应的 legacy 缓存，分别在 1/2/4/8 线程上跑
`ModelIndexCache.hit` 与 `record`，同时用 `ThreadMXBean` 记录 blocked time/count 和线程分配量：

```text
[YSMU-PERF] index lock scaling path=hit threads=1 models=400 wallMs=424 blockedMs=0 blockedCount=0 allocatedBytes=29163320
[YSMU-PERF] index lock scaling path=hit threads=2 models=400 wallMs=199 blockedMs=0 blockedCount=1 allocatedBytes=29182832
[YSMU-PERF] index lock scaling path=hit threads=4 models=400 wallMs=111 blockedMs=0 blockedCount=0 allocatedBytes=29225040
[YSMU-PERF] index lock scaling path=hit threads=8 models=400 wallMs=57 blockedMs=0 blockedCount=1 allocatedBytes=29310032
[YSMU-PERF] index lock scaling path=record threads=1 models=400 wallMs=187 blockedMs=0 blockedCount=0 allocatedBytes=27542288
[YSMU-PERF] index lock scaling path=record threads=2 models=400 wallMs=107 blockedMs=0 blockedCount=0 allocatedBytes=27563536
[YSMU-PERF] index lock scaling path=record threads=4 models=400 wallMs=58 blockedMs=0 blockedCount=0 allocatedBytes=27606000
[YSMU-PERF] index lock scaling path=record threads=8 models=400 wallMs=38 blockedMs=0 blockedCount=0 allocatedBytes=27660656
INDEX_LOCK_SCALING_RESULT pass=8 fail=0
```

`wallMs` 包含源指纹整读和缓存校验，属于并行 I/O；锁等待在 1–8 线程下都是 0 ms，说明
`fingerprint`/缓存校验移出对象锁后，锁内只做表合并，不再随线程数放大。分配量随线程数略增，主要是
每个线程的文件读取缓冲，不随模型数重复持有。

### 08：图片解码/编码复用

- `ModelImageConverter.validateHistoricalImage(..., convert)` 对 JPEG/WebP/AVIF **解码一次并立即转 PNG**，
  返回 `convertedPngData`，不把 `BufferedImage` 留在解析对象上；转换失败则释放像素并保留原有失败结果；
- `NativeModel.validateImages` 把转换结果写到 `RawTexture/SubTexture.convertedPngData`；GUI 背景写到
  `RawImage.convertedPngData`；作者头像/extraAvatars 用 `convert=false` 只校验、不保留像素；
- `RawYsmModelAdapter.getLegacyTextureData` 先判断 PNG 直通，再使用 `convertedPngData`；
- `toLegacyImageData`（GUI 背景）先判断 PNG，再复用 `convertedPngData`；
- 二进制 RGBA 主图和子图由 `rgbaPngFor` 在序列化器、目录信息和桥接之间共享；
- 测试计数只在夹具 opt-in 时递增，生产热路径不做原子写。

`ImageDecodeReuseCheck` 现在新增：

```text
普通 PNG / sRGB PNG、探测不可用时仍逐字节直通、零 PNG 编码
无 native 探测/关闭 image 模块时截断 PNG、尺寸错配仍拒绝且不编码
JPEG 校验一次解码/一次编码，桥接不再解码
作者头像只校验、不编码
RGBA 主图与子图编码一次并复用
反射驱动 NativeModel.validateImages + 真实 YSMBinarySerializer + GUI 背景
```

串行结果：`IMAGE_DECODE_REUSE_RESULT pass=84 fail=0`。native 开/关两种状态都通过；native 实际执行由
`nativeModelCheck` 的 5,345,238 项检查覆盖。

### 09：当前玩家优先

客户端 tick 把本地玩家 `ExtendedModelInfo.getModelId()` 的 path 写入
`OpenYsmModelSyncClient.localPlayerModelPath`，包线程只读这个 volatile 字段，不直接访问
`Minecraft`/EEP。`handlePacket03` 用稳定排序把匹配项排到缓存候选和下载请求最前。
未选中、选择尚未到达或目录里没有该 ID 时，列表顺序与旧路径完全一致。

### 11a：透明采样复用 Pixels

`ClientModelManager.samplesTranslucentTexel(image, List<BuiltGeo>)` 先检查是否存在 native 几何；
存在时只创建一个 `NativeFaces.Pixels`，所有 native 几何共用，Java 几何仍走原采样。
旧路径每个 native 几何都新建并关闭一份纹理副本。

### 11b：多纹理模型按 tick 预算上传

`publishBuiltModelChecked` 仍先发布几何，但纹理分两种路径：

- 单纹理模型：同步上传，保持“这一 tick 就能画”的旧语义；
- 多纹理模型且解码像素 ≥ 8M：把 `BuiltModel` 放进 `PENDING_TEXTURE_UPLOADS`，`tick()` 开头按
  **2 张 / 4M 像素每 tick** 的预算上传；最后一张完成后才 `indexTranslucentTextures` +
  `markGeometryReady`，所以未上传完的模型不会被渲染器绑定到缺失纹理。
- 小纹理集（如内置 6×512²）不排队，避免无收益的首绘延迟。

> 以下 `first correct draw` / `load frames samples` 是 B3a 之前的实机输出，保留作历史对比；新格式见“B3：测量窗口与上传预算”。

临时大纹理夹具 `bigtex`（`05_magical` 复制 + 两张 4096² PNG，仅本地 `run/client`，不入库）：

```text
基线   load frames samples=199 p95Ms=10.9161 p99Ms=33.5768 maxMs=43.7948
       first correct draw bigtex/main sinceSync≈1334 ms
分批   load frames samples=252 p95Ms=9.8286 p99Ms=23.4406 maxMs=34.9287
       first correct draw bigtex/main sinceSync≈1752 ms
       texture upload queued model=ysmu:bigtex textures=8
       texture upload complete model=ysmu:bigtex textures=8
```

结论：加载窗口 p99 从 **33.58 ms** 降到 **23.44 ms**，max 从 **43.79 ms** 降到 **34.93 ms**；
代价是该 130 MiB 纹理集的首次绘制晚约 **0.4 s**。小纹理模型不进入队列，首绘与基线一致
（05_magical 同步后约 0.7 s）。这是“平滑加载帧”而不是“减少总上传量”的取舍，已按阈值限制影响面。

### 12：解密/解压工作区复用

- `ChaCha20Base` 为每个实例复用 16-int `workingState` 和 64-byte `keystream`；`processBlock(byte[],int)`
  直接写调用方数组，不再每个 64 字节块 `state.clone()` + `toByteArray`。
- `XChaCha20.processBytes(in, offset, length, out, outOffset)` 直接写目标区间；
  `processBytesInPlace` 供调用方独占数组使用。
- `YsmCrypt.modifiedChaChaDecrypt` / `modifiedChaChaEncrypt` 直接写结果区间，分段哈希改为对结果区间
  `hash64WithSeed(data, offset, length, seed)`，不再每段分配 `decChunk` 再复制。
- `decrypt`/`read`/`decryptYsmFile` 在私有数组上原地完成 MT19937 XOR；公共 `decompress` 入口仍克隆输入。
- `YsmZstd.decompressOwned` 保留“调用方独占压缩帧”的语义，公共 API 不改入参。

夹具 `DecryptWorkspaceCheck`（`DECRYPT_WORKSPACE_RESULT pass=33 fail=0`）覆盖：

```text
63/64/65、127/128/129、4095/4096/4097、8191/8192/8193 字节
服务端缓存 encryptServerCache -> transcode -> read
native 开/关两种状态
8 线程 × 20 次并发往返
1 MiB / 20 轮分配测量
```

实测：

```text
direct range write allocation = 792 bytes
processBytes allocation = 1,049,384 bytes
decryptYsmFile allocation = 5,274,632 bytes
```

旧路径每 64 字节块都分配 working state 和 keystream；1 MiB/20 轮约 5.5 MiB（评审报告数据）。现在直接
区间写的分配降到 792 字节，`decryptYsmFile` 也从 6,322,960 降到 5,274,632 字节。

### 13：冷烘焙

冷启动时预烘焙的是**服务端发给客户端的模型载荷缓存**，不是客户端的 Java 序列化几何/动画缓存：

- legacy 通道：`EncryptTools.assembleEncryptModels` 生成的容器，文件名就是内容 MD5；
- OpenYSM 通道：`YSMBinarySerializer` 生成的格式 32 载荷，文件名是模型 sha256 + bake version 的哈希对；
- 失效条件：legacy 看内容 MD5，OpenYSM 看哈希对与 `OPEN_YSM_BAKE_VERSION`，索引还看源树指纹；
- 客户端 `BakedGeometryCache` / `BakedAnimationCache` **不预烘焙**：两者默认关闭，实测读回（1–52 ms / 30–79 ms）
  比重新构建（0–7 ms / 6–57 ms）慢，冷启动预烘焙只会把负收益提前。

`ModelCacheWriter` 现在每轮记录 legacy/OpenYSM 的 writes/reuses，`ServerModelManager.publishCatalog` 输出：

```text
[YSMU-PERF] cold bake legacyWrites=2 legacyReuses=0 openYsmWrites=24 openYsmReuses=1 models=27 elapsedMs=6616
[YSMU-PERF] cold bake legacyWrites=0 legacyReuses=0 openYsmWrites=0 openYsmReuses=0 models=27 elapsedMs=874
[YSMU-PERF] cold bake legacyWrites=0 legacyReuses=0 openYsmWrites=1 openYsmReuses=0 models=27 elapsedMs=1134
```

`ColdBakeCheck`（`COLD_BAKE_RESULT pass=7 fail=0`）：

```text
coldMs=10756 writes=26 reuses=1 cacheFiles=28
hotMs=899   writes=0  cacheFiles=28
changedMs=1116 writes=1 cacheFiles=29
```

冷 reload 写出 26 个客户端载荷缓存；热 reload 索引命中、零重写且文件数不变；改动一个源字节后只重新烘焙
受影响的 1 个模型。

### 13：native 预载与专服启动异步化

- `CommonProxy.preInit` 现在先 `NativeLoader.ensureLoaded()`，再派发扫描；`NativeLoader.load` 自己创建
  `config/ysmu/native/...`，不依赖 `reloadPacks`。
- 专服（`Side.SERVER`）调用 `ServerModelManager.startDedicatedReload()`：目录/密码/OpenYSM key 同步准备好，
  普通目录扫描交给已有的后台 reload，`preInit` 立即返回。
- 启动期间登录/入世界/追踪/选模按 `playerNetServerHandler` 连接身份进入 `StartupPendingWork`，不保存玩家实体；
  发布后由 replay 解析当前实例（同连接重生落到新对象，退出/新连接不继承），按“选择 → 入世界 →
  被追踪玩家信息 → NPC/载具 → roaming FULL → 授权 → 同步请求 → 清 dirty”顺序补发。等待期保留运动同步，
  跳过依赖目录的 dirty 广播和选模判定。
- `ModelGrantSync.send` 在启动扫描期间直接返回，避免用空目录发布空受限/授权集合；发布后 replay 再发送。
- 专服启动 async 使用 `Mode.FULL + allowIndexRestore=true`；显式 `/ysm reload FULL` 仍关闭源索引恢复。
  异步 reload 不删除旧缓存文件，避免清掉仍在传输的旧缓存；同步启动仍按原路径清理。
- 客户端/集成服仍走同步 `reloadPacks()`，因为 `LocalModelLoader` 在客户端 init 就要读本机目录。

`StartupAsyncCheck` 串行结果：`STARTUP_ASYNC_RESULT pass=94 fail=0`。两道栅栏（扫描前、发布前）验证登录任务
等待；新增夹具验证连接身份、同连接重生解析、退出/重连隔离、追踪/选模去重、replay 顺序和单连接失败隔离；
Round3-followup 又把 replay 改为全局阶段：全部连接先完成 quiet 选择/授权/入世界整理，再统一发自身状态、
被追踪玩家状态、NPC/载具/roaming、授权/同步，最后清 dirty。外部 `ReplayProbe` 输出
`peerSelectionAppliedAtTracking=[true, true]`；两个互相追踪的玩家不会在对方选择裁决前收到旧状态。
第二轮专服启动验证源索引恢复（`reused > 0`、零重写）；改一个来源只重建受影响模型。
真实“扫描期间登录”窗口仍需隔离专服 + 稳定 jar 记录扫描开始、登录、发布、重审、补同步和完成。

真实 `runClient25` 也确认了顺序：

```text
[21:08:30] [YSMU-NATIVE] loaded windows-x86_64 ysmu_native.dll (abi 3)
[21:08:32] [YSMU-SCAN] tree root=...\config\ysmu\custom ...
[21:08:38] [YSMU-SCAN] sources=27 workers=6 reused=0 elapsedMs=5856
[21:08:40] [YSMU-PERF] client init complete elapsedMs=29051
[21:08:57] [YSMU-PERF] first correct draw model=ysmu:default/main ...
[21:09:03] [YSMU-PERF] first correct draw model=AK_Rosmontis/main ... gpuKb=69989
[21:09:03] [YSMU-PERF] load frames samples=600 p95Ms=7.6091 p99Ms=12.9826 maxMs=60.9094
[YSMU-DEBUG][SUMMARY] cameraShots=7 headPass=4 headFail=0
```

## 验证证据

### 自动检查

命令（Git Bash，本机代理 127.0.0.1:12000 仅用于 Gradle 拉取 manifest）：

```bash
GRADLE_OPTS="-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=12000 \
  -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=12000" \
  ./gradlew.bat compileJava loadingPerfCheck reloadModesCheck catalogScanCheck \
  reloadConnectionCheck performanceCheck portReviewCheck --console=plain --no-daemon
```

结果：

| 任务 | 结果 |
| --- | --- |
| `compileJava` | BUILD SUCCESSFUL |
| `loadingPerfCheck` | `LOADING_PERF_RESULT pass=27 fail=0` |
| `clientPerfTimelineCheck` | `CLIENT_PERF_TIMELINE_RESULT pass=168 fail=0` |
| `defaultModelLoadCheck` | `DEFAULT_MODEL_LOAD_RESULT pass=11 fail=0` |
| `projectionCacheCheck` | `PROJECTION_CACHE_RESULT pass=9 fail=0` |
| `catalogSidecarCheck` | `CATALOG_SIDECAR_RESULT pass=23 fail=0` |
| `textureUploadBatchCheck` | `TEXTURE_UPLOAD_BATCH_RESULT pass=99 fail=0` |
| `decryptWorkspaceCheck` | `DECRYPT_WORKSPACE_RESULT pass=33 fail=0` |
| `indexLockScalingCheck` | `INDEX_LOCK_SCALING_RESULT pass=8 fail=0` |
| `coldBakeCheck` | `COLD_BAKE_RESULT pass=7 fail=0` |
| `startupAsyncCheck` | `STARTUP_ASYNC_RESULT pass=94 fail=0` |
| `imageDecodeReuseCheck` | `IMAGE_DECODE_REUSE_RESULT pass=84 fail=0` |
| `catalogProjectionCheck` | `CATALOG_PROJECTION_RESULT pass=9 fail=0` |
| `reloadModesCheck` | `RELOAD_MODES_RESULT pass=42 fail=0 models=28` |
| `catalogScanCheck` | `CATALOG_SCAN_RESULT pass=11 fail=0 models=26 ownerTurns=176–250` |
| `reloadConnectionCheck` | `ASYNC_RELOAD_RESULT pass=23 fail=0` |
| `sameHashHotReconnectCheck` | `SAME_HASH_HOT_RECONNECT_RESULT pass=199 fail=0` |
| `catalogLifecycleCheck` | `CATALOG_LIFECYCLE_RESULT pass=87 fail=0` |
| `performanceCheck` | `PERFORMANCE_RESULT pass=1119 fail=0 corpus=154`，动画检查 48972 项通过 |
| `portReviewCheck` | `PORT_REVIEW_RESULT pass=58 fail=0` |

> Round 2 的扫描快照新增了 `CatalogScanCheck` 来源/断言与 `LoadingPerfCheck` 快照断言，当前分别为
> `CATALOG_SCAN_RESULT pass=27 models=28` 和 `LOADING_PERF_RESULT pass=43`；`IMAGE_DECODE_REUSE_RESULT` 在包含
> WebP 夹具与原生 DLL 时为 `pass=127`。上表保留 Round 1 的原始数字用于对照。

Round3 外部探针（评审包，不在仓库内）：`ReviewProbe failedExpectations=0`（same-round success/null/throw、失败后重读、上传中断线、超大准入 6/6），`FormatProbe failures=0`（PNG/JPEG/WebP/AVIF × native 开关 8/8）。

Round3-followup 外部探针：`old_success`/`old_failure` 的旧构建上传次数为 0 且不写 READY/FAILED，
等长同 mtime 重写 `replacementPresent=true`，`ReplayProbe peerSelectionAppliedAtTracking=[true, true]`，
`failedExpectations=0`。

`loadingPerfCheck` 输出（节选）：

```text
PASS 03 sound policy participates in cache identity
PASS 04 hot modern model took the index hit
PASS 04 hot modern model read the source fully once, got 1
PASS 04 hot modern model used one short header read
PASS 04 full read was the fingerprint read
PASS 13 unchanged index save accepted
PASS 13 unchanged index keeps identical bytes
PASS 13 unchanged index is not rewritten
PASS 13 whitespace-only main.json is rejected without a full read
PASS 13 non-blank main.json is still accepted
PASS each scan root captures one directory tree
PASS all five discovery steps replay the captured tree
PASS 04 legacy scanner skipped modern source without a full read
PASS 04 legacy YSGP header is still read by the legacy scanner
PASS 06b transcode returns the clear payload directly
PASS 06b transcode clear payload matches the old decrypt-and-decompress path
PASS 06a verified client/0 hit returns the clear payload without server IO
PASS 06a corrupted client/0 entry is rejected
PASS 12 owned zstd path returns the original bytes
PASS 12 public zstd path returns the original bytes
PASS 12 public zstd path leaves the caller array untouched
PASS 08 metadata conversion produced a PNG
PASS 08 serializer reuses the metadata conversion result
PASS 07 author metadata registered
PASS 07 avatar upload is deferred until the page asks
PASS 07 pack cover upload is deferred until the selection page asks
LOADING_PERF_RESULT pass=27 fail=0
```

`reloadModesCheck` 的扫描读数（本机、28 个来源、3 workers）：

```text
首次发现/处理 elapsedMs≈2000–2430（冷启动，文件系统未预热；不同轮次差异来自 OS 缓存）
FULL 重载 elapsedMs≈1259–1283
连续 FAST 重载 elapsedMs=170 / 165 / 189 / 163 / 190 / 185
FAST reused=28/28（删除/新增/损坏候选用例按预期减少或恢复）
```

热启动日志新增：

```text
[YSMU-PERF] reload fullReads=589 fullReadBytes=59730557 headerReads=0 indexHits=28 ...
```

这组内置语料全是目录模型，没有 `.ysm`，所以 `headerReads=0` 是预期；现代 `.ysm`
的 1 次整读由 `loadingPerfCheck` 的独立夹具断言，而不是由内置语料推断。

### 已知未验证 / 环境限制

- `nativeModelCheck` 现覆盖 65 个模型、5345238 项检查（含 main/arm/projectile/vehicle 几何对照），全部通过；
  运行目录里的真实 `AK_Rosmontis_v1.0.ysm` 也在语料内。
- 已用 `runClient25 + ModelDebugCapture` 在真实 Forge 客户端/集成服务器跑通模型选择、首次绘制、截图、帧时间与首绘纹理字节；另一轮用独立 `runServer` 做了同进程断线重连（见下）。`frames` 行的 `gpuMb=0` 是采样点在默认模型首绘，目标模型首绘的 `gpuKb` 已单独记录。
- 05 已量化：`IndexLockScalingCheck` 在 400 个 64 KiB 源上跑 hit/record 的 1/2/4/8 线程；hit 424/199/111/57 ms，record 187/107/58/38 ms，锁等待 0 ms，分配约 27.5–29.3 MB（含整读源文件）。
- 12 已完成工作区复用与边界夹具：63/64/65、4095/4096/4097、8191/8192/8193 字节，native 开/关，8 线程并发；1 MiB 直接区间写分配 792 字节（旧路径每个 64 字节块 clone/keystream，约 5.5 MiB）。
- 13 已完成：每根一次目录 capture、服务端冷烘焙、native 扫描前预载、专服后台启动扫描；`ColdBakeCheck` 和 `StartupAsyncCheck` 覆盖。客户端几何/动画磁盘缓存按实测保持默认关闭。14 已拆后台解析与 tick 安装；动画准备在缓存未命中时仍 inline。16 已完成内容投影复用、目录/内容注册分离、OpenYSM 与 legacy 加密缓存的目录载荷丢弃、侧车 v2 的完整目录字段与子实体索引，以及独立 dedicated server 同会话重连验证。按 2026-12-13 owner 裁决，侧车是评审 16 的最终范围；packet 03 保持哈希索引，不扩协议。
- 10 的预算是按 PNG IHDR/载荷字节估算，非 PNG 仍用保守倍数；没有实机测峰值堆、GC 和超大单模型。
- 06a/06b 的本地命中与转码清楚载荷有独立加解密夹具；`LocalModelLoader` 的完整“启动即进服”时序仍需实机验证。
- 07 首次打开作者页/模型选择页会支付解码上传，需单独测首次翻页耗时。
- 09 当前玩家优先只覆盖 packet 03 的候选/下载顺序；没有实现上游的完整资源调度器
  （构建、动画、发布层的抢占）。



## 2026-12-13 扫描耗时对照（16c0953 vs 当前分支）

对照方法：两个独立 worktree，同一份 `config/ysmu` 语料（26 个内置模型 + 64 个目录模型，共 90 个来源），
每个进程先清空 `config/ysmu/cache`，再调用 `ServerModelManager.reloadPacks()` 一次（冷），紧接着再调用一次（热）。
运行环境与 JDK 相同，Gradle 使用同一代理和 `--no-daemon`。该语料是目录模型，用于比较扫描/index 路径；
现代 `.ysm` 的“热启动 1 次整读 + 1 次短头”由 `loadingPerfCheck` 的逻辑读取计数验证，不能由这组墙钟直接推断。

| 版本 | 冷启动 | 热启动 |
| --- | ---: | ---: |
| 基线 `16c0953` | 8501 ms / 8221 ms | 2211 ms / 2133 ms |
| 当前（验证缓存前） | 7985 ms / 7656 ms | 1288 ms / 1225 ms |
| 当前（内置契约 stat 缓存后） | 7607 ms / 7436 ms | 1148 ms / 1126 ms |

热启动两次中位数约从 **2172 ms 降到 1137 ms**（约 **48%** 减少）；冷启动约从 **8361 ms 降到 7521 ms**。
差异主要来自单次目录 capture、legacy 扫描器跳过现代容器、索引锁外指纹/缓存校验、侧车无变化跳过重写，
以及 `BuiltinModelIndex` 在文件路径/大小/mtime 未变时复用内容摘要。
冷启动仍受 90 个源的解析/烘焙主导，不能把热启动比例当成真实客户端进服端到端收益。

原始输出（每轮同一进程）：

```text
# baseline 16c0953, run 1
SCAN_BENCH coldMs=8221 hotMs=2133 models=90 modern=24
# baseline 16c0953, run 2
SCAN_BENCH coldMs=8501 hotMs=2211 models=90 modern=24
# current, before verification cache
SCAN_BENCH coldMs=7985 hotMs=1288 models=90 modern=24
SCAN_BENCH coldMs=7656 hotMs=1225 models=90 modern=24
# current, after verification cache
SCAN_BENCH coldMs=7607 hotMs=1126 models=90 modern=24
SCAN_BENCH coldMs=7436 hotMs=1148 models=90 modern=24
```

热启动阶段读数：

```text
[YSMU-PERF] reload phases builtinExtractMs=5 verifyMs=260 scanMs=833 totalMs=1099
[YSMU-PERF] reload phases builtinExtractMs=5 verifyMs=281 scanMs=836 totalMs=1123
```

其中 `verifyMs` 是内置契约校验；`scanMs` 包含 90 个源的指纹/索引/缓存校验。

对应 `[YSMU-SCAN]` 热启动工作段：基线约 624 ms / 626 ms，当前约 232 ms / 237 ms。



### 真实现代 `.ysm` 语料

为避免目录模型掩盖评审 04 的目标，另用一份真实现代 `.ysm` 资产做临时夹具：`AK_Rosmontis_v1.0.ysm`
（574,620 字节，BOM + `YSGP` 头），复制为 32 个不同文件名，加上 26 个内置目录模型，共 58 个来源。
该二进制只在临时目录使用，不进入仓库。

| 版本 | 冷启动 | 热启动 | 热启动工作段 |
| --- | ---: | ---: | ---: |
| 基线 `16c0953` | 70,289 ms | 1,789 ms | 590 ms |
| 当前 `perf-optimize` | 69,802 ms | 900 ms | 210 ms |

热启动工作段约减少 **64%**。当前热启动计数：

```text
[YSMU-PERF] reload fullReads=613 fullReadBytes=78117293 headerReads=64
             indexHits=58 indexMisses=0 indexReadBytes=78117293
```

内置目录本身贡献 581 次整读（26 个目录模型的全部文件）；613 - 581 = **32**，正好每个现代 `.ysm`
一次完整源读（源指纹），另每个源一次短头读用于格式分流。这就是评审 04 目标
“4 次整读 → 1 次整读 + 短头”的直接计数证据。



## 真实 Forge 客户端验证（2026-12-13）

使用项目内置的 `ModelDebugCapture` 自动化夹具启动 `runClient25`，真实 Forge 客户端创建超平坦世界、
选择本地真实模型 `AK_Rosmontis_v1.0.ysm`、等待模型就绪、渲染第三人称/第一人称/行走/冲刺/头部姿态并截图，
最后走原版 save-and-quit 退出。该夹具同时经过客户端本地注册、集成服务器同步和真实 GL 绘制。

### 热客户端缓存（第二次启动）

```text
[YSMU-PERF] client init complete elapsedMs=26436
[YSMU-LOCAL] Local model load complete: registered=25, skipped=0, failed=0
             cacheHits=25, serverReads=0, elapsedMs=4737
[YSMU-PERF] first correct draw model=ysmu:default/main
             sinceInitMs=16345 elapsedMs=42781
[YSMU-PERF] cache registration complete elapsedMs=47420 loaded=25
             downloaded=0 cacheHits=25
[YSMU-PERF] frames samples=600 p95Ms=6.5238 p99Ms=22.1126
             heapUsedMb=956 gpuMb=0
[YSMU-PERF] first correct draw model=ysmu:_name_414b5f526f736d6f6e7469735f76312e30/main
             sinceInitMs=25026 elapsedMs=51463
[YSMU-DEBUG][SUMMARY] cameraShots=7 headPass=4 headFail=0
```

- 本地模型注册 25 个全部命中客户端缓存，`serverReads=0`，验证评审 06a。
- 缓存登记完成后约 4.0 s 完成所选模型首次正确绘制（`51463 - 47420`）。
- 首绘后 600 帧：p95 ≈ 6.52 ms，p99 ≈ 22.11 ms，Java 堆约 956 MiB（运行参数 1.5 GiB）。
- 本次 `gpuMb=0` 说明该运行没有把模型纹理显存计入诊断字段（`TextureVramBudget` 配置为 256，但计数链路未给出非零值）；不能当作零显存。截图证明贴图已上传，GPU 字节数仍需单独核对。
- 7 张相机截图、4 项头部姿态检查通过，证明真实 GL 绘制和贴图上传完成。
- 第一轮冷启动 `Local model load ... cacheHits=0 serverReads=25 elapsedMs=5032`，第二轮热启动
  `cacheHits=25 serverReads=0`，两者对照验证缓存复用路径。

截图与原始日志在本地 `tmp/live-capture/`、`tmp/live-capture2/`（临时资产，不入库）。

真实模型 projectile 子实体的 native 几何问题已修复：skeleton blob 的头部仍带完整 quad 总数、但不含
quad 记录，旧读取器用“剩余字节数”上界拒绝了 570 这个合法计数。现在 layout 2 用独立上界读取该计数，
其余结构仍按剩余字节校验；`nativeModelCheck` 增加 projectile/vehicle 几何对照后
`NATIVE_MODEL_RESULT checks=5345238 models=65 geometries=3 fail=0`。真实客户端不再出现
`bad quad count 570`，projectile 探针为 `tracked=true ... verdict=PASS`。



### 加密目录侧车（runClient25 第 4 轮）

本轮让本地注册写加密目录侧车，服务器同步只读侧车建立目录，首次展示再从缓存解析：

```text
[YSMU-PERF] client init complete elapsedMs=26744
[YSMU-LOCAL] Local model load complete: registered=25, skipped=0, failed=0
             cacheHits=25, serverReads=0, elapsedMs=6026
[YSMU-PERF] first correct draw model=ysmu:default/main
             sinceInitMs=17977 elapsedMs=44721
OpenYSM client sync complete: loaded=25, downloaded=0, cacheHits=25,
             catalogSidecars=25, session=1918412538
[YSMU-PERF] cache registration complete elapsedMs=45296
[YSMU-PERF] frames samples=600 p95Ms=7.2301 p99Ms=14.8587
             heapUsedMb=921 gpuMb=0
[YSMU-PERF] first correct draw model=ysmu:_name_414b5f526f736d6f6e7469735f76312e30/main
             sinceInitMs=23609 elapsedMs=49659 gpuKb=69989
[YSMU-DEBUG][SUMMARY] cameraShots=7 headPass=4 headFail=0
```

`catalogSidecars=25` 证明本轮 25 个模型都走了“只读加密侧车、延迟内容解析”的路径。这里的“只读”是历史阶段描述：当前实现读取侧车前仍会读取并校验完整加密载荷（`OpenYsmModelSyncClient.java:844-871`），所以该计数只证明没有重复下载和同步阶段的全量解密反序列化，仍有载荷磁盘读取与校验成本；
同哈希 A/B 热重连夹具 `SAME_HASH_HOT_RECONNECT_RESULT pass=199 fail=0` 也验证了逐 ID 终态与 alias 扇出；
B2 缓存生命周期夹具 `CATALOG_LIFECYCLE_RESULT pass=87 fail=0` 覆盖损坏恢复、代次所有权和本地模型重连。所选模型仍在
缓存登记后约 **4.4 s** 完成首次正确绘制，7 张截图和 4 项头部姿态检查通过。帧 p95 7.23 ms、p99 14.86 ms，
堆约 921 MiB；所选模型首次绘制时纹理显存记账 `gpuKb=69989`（约 68.3 MiB），默认模型为 `gpuKb=357`。
`frames` 行的 `gpuMb=0` 是首绘默认模型时尚未计入所选模型纹理，不能作为最终显存。

### 侧车 v2 与 legacy 可重建（本轮补充）

侧车版本升到 2：贴图表从“玩家皮肤子集”改成完整键表，并新增 projectile/vehicle 的 match id。
目录阶段没有几何键，`registerAll` 会清掉子实体替换索引，所以 `applyAuxiliary` 在登记后显式补回；
旧 v1 侧车因版本不符自动回退一次完整解析并重写。legacy 加密缓存现在通过
`rememberLegacyModelCache` 记录文件关联，与 OpenYSM 缓存一起进入 `hasReloadableClientCache`，
同步后同样丢弃 `CATALOG_CONTENT`。

```text
CATALOG_SIDECAR_RESULT pass=23 fail=0
PASS 16 sidecar keeps sub-entity texture names
PASS 16 sidecar keeps projectile matches
PASS 16 sidecar keeps vehicle matches
PASS 16 old sidecar version falls back to a full parse
PASS 16 catalog restores projectile match index
PASS 16 catalog restores vehicle match index
LEGACY_CATALOG_RELOAD_RESULT pass=5 fail=0
PASS 16 legacy cache association is reloadable
PASS 16 legacy catalog content is dropped once reloadable
```

### 独立 dedicated server + 同会话断线重连（runClient25 第 5 轮）

用 `YSMU_DEBUG_SERVER=127.0.0.1:25565 YSMU_DEBUG_RECONNECT=1` 启动真实 Forge 客户端，连接独立
dedicated server（同一 `runServer` classpath；客户端并行构建时把 mod jar 复制到稳定路径，避免 Windows
覆盖 `build/libs` 里服务端正在读的 jar）；第一次同步完成后客户端主动断开并重新连回同一服务器，第二次同步完成后再执行正常截图/姿态检查。

```text
[10:03:16] [YSMU-PERF] client init complete elapsedMs=20247
[10:03:31] [YSMU-DEBUG] initial join: connecting to 127.0.0.1:25565
[10:03:40] [YSMU-PERF] first correct draw model=ysmu:default/main
             sinceInitMs=24258 elapsedMs=44506 gpuKb=357
[10:03:46] OpenYSM client sync complete: loaded=25, downloaded=25, cacheHits=0,
             catalogSidecars=0, session=359849466
[10:03:46] [YSMU-PERF] cache registration complete elapsedMs=50909
[10:03:46] [YSMU-DEBUG] same-session reconnect: first sync complete count=1; disconnecting
[10:03:49] [YSMU-DEBUG] same-session reconnect: connecting to 127.0.0.1:25565
[10:03:52] OpenYSM client sync complete: loaded=25, downloaded=0, cacheHits=25,
             catalogSidecars=25, session=1991849529
[10:03:52] [YSMU-PERF] cache registration complete elapsedMs=57043
[10:03:52] [YSMU-DEBUG] same-session reconnect: second sync complete count=2
[10:03:52] [YSMU-PERF] first correct draw model=ysmu:default/main
             sinceInitMs=36096 elapsedMs=56343 gpuKb=586
[10:03:55] [YSMU-PERF] frames samples=600 p95Ms=3.9495 p99Ms=6.9832
             heapUsedMb=721 gpuMb=0
[10:03:58] [YSMU-PERF] first correct draw model=ysmu:_name_414b5f.../main
             sinceInitMs=41927 elapsedMs=62175 gpuKb=70218
[10:04:12] [YSMU-DEBUG][SUMMARY] cameraShots=7 headPass=4 headFail=0
```

第一次进服是冷缓存：`downloaded=25 cacheHits=0 catalogSidecars=0`。断线重连后 `downloaded=0`、
`cacheHits=25`、`catalogSidecars=25`，说明同一客户端进程第二次同步没有重新下载或反序列化完整载荷；
当前实现读取侧车前仍会读取并校验完整加密载荷，仍有磁盘读取成本，不能把它理解为零 I/O；第二次同步在 `cache registration complete` 上比第一次晚 **6.1 s**（含 3 s 主动等待），
所选模型在第二次同步登记后约 **5.1 s** 完成首次正确绘制。重连后 600 帧 p95 **3.95 ms**、p99 **6.98 ms**，
堆约 **721 MiB**；所选模型首绘纹理显存 `gpuKb=70218`（约 **68.6 MiB**）。7 张截图、4 项头部检查通过。

`frames` 行仍早于所选模型首绘，因此 `gpuMb=0`；最终显存以紧随其后的 `first correct draw ... gpuKb=70218` 为准。

### native projectile skeleton 修复（runClient25 第 6 轮）

旧读取器把 skeleton blob 头部的全局 quad 总数也按“剩余字节数”校验；layout 2 的 skeleton 只保留
每个 cube 的 quad 计数、不保留 quad 记录，因此 570 个 quad 的 projectile 被误判为损坏并回退 Java 烘焙。
现在 layout 2 用独立上界（16M）读取该计数，逐 cube 的计数和总和仍做一致性校验；`nativeModelCheck`
同时把 projectile/vehicle 纳入 native 与 Java 的几何对照。

```text
NATIVE_MODEL_RESULT checks=5345238 models=65 geometries=3 fail=0

[YSMU-DEBUG][NATIVE] geometry=10 nativeCubes=88 javaQuadSlots=0
[YSMU-DEBUG][PROJECTILE] model=ysmu:_name_414b5f... tracked=true
             bound=ysmu:_name_414b5f... serverDead=false
             textures=[.../projectile_arrow_base_texture_0.png] verdict=PASS
[YSMU-DEBUG][SUMMARY] cameraShots=7 headPass=4 headFail=0
```

该轮首绘 `gpuKb=69989`，600 帧 p95 **7.416 ms**、p99 **13.8278 ms**，堆约 **1535 MiB**（集成客户端
运行参数 1.5 GiB）。`bad quad count 570` 不再出现。

复现命令（服务端与客户端分两个进程；服务端 `runServer` 需先接受 EULA 并放入模型。若客户端构建会覆盖
`build/libs`，先把其中的 mod jar 复制到稳定目录，并替换服务端 `-cp` 里的这一项）：

```bash
# 终端 1
./gradlew runServer --console=plain

# 终端 2
YSMU_DEBUG_CAPTURE="D:/.../tmp/live-reconnect" \nYSMU_DEBUG_MODELS="AK_Rosmontis" YSMU_DEBUG_FEATURES=0 \nYSMU_DEBUG_SERVER="127.0.0.1:25565" YSMU_DEBUG_RECONNECT=1 \n./gradlew runClient25 --username=YSMUPerf --console=plain
```

该夹具只影响 `runClient` 调试进程；未设置 `YSMU_DEBUG_CAPTURE` 时不注册。

### B2：缓存损坏、代次与本地模型重连

B2 串行结果：

```text
SAME_HASH_HOT_RECONNECT_RESULT pass=199 fail=0
CATALOG_LIFECYCLE_RESULT pass=87 fail=0
```

覆盖：

- 有效侧车 + 截断、等长损坏、读前删除、错误版本、合法大包热命中；
- 侧车/投影登记前先做有界文件验签，不批量解密/反序列化；
- 懒加载失败删除坏缓存并丢弃关联，不在已结束轮次发请求，也不每帧重试；
- 旧轮成功/失败/null/提交拒绝不发布、不污染新轮失败集，不删除新轮同 ID 在途标记；
- 旧代次几何构建不删除新代次请求标记；
- 带斜杠的包内本地 id 在断线后仍可重建，远端同名项不被继承；
- 本地注册在读/转码前绑定代次，发布前复核远端所有权；
- 原始缓存读取在断线后返回 null，不把旧音效交给新连接。

B2 验证过程中修正的两个问题：

1. 失效夹具只等失败标记，未等删除完成；改为等 reload 任务完成计数。
2. `hasReloadableClientCache` 对带斜杠 base id 使用 `getParentModelId` 误剥包名；改为先查完整 id/getMainId，再回退父模型。

Round3 评审补强：

- `CatalogReloadTask` 捕获 generation、每 main-id 注册 epoch、实际 cache key、cachePath 和文件 size/mtime；
  同轮同 ID 替换会 retire 旧任务，旧任务的 success/null/throw 均不能发布或标记失败。
- 失败失效只删除任务提交时捕获的文件版本；同路径重写（size/mtime 变化）跳过删除，删除 IOException 仍清理
  旧关联，不误删替换文件或别名。
- 相同内容重新登记后，`remember*` 在有效重绑时清除 `CATALOG_RELOAD_FAILED`，允许第二次读取；没有新绑定时
  仍保持每帧不重试。
- 夹具新增 same-round success/null/throw、同路径重写、删除异常、失败后重读；`CATALOG_LIFECYCLE_RESULT pass=87 fail=0`。

### B3：测量窗口与上传预算

B3 串行结果：

```text
CLIENT_PERF_TIMELINE_RESULT pass=168 fail=0
TEXTURE_UPLOAD_BATCH_RESULT pass=99 fail=0
```

B3a 覆盖：

- 轮次状态整体发布，packet 03 与渲染线程不再各读一组独立字段；同 ID 第二轮独立记录，未终结轮记 `SUPERSEDED`；
- 只有世界 pass、非预览、非 default、`drawn == requested`、皮肤匹配且 `super.doRender` 成功返回才记目标首绘；default、旧 applied、HUD 纸娃娃与 GUI 预览不再结束加载窗口；
- default/null 帧进入 waiting（最多 600 帧）；waiting 满额先输出 `NO_SELECTION` 但轮次保持打开，晚到的非 default 选择会复活目标阶段，不会被 default 帧耗尽窗口；
- 目标窗口从首次非 default `requested` 起算，独立 600 帧；目标后 600 帧；输出 `framesSeen` / `truncated` / `windowComplete`，并记录相邻帧起点间隔、峰值堆、GC 次数/耗时差、发布/上传 max 与 total；
- 明确结局 `TARGET_DRAWN`、`TARGET_TEXTURE_MISMATCH`、`NO_SELECTION`、`TIMEOUT`、`CONNECTION_RESET`、`SUPERSEDED`；
- 每帧 START 覆盖旧起点，缺失 END 不跨帧累计；`syncCompletionCount` 语义不变，B1 夹具仍通过。

B3b 覆盖：

- worker 结束只归还 `OUTSTANDING_BUILDS`，压缩/像素租约随 `BuiltModel` 进入 `COMPLETED_BUILDS` 和 `PENDING_TEXTURE_UPLOADS`；
- 成功发布、同步上传、分批最后一张、上传失败回滚、过期项、`clearRuntimeModelCaches` 两队列与断线清理各自恰好释放一次，计数器不为负；
- 保留 B2 反射依赖的 `BuiltModel` 7 参构造器与 `publishBuiltModelChecked`；
- 夹具修正了一个 tick 假设：两张 2048² 图各 4,194,304 像素，正好等于每 tick 预算，因此分批模型至少需要 2 个 tick；现在用有界 tick 循环并断言 `drainTicks >= 2`，没有放宽终态断言。
- Round3：`finishPublishedModel` 在最终提交锁内复核 generation 与 `PENDING_GEOMETRY` 的 payload 身份，再写透明度/READY；
  同步上传、分批最后一张、断线和同 ID 替换都不会让旧构建写回新状态。
- Round3：超大任务独占条件改为所有存活租约（构建、待发布、待上传）均为空；completed 128 MiB 租约存在时，
  压缩/像素两种超大普通任务都被拒绝，urgent default 保持例外。
- Round3：`CustomPlayerRenderer` 重写 body `render`，只有父渲染器实际调用本体并正常返回才把 `rendered=true`
  交给时间线；不可见实体和父类捕获的 body 异常不会开启后窗口。
- Round3-followup：非重复 `registerAll` 在真正替换内容时撤销旧 payload 的全部几何生命周期（PENDING/READY/
  FAILED/REQUESTED、动画准备、透明纹理），但不提前 park 新目录模型；旧完成队列/分批上传中的构建只能释放租约，
  不再上传、发布或把新 ID 标失败。新模型仍由首次 `ensureGeometry` 构建。
- Round3-followup：缓存失效改用任务在 loader 线程捕获的文件内容摘要（长度 + SHA-256 前缀），不再依赖
  size/mtime；等长且恢复 mtime 的重写不会误删。目标路径的写入/失效共享 per-path 锁，且摘要读取与删除不再
  放在 `GEOMETRY_STATE_LOCK` 内。
- Round3-followup：`scheduleCatalogReload` 先检查在途任务，再取任务所有权；文件身份只在 loader 线程读一次，
  连续 600 帧等待不会重复查询文件系统。
- Round3-final：packet 03 校验失败不再直接删除缓存文件，只清内存投影并请求重新下载，由成功后的原子替换修复；
  路径失效只在已知内容身份一致时删除，`CacheFileIdentity.UNKNOWN` 不作为删除依据。
- Round3-final：启动 replay 的 NPC/载具副作用只对真实应用的选择或授权重置发布；普通登录/入世界只刷新 roaming
  baseline，保留已有 NPC 覆盖。`STARTUP_ASYNC_RESULT pass=94 fail=0` 覆盖门控组合。

真实客户端结果（`runClient25`，选择 AK_Rosmontis）：

```text
waiting window round=1 samples=165 truncated=false complete=true p95Ms=8.041 p99Ms=43.0788 maxMs=114.251
texture upload queued model=ysmu:_name_414b5f... textures=2 pendingModels=1
texture upload complete model=ysmu:_name_414b5f... textures=2
load outcome=TARGET_DRAWN phase=target model=ysmu:_name_414b5f.../main framesSeen=542
            truncated=false windowComplete=true sinceSyncMs=4204 skinMatched=true gpuKb=69989
load window samples=542 p95Ms=2.7212 p99Ms=12.7386 maxMs=181.5097 peakHeapMb=1850 gcCount=4
post window samples=600 truncated=true p95Ms=2.7054 p99Ms=3.5394 maxMs=10.7106 peakHeapMb=1872
```

首帧 `requested=ysmu:default/main` 只进入 waiting，不再被当成目标；目标窗口从非 default 选择起算，
`TARGET_DRAWN` 落在实际选择模型。AK 的 waiting 阶段 p99 43.08 ms（含进服/纹理上传），目标后 600 帧
p99 3.54 ms、max 10.71 ms。

加入 body `render` 实际返回计数后复跑同一场景：waiting 161 帧，`TARGET_DRAWN` 在 `sinceSyncMs=4131`，
后窗口 600 帧 p99 **3.0474 ms**、max **8.6259 ms**，`BUILD SUCCESSFUL / EXIT=0`。

Round3-followup 又复跑两次，暴露了 600 帧目标预算的临界性：一次 `sinceSyncMs=4149` 时目标窗口已满 600 帧，
记 `TIMEOUT`，但目标纹理随后仍完成上传并 `published=2`；另一次 `sinceSyncMs=4238`、568 帧时正常
`TARGET_DRAWN`，后窗口 600 帧 p99 **4.1045 ms**、max **5.0191 ms**。两次 `EXIT=0`，说明目标发布路径没有回归；
600 帧约等于高帧率下的 4 秒，是否扩大目标预算或增加时间下限属于后续统计口径决策。

大纹理真实分批（`bigtex` = 05_magical + 两张 4096²，8 张纹理，仅本地 `run/client`，不入库）：

```text
waiting window round=1 samples=158 truncated=false complete=true
texture upload queued model=ysmu:bigtex textures=8 pendingModels=1
texture upload complete model=ysmu:bigtex textures=8
load outcome=TARGET_DRAWN phase=target model=ysmu:bigtex/main framesSeen=30
            truncated=false windowComplete=true sinceSyncMs=2268 skinMatched=true gpuKb=132965
post window samples=600 truncated=true p95Ms=3.9102 p99Ms=5.0802 maxMs=8.9854 gpuMb=129
round stats round=1 publishCalls=326 published=1 uploadCalls=326 uploaded=8
            uploadTotalMs=469.0151 uploadMaxMs=438.7404 pendingMax=1
```

8 张纹理按 tick 预算分批完成，`uploadMaxMs=438.74`，目标首绘在同步后约 2.27 s；目标后 600 帧
p99 5.08 ms、max 8.99 ms，显存约 129 MiB。`uploadMaxMs` 覆盖待上传队列处理，包含末张上传后的透明度
处理和发布工作，不能把这 438.74 ms 归因于 GPU 驱动压缩；438.74 ms 与首绘后 p99 5.08 ms 可以同时成立。
定位卡顿应把同一轮的 upload/publish、相邻帧起点间隔和 GC 对齐看。真实 GL 上传耗时、GPU 驱动压缩和
超大包峰值仍以本机为准，不能从夹具推断。

B3a 起日志改为 `load outcome=...`、`waiting window ...`、`load window ...`、`post window ...`、`round stats ...`；前文保留的 `first correct draw`、`frames samples` 是改动前的历史实机输出。

## 实机验收清单（集中一次跑完）

1. **启动热缓存**：安装至少一个现代 `.ysm` 和一个目录模型，第一次启动后重启客户端；
   日志应看到 `indexHits`、`headerReads > 0`，且源文件没有重复读取的 warn。
2. **启动即进服**：主菜单出现后立刻进服；记录 `[YSMU-LOCAL]` 的 `cacheHits/serverReads/elapsedMs`
   与进服同步完成日志。第二次启动应观察到本地 `cacheHits` 增加、`serverReads` 不增加。
3. **当前玩家模型在目录末尾**：把当前模型放到服务端目录最后，进服后确认它先显示；
   再验证目录其余模型最终仍全部完成、没有长时间饥饿。
4. **同内容多 ID**：复制同一现代包为 A/B，进服后两个 ID 都能被选择/绘制，
   同步完成消息只出现一次，断线重连不挂起。
5. **声音开关**：同一模型在开/关音效之间切换，确认第二次不会复用旧声音载荷；
   旧存档选择与设置身份不变。
6. **头像/封面**：不打开信息页/模型选择页进服，确认没有头像/封面解码日志；
   打开作者页和文件夹页，确认图片出现，关闭后不再重试坏图。
7. **透明贴图**：用含平面贴花、PBR、子实体、多皮肤模型检查透明度分类和绘制；
   对照修改前截图，确认没有新的透明/剔除差异。
8. **断线与重连**：快速断线重连、切换服务器，确认旧轮任务不覆盖新轮，
   下载许可恢复，内存无持续增长。

## 回滚点

- 04/05：`OpenYsmFormat`、`YsmFormat`、`MxcContainer`、`ModelIndexCache` 单文件可独立回滚；
  回滚后仅恢复重复读取，缓存格式不变。
- 06a：`LocalModelLoader` 回退到直接读 server cache；`tryRegisterLocalModelFromClientCache` 不影响旧路径。
- 07：`acceptStructuredAuthors`/`accept` 恢复立即上传即可，缓存格式不变。
- 09：删除 `prioritizeLocalPlayerModel` 调用即恢复目录顺序。
- 11a：恢复逐几何 `NativeFaces.samplesTranslucent` 调用即可。
- 03：删除 `hashSourceFor` 中的 `sound=` 后旧缓存名恢复，但会重新使用旧载荷；回滚时应同时清
  `cache/server` 中旧 OpenYSM 缓存，避免声音开关再次串包。

## 2026-12-26 内置模型冷扫描与可选皮肤兼容

本轮基于 `rust` 分支 `0c6d058` 的未提交工作树，Java 上游为 `9f11443f`，原生上游为 `6d67a18`。以 Windows x64、Java 25.0.4.1 和仓库的可分发内置资源为准。普通玩家自己放入的模型没有随包回执，不适用下面的冷扫描收益。机制和上游行号见 [第 94 轮记录](../.agent/phase94-resource-delivery-and-loading.md)。

### 两步分别核对

第一步只改变随包音频候选，三对交错运行。每个新 JVM 先加载模组主类，再从空的实例目录与独立的 `YSM_HOME` 做一次冷扫描和一次热扫描。第二对带 JFR。纯源组每次冷扫描请求音频 30 次，准备 14 份，实际转码 13 份。候选组使用 13 份随包结果，转码次数降为 0。三次冷扫描的中位数从 16,116 ms 降到 9,688 ms。18 个转换物的文件 SHA-256、修订和身份完全相同。证据保存在 `tmp/phase94-sound-pair.log` 和 `tmp/phase94-report/sound-pair-catalog.json`。

| 音频对照 | 源音频冷 / 热 ms | 音频候选冷 / 热 ms | 源 / 候选处理阶段 ms |
| --- | ---: | ---: | ---: |
| 1 | 14,872 / 664 | 8,844 / 647 | 11,942 / 6,059 |
| 2，含 JFR | 18,273 / 940 | 10,226 / 872 | 15,240 / 7,298 |
| 3 | 16,116 / 687 | 9,688 / 666 | 12,815 / 6,834 |

第二步保留两组的音频候选与默认动画索引，只改变 `assets/ysmu/compiled-models`。可复用的 18 个现代目录在冷扫描时组装并验证 MXC。保留源包全部 585 份文件。扫描器统计的 581 次完整读取共 59,730,130 字节，两组相同。每轮得到 26 个模型、24 个现代模型。内置 default 走常驻路径，另外五个含控制器最短路径混合或粒子扩展的目录走原来的完整解析，避免丢失 1.7.10 特有字段。

| MXC 首轮 | 源目录冷 / 热 ms | 复用冷 / 热 ms | 源 / 复用处理阶段 ms |
| --- | ---: | ---: | ---: |
| 1 | 29,753 / 1,214 | 28,645 / 2,398 | 23,828 / 22,902 |
| 2，含 JFR | 46,714 / 1,828 | 24,742 / 1,616 | 38,717 / 13,728 |
| 3 | 21,295 / 886 | 29,463 / 1,516 | 16,258 / 20,288 |

首轮冷扫描中位数下降 3.7%，热扫描中位数上升 402 ms。两组类初始化范围为 11.4–28.7 s，内置展开和验证的耗时也有明显波动。第二对 JFR 中扫描线程的估算分配量为 3,907.6 / 1,917.3 MiB，复用组在该线程未采到音频转码或模型写入器组装。JFR 分配采样有统计误差。详细证据见 `tmp/phase94-mxc-pair.log` 和 `tmp/phase94-report/mxc-{pair-timings,pair-catalog}.json`、`mxc-jfr.txt`。

### 同盘复核

第二组实验把两份资源都复制到 D 盘的独立测试根，执行顺序为源、复用、复用、源、复用、源、源、复用。默认 JVM 参数和最大堆 1,536 MiB 相同，均不开 JFR。每个 JVM 做一次冷扫描和六次热扫描。使用 `OperatingSystemMXBean.getProcessCpuTime()` 和 `ThreadMXBean.getTotalThreadAllocatedBytes()` 在每次 `reloadPacks()` 前后取差。CPU 时间包含并行工作线程、GC 和 JIT，可以大于墙钟时间。分配量是所有 Java 线程累计分配的估计值，不能当作峰值占用。

| 冷扫描 | 源 / 复用墙钟 ms | 源 / 复用进程 CPU ms | 源 / 复用分配 MiB |
| --- | ---: | ---: | ---: |
| 1 | 23,995 / 25,850 | 68,859 / 46,547 | 3,970 / 1,964 |
| 2 | 15,967 / 10,868 | 57,797 / 36,766 | 3,980 / 1,969 |
| 3 | 23,260 / 18,760 | 64,391 / 44,469 | 3,930 / 1,971 |
| 4 | 29,117 / 20,103 | 66,641 / 45,422 | 3,967 / 1,976 |
| 中位数 | 23,628 / 19,432 | 65,516 / 44,945 | 3,969 / 1,970 |

冷扫描墙钟中位数减少 17.8%，进程 CPU 时间减少 31.4%，分配量减少 50.4%。四对中有一对墙钟较慢，四对的 CPU 时间和分配量均降低。48 次热扫描全部命中 26 个索引，均未再次使用随包候选。两组各 24 次热扫描的墙钟中位数分别为 1,586 和 1,201 ms，CPU 时间分别为 2,523 和 2,484 ms，分配量分别为 61.90 和 61.86 MiB。热扫描没有稳定的额外收益或退化证据。各阶段的百分比来自不同批次，不能相加或外推为游戏总启动加速。

全部 14 轮现代目录对照都与前一版 18 份转换物的完整文件 SHA-256、文件长度、模型身份、容器身份、来源修订和清单前缀一致。比较索引时排除了会话派生字段和随机文件名。26 行目录及诊断的规范化摘要均为 `ea7afba7b675aea08f4eb19fbb536a58da4249fafdda64c8891bdff5ef5b9c7c`。补测脚本 `tmp/phase94-report/ControlledScan.java`、`control-mxc.gradle` 和 `verify-control.py` 使用仓库现有的 Gradle 测试类路径，原始数据见 `tmp/phase94-mxc-control.log`、`tmp/phase94-report/mxc-control.json`。

### 实机测量方法

隔离客户端用 `tools/port-review/capture-isolated.gradle` 和全新的实例与全局目录，Java 25，256–1,024 MiB 堆，1280×720，视距 4，关闭垂直同步，排除 TaCZ，加入 SimpleSkinBackport 1.1.1-GTNH 开发包。每个场景先预热 60 tick，再测量 140 tick，截图与写盘在测量窗口之外。上一场捕获仅在背包预热前完成三个场景，已恢复的 JFR 显示录制时钟与墙钟的比例约为 1.19。新采集在每个窗口开始和结束写入 JFR 事件，通过同一次墙钟值核对 TSV，样本归属使用录制内的左闭右开区间。报告拒绝缺损、重复、乱序或与模型、场景和客户端线程不符的事件。没有标记的历史文件单独标明时钟未校准。事件类仅放入隔离客户端类路径。


### 实际客户端与皮肤

本轮一次完整采集的原件在 `tmp/phase94-live-final2/cold`，清理实例前保留了 `evidence` 内的 Forge 日志、模型索引及相关配置。JFR 共 260,176 个事件。30 个窗口标记与 TSV 逐一匹配，按标记校准后首末点拟合的最大残差为 0.728 ms。帧间隔直接取自性能采集器。15 个窗口合计 10,987 个帧间隔，78 个超过 50 ms，另有 15 张对应截图。表内每格为平均 FPS 和帧间隔 P95 毫秒。

| 模型 | 静止 | 行走 | 第一人称 | 创造物品页 | 模型目录 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 05_magical | 53.27 / 40.37 | 57.29 / 43.58 | 91.28 / 22.03 | 57.64 / 29.25 | 70.24 / 19.69 |
| Steve | 126.31 / 17.36 | 55.33 / 28.36 | 166.51 / 11.69 | 87.89 / 24.19 | 115.82 / 17.20 |
| Alex | 142.56 / 13.09 | 122.41 / 17.83 | 123.20 / 18.95 | 106.66 / 15.60 | 109.37 / 17.02 |

游戏初始化耗时 97,410 ms，其中冷扫描 23,096 ms，处理阶段 17,948 ms。扫描复用内置转换物 18 份，音频请求与转码均为零。主线程等待扫描的时间与工作线程的处理阶段重叠。注册成功 25 个，跳过 1 个，失败 0 个，用时 12,641 ms。同步加载 24 个，下载 0 个，缓存与侧车命中 23 个。同步至首次目标绘制 3,054.11 ms，构建 55.73 ms，请求至发布 63.83 ms，上传 7.07 ms。实机目录 18 份 MXC 的文件摘要、修订、身份、长度和清单前缀与原始对照全部一致。见 `tmp/phase94-report/final2-live-catalog.json`。

较早的 `phase94-live-final1` 未装 SimpleSkinBackport，在物品页预热时中断，仅有前三个场景。该轮初始化 48,057 ms，冷扫描 10,962 ms，注册 3,360 ms。两次启动的系统负载、模组和采集环境不同，完整采集这一轮更慢，不能据此推断单个改动对游戏总启动的影响。

* `SimpleSkinBackport 1.1.1-GTNH` 官方开发包由 FML 加载，早期 Mixin 已注入。角色在两个模型的身体和手臂上都使用平台注册的同一张个人皮肤。透明外层只丢弃 alpha 为零的像素。三人称静止、行走、第一人称截图可见完整腰腹和手臂。角色实际取得个人皮肤，没有在游戏中触发 UUID 默认图选择。背包窗口为创造模式物品页，没有单独覆盖生存背包。
* 实机 10 项绘制检查通过，包括外层透明皮肤、监听器抛出异常后的状态恢复和受伤图层解绑。三次选模各只请求一次。日志没有 YSMU 警告、Molang 解析失败、已释放几何或打断重试。Forge 汇总一项缺图。JFR 中 `angelica:textures/test_block.png` 的读取失败来自 `TextureMap.loadTextureAtlas`，与汇总数量吻合。Hodgepodge 隐藏具体清单，异常事件有限流。日志还含开发环境、NEI 配置与 GTNHLib 团队提示。
* `Steve/third_walk` 的 140 tick 用时 13.129 s，帧间隔 P99 为 134.526 ms。服务端同期落后 2,230 ms。按安全点编号，1,314 次进入中的 1,313 次关联 spark 采样线程的线程转储请求，安全点同步时段累计约 5,494 ms，实际 VM 转储操作约 66 ms。同步时段无法等同于所有线程停顿。最长一次声音锁等待约 1,159 ms，与其中约 1,126 ms 重叠。GC 约 6.7 ms。不能把这些时段相加或断定单一根因。
* 该窗口有 14 次 `AnimationFrameRate.updateRefreshRate` 经 lwjgl3ify 等待窗口线程，约 778 ms，其中约 372 ms 在上述安全点同步时段外。其他 14 场同路径可见 28 次等待，约 477 ms。记录只包含超过阈值的阻塞。该版窗口模式的 `getDisplayMode()` 只返回最近设置值，宽高构造器的频率为零。逐 tick 采样桌面频率的时序保持不变，跨屏窗口仍受其主显示器实现限制。

详见 `tmp/phase94-report/verify-live.txt`、`final-live-summary.json`、`sampling-review/final2/README.md`、`combined-capture.jpg` 与 `skin-closeups.png`。此实机记录早于后续头像样本、连续流和求值分配的优化，后续验证单列。

### 头像解码、连续读取和求值分配

这组离线对照使用同一块盘、八个独立 JVM，交错执行四组对照。每个进程冷扫描一次，再热扫描六次。765 份共同输入逐字节相同，复用组额外携带 16 份 AVIF 头像的 RGB 样本。17 份原图对应 16 份不同内容，合计 310,912 像素，新增 1,244,800 字节，压缩后 511,410 字节。运行时验证原图、样本、尺寸与长度，再由当前 PNG 编码器生成客户端所需的内容。Java 和原生编码路径各自对 17 份原图验证了逐字节一致。未命中或候选损坏时仍解码原图。

| 冷扫描中位数 | 优化前 | 优化后 | 减少 |
| --- | ---: | ---: | ---: |
| 墙钟时间 ms | 22,248.45 | 13,750.84 | 38.19% |
| 进程 CPU 时间 ms | 41,343.75 | 34,742.19 | 15.97% |
| 分配 MiB | 1,980.42 | 1,793.57 | 9.43% |
| 处理阶段 ms | 13,961.5 | 8,016 | 42.58% |

四组的 CPU 时间和分配量均降低，第一组墙钟时间却从 22,321.88 ms 增到 42,512.95 ms。两边各 24 次热扫描的墙钟中位数为 2,245.877 和 1,414.849 ms，CPU 时间为 2,578.125 和 2,625 ms，分配量为 61.107 和 61.098 MiB。环境波动较大，热扫描未证实稳定收益。全部 48 次热扫描均命中 26 项索引。每个 JVM 生成的 18 份 MXC 的文件摘要、修订、身份、大小及前缀与先前对照相同，规范化目录摘要也未变。

同一模型中连续向前的分片复用已有流。18 份转换物共 16,195,812 字节，按正式包复演读取结果逐字节相同，音频打开次数从 159 降到 27，跳过的字节从 32,213,355 降到 3,201。固定输入各执行 200,000 次时，声音作用域分配从 14,399,968 降到 8,000,000 字节，数字版本判断与规范的内置模型 ID 判断分别从 76,800,000 和 24,400,000 字节降到 0。这些局部计数无法换算成游戏 FPS 或启动时间。原始记录为 `tmp/phase94-followup-control.log`、`tmp/phase94-report/followup-control.json` 和 `frame-cost.json`。

### Phase 94 原生摘要与压缩区间对照

相同 Java 类和 780 份共同资源，仅替换 Windows x64 DLL。8 个独立 JVM 交错运行，每个 JVM 进行一次冷扫描和六次热扫描。每次完整指纹读取 581 个文件，共 59,730,130 字节。累计 144 份 MXC 与既有对照一致，热扫描 48 次均命中 26 项索引。8 份规范化目录一致。相比上一批，仅 `misc/4_default_controllers` 的无效默认名按 `ModelManifestLookup.java:13–28` 回落到首项 `texture.png`。

| 冷扫描中位数 | 66 入口旧库 | 69 入口库 |
|---|---:|---:|
| 分配量 MiB | 1,596.49 | 1,257.17 |
| 进程 CPU 时间 ms | 33,242.19 | 32,687.50 |
| 墙钟时间 ms | 13,768.20 | 22,054.43 |

四对分配量均降低，中位数减少 21.25%。墙钟中位数增加 60.18%，CPU 时间减少 1.67%，两项均有较大波动。各组 24 次热扫描的墙钟中位数为 2,016.98 和 2,079.37 ms。不能据此认定启动时间改善，各批百分比也不能相加。原始记录为 `tmp/phase94-report/blake3-control.json` 和 `verify-blake3.txt`。后续 Java 分配、替换目标和取消逻辑的改动未参与这组测量。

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
| 08 重复图片解码/编码 | 部分完成 | `RawYsmModel.RawTexture.convertedPngData`、`RawYsmModelAdapter`、`YSMBinarySerializer` | 同一解析对象内 RGBA/非 PNG 转 PNG 的结果被服务端信息、桥接和序列化共用，不再重复转换 |
| 09 当前玩家优先 | 已完成（第一层） | `ClientEventHandler.onClientTick` 缓存选择、`OpenYsmModelSyncClient.prioritizeLocalPlayerModel` | packet 03 的缓存候选和下载请求把本地玩家当前模型稳定排到最前；选择未到达时顺序不变；未改服务端目录语义 |
| 11a 透明分类像素复制 | 已完成 | `NativeFaces.samplesTranslucent(long, Pixels)`、`ClientModelManager.samplesTranslucentTexel` | 一张图的多几何透明采样共用一个 `Pixels`，不再每个 native 几何新建 4·w·h 副本 |
| 11b 分批贴图上传 | 已完成（阈值） | `ClientModelManager.PENDING_TEXTURE_UPLOADS`、`uploadPendingTextures`、`shouldBatchTextures` | 单纹理同步上传；多纹理模型只有解码像素 ≥8M 才按 tick 预算排队（2 张/4M 像素每 tick），上传完最后一张才标记 ready；小纹理集保持同步，不增加首绘延迟 |
| 10 在途构建内存上限 | 基本完成 | `ClientModelManager` 的 `OUTSTANDING_BUILDS`、`IN_FLIGHT_COMPRESSED_BYTES`、`IN_FLIGHT_PIXELS` | 排队 + 构建中的模型数限制 16；压缩字节预算 64 MiB、解码像素预算 512 MiB（PNG 只读 IHDR 估算）；超预算请求下一帧重试，单个超大模型可在队列为空时独占前进 |
| 13 扫描/冷烘焙/启动 | 已完成 | `ModelScanWork.ScanTree`、`ModelCacheWriter` 冷烘焙统计、`ColdBakeCheck`、`StartupAsyncCheck`、`CommonProxy.preInit` | 每个扫描根只 capture 一次目录树；冷 reload 为所有发现模型写 legacy MD5 / OpenYSM 哈希客户端载荷缓存，热 reload 零重写，源字节变化重新烘焙。NativeLoader 在扫描派发前加载；专服 `startDedicatedReload` 立即返回、后台扫描，扫描期间登录的玩家先挂起，目录发布后补发同步；客户端/集成服仍同步以保护 `LocalModelLoader`。客户端几何/动画磁盘缓存按实测保持默认关闭 |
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
- 扫描期间登录的玩家由 `sendRequestSyncModelMessage` 放入 `STARTUP_PENDING_SYNC`，目录发布后统一补发
  `RequestSyncModel`；异步失败则回退同步 `reloadPacks()`。
- 客户端/集成服仍走同步 `reloadPacks()`，因为 `LocalModelLoader` 在客户端 init 就要读本机目录，不能看到空目录
  后消耗一次性启动标记。

`StartupAsyncCheck`（`STARTUP_ASYNC_RESULT pass=6 fail=0`）：

```text
PASS 13 native preload has a status before scanning
PASS 13 dedicated reload returns while scanning
PASS 13 dedicated preInit does not wait for the full scan (141 ms)
PASS 13 async startup reload completes
PASS 13 async reload publishes the model catalog
PASS 13 async reload still performs the cold bake
[YSMU-PERF] startup async returnedMs=141 models=27 elapsedMs=6483
```

专服 `preInit` 141 ms 返回，后台扫描约 6.5 s 完成并发布 27 个模型；扫描仍完成冷烘焙。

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
| `loadingPerfCheck` | `LOADING_PERF_RESULT pass=27 fail=0`
| `defaultModelLoadCheck` | `DEFAULT_MODEL_LOAD_RESULT pass=11 fail=0` |
| `projectionCacheCheck` | `PROJECTION_CACHE_RESULT pass=9 fail=0` |
| `catalogSidecarCheck` | `CATALOG_SIDECAR_RESULT pass=23 fail=0` |
| `textureUploadBatchCheck` | `TEXTURE_UPLOAD_BATCH_RESULT pass=4 fail=0` |
| `decryptWorkspaceCheck` | `DECRYPT_WORKSPACE_RESULT pass=33 fail=0` |
| `indexLockScalingCheck` | `INDEX_LOCK_SCALING_RESULT pass=8 fail=0` |
| `coldBakeCheck` | `COLD_BAKE_RESULT pass=7 fail=0` |
| `startupAsyncCheck` | `STARTUP_ASYNC_RESULT pass=6 fail=0` |
| `catalogProjectionCheck` | `CATALOG_PROJECTION_RESULT pass=9 fail=0` |
| `reloadModesCheck` | `RELOAD_MODES_RESULT pass=42 fail=0 models=28` |
| `catalogScanCheck` | `CATALOG_SCAN_RESULT pass=11 fail=0 models=26 ownerTurns=176–222` |
| `reloadConnectionCheck` | `ASYNC_RELOAD_RESULT pass=23 fail=0` |
| `performanceCheck` | `PERFORMANCE_RESULT pass=1119 fail=0 corpus=154`，动画检查 48972 项通过 |
| `portReviewCheck` | `PORT_REVIEW_RESULT pass=58 fail=0` |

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

`catalogSidecars=25` 证明本轮 25 个模型都走了“只读加密侧车、延迟内容解析”的路径；所选模型仍在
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
`cacheHits=25`、`catalogSidecars=25`，说明同一客户端进程第二次同步只读加密侧车建立目录，没有重新下载
或反序列化完整载荷；第二次同步在 `cache registration complete` 上比第一次晚 **6.1 s**（含 3 s 主动等待），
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

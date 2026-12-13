# Round 2 Phase 0：加载阶段测量基线

基线为 `perf-baseline-round1`（代码 `cace63b` + CI native 库，HEAD `86c8923`）。
本轮只增加测量点，不改变加载、发布、缓存或渲染决策。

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

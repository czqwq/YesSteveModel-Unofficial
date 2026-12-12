# 手部动画来源版本兼容：移植与独立实机验证

日期：2026-12-06。工作分支 rust，基线 a823bc2；本次未提交或改变暂存状态。

## 结论与上游依据

此前攻击审查留下的 originVer / file-hand-loop 缺口已补齐。规则按上游实现：

| 动画来源 | 持物 hold | 使用 use | 挥动 swing |
| --- | --- | --- | --- |
| 来源索引 <19，模型自己的片段 | 强制 LOOP | 强制 LOOP | 强制 PLAY_ONCE |
| 来源索引 >=19 | 文件声明 | 文件声明 | 文件声明 |
| 从默认动画存储回退取得的片段，任意来源版本 | 文件声明 | 文件声明 | 文件声明 |

19 对应 2.4.2-snapshot-32，不是容器格式号。未声明版本的源文件夹按当前 3.0.0；
历史二进制布局没有来源字段时按历史索引 0。既有 1.7.10 格挡适配仍保留。

上游路径以 `tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/` 为根：

- `format/schema/model/ModelOriginVersion.java:10-57`：完整历史表、版本比较、阈值与默认回退例外。
- `client/animation/predicate/IAnimationPredicate.java:26-33` 及同目录 MainhandPredicate:44-61、
  OffhandPredicate:33-46、UsePredicate:26-47、SwingPredicate:44-70：调用位置与重载时机。
- `format/parser/RawModelAssembler.java:82-85,119-125`：源文件夹的默认值与 originVer。
- `src/main/proto/manifest/info/properties.proto:9`（相对上游根目录）：MXC 来源字段。
- `tmp/YesSteveModel-Native-dev/modules/legacy/src/v3/container/decoder.cc:1205-1207`：
  format >=27 在模型信息尾部读取来源索引；Java `natives/legacy/LegacyFormalModelMapper.java:41-43` 映射版本。
- `model/resource/client/render/ModelRenderTargetLoader.java:375-379` 及
  `model/resource/client/AnimationStore.java:223-228`：默认来源由存储解析返回，不能提前复制成模型自己的内容。
- `geckolib3/core/controller/AnimationPlayer.java:139-153` 与 `CodedAnimationController.java:80-85`：
  相同请求保留已结束状态；显式重载/打断后允许再次播放。

## 实现

来源版本从 folder/MXC/legacy 读入 RawProperties，经同步及 JSON/结构化几何进入实际绘制模型的
`ysm_origin_version`，hold/use/swing 共用兼容 helper，并在当前 animatable 自身动画域查询 fallback。
复用 FML 既有 Maven 版本比较器，无新增版本库依赖。

旧字段 footer.version 原本就是来源索引，现将其读取位置移到模型信息尾部，公开别名保留，
没有额外重复的线字段。真实加密 LaPluma 包用于校验 footer 对齐，避免仅靠成对写入/读取的测试自证。

缺失的模型自有动画文件保持空，由既有 AnimationStore 回退提供默认动画并保留来源。
普通使用仅在使用开始时重载；引擎保留相同已完成请求，显式 STOP 打断运行中播放时重新允许载入。
未增加延时门控或额外触发记录表。native v1 blob ABI 不变，其 Java 接口流式读取几何 description 补入 host 元数据。

缓存 bake 版本为 15，清掉旧语义及失败的中间版本 14；NETWORK_PROTOCOL 为 14，混用旧端会按现有握手拒绝。
客户端与服务端应一起更新。

## 回归与独立 Debug Capture

所有 Gradle 调用均申请自动授权，使用仓库 `gradlew.bat` 与已有 `D:\gradle_cache`，未拷贝 wrapper/home/cache。

| 验证 | 结果 | 证据 |
| --- | --- | --- |
| handLoopCheck r3 | 65 PASS / 0 FAIL | tmp/hand-loop-check-20261206-r3.log |
| 同轮 portReviewCheck | 58 PASS / 0 FAIL | 同上 |
| 独立客户端三组兼容模型 r4 | 69 PASS / 0 FAIL | tmp/capture-hand-loop-20261206-r4-console.log |
| 同轮三个真实模型攻击回归 | 32 PASS / 0 FAIL | 同上 |

解析回归包含全部 34 个历史版本、阈值/空值/版本间隔/build metadata、默认回退例外、
folder/MXC/legacy/同步与两种几何桥接。真实 LaPluma 解析为 2.5.2 / index28，导出时间戳 1765791775，
footer flag/random/time 保持对齐。

r4 单独启动客户端，游戏目录为 `tmp/hand-loop-client`，堆上限 3 GiB，通过
`tools/port-review/capture-isolated.gradle` 配置正常 runClient25；不手工拼运行类路径。
启用 `YSMU_DEBUG_HAND_LOOP=1` 和 `YSMU_DEBUG_ATTACK=1`，关闭音频专项及普通广泛相机流程。
目标为 review_hand_old、review_hand_new、review_hand_fallback、4_default_controllers、LaPluma2.5.3、05_magical。

兼容测试通过真实持弓、宿主右键使用和左键空挥触发，读取实际控制器片段、请求覆盖、
文件 loop、生效 loop、fallback 来源、骨骼变化和晚期播放状态：

| 模型 | 持物晚期 | 使用晚期 | 挥动晚期 | 检查 |
| --- | --- | --- | --- | --- |
| review_hand_old（18） | Running，5 次回绕 | Running，4 次回绕 | Stopped，停在 10 tick | 23/0 |
| review_hand_new（19） | Stopped，停在 10 tick | Stopped，停在 10 tick | Running，4 次回绕 | 23/0 |
| review_hand_fallback（18） | 文件 HOLD_ON_LAST_FRAME，停留 41.666 tick | 文件 HOLD_ON_LAST_FRAME，停留 20 tick | 文件 PLAY_ONCE，Stopped 于 7.5 tick | 23/0 |

循环播放器在回绕后也可能报告 finished=true，因此循环检查使用 Running 加实际回绕。
单次播放的测试断言允许 finished 或 Stopped，本次另人工核对日志，三个对应单次路径实际均为 Stopped。
回退模型没有把默认动画误标成自己的片段。

真实模型回归：

| 模型 | 结果 | 实际证据 |
| --- | --- | --- |
| misc/4_default_controllers | 11/0 | 单击仅一次连击触发；连点进入 attack1/attack2/attack3；37 个姿态通道变化 |
| LaPluma2.5.3 | 10/0 | 加密包正常载入；parallel_5 与武器片段进入实际引擎；68 个姿态通道变化 |
| wine_fox/05_magical | 11/0 | 空手/持剑长片段在宿主挥手标记清除后继续；73 个姿态通道变化 |

三者均接纳 7 次宿主挥动，停止点击后宿主退出挥手状态，单次片段结束。
共保存 27 张截图至 `tmp/capture-hand-loop-20261206-r4/screenshots`；抽查旧版使用、LaPluma 持剑、
wine fox 持剑截图。静态截图用于确认模型与画面，循环/停止结论来自动态引擎采样。
LaPluma 持剑截图右侧有模型几何遮挡，不能据此声称全视角画面均已确认。
客户端自行保存退出，Gradle BUILD SUCCESSFUL；验收同时检查探针结果，不以 Gradle 成功代替断言。

## 失败轮次与边界

- r1 客户端有 3 项失败，且真实 LaPluma footer 拒绝；发现重复来源字段、默认动画来源丢失、
  相同单次请求自动重启和测试误用 finished 标记，修复后才进行上述验收。
- r2 在探针开始前因 Windows 1455 / 内存提交不足失败，不作为功能测试结果。
- r3 独立启动脚本参数时序错误，客户端未启动；更正为由任务从 workingDir 推导 gameDir 后 r4 成功。
- 本轮为单客户端加集成服务端，主手第三人称；没有副手动态、远端多人、受击实体及所有 fp.arm 脚本的穷举。
- 未穷举可选模组、所有武器、格挡与所有上游功能。来源兼容 helper 的副手入口已静态接线，不能称为副手实测。
- 日志仍有 LaPluma `Contrl_Idle` 缺失片段、无法由 1.7.10 物品分类器直接选中的包自定义后缀，
  及开发启动环境告警；不是零警告验收。原 Opus 专项仍以 OPUS_VALIDATION.md 的独立通过轮次为准，本轮未重跑音频。

已从原 `run/client/config/ysmu/custom` 清除本任务加入的三个 review_hand_* 目录；
隔离运行目录、生成夹具与捕获证据保留在 tmp，不影响用户原模型目录。

## 最终构建与交付包

授权执行本地 `gradlew.bat build --console=plain`，使用既有 `D:\gradle_cache`。
`tmp/hand-loop-final-build-20261206.log`：BUILD SUCCESSFUL，3m45s。
build 自身的 test 为 NO-SOURCE；专项回归结果来自前述 handLoopCheck / portReviewCheck 与真实客户端探针。
捕获验收后生产代码仅调整 import 排序、空行与缓存版本说明，行为实现未再变化。

- 发布包：`build/libs/ysmu-pre-3.2-rust-rust.3+a823bc25ba-dirty.jar`
- 大小：35,283,327 bytes。
- SHA-256：`1427564F56FCCC3CDF3D4AEC92401D8DA3D784B4D43A1D65D2E7E7D911998F95`
- 检查 ModelOriginVersion、AnimationManager、AnimationController、CodecOpus 与重定位后的 OpusDecoder，
  class major 均为 52（Java 8）。Concentus licence 存在，没有原包名的 Concentus 类。

本包校验取代旧音频验收快照的哈希；音频运行时仍以其独立实测记录为证据。

2026-12-06 后续末影龙娘姿态修复重新生成了同名发布包；上述大小与哈希保留为本轮历史快照。
当前交付包校验与修复后的69项循环兼容、32项其他模型攻击回归，见
[DRAGON_SWORD_POSE_VALIDATION.md](DRAGON_SWORD_POSE_VALIDATION.md)。

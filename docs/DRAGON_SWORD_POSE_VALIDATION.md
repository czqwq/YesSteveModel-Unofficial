# 末影龙娘持剑腿部扭曲：诊断与修复

日期：2026-12-06。对象为用户指定的
`run/client/config/ysmu/auth/末影龙娘__属性未知__IP未知__哥斯拉__2.6.2.ysm`。

## 结论

本次可复现的持剑扭曲来自 YSMU 动画混合语义错误，不是模型损坏。
该错误机制在本轮来源版本/攻击改动前的 HEAD a823bc2 已存在；getter 的 blame 指向
5a2de222（内置引擎合并提交）。没有运行完整历史客户端来断言它首次可见的具体版本，
但同一当前代码只改一处混合判定的实机 A/B 已确认本次原因。

原始模型未修改；与隔离副本相同的 SHA-256 为：
`3802DDEFFBE387831657B72A197315CE6F92B1EADD304E2C399C97E4AA643BF8`。
生产解析器读出的容器格式为31，来源版本2.6.0；文件名中的2.6.2不是解析出的行为版本。

## 模型与上游的实际机制

- 模型的 `arm` 集 `hold_mainhand:sword` 是空骨骼的 HOLD_ON_LAST_FRAME 占位片段。
- 真正全身持剑姿态由自定义 `player.parallel_2` 状态 `hold_sword_idle` 播放同名片段，
  涉及198根骨骼；它和主 idle 都包含腿部旋转。
- 上游根为 `tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/`。
  `geckolib3/core/controller/HybridAnimationController.java:30-36,60-65,94-99,112-113`
  将 blendRotation 委托给当前活动控制器；该开关仅传给 coded 分支。
- Bedrock 分支使用 `IAnimationController.java:86-87` 的 false 默认值，覆盖下层姿态。
  `CodedAnimationController.java:221-223` 则仅在 RUNNING 时对旧式并行片段相加。
  消费在 `geckolib3/core/processor/AnimationProcessor.java:98-105,121-132`。
- 本地把并行槽位的 additiveRotation 标志无条件用于两种分支，导致主 idle 与全身持剑片段相加。

修复只在 `AnimationController.isAdditiveRotation` 按当前分支回答：
`additiveRotation && !concurrentMode && animationState == Running`。
concurrentMode 是移植已有的活动 Bedrock 分支，不新增状态、不按模型名称修补生产逻辑。
隐式 coded 并行片段仍保留运行时相加；自定义状态机覆盖下层。

## 实机 A/B

均通过自动授权的本地 gradlew、已有 `D:\gradle_cache` 与正常 runClient25 任务启动。
使用 `tmp/dragon-client` 独立游戏目录、3 GiB 堆；没有复制 Gradle home/cache/wrapper 或手拼类路径。

首轮隔离目录按 auth 根加载，因新测试玩家没有授权而未能选择模型；该轮不作为姿态验收。
后续只将隔离副本移到隔离 custom 根，通过普通自定义模型入口加载；原始 auth 文件、配置、存档不动。

| 关键分量 | 修复前实际值 | 修复前持剑输出加绑定值 | 额外误差 |
| --- | ---: | ---: | ---: |
| LeftLeg Y | 1.553369761 rad | 0.777550936 rad | 44.45° |
| RightLeg Z | 1.533053398 rad | 0.750683725 rad | 44.83° |

修复前日志：`tmp/capture-dragon-before-20261206-r2-console.log`。
实际选择 hold_sword_idle，parentAdditive=true，姿态检查0通过/1失败（预期暴露缺陷）。
截图复现用户所示的重复腿部扭转。Gradle成功不等于该轮姿态通过。

修复后最终日志：`tmp/capture-dragon-after-20261206-r2-console.log`。
实际选择相同片段，parentAdditive=false；AllBody、LeftLeg、RightLeg、LeftLowerLeg、RightLowerLeg
共15个旋转分量与实际作者动画输出加绑定值一致，最大误差0，姿态检查1通过/0失败。
抽查最终持剑截图，重复扭转消失，模型作者原本的非对称站姿保持。

![修复前后](../tmp/dragon-investigation/sword-pose-before-after.png)

图左为修复前，右为修复后；采样时间并非同一动画时刻，动态误差结论来自各自同帧的引擎数值。

## 攻击与其他模型回归

| 检查 | 结果 | 日志 |
| --- | --- | --- |
| 末影龙娘持剑专项最终复测 | 1/0，15个分量误差0 | capture-dragon-after-20261206-r2-console.log |
| 末影龙娘空手/持剑/连击 | 10/0 | 同上 |
| 三组来源版本/默认回退模型 | 69/0 | capture-dragon-after-20261206-console.log |
| 4_default_controllers / LaPluma2.5.3 / 05_magical 攻击 | 11/0 +10/0 +11/0 | 同上 |

日志均位于 tmp。末影龙娘接纳7次宿主挥动，实际进入 hold_sword_attack_1/2/3
及 hold_sword_attack_1_reset，471个姿态通道变化；停止点击后宿主退出挥手。

第一轮修复后综合测试的末影龙娘攻击曾为9/1，不能称整轮全通过：旧探针要求所有挥剑片段单次结束。
该包 `swing:sword` 明确声明 loop=true，只有 t0 写 v.Swing_sword=1，无骨骼且未声明时长。
上游 `geckolib3/util/json/JsonAnimationUtils.java:141-168` 在无骨骼关键帧时推导 Float.MAX_VALUE，
`IAnimationPredicate.java:26-33` 对新版模型保留文件循环。因此其触发播放器保持运行是模型声明的行为。
修正探针为：有效循环片段验证仍为 Running；单次片段继续验证完成/停止。最终独立复测10/0。
这只调整显式启用的测试预期，生产动画规则未为测试改变。

## 边界与交付

单客户端、集成服务端、第三人称主手；不是所有模型、可选模组、副手与多人场景的穷举。
未运行原生1.20客户端做逐像素比较；上游对照为代码，修复验收为本地实际作者输出与最终骨骼值。
最终轮保存了6张截图。退出时日志尾有一行无堆栈的 `Exception in thread "Client Shutdown Thread"`，
未定位其来源；进程返回0、Gradle成功，姿态与攻击断言在退出前完成。不将本轮称为零告警或完全干净退出。
其他包缺失片段/开发环境日志与本次姿态缺陷分开记录。

最终授权构建使用本地 `gradlew.bat build --console=plain` 与既有 `D:\gradle_cache`，
`tmp/dragon-final-build-20261206.log` 记录 BUILD SUCCESSFUL，2m27s。build 的 test 为 NO-SOURCE；
功能验收依据上面的真实客户端探针。捕获之后生产源码仅补充注释，没有再更改行为。

- 发布包：`build/libs/ysmu-pre-3.2-rust-rust.3+a823bc25ba-dirty.jar`。
- 大小：35,293,709 bytes。
- SHA-256：`1891B6E2751676FEE5CBB1D610F64BBBB656F66BE5B0272903827EDAA88A8FDC`。
- 抽查根目录的 AnimationController、AnimationManager、ModelOriginVersion、CodecOpus 与重定位后的
  OpusDecoder，class major 均为52（Java 8）；多版本目录 `META-INF/versions/21` 中对应现代版本为65。
  Concentus 许可证与重定位解码器存在。音频运行时仍以原 Opus 专项记录为准，本轮未重跑音频。
- 最终复核原始模型 SHA-256 仍为本文开头记录的值；没有改动原包。

此校验值取代 HAND_LOOP_COMPAT_VALIDATION.md 中同名文件的历史快照。
未执行 git add 或 commit，保留工作区原有暂存/未暂存修改。

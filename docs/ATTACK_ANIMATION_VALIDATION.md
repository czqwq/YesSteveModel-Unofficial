# 攻击动画调用链审查与实机验证

本次以工作区 `tmp/YesSteveModel-dev-1.20` 为上游，检查真实客户端左键、主副手条件选择、
模型时间线、Bedrock 状态转移和引擎骨骼输出。验证入口只在 `YSMU_DEBUG_ATTACK=1`
及 Debug Capture 同时启用时运行，不改变普通启动流程。

## 调用链与上游对应

| 环节 | 本地 | 上游与结论 |
| --- | --- | --- |
| 左键输入 | Minecraft `func_147116_af` → `EntityLivingBase.swingItem` → `isSwingInProgress` / `swingProgressInt` | 1.7.10 宿主入口；攻击实体与空挥都先调用 swingItem。捕获直接调用真实左键方法，不直接播放指定片段。 |
| 控制器顺序 | CustomPlayerEntity.registerControllers：pre_swing → swing_controller → post_swing | `client/controller/collections/PlayerControllerCollection.java:54-56`，顺序一致。 |
| 条件选择 | AnimationManager.predicateSwing → BackhandCompat.swingingArm → ConditionManager.getSwing → ConditionalSwing.doTest | `client/animation/predicate/SwingPredicate.java:50-69`；`condition/ConditionalSwing.java:29-95`：主副手分表，物品 id → 标签/矿辞 → 内部类别/使用动作，最终 swing_hand / swing_offhand。矿辞与 Backhand 是宿主适配。 |
| 新挥动重播 | markSwingStart 检测活动上升沿及进度重置，再重载 swing 控制器 | `SwingPredicate.java:51-55` 与 `geckolib3/model/EntityStateTracker.java:39-52`，每次挥动重载。1.7.10 连点会将递增计数重置为 -1，因此额外识别计数回退。 |
| 模型变量 | 模型片段 timeline 写变量；控制器读共享的实体/模型作用域 | 上游 `builtin/misc/4_default_controllers/animations/arm.animation.json:15-19` 的 swing:sword 写 v.swing_sword；`controller/main_controllers.json:267-321` 消费并在 on_exit 清理。宿主不得额外合成或清零这些变量。 |
| 状态机 | OpenYsmPlayerControllerRuntime 按声明顺序检查转移，执行 on_exit/on_entry，再交接并发条目 | `geckolib3/core/controller/BedrockAnimationController.java:244-275`；片段完成状态参与 q.all_animations_finished。 |
| 收招与结束 | 原版挥手标记清除后继续现有片段；完成后保持停止，直到下一次请求/重载 | `SwingPredicate.java:70` 的 CONTINUE；`AnimationPlayer.java:185-205` 的结束过渡/IDLE。 |
| 第一人称 | CustomFirstPersonArmEntity 独立 animatable、fp.arm 控制器及动画域 | `client/controller/collections/FPArmControllerCollection.java:22-34`。上游没有把身体 swing 控制器直接套到手臂；第一人称响应由该域的模型脚本/片段决定。 |

## 本次修复

1. 本地在原版挥手标记结束后返回 STOP，截断长攻击片段与后续时间线。改为上游的 CONTINUE。
2. 本地控制器运行时额外合成并逐帧清理 `v.swing`、`v.swing_sword`、`v.swing_end`、`v.jump`，
   干预包自身时间线。删除该合成器及无用的挥动采样字段，仅保留共享变量同步。
3. 放行收招后，实机发现本地引擎会把已结束片段再次置为 Running；因为结束时已清空事件集合，
   零时刻的连击指令被重复执行，单次点击会推进下一段。按上游 AnimationPlayer 的 IDLE 语义，
   已完成且无新请求/重载时保持停止，并在终结分支标记完成。未添加延时或额外的触发记录表。

上述第 3 项为内置引擎相对 GeckoLib 快照的有意修改，亦记录于 PROVENANCE.md。

## 验证

启用 `YSMU_DEBUG_CAPTURE`、`YSMU_DEBUG_MODELS=review_opus,4_default_controllers,LaPluma2.5.3,05_magical`、
`YSMU_DEBUG_FEATURES=0`、`YSMU_DEBUG_OPUS=1`、`YSMU_DEBUG_ATTACK=1`，通过本地 gradlew 授权启动。

捕获用真实左键入口执行空手单击、钻石剑单击和每四个实际绘制 tick 一次的连续点击，读取引擎实际
片段、并发子播放器、模型声明状态名、宿主挥手状态和骨骼变化，并保存各阶段截图。

`tmp/capture-opus-attack-20261206-r6-console.log`：Opus 18 PASS / 0 FAIL；攻击检查共 31 PASS / 0 FAIL。
但 r6 的原有断言未限制单次触发次数，日志揭示额外连段，不能据此宣称攻击行为完全正确。
最终攻击结果：`tmp/capture-opus-attack-20261206-r7-console.log`，**32 PASS / 0 FAIL**：

| 模型 | 攻击断言 | 连击证据 | 最大变化姿态通道数（旋转/位移） |
| --- | --- | --- | ---: |
| misc/4_default_controllers | 11 PASS / 0 FAIL | 单次点击只进入 attack1；连续点击进入 attack1/attack2/attack3；7 次宿主挥动被接纳 | 38 |
| LaPluma2.5.3 | 10 PASS / 0 FAIL | parallel_5 的 swd1/swd2/swd3 与 swing:sword_up/down/jump 实际进入引擎；7 次宿主挥动被接纳 | 67 |
| wine_fox/05_magical | 11 PASS / 0 FAIL | 空手/持剑实际播放；两项长片段在原版挥手标记清除后继续推进；7 次宿主挥动被接纳 | 79 |

三者均验证停止点击后宿主退出挥手状态、单次片段完成。短片段的收招断言显式跳过，
不当作通过；长片段收招的动态证据来自 wine fox。
截图在 `tmp/capture-opus-attack-20261206-r7/screenshots/model{1,2,3}_attack_{empty,sword,combo}.png`。
普通捕获也完成四个模型的相机、移动、头部与可用的箭矢路径。实测并非全部功能的穷举。

r7 同轮 Opus 替换跟随检查在固定时刻采样失败（12 PASS / 1 FAIL），不把整轮称为全通过；
其音频部分在 r8 专项复测 18 PASS / 0 FAIL，见 OPUS_VALIDATION.md。r8 仅修改显式启用的
音频捕获等待条件，攻击生产实现与 r7 一致。

## 后续兼容修复与验证边界

- 上游 `client/animation/predicate/IAnimationPredicate.java:26-33`、
  `format/schema/model/ModelOriginVersion.java:26,34-35` 根据模型 originVer 与默认回退来源，选择
  文件声明的 loop 或兼容覆盖。`FILE_HAND_LOOP=19`（2.4.2-snapshot-32）。该缺口现已补齐：
  来源版本贯穿解析、缓存、同步和实际绘制模型；hold/use/swing 共用来源兼容入口。
  独立 r4 实机捕获验证三组受控模型 69 PASS / 0 FAIL，并对本报告三个真实模型重新执行攻击检查，
  结果为 32 PASS / 0 FAIL。详情与失败轮次记录见 [HAND_LOOP_COMPAT_VALIDATION.md](HAND_LOOP_COMPAT_VALIDATION.md)。
- 实测为单客户端与集成服务端，左键空挥主手；没有受击目标、独立远端客户端或副手攻击的动态断言。
  Backhand 与副手条件表已静态核对，不能把静态核对称为副手实测通过。
- 普通相机捕获包括第一人称手臂，但攻击专测为第三人称；没有声称每个模型 fp.arm 的攻击脚本均已验证。
- 骨骼变化证明姿态在变化；与实际攻击片段及状态机记录结合评估，不单独以像素变化作为攻击正确的证明。
- 本轮未穷举每个模型所有武器、跳劈、潜行攻击、格挡和可选模组兼容。
- 日志仍有 LaPluma 的 `Contrl_Idle` 缺失片段警告（包中既有名称）及启动期 GL 1281，
  没有据此声称整次客户端零警告；攻击专测的片段选择与姿态断言仍分别保留其实际结果。

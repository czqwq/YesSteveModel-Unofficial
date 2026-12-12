# 2026-12-06 YSMU 移植审查修复与实机验证

本次修复基于工作区分支 `rust`、起点 `a823bc2`，对照本地
`tmp/YesSteveModel-dev-1.20`（观察到的上游 HEAD 为 `15c2c25f`）。更改未提交。
验证通过项目自身 `gradlew.bat` 和本机已有缓存进行；每次编译或启动客户端均申请了工具自动授权。
没有复制 Gradle home 或 wrapper。

## 四项修复

| 审查问题 | 修复 | 依据 |
| --- | --- | --- |
| 握手或更换世界期间，模型设置可能错误走本地执行路径 | `ServerSwitchState` 读取 FML 的 REGISTER/UNREGISTER 事件，将通道存在性绑定到 `NetworkManager.channel()`；配置回复也绑定到同一连接 | 上游 `network/NetworkHandler.java:61-63` 的连接级通道查询；宿主 `build/rfg/minecraft-src/java/cpw/mods/fml/common/network/handshake/ChannelRegistrationHandler.java:20-29` |
| `EntityModelRenderApi.isModelLoaded` 将尚未构建的模型当作就绪 | 与外部绘制入口共用 `selectDrawn`，检查实际几何，允许已有 applied 模型，不以 intrinsic default 代替不可用的外部覆盖 | 此 API 是移植自身接口；依据其现有 `doRenderModel` 行为，未给上游发明新的就绪语义 |
| 模型源缺少 `.7z` 和 `.mxc` | 7z 走现有有界暂存与目录解析；MXC 校验容器、BLAKE3、版本和预览，将目标、几何、纹理、动画等转换到现有 RawYsmModel/同步路径 | 上游 `model/catalog/source/ModelSourceDiscovery.java:158-186`、`format/container/AssetContainerReader.java:43-210`、`ChunkDecoding.java:19-65` 与 CC0 `src/main/proto` |
| 旧平铺格式丢弃 `arrow.json` / `arrow.png` | 三条读取路径均保留独立 `projectile_arrow`，可选箭矢动画单独索引，箭矢纹理不进入玩家皮肤列表，不完整配对被拒绝 | 上游 `format/parser/LegacyManifestBuilder.java:22-76` |

MXC 适配支持 container `0.1.0-unstable` / model schema `0.1.1-unstable`。
不支持的版本和无法在现有配置表中表达的写入程序会明确拒绝。
首次实机验证暴露了 MXC 几何未设置旧同步所需类型的错误（`Unknown model type: 0`）；
现已为身体、手臂和动画域设置相应类型，并新增二进制同步往返检查。
`OPEN_YSM_BAKE_VERSION` 已升至 13，避免复用旧烘焙载荷。

## 自动回归检查与构建

最终命令：

```powershell
.\gradlew.bat --offline portReviewCheck assemble
```

结果：`PORT_REVIEW_RESULT pass=58 fail=0`，随后 `BUILD SUCCESSFUL`。
日志：`tmp/port-review-final-build-console.log`。
可重复测试源：`tools/port-review/com/fox/ysmu/model/resource/mxc/PortReviewCheck.java`。

最终产物：`build/libs/ysmu-pre-3.2-rust-rust.3+a823bc25ba-dirty.jar`（34,757,442 字节）。
SHA-256：`E1F8FDD08CD721C6955AF058D49B1DD49F32F40761E3ABC43A83B07D8179E8F1`。
检查产物确认 SevenZFile、XZ、BLAKE3 依赖已重定位打包；基础 MXC reader 类文件版本为 52（Java 8）。

覆盖内容：

- 连接注册前没有继承的通道事实；REGISTER 在配置回复前生效；另一个连接不继承；无关通道不影响；UNREGISTER 撤销。
- 平铺目录、旧加密包的条目读取器、OpenYSM 平铺目录读取器均保留箭矢；缺半边被拒绝；可选箭矢动画保留；箭矢不作为皮肤。
- ZIP/7z 的九个条目字节与原始模型一致；上传校验通过；7z 路径越界条目被拒绝。
- MXC 身体、手臂、箭矢的面数据与原始资产一致；纹理字节一致；动画 tick 转换、关键帧和单次播放语义一致。
- MXC 经过实际二进制同步编解码后，身体、手臂、箭矢和动画域仍存在。
- MXC 对齐填充可读；损坏的前导区、载荷哈希、预览及截断数据被拒绝。
- portable 浮点常量转换为现有解释器可读的十进制并实际求值；未知节点、非法 UTF-8 被拒绝。

测试中的加密旧包路径直接调用其解密后的生产条目读取器，不等同于新增完整加密/解密测试。
连接检查使用真实 FML 事件和独立 Netty 通道，不等同于实机反复断线、重生、换维度的压力测试。

## 五个实际模型的 Debug Capture

有效主轮输出：`tmp/capture-port-review-20261206-r2/`，共 96 张截图。
日志：`tmp/capture-port-review-20261206-r2-console.log`。

| 模型 | 走路与跑步姿态不同的骨骼数 | 表情骨骼变化 | 模型设置读回 | 外部渲染 API 检查 |
| --- | ---: | ---: | --- | --- |
| LaPluma2.5.3 | 63 | 18 | PASS | PASS |
| 芙宁娜v3.14中文配音 | 95 | 8 | PASS（含 radio） | PASS |
| wine_fox/05_magical | 104 | 36 | PASS | PASS |
| Endfield_Rossi_v1.1 | 92 | 20 | 普通表单 PASS，跨页 radio 在最终轮复测 PASS | PASS |
| 埃吉尔3.5.1 | 101 | 6 | PASS（含 radio） | PASS |

五个模型各有七种相机/移动截图，包括第一人称手臂；各四项头部方向检查与两项成对角度范围检查，合计 30 PASS / 0 FAIL。
均记录了实际 walk/run 动画及姿态变化，轮盘和设置页也完成捕获。
API 检查每个模型验证：未注册 false、不可用覆盖 false、就绪模型 true、清除覆盖 false。
该检查未强行制造已有载荷但仍停放的中间帧。

主轮 Endfield radio 的 FAIL 来自捕获工具未翻到第二页，并非被计为通过。
修正翻页后，又确认其预设是 action-only radio（read 始终为 0）；
最终改为比较点击后真实变量效果，避免用选择索引误判作者声明的操作。

## 格式与设置专项复测

最终输出：`tmp/capture-port-review-20261206-final/`，52 张截图，18 项头部检查 PASS / 0 FAIL。
日志：`tmp/capture-port-review-20261206-final-console.log`。

| 模型 | 最终证据 |
| --- | --- |
| Endfield_Rossi_v1.1 | 普通表单读回 PASS；跨页预设 actionEffects 与期望的五个变量完全一致；API PASS |
| review_capture_mxc_arrow | 真实服务端箭实体在客户端被跟踪并绑定正确 MXC 模型/纹理，PROJECTILE PASS；身体及第一人称手臂截图可见；API PASS |
| review_capture_7z_arrow | 真实服务端箭实体绑定平铺自定义箭矢纹理，PROJECTILE PASS；身体及第一人称手臂已捕获；API PASS |

另在 `tmp/capture-port-review-20261206-formats/` 中验证了原始平铺目录的真实箭实体，PROJECTILE PASS。
该较早轮次的 MXC 同步失败和 radio 误判由上述最终轮替代，不能把整轮算作全通过。

MXC 测试容器由上游协议和项目内真实 default-boy 身体/手臂、wine-fox 箭矢几何及纹理生成，
不是从上游工具实际导出的用户包。运行时使用的是较早的几何夹具；后来新增的动画夹具通过上述 58 项检查及同步往返，未再次启动客户端播放。

人工查看的代表截图包括：

- `tmp/capture-port-review-20261206-final/screenshots/model1_projectile.png`：MXC 自定义箭矢及身体。
- `tmp/capture-port-review-20261206-final/screenshots/model1_shot6_tpv0_fov70.png`：MXC 第一人称手臂与 HUD。
- `tmp/capture-port-review-20261206-final/screenshots/model0_modelconfig_radio_after.png`：Endfield 跨页预设界面。
- `tmp/capture-port-review-20261206-formats/screenshots/model1_projectile.png`：平铺目录箭矢。
- 主轮五个模型的正面图，以及 LaPluma/wine-fox 的第一人称图。

捕获工具同时修正了三个验证问题：只在新绘制帧之后推进界面、第一人称保留 vanilla 手臂渲染所需 HUD 开关、设置操作等实际值回传后再截图。
这些入口仅在启用 Debug Capture 时运行。
结束后已从 `run/client/config/ysmu/custom` 清除本次加入的三个 `review_capture_*` 样本；
生成夹具保留于 `tmp/port-review-fixtures`，日志与截图均保留。

## 保留的限制与日志观察

- 本次为单客户端加集成服务端，未测试独立服务器、多玩家权限/同步、反复断线重连、所有载具和所有物品兼容。
- 每个模型执行了代表性移动、头部、表情和设置操作；没有穷举包声明的每一段动画、声音或表单。
- 此轮审查时 MXC 的 OGG_OPUS 播放仍受 G09 限制；后续已接入随包 Concentus 解码器。该后续工作的实际验证见 `docs/OPUS_VALIDATION.md`，不以此前截图代替音频验证。
- 主轮出现一次 LaPluma `Contrl_Idle` 缺失动画警告。既有调查已记录该名称在包内不存在；本次保留此观察，不把日志称为零警告。
- 最终轮在开始模型操作前记录一次 `GL 1281: Invalid value`（Pre render）、启动资源阶段一项缺失纹理，以及 NEI 配置错误。代表模型截图未见对应缺面/缺纹理；尚未定位这些记录的具体调用来源。
- 上述已通过项目可以确认本次修复的实际效果；这些证据不足以证明整个移植的所有行为均正常。

# YSMU 对照 9f11443 的移植与验收

Java 基准为 `tmp/YesSteveModel-dev-1.20` 的 `9f11443f7262b5173316fcd84850b70ba7be7ff2`，增量从 `1de3ddf80c35ff7c11efa412ef186b7608b4dade` 起算。原生基准为 `tmp/YesSteveModel-Native-dev` 的 `6d67a180ee4d8027008aa6f4202426449d8c6dda`。本次复核包括 YSMU 工作树已有的移植，没有更改 TLM。各专题记录包含上游文件、行号和 1.7.10 适配原因。

两端提交之间有 563 个文件变化，其中 275 个位于 `src/main/java`，20 个位于 `src/main/resources`。这些数字描述上游变化范围，不能折算为功能移植率。

## 按功能复核

| 功能 | 本轮核对和补齐的行为 | 工作区依据 |
| --- | --- | --- |
| 骨骼和开放接口 | 两类事件传递当前贴图、图层顺序、渲染上下文和透明类型，保留旧构造。头部、主副手和 TaCZ 仅绘制活动挂点，回调后重新绑定身体贴图 | [事件和挂点](../.agent/phase91-bones.md) |
| 通用片段和表情 | 从宿主给定的文件解析片段，应用实际骨骼姿态，保护头部并还原图层。调用由宿主发起 | [宿主验证](../.agent/phase89-host-verification.md) |
| 玩家及第一人称控制器 | 按声明扩展与回收具名槽，分支中的可选模组条件不再屏蔽整组。保留显式配置为零时的禁用行为 | [控制器](../.agent/phase91-controllers.md) |
| 光照、子模型和粒子 | ysmGlow 前缀、逐骨骼光照和恢复，箭和载具的分面、透明排序、子目标默认贴图、源版本、世界坐标和粒子旋转 | [发光](../.agent/phase91-gfx.md)，[子模型](../.agent/phase91-entities.md) |
| 查询和音效 | 披风摆动、相对方块名与标签、控制器分发，区分字符串和数值音效标识，跟随原版暂停和清理直接音源 | [查询](../.agent/phase91-molang.md)，[音效](../.agent/phase91-media.md) |
| 握手、选模和漫游 | 未应答的指派下发空字典，连接固定漫游策略。同身份纹理失效交由模型解析。偏好字段增量和按需快照，写入校验失败不打断选模 | [选模](../.agent/phase91-selection.md)，[偏好](../.agent/phase91-delta.md)，[授权](../.agent/phase90-authority-export.md) |
| 目录和传输 | 可选全局模型根，发布前按稳定身份排重，缓存和包来源隔离，限制请求大小，处理重复和重叠分片，拦截连接切换后旧目录发布 | [目录](../.agent/phase91-catalog.md)，[传输](../.agent/phase91-sync.md) |
| 默认动画 | 两条通道比较同一份当前片段表。原始来源与 MXC 导出共用默认动画判定，第一人称、箭和载具按域借用，保留自有动作与漫游字段 | [协商、来源和回退](../.agent/phase93-default-animation-and-global-storage.md) |
| 跨实例存储 | 独立的偏好、转换、下载和烘焙数据库。启动登记消费者，按作用域提交目录与来源，核实权限与内容后复用文件，独占窗口内执行维护 | [SQLite 存储](../.agent/phase93-default-animation-and-global-storage.md)，[平台支持](../native/README.md) |
| 按需下载和扩展异常 | OpenYSM 首次需要模型时按目录身份请求，扩展执行失败按模型身份和发布代次隔离，分离预览仅关闭自身作用域 | [按需传输与错误处理](../.agent/phase92-on-demand-transfer-and-molang-failure-isolation.md) |
| MXC 导出 | 声明资源损坏时停止导出并保留原文件，空匹配保持跳过。对照当前内置资源的编码载荷及历史摘要，仅在有相同域回退时去重 | [严格导出](../.agent/phase91-format.md)，[默认动画](../.agent/phase91-defaultanim.md) |
| 界面和诊断 | 加载提示开关、六个位置和阶段显示，失败卡片和路径复制，观测名转义，网络、实体和存储跟踪 | [界面](../.agent/phase91-ui.md)，[失败卡片](../.agent/phase91-failed-cards.md)，[命令](../.agent/phase91-cmd.md)，[存储](../.agent/phase91-storage.md) |

内置兜底初始化参考 `model/resource/client/ClientModelRenderTargetManager.java:550–566,760–765`。隔离客户端曾在默认几何发布前误报不可用。客户端现在使用已有准备、等待安装、请求构建和失败状态区分等待与终止。等待时保持原版渲染，目录清理打断安装时重新准备。损坏的默认模型仍然报告失败。

手部循环测试使用单独的无版本夹具，另行核对内置 `misc/3_default_boy` 声明的 2.6.5。运行前用 `python tools/port-review/hand-loop-fixtures.py` 生成。专服启动检查保留 5 秒异步返回约束，完整冷烘焙的发布等待为 2 分钟。

## 升级与隔离

* 网络协议为 **19**，YSMU 客户端和服务端需要一起升级。AUTO 在接收目录前比较默认动画表。失配会拒绝普通目录并保留服务端玩家策略，LOCAL 继续使用本地模型。旧路径型授权没有自动转换，需按稳定身份重新授权。旧的 `ignore_auth` 入口已删除。
* OpenYSM 烘焙版本为 23，实例动画缓存为 3，目录旁车为 4，模型索引为 5。首次启动可能重新扫描和烘焙。内置模型清单变化会重新展开 `config/ysmu/builtin`。升级前备份手改的内置模型，用户素材放在 `config/ysmu/custom`。授权排除的内置模型 09、10、17 没有补回。
* Windows 默认数据根为 `%LOCALAPPDATA%/ysm`。可设置位于游戏目录之外的绝对路径 `YSM_HOME`，使用其下的 `model`、`data/preferences-c2.sqlite` 和 `cache/ysmu`。偏好按玩家 UUID 区分，既有实例数据不自动搬迁。没有可选原生入口时保留实例文件缓存，旧 ABI 3 的偏好回退到 `config/ysmu/data`。完整共享功能目前随 Windows x64 库分发。
* 共享缓存的 `catalog-c1.sqlite`、`remote-c1.sqlite` 和 `bake-c1.sqlite` 由 `admission.sqlite`、`consumers.sqlite` 协调。启动扫描完整且没有其他活跃消费者时，按 72 小时间隔尝试清理。`/ysm cache prune-next [all]` 与 `/ysmclient cache prune-next [all]` 安排下次启动维护。`all` 允许清理旧格式，必要索引缺失时保留文件和待执行请求。
* 服务器扫描时，同一稳定身份只发布一个地址。按公开地址的 UTF-8 字节序，先后为 `builtin:`、`global:`、`local:`。随包清单为 26 个内置模型保留身份，即使某个内置来源暂时缺失，自定义副本也不能占用它的身份。副本会出现在冲突报告里，磁盘文件保留。同名但身份不同的全局与本地条目可以并存。仅有旧地址且无有效稳定身份的记录保留原有处理。

## 协议 19 与共享存储的核心验收（029e265 工作树）

* 上游 `SessionCollectionPublication.java:58-102` 和 `ClientAssetTransfer.java:414-432` 按会话发布并撤回目录。1.7.10 的 `/ysm sync` 复用正常的版本请求和目录授权流程，客户端入队时捕获既有同步代次，处理前核对连接、代次和会话。已退役任务不能重置新一轮。摘要表独立核对 407 项，共 29,061 字节。会话检查通过 556 项，覆盖失配、截断、同连接重发和新一轮空目录。
* 参照 `RemoteModelStore.java:156-173,551-606,695-718`、`DirectoryAccess.java:326-350` 和 `ClientAssetTransfer.java:365-390,512-545,568-584`，两条通道重读实例文件时按原绑定验证，只有仍获授权的模型可从共享库恢复。legacy 分片按实际帧容量计算，限制为 128 MiB 和 16,384 个记录。相同区间同内容可重发，冲突和交叠会取消当前接收。旧协议没有独立传输 ID，服务端仍负责停止旧发送。
* 参照 `ServerAssetTransfers.java:549-561,896-905`、`RawModelAssembler.java:420-430,526-546` 和原生 `legacy/src/v3/conversion/projector.cc:932-947,1024-1033`，MXC、历史 YSGP、目录和 ZIP 优先使用作者缩略图，独立生成的预览保留。全局模型的测试使用编码后的 `global:` 身份。目录测试 119 项、全局缓存主测试 140 项、偏好合并 45 项、共享烘焙 33 项、legacy 缓存与分片 84 项、默认动画回退 58 项、维护 46 项均通过。
* `runClient25` 使用新建的 `tmp/phase93-live-mxw2i84w`。参照 `GeoReplacedEntityRenderer.java:157-165` 和 `CustomHumanoidEntity.java:68-82,93-104`，Debug Capture 在世界身体绘制事件内采集骨骼快照。旧探针在还原后才读取，旧数据会被新校验器拒绝。实机四个方向通过，俯仰跨度 80°、偏航跨度 −140°。渲染状态 9 项、攻击 11 项、预览修复 28 项、命令 13 条、导出 2 次、物理样本 24 个及 33 张截图均通过。管理预览未注册或授予受限模型。
* 退出后 6 个 SQLite 文件的只读 `PRAGMA quick_check` 均返回 `ok`。本次集成服的烘焙库没有记录，读写复用由专项回归覆盖。集成服仅验证匹配表。按本轮范围提前停止扩展回归，修正两个测试夹具后仅复跑目录与会话，再完成上述实机验收。未进行独立双端联机和正式发行包验证。仅 Windows x64 同步了新 ABI 3 可选入口。

## 早期验收记录（26b8e07007）

使用仓库的 Gradle Wrapper 和本机缓存离线执行。下列记录对应 `rust` 分支 `26b8e07007` 加本轮工作树。日志位于本机 `tmp` 目录，早期分组运行发现的失败已按项目重跑。

| 验证范围 | 结果和证据 |
| --- | --- |
| 构建与扩展 | `tmp/phase90-reserved.log` 中 `build`、Spotless、Checkstyle、兼容检查 43 项、声明 104 项、提供者生命周期 42 项和执行 28 项通过。Rust 测试 62 项通过、2 项忽略。原生平台检查 82 项，宿主为 Windows x64。普通模式和 `-PcheckBaseClasses` 的打包表达式 2 项与 Molang 3 项均通过，后者见 `tmp/phase90-reserved-base.log`。降级工具仍报告注解处理器使用高版本编译器 API。 |
| 骨骼与动作 | 对 TLM 的 `moreanimation/animation/unknown.animation.json` 执行 `ysmClipCheck`。解析 59 个动作与 9 个结尾表情，完成 1,062 次实际骨骼应用，验证保护头部、恢复图层、变量、插值以及坏片段隔离。独立玩家控制器 93 项、子控制器 129 项、手臂循环 63 项见 `tmp/phase90-suite2.log`，条件 108 项与动画诊断 8 条见 `tmp/phase90-release.log`。 |
| 目录与同步 | `tmp/phase90-dedup.log` 的 17 个任务通过，含冷启动与索引重放 101 项、重载 75 项、扫描报告 52 项、本地会话 489 项、同内容重连 264 项、授权 81 项。`tmp/phase90-reserved.log` 又复验其中 10 项任务，目录扫描 73 项通过，包含优先来源移除后副本恢复和内置身份保留。 |
| 模型与音频 | `tmp/phase90-suite2.log` 与 `tmp/phase90-suite3.log` 中的专项结果包括 14 个历史模型的 1,241 项断言、几何 897 项、MXC 导出 328 项和程序导出 66 项、外部音频 89 项、Opus 69 项和驻留 40 项。 |
| 普通客户端 | `tmp/phase90-live-08` 通过 25 张截图、192 次叠加绘制、24 个物理样本、13 条命令与两次导出。自动验收后又目视发现枕头在脚边，修正床方块朝向后由受限组复验。 |
| 受限客户端 | `tmp/phase90-live-09` 通过。加入内置身份清单后的 `tmp/phase90-live-11` 通过 25 张截图、173 次叠加绘制、24 个物理样本、13 条命令和两次导出。管理员独立预览 `review_locked` 一次，检查当时 `registered=false`、`granted=false`。渲染状态 9 项、攻击 11 项通过。因挥砍片段过短或缺失，额外的尾段断言跳过。见 [选模截图](../tmp/phase90-live-11/picker-contact.png) 与 [睡眠预览](../tmp/phase90-live-11/shots/screenshots/picker_sleep.png)。 |
| Opus 客户端 | `tmp/phase90-live-10/client.log` 的 `[OPUS] RESULT pass=26 fail=0` 覆盖从同步 MXC 取流、循环、多作用域、宿主暂停、恢复、停止与释放。退出前活动和准备中音源、编码和解码字节均为零。早期 `live-07` 退出末尾出现无堆栈的 `Client Shutdown Thread` 异常，后续四次未复现，原因未定。 |

四次客户端均使用独立游戏目录和 `YSM_HOME`，运行开发环境的 `runClient25`。界面测试通过文本框的 `writeText` 和实际搜索更新入口输入内容，覆盖过滤、点击、翻页、换肤、拖拽、复位、停止与坐骑切换。未验证物理键盘和输入法。受限组切换时有两条普通模型尚未加载的警告，等待时保留原绘制，之后完成选模和授权验证。四次运行均未再出现内置兜底初始化误报。

## 实现审查

* 睡眠预览依据 `util/RenderUtil.java:109–131,162,184–198` 和 `geckolib3/geo/GeoReplacedEntityRenderer.java:251–259,299–322`。1.7.10 的直接绘制入口补入睡眠方向，私有预览玩家独立提供睡眠状态。按 1.7.10 `BlockBed.java:24,52–56,146–166`，预览床局部正 Z 为头端。骑乘沿用上游 `util/RenderUtil.java:139–152,238–265` 的偏移和玩家挂点。默认缩放下测试模型骑马时头顶超出预览区域，乘船时鞋尖穿出船侧。未针对单一模型改变缩放和偏移。
* 上游 `model/resource/client/render/AnimationProtoMapper.java:37–42` 保留空骨骼通道动画。移植在诊断时也保留该片段，避免丢失时间线。兼容性测试让生成的检查器在模拟 FML 的加载器中运行，宿主仍核对实际扩展及绑定的精确类身份。相关记录见 [表达式验证](../.agent/phase89-host-verification.md)。
* 原生 `modules/gfx/src/bake/baked_model.cc:459` 保留浮点法线，移植的 `GeoQuad.java:116` 按 Java 规则取整。Rust 的 `geometry/bake.rs:589–592` 先扩宽再取整。读取旧 ABI 3 的网格时仅兼容 `direction == -1` 且分量恰为 `Math.nextDown(0.5f)` 的已知旧舍入差异。此次保留六个平台的 Rust 预编译库，仅更新并验证 Windows x64 物理 DLL。

## 早期成品核对（26b8e07007）

`build/libs/ysmu-pre-3.2-rust-rust.19+26b8e07007-dirty.jar` 为 52,676,785 字节，SHA-256 为 `838d0f97239f5d6d9aebd857157c312c950f3a83d1f9f7f591f43d13d596a59c`。基础类共 6,391 个，最高版本 52，另有 2,731 个多版本类。JAR 中无重复条目，包含两个注解处理器服务、依赖许可及七个原生文件。Windows 物理 DLL 与本机编译的分发件一致，哈希见 [原生库记录](../native/README.md)。

## 仍有差异

1. OpenYSM 首次需要未缓存的模型时，仍按整个加密缓存文件分片。上游 `network/forge/ClientAssetTransfer.java:148–199` 的独立资源块和展示资源分页尚未完全覆盖。
2. 五份非 Windows x64 的预分发库仍缺少共享存储新入口。macOS 的 Foundation 查询已加入 Rust 源码，分发库重编前可通过 `YSM_HOME` 指定全局模型根。内置 default 来自随包资源，其他可编辑的内置目录仍保留 YSMU 的校验和报告行为。
3. 无替换域的旧缓存保留自身片段。新导入的 `arrow` 与 `minecraft:arrow` 依上游规则属于不同匹配组，找不到默认来源时仅停用对应替换目标。多块 Opus 原生解码检查点和共享前缀缓存尚缺。
4. Forge 1.7.10 缺少数据驱动方块标签表，当前支持已有 replaceable 映射。旧数值变量已丢失的空字符串和数值 0 无法还原。扩展执行异常由 1.7.10 共享模型注册表按发布代次处理，内置 default 失败时恢复原版绘制。网络诊断的成功帧只表示编解码成功。
5. 1.7.10 图形管线、鞘翅层、原版粒子寿命和缺少宿主模组的兼容入口仍受平台限制。独立 1.20 互操作、非 Windows x64 原生平台、远程多人服、旧 TLM 成品仍需单独验证。

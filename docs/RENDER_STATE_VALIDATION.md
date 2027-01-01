# 第一/第三人称渲染及管线状态修复验证

日期：2026-12-12；分支 rust，起始 HEAD f6a093761169dfb190518795b89c61d4e2c99fa2。
修复前工作区干净；本轮不暂存、不提交。

## 六处修复

| 缺陷 | 修复 |
| --- | --- |
| GlStateManager 的私有缓存与宿主直接 GL 调用失步 | 所有缓存型 setter 无条件转发到 GL；纹理操作作用于实际活动单元 |
| Pending 切换时手臂把 applied 的 /main 当模型根 | 先还原根 ID，再解析 /arm 和主模型，沿用 applied 的纹理 |
| 发光骨骼切光照时未提交普通顶点，退出还强制开光照 | Java/原生遍历在两侧提交普通批次，并恢复进入时的光照；材质面仍保留联合排序 |
| 材质分区首面为 false 的状态未初始化 | 首面显式建立混合、alpha、光照、polygon offset 和纹理状态 |
| 第三人称受伤层重复绘制，且第二次绕过可见性门控 | 仅保留可见性门内的一次 |
| 受伤层退出无条件开启光照图 | GL 属性栈保留并恢复两纹理单元、活动单元及其他实际进入状态，支持嵌套 |

上游依据与 1.7.10 适配理由见 .agent/render-state-review-fixes.md 和 PROVENANCE.md。
本轮未更改模型资源、动画、材质分类或排序规则。

## 实机与断言

使用自动审核授权的仓库本地 gradlew.bat 和既有 D:/gradle_cache，离线运行。
未复制 Gradle home、wrapper 或缓存。隔离游戏目录为 tmp/render-state-client-20261212，
由既有 tools/port-review/capture-isolated.gradle 配置为 256 MiB–3 GiB 堆。

环境：YSMU_DEBUG_MODELS=05_magical、YSMU_DEBUG_FEATURES=0、YSMU_DEBUG_RENDER_STATE=1。
客户端实际加载 Forge、Angelica、Backhand、YSMU 原生库；模型为内置 wine_fox/05_magical。

日志：tmp/render-state-validation-20261212-r3.log。

| 状态专项 | 结果 |
| --- | --- |
| 外部 GL 改动后重设光照、alpha、深度、混合与纹理单元/绑定 | PASS |
| Java 遍历的普通→发光→普通提交状态 | PASS |
| Java 遍历原本关闭光照时恢复原状 | PASS |
| 原生遍历的普通→发光→普通提交状态 | PASS |
| 原生遍历原本关闭光照时恢复原状 | PASS |
| 冲突 GL 状态下的首个不透明材质面 | PASS |
| 光照图开启/关闭与嵌套受伤层的恢复 | PASS |
| 可见玩家一层受伤叠色，不可见玩家零层 | PASS |
| Pending 选择时真实第一人称上下文沿用 applied 主模型和纹理 | PASS |

最终 RENDER-STATE RESULT pass=9 fail=0；每项同时检查 GL 无错误。
顶点记录器仅代替 GPU 提交，使用生产顶点发射器和真实 GL 状态查询。
原生遍历专项代替其最内层原生发射器，所以它证明原生遍历的状态边界，不是 Rust ABI 穷举。

同轮正常绘制保存 12 张截图：7 个相机/运动视角，5 个头部姿态。
截图在 tmp/render-state-capture-20261212-r3/screenshots；已抽查第三人称正面与第一人称空手，
玩家主体、手臂及 HUD 纸娃娃可见。头部检查 4 PASS / 0 FAIL，俯仰与偏航范围配对也通过。
默认功能大套件已显式关闭，不能把本轮称为所有功能、所有模型或多人兼容通过。

Gradle 以退出码 0 返回，BUILD SUCCESSFUL in 6m。
开发运行日志仍含 Forge/Mixin、NEI untranslator、团队信息和一项缺失纹理的错误级消息；
不将本轮称为零告警。状态专项无失败，本轮没有渲染异常堆栈或客户端崩溃。

## 最终格式化与编译

仓库 gradle.properties 原本设置 disableSpotless=true，直接调用没有 spotlessApply 任务。
本轮临时传 -PdisableSpotless=false，通过 -PspotlessIdeHook=<8 个绝对 Java 文件路径>
只格式化此次修改的文件，保留项目原配置。格式化包含这些文件原有代码的换行、Javadoc 和 import 排序。

第一次编译指出新增探针测试模型缺少 setMolangQueries；补齐后 r3 的 spotlessApply、compileJava、
runClient25 全部成功。实机后仅调整启动示例的 Javadoc，避免格式器生成尾随空白，并补本文档；
最终再次运行限定范围的 spotlessApply compileJava，结果记录于 tmp/render-state-final-20261212.log。

最终结果：spotlessApply compileJava 退出码 0，BUILD SUCCESSFUL in 37s；git diff --check 通过。

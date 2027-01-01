# 读取玩家的 WORLD 姿态

在 Minecraft 客户端主线程调用 `EntityModelRenderApi.previousModelState(player)`。它读取该玩家当前实际安装的模型最后一次完成的 WORLD 输出。模型还没有完成取样、玩家已离开世界或安装已失效时返回 `null`。查询不会创建会话、加载模型、写回共享骨骼、推进动画或发起绘制。

下面的例子获取头部枢轴在模型空间中的位置，单位为格。可在渲染事件之外调用。

```java
import net.minecraft.entity.player.EntityPlayer;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import com.fox.ysmu.api.rendering.BonePoseView;
import com.fox.ysmu.client.renderer.EntityModelRenderApi;

public final class HeadPosition {
    public static Vector3f read(EntityPlayer player) {
        BonePoseView pose = EntityModelRenderApi.previousModelState(player);
        if (pose == null) return null;
        int head = pose.getBoneIndex("Head");
        if (head < 0 || !pose.hasPose(head)) return null;

        Vector3f pivot = pose.getPivot(head, new Vector3f()).mul(1f / 16);
        return pose.getPose(head, new Matrix4f()).transformPosition(pivot);
    }
}
```

## 数据和生命周期

- 每次使用时重新查询。相邻帧可能读到同一次取样。下次发布、模型或贴图切换、几何释放或会话关闭后，旧视图的 `isValid()` 返回 `false`。保存调用者自己的矩阵或向量即可跨帧使用。
- `getBoneCount()`、`getBoneName(i)`、`getParentIndex(i)` 可遍历完整层级。根骨骼的父索引为 `-1`。索引只适用于当前模型。名称按原样匹配。
- 零缩放、非有限变换和父级隐藏子树会令 `hasPose(i)` 返回 `false`，此时跳过该骨骼。只隐藏自身几何的骨骼仍有变换，`isVisible(i)` 为 `false`，子级可以继续显示。
- `getPose` 已累积父链，包含当次头部代码偏移和生效的物理增量。WORLD 表示动画来源，矩阵以模型空间的格为单位。实体世界位置、朝向、渲染器整体缩放和相机变换由调用方按用途组合。绘制事件里临时修改的骨骼不写入这份输出。
- `getNormal`、`isUniformScale`、`getNormalScale` 和 `getTangentOrientation` 沿用上游法线及镜像规则。`getColor` 为 ABGR，`getLightLevel` 的 `-1` 表示常规光照。

## 移植依据

上游 dev/1.20 的 `9f11443f` 中，`client/entity/EntityRenderOutputs.java:50-62` 读取当前安装最后完成的主输出，`client/entity/PlayerPoses.java:204-221` 在提取时合并物理增量，`natives/render/BonePoseView.java:12-25,54-94` 规定借用和矩阵复制方式，`expression/host/builtin/ModelBuiltins.java:77-108` 使用该输出计算 MoLang 绝对枢轴。

1.7.10 的世界、HUD 与 GUI 共享活动骨架。会话分别保留应用代码偏移前的恢复快照和完成取样后的骨骼值。查询时按需计算所需父链。独立展示和带有 HUD 专用头部角度的共享纸娃娃绘制均不覆盖最终 WORLD 输出。

## 载具与弹射物

持有普通 `Entity` 时调用 `EntityModelRenderApi.previousModelState(entity)`。玩家走原有重载，载具与弹射物从当前替换会话读取。首次完整采样之前、实体退场后、几何已被替换或动画库已关闭时返回 `null`。阴影绘制不会覆盖 WORLD 姿态。它与玩家视图遵循同一借用规则。

## 区分请求、安装和绘制

在客户端主线程查询已跟踪的玩家或 NPC。下面的方法位于 `EntityModelRenderApi`。查询不会发起绘制或加载。

| 要判断的问题 | 方法 |
| --- | --- |
| 目前装的是哪个模型 | `getInstalledModelId(entity)`，没有安装时返回 `null` |
| 当前安装是否符合请求 | `getInstallationRelation(entity)` 返回 `MATCHING`、保留旧模型的 `RETAINED`、内置替代的 `DEFAULT_SUBSTITUTE` 或未安装的 `UNBOUND` |
| 为什么没切到新模型 | `getSelectionBlockReason(entity)`，若为 `FAILED` 可查 `modelLoadFailure(entity)` |
| 能否用当前安装做准备 | `getPreparationBlockReason(entity, ctx)`，旧模型可继续绘制时可以为 `NONE` |
| 当前事件数据是否仍属于该实体 | `canConsume(entity, data, ctx)`，需要原因时用 `getConsumptionBlockReason(entity, data, ctx)` |

`RenderModelEvent` 和 `RenderLayerEvent` 的 `renderData()` 在回调中提供宿主 `owner`、安装标识 `installation`、动画输入 `animationData`、物理样本标识 `physicsSample` 和物理根 `physicsRoot`。两个标识只比较对象身份。外部自行构造的事件可能没有这些数据。退出事件后不要保留活动模型或动画输入。

`ctx.isWorldBody()` 判断世界身体通道。`ctx.observesWorldPhysics()` 允许世界、阴影及符合条件的离屏绘制读取物理根。只有实际应用了物理增量且本帧有对应变换时才提供根。沿用上次样本的帧可能只有样本标识。根的 `x/y/z` 是解算器的世界坐标，`offsetX/Y/Z` 为应用座位前的局部偏移。1.7.10 用独立的座位矩阵副本表示 `riderPose()`。

## 组件回调

在组件评估期间用 `AnimatableEntity.getBone(pooledName)` 借用当前工作骨骼。回调结束后查询返回 `null`。跨帧读取仍使用上面的 WORLD 接口。`getLoadedGeoModel()` 返回本移植的共享几何，扩展应将它视为只读资源。`animationResolutionSource()` 根据身体或第一人称手臂选择动画库。`resolveAnimation(name)` 返回片段及 `fallback`、`cacheable` 标志。`getAnimationControllerData(name)` 使用完整控制器名，初始状态和状态表使用字符串池编号，条件保留解释器所用的表达式文本。

`AnimationEvent` 的 `getEntityTickCount()` 和 `getRequestedPartialTick()` 描述输入，`getPartialTick()` 返回实际插值，`getRenderTicks()` 在评估时跟随动画时钟。旧构造器仍可调用，未提供实体时钟时计数从零开始。

上述接口依据同一上游的 `AnimatableEntity.java:237-275,301-303,632-693,1075-1086`、`EntityModelBinding.java:712-733`、`EntityRenderOutputs.java:116-129`、`EntityAnimation.java:201-248,341`、`PlayerPhysicsSession.java:228-237` 及 `geckolib3/geo/GeoRenderData.java:14-41`。

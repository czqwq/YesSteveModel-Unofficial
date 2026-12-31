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

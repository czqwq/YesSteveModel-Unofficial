package com.fox.ysmu.client.animation.molang;

import java.util.Locale;

import javax.annotation.Nullable;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.item.EntityEnderPearl;
import net.minecraft.entity.item.EntityExpBottle;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.projectile.EntityArrow;
import net.minecraft.entity.projectile.EntityEgg;
import net.minecraft.entity.projectile.EntityFireball;
import net.minecraft.entity.projectile.EntityFishHook;
import net.minecraft.entity.projectile.EntityLargeFireball;
import net.minecraft.entity.projectile.EntityPotion;
import net.minecraft.entity.projectile.EntitySmallFireball;
import net.minecraft.entity.projectile.EntitySnowball;
import net.minecraft.entity.projectile.EntityThrowable;
import net.minecraft.entity.projectile.EntityWitherSkull;

import com.fox.ysmu.data.VehicleModelStates;
import com.fox.ysmu.util.IFishingHookState;
import com.fox.ysmu.util.IProjectileModelArrow;
import com.fox.ysmu.util.ProjectileShootItemIds;

import software.bernie.geckolib3.core.molang.LazyVariable;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangStringPool;

/** ProjectileBuiltins.java:14-64. Query the actual frame subject, including the empty answers for other roles. */
public final class ProjectileQueries {

    private ProjectileQueries() {}

    public static void register(MolangParser parser) {
        parser.register(new LazyVariable("ysm.in_ground", () -> inGround(MolangFrameContext.getFrameEntity()) ? 1 : 0));
        parser.register(
            new LazyVariable(
                "ysm.on_ground_time",
                () -> MolangFrameContext.getFrameEntity() instanceof IProjectileModelArrow arrow
                    ? arrow.ysmu$getInGroundTime()
                    : 0));
        // There is no vanilla SpectralArrow class on 1.7.10.
        parser.register(new LazyVariable("ysm.is_spectral_arrow", () -> 0));
        parser.register(
            new LazyVariable(
                "ysm.is_biting",
                () -> MolangFrameContext.getFrameEntity() instanceof IFishingHookState fish && fish.ysmu$isBiting() ? 1
                    : 0));
        parser.register(
            new LazyVariable(
                "ysm.hooked_in",
                () -> MolangFrameContext.getFrameEntity() instanceof IFishingHookState fish
                    ? MolangStringPool.intern(entityType(fish.ysmu$getHookedIn()))
                    : MolangStringPool.EMPTY_ID));
        parser.register(new LazyVariable("ysm.throwable_item", () -> {
            var subject = MolangFrameContext.getFrameEntity();
            return subject instanceof EntityThrowable ? MolangStringPool.intern(throwableItem(subject.getClass()))
                : MolangStringPool.EMPTY_ID;
        }));
        parser.register(
            new LazyVariable(
                "ysm.projectile_owner",
                () -> MolangContextHandles.publish(owner(MolangFrameContext.getFrameEntity()))));
        parser.register(
            new LazyVariable(
                "ysm.shoot_item_id",
                () -> MolangFrameContext.getFrameEntity() instanceof IProjectileModelArrow arrow
                    ? MolangStringPool.intern(ProjectileShootItemIds.toModernId(arrow.ysmu$getShootItemId()))
                    : MolangStringPool.EMPTY_ID));
    }

    public static boolean inGround(@Nullable Entity subject) {
        return subject instanceof IProjectileModelArrow arrow && arrow.ysmu$isInGround();
    }

    @Nullable
    private static Entity owner(@Nullable Entity entity) {
        if (!VehicleModelStates.isProjectile(entity) || entity.worldObj == null) return null;
        // Only arrows carry a watcher for the launcher's numeric id. Throwable.getThrower() and
        // fireball.shootingEntity are usually server-only, so use the captured UUID for tracked players.
        var assigned = VehicleModelStates.get(entity);
        if (assigned != null && assigned.getOwnerId() != null)
            return entity.worldObj.func_152378_a(assigned.getOwnerId());
        if (entity instanceof IProjectileModelArrow arrow) {
            int id = arrow.ysmu$getProjectileOwnerId();
            return id > 0 ? entity.worldObj.getEntityByID(id) : null;
        }
        if (entity instanceof EntityFishHook hook) return hook.field_146042_b;
        if (entity instanceof EntityThrowable thrown) return thrown.getThrower();
        return entity instanceof EntityFireball ball ? ball.shootingEntity : null;
    }

    /** ThrowableItemProjectileAccessor.java:8-13. 1.7 has no common default-item method. */
    public static String throwableItem(Class<?> type) {
        if (type == EntityEgg.class) return "minecraft:egg";
        if (type == EntitySnowball.class) return "minecraft:snowball";
        if (type == EntityEnderPearl.class) return "minecraft:ender_pearl";
        if (type == EntityExpBottle.class) return "minecraft:experience_bottle";
        if (type == EntityPotion.class) return "minecraft:splash_potion";
        return "";
    }

    /** CustomProjectileEntity.java:31-41. EntityList.java:285-294 uses older names and omits eggs and hooks. */
    public static String entityType(@Nullable Entity entity) {
        if (entity == null) return "";
        if (entity instanceof EntityPlayer) return "minecraft:player";
        var vanilla = vanillaProjectileType(entity.getClass());
        if (!vanilla.isEmpty()) return vanilla;
        String raw = EntityList.getEntityString(entity);
        if (raw == null || raw.isEmpty()) return "";
        String name = raw.toLowerCase(Locale.ROOT);
        if (name.indexOf(':') >= 0) return name;
        int dot = name.indexOf('.');
        return dot > 0 && dot < name.length() - 1 ? name.substring(0, dot) + ":" + name.substring(dot + 1)
            : "minecraft:" + name;
    }

    public static String vanillaProjectileType(Class<?> type) {
        if (type == EntityArrow.class) return "minecraft:arrow";
        if (type == EntityFishHook.class) return "minecraft:fishing_bobber";
        if (type == EntityPotion.class) return "minecraft:potion";
        if (type == EntityLargeFireball.class) return "minecraft:fireball";
        if (type == EntitySmallFireball.class) return "minecraft:small_fireball";
        if (type == EntityWitherSkull.class) return "minecraft:wither_skull";
        return throwableItem(type);
    }

    /** A historical arrow declaration is bare. Preserve its exact key when looking up the model's resources. */
    public static boolean matches(String declared, String type) {
        if (type.isEmpty()) return false;
        String name = declared.startsWith("#") ? declared.substring(1) : declared;
        if (name.indexOf(':') < 0) name = "minecraft:" + name;
        return type.equals(name.toLowerCase(Locale.ROOT));
    }
}

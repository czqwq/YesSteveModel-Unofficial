package com.fox.ysmu.client.particle;

import java.util.List;

import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityBoat;
import net.minecraft.entity.projectile.EntityArrow;

public final class SubEntityParticleCheck {

    private SubEntityParticleCheck() {}

    public static int run() {
        int checks = 0;
        for (Entity entity : List.of(new EntityArrow(null), new EntityBoat(null))) {
            entity.setPosition(355, 70, -410);
            entity.rotationYaw = 90;
            entity.rotationPitch = 45;
            for (boolean batch : new boolean[] { false, true }) {
                verify(ParticleEffectUtil.spawnPosition(entity, 1, 2, 3, true, batch), 356, 72, -407);
                verify(ParticleEffectUtil.spawnPosition(entity, 1, 2, 3, false, batch), 352, 72, -409);
                checks += 2;
            }
        }
        return checks;
    }

    private static void verify(double[] result, double x, double y, double z) {
        if (Math.abs(result[0] - x) > 1e-6 || Math.abs(result[1] - y) > 1e-6 || Math.abs(result[2] - z) > 1e-6) {
            throw new AssertionError("incorrect world particle position");
        }
    }
}

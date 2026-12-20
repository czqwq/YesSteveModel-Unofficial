package com.fox.ysmu.client.animation.molang;

import java.util.regex.Pattern;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.world.IBlockAccess;

/** WorldBuiltins.java:21,57-63,113-158. The 1.7.10 player's feet are at boundingBox.minY. */
record RelativeBlock(Block block, IBlockAccess world, int x, int y, int z) {

    private static final Pattern ID = Pattern.compile("(?:[a-z0-9_.-]*:)?[a-z0-9/._-]+");

    static RelativeBlock at(Entity entity, double dx, double dy, double dz) {
        if (entity == null || entity.worldObj == null || !inRange(dx, dy, dz)) return null;
        int x = coordinate(entity.posX, dx);
        int y = coordinate(entity.boundingBox.minY, dy);
        int z = coordinate(entity.posZ, dz);
        if (!entity.worldObj.blockExists(x, y, z)) return null;
        Block block = entity.worldObj.getBlock(x, y, z);
        return block == null ? null : new RelativeBlock(block, entity.worldObj, x, y, z);
    }

    static int coordinate(double pos, double offset) {
        return (int) Math.round(pos + offset - 0.5D);
    }

    static boolean inRange(double dx, double dy, double dz) {
        return Math.abs(dx) <= 5 && Math.abs(dy) <= 5 && Math.abs(dz) <= 5;
    }

    // 1.7.10 ResourceLocation lacks the upstream tryParse validation and default namespace rules.
    static String id(String name) {
        if (name == null || !ID.matcher(name)
            .matches()) return null;
        int colon = name.indexOf(':');
        if (colon < 0) return "minecraft:" + name;
        return colon == 0 ? "minecraft" + name : name;
    }
}

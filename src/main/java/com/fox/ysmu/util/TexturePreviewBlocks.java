package com.fox.ysmu.util;

import net.minecraft.block.Block;
import net.minecraft.client.renderer.RenderBlocks;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraftforge.common.util.ForgeDirection;

import org.lwjgl.opengl.GL11;

/**
 * RenderUtil.java:184-226 in upstream 9f11443 uses renderSingleBlock. The 1.7.10 inventory renderer
 * cannot render a bed or crossed squares, so give the vanilla block renderer a read-only patch of blocks.
 */
final class TexturePreviewBlocks implements IBlockAccess {

    private static final TexturePreviewBlocks BED = new TexturePreviewBlocks(true);
    private static final TexturePreviewBlocks GROUND = new TexturePreviewBlocks(false);

    private final boolean bed;
    private final RenderBlocks renderer;

    private TexturePreviewBlocks(boolean bed) {
        this.bed = bed;
        renderer = new RenderBlocks(this);
    }

    static void renderGround(float yaw) {
        GROUND.draw(yaw);
    }

    static void renderBed(float yaw) {
        BED.draw(yaw + 180);
    }

    private void draw(float yaw) {
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_CURRENT_BIT);
        GL11.glPushMatrix();
        try {
            GL11.glRotatef(yaw, 0, 1, 0);
            GL11.glTranslatef(-0.5f, 0, -0.5f);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDisable(GL11.GL_LIGHTING);
            GL11.glEnable(GL11.GL_ALPHA_TEST);
            RenderManager.instance.renderEngine.bindTexture(TextureMap.locationBlocksTexture);
            var vertices = Tessellator.instance;
            vertices.startDrawingQuads();
            try {
                if (bed) {
                    renderer.renderBlockByRenderType(Blocks.bed, 0, 0, 1);
                    renderer.renderBlockByRenderType(Blocks.bed, 0, 0, 0);
                } else {
                    for (int x = -1; x <= 1; x++) {
                        for (int z = -1; z <= 1; z++) renderer.renderBlockByRenderType(Blocks.grass, x, -1, z);
                    }
                    renderer.renderBlockByRenderType(Blocks.tallgrass, 1, 0, -1);
                    renderer.renderBlockByRenderType(Blocks.red_flower, 1, 0, 0);
                }
            } finally {
                vertices.draw();
            }
        } finally {
            GL11.glPopMatrix();
            GL11.glPopAttrib();
        }
    }

    @Override
    public Block getBlock(int x, int y, int z) {
        if (bed) return x == 0 && y == 0 && (z == 0 || z == 1) ? Blocks.bed : Blocks.air;
        if (y == -1 && x >= -1 && x <= 1 && z >= -1 && z <= 1) return Blocks.grass;
        if (y == 0 && x == 1 && z == -1) return Blocks.tallgrass;
        if (y == 0 && x == 1 && z == 0) return Blocks.red_flower;
        return Blocks.air;
    }

    @Override
    public int getBlockMetadata(int x, int y, int z) {
        var block = getBlock(x, y, z);
        // RenderUtil.java:128-131,194-197 rotates the bed by yaw + 180. The sleeper extends towards
        // local +Z in this bed frame. BlockBed.field_149981_a[0] points from the foot to the head at z=1.
        if (block == Blocks.bed) return z == 1 ? 8 : 0;
        if (block == Blocks.tallgrass) return 1;
        if (block == Blocks.red_flower) return 4;
        return 0;
    }

    @Override
    public int getLightBrightnessForSkyBlocks(int x, int y, int z, int minimum) {
        return 0xf000f0;
    }

    @Override
    public TileEntity getTileEntity(int x, int y, int z) {
        return null;
    }

    @Override
    public int isBlockProvidingPowerTo(int x, int y, int z, int direction) {
        return 0;
    }

    @Override
    public boolean isAirBlock(int x, int y, int z) {
        return getBlock(x, y, z) == Blocks.air;
    }

    @Override
    public BiomeGenBase getBiomeGenForCoords(int x, int z) {
        return BiomeGenBase.plains;
    }

    @Override
    public int getHeight() {
        return 256;
    }

    @Override
    public boolean extendedLevelsInChunkCache() {
        return false;
    }

    @Override
    public boolean isSideSolid(int x, int y, int z, ForgeDirection side, boolean fallback) {
        return getBlock(x, y, z) == Blocks.grass;
    }
}

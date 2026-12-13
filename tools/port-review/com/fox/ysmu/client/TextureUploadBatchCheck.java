package com.fox.ysmu.client;

/**
 * 评审 11b：分批上传策略的离线夹具。GL 上传本身只能在真实客户端测，这里固定“哪些模型进入队列”的边界：
 * 单纹理永远同步（首绘回退），小纹理集同步（避免无收益的首绘延迟），只有大纹理集才按 tick 预算排队。
 */
public final class TextureUploadBatchCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("TEXTURE_UPLOAD_BATCH_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() {
        check(!ClientModelManager.shouldBatchTextures(1, 64L * 1024 * 1024),
            "11b single texture stays synchronous");
        check(!ClientModelManager.shouldBatchTextures(6, 6L * 512 * 512),
            "11b small multi-texture model stays synchronous");
        check(ClientModelManager.shouldBatchTextures(8, 2L * 4096 * 4096 + 6L * 512 * 512),
            "11b large multi-texture model is queued");
        check(ClientModelManager.shouldBatchTextures(2, 8L * 1024 * 1024),
            "11b threshold is inclusive");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}

package com.fox.ysmu.client.compat;

/**
 * Phase 3 PBR gate: pins the pure decision that {@code ClientModelManager#buildModel} uses to decide whether a PBR
 * texture's components are decoded eagerly on the loader thread.
 *
 * <p>The rule is "decode only when something will consume the pixels": a host is present (the loader registered by
 * {@link AngelicaPbrCompat#init()} exists) <b>and</b> a shader pack is in use. The risky direction is a false negative
 * - skipping the decode while the host is about to ask for it - which would move 147-188 ms of image work onto the
 * render thread. So an unknown shader state (an older Angelica without {@code IrisApi}, or a reflective failure) must
 * answer "consuming", and that is the table asserted here.
 *
 * <p>No Angelica or Iris classes are touched: {@link AngelicaPbrCompat#consumesPbr(boolean, Boolean)} and the test
 * override are the whole surface. This fixture is also invoked from {@code TextureUploadBatchCheck}, which is the
 * Gradle entry point; {@link #main(String[])} exists for running it alone.
 */
public final class PbrConsumptionCheck {

    private static int passed;

    private PbrConsumptionCheck() {}

    public static void main(String[] args) {
        try {
            run();
            System.out.println("PBR_CONSUMPTION_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.out.println("PBR_CONSUMPTION_RESULT pass=" + passed + " fail=1");
            System.exit(1);
        }
    }

    /** @return how many assertions this fixture added to the caller's tally */
    public static int run() {
        int before = passed;
        consumptionTable();
        shaderOverride();
        return passed - before;
    }

    /**
     * The four rows of the gate. "No host" wins over everything: without the loader, even a shader pack has no path to
     * {@code preparePbr}. With a host, only an explicit {@code false} from the shader state skips the decode.
     */
    private static void consumptionTable() {
        check(
            !AngelicaPbrCompat.consumesPbr(false, null),
            "P3 no host never consumes PBR, even when the shader state is unknown");
        check(
            !AngelicaPbrCompat.consumesPbr(false, Boolean.TRUE),
            "P3 no host never consumes PBR even if the shader answer says shaders are on");
        check(
            AngelicaPbrCompat.consumesPbr(true, null),
            "P3 a present host with an unknown shader state stays eager (safe fallback)");
        check(
            AngelicaPbrCompat.consumesPbr(true, Boolean.TRUE),
            "P3 a present host with a shader pack consumes PBR");
        check(
            !AngelicaPbrCompat.consumesPbr(true, Boolean.FALSE),
            "P3 a present host with shaders off does not consume PBR");
    }

    /**
     * The override is consulted before the reflective host call, which is what lets this fixture run without Angelica.
     * {@code null} restores the host answer; this fixture never calls {@code init()}, so that answer is "unknown here".
     */
    private static void shaderOverride() {
        AngelicaPbrCompat.installShaderPackInUseForTest(Boolean.FALSE);
        try {
            check(
                Boolean.FALSE.equals(AngelicaPbrCompat.shaderPackInUse()),
                "P3 the test override wins before the Iris call: false means shaders off");
            check(
                !AngelicaPbrCompat.consumesPbr(true, AngelicaPbrCompat.shaderPackInUse()),
                "P3 override false makes a present host take the eager-decode skip");
            AngelicaPbrCompat.installShaderPackInUseForTest(Boolean.TRUE);
            check(
                Boolean.TRUE.equals(AngelicaPbrCompat.shaderPackInUse()),
                "P3 the test override can force shaders on");
            check(
                AngelicaPbrCompat.consumesPbr(true, AngelicaPbrCompat.shaderPackInUse()),
                "P3 override true keeps a present host eager");
            check(
                !AngelicaPbrCompat.isConsumingPbr(),
                "P3 without a host isConsumingPbr is false even while the override says shaders are on");
        } finally {
            AngelicaPbrCompat.installShaderPackInUseForTest(null);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}

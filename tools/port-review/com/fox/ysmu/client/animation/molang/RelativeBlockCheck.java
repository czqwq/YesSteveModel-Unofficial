package com.fox.ysmu.client.animation.molang;

import software.bernie.geckolib3.core.molang.MolangParser;

public final class RelativeBlockCheck {
    private RelativeBlockCheck() {}

    public static void run(MolangParser parser) throws Exception {
        check(RelativeBlock.coordinate(0.25, 0) == 0, "positive fraction");
        check(RelativeBlock.coordinate(-1, 0) == -1, "negative integer");
        check(RelativeBlock.coordinate(-0.25, -1) == -2, "negative fraction");
        check(RelativeBlock.inRange(5, -5, 5), "inclusive range");
        check(!RelativeBlock.inRange(-5.001, 0, 0) && !RelativeBlock.inRange(0, 6, 0)
            && !RelativeBlock.inRange(0, 0, -6), "all axes");
        check("minecraft:air".equals(RelativeBlock.id("air")), "default namespace");
        check("other:replaceable".equals(RelativeBlock.id("other:replaceable")), "explicit namespace");
        check(RelativeBlock.id("minecraft:bad:syntax") == null, "malformed id");
        check(test(false, true, "unmapped", "replaceable"), "any");
        check(!test(true, true, "minecraft:replaceable", "unmapped"), "all");
        check(test(true, true, "replaceable", "minecraft:replaceable"), "all positive");
        check(!test(true, false, "replaceable"), "solid");
        check(!test(false, true, "bad syntax", "replaceable"), "malformed short circuit");
        check(parser.parseExpression("q.relative_block_has_all_tags(0,0,0,'replaceable')").get() == 0,
            "all tags no subject");
        check(parser.parseExpression("query.relative_block_has_any_tag(0,0,0,'replaceable')").get() == 0,
            "any tag no subject");
    }

    private static boolean test(boolean all, boolean replaceable, String... tags) {
        return QueryBlockTagFunction.testTags(all, tags.length + 3, i -> tags[i - 3], () -> replaceable);
    }

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
}

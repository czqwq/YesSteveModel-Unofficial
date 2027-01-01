package com.fox.ysmu.client.animation;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime;
import com.fox.ysmu.client.animation.controller.RenderControllerCheck;
import com.fox.ysmu.client.animation.molang.PlayerEventBufferCheck;
import com.fox.ysmu.client.animation.molang.RelativeBlockCheck;
import com.fox.ysmu.client.animation.molang.YsmSoundIdCheck;
import com.fox.ysmu.client.animation.store.AnimationBinder;
import com.fox.ysmu.client.render.PlayerPoses;
import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.diagnostics.TraceSubject;
import com.fox.ysmu.model.resource.AnimationSampleRecoveryCheck;
import com.fox.ysmu.model.resource.RoamingInventoryCheck;
import com.fox.ysmu.model.resource.SourceIdentityCheck;

import software.bernie.geckolib3.core.molang.MolangException;
import software.bernie.geckolib3.core.molang.MolangMath;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangRandom;
import software.bernie.geckolib3.geo.RenderContext;

public final class MolangPortCheck {
    private static int checks;

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        AnimationRegister.registerMolangHooks();
        var parser = new MolangParser();
        for (String name : List.of("math.hermite", "math.hermite_blend")) {
            check(parser.parseExpression(name + "(0.25)").get() == 0.15625, name);
        }
        check(MolangMath.hermiteBlend(Float.MAX_VALUE) == 0, "nonfinite Hermite");
        check(MolangRandom.dieRoll(1.9, 3, 3) == 3, "truncate");
        check(MolangRandom.dieRollInteger(1.9, 3, 3) == 6, "round");
        check(MolangRandom.dieRollInteger(1e20, 3000000, 3000000) == 3072000000L, "roll cap and wide sum");
        check(MolangRandom.dieRoll(2000, 2, 2) == 2048, "float roll cap");
        check(MolangRandom.dieRollInteger(-1, 7, 7) == 0, "negative count");
        for (int i = 0; i < 128; i++) {
            check(MolangRandom.randomInteger(3, 2) == 2, "exclusive upper endpoint");
            check(Double.isFinite(MolangRandom.random(-Float.MAX_VALUE, Float.MAX_VALUE)), "wide float");
            check(Double.isFinite(MolangRandom.randomInteger(Integer.MIN_VALUE, Integer.MAX_VALUE)), "wide int");
        }

        var eval = ProjectileControllerRuntime.class.getDeclaredMethod("eval", String.class);
        eval.setAccessible(true);
        var shadow = parser.parseExpression("ysm.rendering_in_shadow()");
        for (boolean independent : new boolean[] { true, false }) {
            var pass = PlayerPoses.select(RenderContext.SHADOW, true, false, independent).context;
            FrameRenderQueries.bind(parser, null, pass, true, 0);
            check(shadow.get() == (independent ? 1 : 0), "shadow source");
            check(parser.parseExpression("q.is_first_person()").get() == (independent ? 0 : 1), "local camera");
            check(parser.parseExpression("ysm.person_view").get() == (independent ? 2 : 0), "person view");
        }
        for (var pass : List.of(RenderContext.SHADOW, RenderContext.NONE, RenderContext.inventoryPass(),
            RenderContext.paperDollPass(), RenderContext.firstPersonPass())) {
            FrameRenderQueries.bind(parser, null, pass, false, 0);
            check(parser.parseExpression("ysm.person_view()").get() == 2, "remote camera");
            check(shadow.get() == (pass.irisShadow() ? 1 : 0), "shadow");
            check(parser.parseExpression("ysm.rendering_in_inventory").get() == (pass.inventory() ? 1 : 0), "inventory");
            check(parser.parseExpression("ysm.rendering_in_paperdoll").get() == (pass.paperDoll() ? 1 : 0), "HUD");
            for (String name : FrameRenderQueries.FUNCTIONS) {
                double value = parser.parseExpression(name).get();
                check(parser.parseExpression(name + "()").get() == value, name);
                check((double) eval.invoke(null, name + "()") == value, "projectile " + name);
                check(RenderControllerCheck.evaluate(name) == value, "player variable " + name);
                check(RenderControllerCheck.evaluate(name + "()") == value, "player function " + name);
            }
        }
        check(RenderControllerCheck.evaluate("math.hermite(0.25)") == 0.15625, "player Hermite");
        check((double) eval.invoke(null, "math.hermite(0.25)") == 0.15625, "projectile Hermite");
        check(parser.parseExpression("ysm.perlin_noise(1,0.32)").get() == -0.2590316f, "STB seed/x");
        check(parser.parseExpression("ysm.perlin_noise(1,0.32,-0.75)").get() == -0.43509963f, "STB seed/x/y");
        check(parser.parseExpression("ysm.perlin_noise(1,2.3,3.7,4.1)").get() == -0.24161951f, "STB seed/x/y/z");
        var rejected = new ArrayList<Exception>();
        var sink = parser.swapParseDiagnostics((text, error) -> rejected.add(error));
        try {
            parser.parseInstruction("v.probe=1;'comment';'注释：ysm.bone_rot('m1').x';v.probe=v.probe+2;").get();
            check(parser.parseExpression("v.probe").get() == 3, "resume after malformed quoted instruction");
            check(rejected.size() == 1 && rejected.get(0) instanceof MolangException.RecoveredStatement,
                "only the malformed quote is diagnosed");
            check(parser.parseInstruction("'rifle'=='rifle'").get() == 1, "quoted comparison is executable");
        } finally {
            parser.swapParseDiagnostics(sink);
        }
        diagnostics(parser);
        PlayerEventBufferCheck.run();
        RelativeBlockCheck.run(parser);
        cape(parser);
        YsmSoundIdCheck.run(parser);
        RenderControllerCheck.verifyPlayerRoutes();
        for (String slot : List.of("cap_controller", "hover_controller", "focus_controller"))
            check(!AnimationManager.hybridSlot(slot), "coded only " + slot);
        for (String slot : List.of("main_controller", "passenger_controller", "vehicle_controller",
            "fire_controller", "fp.arm.misc", "player.post_main"))
            check(AnimationManager.hybridSlot(slot), "hybrid " + slot);
        AnimationSampleRecoveryCheck.run();
        RoamingInventoryCheck.run();
        SourceIdentityCheck.run();
        System.out.println("Molang port checks passed: " + checks + " plus sync queue checks");
    }

    private static void cape(MolangParser parser) throws Exception {
        check(List.of(EntityQueryBindings.PUBLISHED_NAMES).contains("query.cape_flap_amount"), "cape binding");
        check(EntityQueryBindings.cloakDelta(0.5f, 20_000_000, 20_000_001.25, 20_000_000, 20_000_001)
            == 0.125f, "cape interpolation near world border");
        check(EntityQueryBindings.capeFlap(0, 0, 0, 0, 0, 0, false) == 6f / 108, "idle cape");
        check(EntityQueryBindings.capeFlap(0, 0, 0, 0, 0, 0, true) == 31f / 108, "sneaking cape");
        check(EntityQueryBindings.capeFlap(0, 0, -1, 0, 0, 0, false) == 56f / 108, "forward cape");
        check(EntityQueryBindings.capeFlap(1, 0, 0, 90, 0, 0, false) == 56f / 108, "turned cape");
        check(EntityQueryBindings.capeFlap(0, 0, 0, 0, 1, (float) Math.PI / 12, false) == 38f / 108,
            "walking cape");
        check(EntityQueryBindings.capeFlap(0, 5, -2, 0, 0, 0, false) == 1, "clamped cape");
        check(EntityQueryBindings.capeFlap(0, Float.NaN, 0, 0, 0, 0, true) == 0, "nonfinite cape");
        parser.setValue("query.cape_flap_amount", () -> 0.625);
        check(parser.parseExpression("q.cape_flap_amount").get() == 0.625, "cape variable");
        check(parser.parseExpression("query.cape_flap_amount()").get() == 0.625, "cape function");
        check(RenderControllerCheck.evaluate("q.cape_flap_amount()") == 0.625, "cape controller");
        check(RenderControllerCheck.evaluate("q.cape_flap_amount") == 0.625, "cape controller variable");
        parser.setValue("Q.Cape_Flap_Amount", 0.25);
        check(parser.parseExpression("query.cape_flap_amount").get() == 0.25, "mixed case alias updates canonical key");
        parser.setValue("query.cape_flap_amount", () -> 0);
    }

    private static void diagnostics(MolangParser parser) throws Exception {
        var scope = RuntimeTrace.client();
        List<String> lines = new ArrayList<>();
        scope.setDisplay((time, level, category, body) -> lines.add(body));
        scope.set(TraceCategory.ANIMATION, false);
        AnimationBinder broken = name -> {
            parser.parseExpression("unknown.port_probe()");
            return null;
        };
        var bound = broken.withSource(new ResourceLocation("ysmu", "probe"), "main", parser);
        for (int i = 0; i < 3; i++) {
            if (i == 1) scope.panelTarget(new TraceSubject());
            if (i == 2) scope.set(TraceCategory.ANIMATION, true);
            try {
                bound.bind("walk");
                throw new AssertionError("invalid expression accepted");
            } catch (MolangException expected) {
                check(lines.size() == (i == 2 ? 1 : 0), "trace scope " + i + " " + lines);
            }
        }
        check(lines.get(0).contains("molang-parse model=ysmu:probe source=main/walk"), "binding provenance");
        check(parser.swapParseDiagnostics(null) == null, "leaked diagnostic sink");
    }
}

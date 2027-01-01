package com.fox.ysmu.client.animation.molang;

import java.util.concurrent.atomic.AtomicInteger;

import com.eliotlash.mclib.math.IValue;
import com.fox.ysmu.expression.host.ExtensionPrograms.TypedExpression;
import com.fox.ysmu.expression.host.ModelSoundId;

import dev.semaweave.interpreter.InterpretedValue;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangStringPool;

public final class YsmSoundIdCheck {
    private static int checks;

    private YsmSoundIdCheck() {}

    public static void run(MolangParser parser) throws Exception {
        checks = 0;
        int handle = MolangStringPool.intern("MolangSoundId");
        verify(parser, "''", ModelSoundId.string(""));
        verify(parser, "0", ModelSoundId.numeric(0));
        verify(parser, "'MolangSoundId'", ModelSoundId.string("MolangSoundId"));
        verify(parser, Integer.toString(handle), ModelSoundId.numeric(handle));
        verify(parser, "(" + (handle - 1) + "+1)", ModelSoundId.numeric(handle));
        verify(parser, "(1 ? '' : 0)", ModelSoundId.string(""));
        verify(parser, "(0 ? '' : 0)", ModelSoundId.numeric(0));
        verify(parser, "(0 ? '' : 'MolangSoundId')", ModelSoundId.string("MolangSoundId"));
        match(parser.parse("ysm.stop_sound(null)"), ModelSoundId.string(""));
        match(parser.parse("ysm.play_sound(null, 'test')"), ModelSoundId.numeric(0));

        var calls = new AtomicInteger();
        TypedExpression dynamic = () -> calls.getAndIncrement() == 0 ? InterpretedValue.ofString("")
            : InterpretedValue.ofFloat(handle);
        var stop = new YsmSoundFunction.Stop(new IValue[] { dynamic }, "ysm.stop_sound");
        match(stop, ModelSoundId.string(""));
        match(stop, ModelSoundId.numeric(handle));
        check(calls.get() == 2, "evaluated dynamic id more than once");
        check(parser.parse("'' == 0").get() == 1, "empty projection changed");
        check(parser.parse("'MolangSoundId'").get() == handle, "pooled projection changed");
        System.out.println("YSM_SOUND_ID_RESULT pass=" + checks);
    }

    private static void verify(MolangParser parser, String id, ModelSoundId expected) throws Exception {
        match(parser.parse("ysm.play_sound(" + id + ", 'test')"), expected);
        match(parser.parse("ysm.stop_sound(" + id + ")"), expected);
    }

    private static void match(IValue value, ModelSoundId expected) {
        ModelSoundId id = ((YsmSoundFunction) value).soundId();
        check(expected.equals(id), "expected " + expected + ", got " + id);
    }

    private static void check(boolean passed, String detail) {
        if (!passed) throw new AssertionError(detail);
        checks++;
    }
}

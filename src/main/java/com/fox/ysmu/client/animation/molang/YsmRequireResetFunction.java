package com.fox.ysmu.client.animation.molang;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;

import software.bernie.geckolib3.core.manager.AnimationData.PlayerSession;
import software.bernie.geckolib3.core.molang.MolangActionPermission;

/** EffectBuiltins.java:100-104. Only the active local world player's installation can request a reset. */
public final class YsmRequireResetFunction extends Function {

    private static final ThreadLocal<PlayerSession> CURRENT = new ThreadLocal<>();

    public YsmRequireResetFunction(IValue[] values, String name) throws Exception {
        super(values, name);
    }

    public static PlayerSession bind(PlayerSession session) {
        PlayerSession previous = CURRENT.get();
        if (session == null) CURRENT.remove();
        else CURRENT.set(session);
        return previous;
    }

    @Override
    public int getRequiredArguments() {
        return 0;
    }

    @Override
    public double get() {
        PlayerSession session = CURRENT.get();
        if (session != null && MolangActionPermission.isAllowed()) session.requireReset();
        return 0;
    }
}

package com.fox.ysmu.client.animation.molang;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;
import com.fox.ysmu.client.audio.MolangSoundContext;
import com.fox.ysmu.client.gui.overlay.DebugAnimationScreen;
import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.C2SMolangSync;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.manager.AnimationData.PlayerSession;
import software.bernie.geckolib3.core.molang.MolangActionPermission;

/** EffectBuiltins.java:106-114. Only the local player evaluation owns a network producer. */
public class YsmSyncFunction extends Function {

    private static final ThreadLocal<Evaluation> CURRENT = new ThreadLocal<>();

    // The 1.7 renderer uses a shared parser. Borrow the session only while its animation is evaluating.
    public static final class Evaluation implements AutoCloseable {

        private final Evaluation previous = CURRENT.get();
        private final EntityPlayer player;
        private final AnimationData manager;
        private final PlayerSession session;
        private PlayerEventBuffer events;
        private TraceContext syncTrace;
        private long intent;

        private Evaluation(EntityPlayer player, AnimationData manager, PlayerSession session) {
            this.player = player;
            this.manager = manager;
            this.session = session;
            CURRENT.set(this);
        }

        private boolean installed() {
            return player == Minecraft.getMinecraft().thePlayer
                && manager.playerSession(session.mainModel()) == session;
        }

        // EntityExpressionRuntime.java:760-778,1297-1306. Descendants inherit the delivery's original pass.
        private TraceContext trace() {
            if (syncTrace != null) return syncTrace;
            var context = DebugAnimationScreen.syncTrace(player);
            var pass = MolangFrameContext.getRenderContext();
            return pass.inventory() || pass.paperDoll() ? context.withGui() : context;
        }

        private void deliver(double[] values, TraceContext trace) {
            var previousTrace = syncTrace;
            syncTrace = trace;
            try (var sound = MolangSoundContext.push(player, player, session.mainModel(), null, false, true)) {
                PackUserFunctions.dispatchSync(
                    session.mainModel(),
                    values,
                    trace,
                    player.getUniqueID()
                        .toString());
            } finally {
                syncTrace = previousTrace;
            }
        }

        // FrameEffects.java:30-37. A model that is still drawn during a selection change cannot publish as its
        // replacement.
        private void send(double[] values) {
            if (intent <= 0 || ClientSelectionOwner.isLocal()) return;
            var info = ExtendedModelInfo.get(player);
            if (info != null && info.getSelectionIntent() == intent
                && info.getModelId() != null
                && session.mainModel()
                    .equals(ModelIdUtil.getMainId(info.getModelId()))) {
                NetworkHandler.CHANNEL.sendToServer(new C2SMolangSync(values));
            }
        }

        public void finish(boolean successful) {
            if (events != null) events.finish(successful, this::installed, this::deliver, this::send);
        }

        @Override
        public void close() {
            try {
                finish(false);
            } finally {
                if (previous == null) CURRENT.remove();
                else CURRENT.set(previous);
            }
        }
    }

    public static Evaluation begin(EntityPlayer player, AnimationData manager, PlayerSession session) {
        return new Evaluation(player, manager, session);
    }

    /** EffectBuiltins.java:106-114. A nested vehicle or projectile is never the local player producer. */
    public static Evaluation withoutPlayer() {
        return new Evaluation(null, null, null);
    }

    public YsmSyncFunction(IValue[] values, String name) throws Exception {
        super(values, name);
        if (values.length > C2SMolangSync.MAX_VALUES) throw new IllegalArgumentException("Too many sync arguments");
    }

    @Override
    public double get() {
        if (!MolangActionPermission.isAllowed()) return 0;
        var values = new ArrayList<Double>(args.length);
        for (IValue arg : args) values.add(arg.get());
        return request(null, values);
    }

    public static double request(EntityPlayer caller, List<Double> values) {
        if (!MolangActionPermission.isAllowed()) return 0;
        // EffectBuiltins.java:106-114 validates EventArguments.java:12-35 before selecting a producer.
        // Even a remote handler must fail on an invalid argument. Only the local player can enqueue it.
        if (values.size() > C2SMolangSync.MAX_VALUES)
            throw new IllegalArgumentException("sync arguments exceed protocol bound");
        double[] packed = new double[values.size()];
        for (int i = 0; i < packed.length; i++) {
            float value = values.get(i)
                .floatValue();
            if (!Float.isFinite(value)) throw new IllegalArgumentException("event argument must be finite");
            packed[i] = value;
        }
        var current = CURRENT.get();
        if (current == null || current.session == null || caller != null && caller != current.player) return 0;
        if (current.events == null) {
            current.events = new PlayerEventBuffer();
            current.intent = ClientSelectionOwner.get()
                .intentId();
        }
        current.events.enqueue(packed, current.trace());
        return 0;
    }
}

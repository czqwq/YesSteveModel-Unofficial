package com.fox.ysmu.diagnostics;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.util.ResourceLocation;

import org.apache.logging.log4j.LogManager;

import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.animation.molang.PlayerEventBufferCheck;
import com.fox.ysmu.client.animation.molang.YsmSyncFunction;
import com.fox.ysmu.data.selection.RemoteSyncTraceCheck;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.network.NetworkTraceCheck;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.core.molang.MolangActionPermission;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** Exercise the real event buffers, script bindings and one-second ANIMATION / ERROR summaries. */
public final class SyncTraceCheck {
    private static int passed;

    private final AtomicLong clock = new AtomicLong();
    private final TraceRuntime runtime = new TraceRuntime(LogManager.getLogger("SyncTraceCheck"), clock::get, Map.of());
    private final TraceScope client = runtime.client(Map.of());
    private final TraceContext trace = client.context();
    private final ArrayList<String> lines = new ArrayList<>();

    public static void main(String[] args) {
        new SyncTraceCheck().run();
        System.out.println("SYNC_TRACE_RESULT pass=" + passed + " fail=0");
    }

    private void run() {
        client.setDisplay((time, level, category, line) -> lines.add(level + " " + category + " " + line));
        SyncTrace.event(null, SyncTrace.Stage.TRIGGER, 1);
        SyncTrace.remote(trace, SyncTrace.Stage.DROP, 1, 21, 43, "selection-or-intent");
        SyncTrace.failed(trace, "silent", "player", "function/silent", new IllegalArgumentException(), false);
        check(flush().isBlank(), "disabled INFO and already reported preparation failure");
        NetworkTraceCheck.run(client);
        String packets = flush();
        has(packets, "s2c_120_rx=1", "s2c_120_ok=1", "c2s_121_try=1", "c2s_121_sub=1", "s2c_121_drop=1",
            "remote-texture=2");
        check(packets.indexOf("s2c_120_rx=1") == packets.lastIndexOf("s2c_120_rx=1"), "disabled frame leaked");
        check(!packets.contains("s2c_121_ok"), "wrong direction reported parsed");
        check(packets.contains("remote-selection subject=7 model=default intent=0 result=accepted reason=server-default")
            && packets.indexOf("remote-selection") == packets.lastIndexOf("remote-selection"),
            "texture delta replaced selection");
        PlayerEventBufferCheck.run(trace);
        String local = flush();
        has(local, "sync-trigger=74", "sync-local=70", "sync-local-drop=4");
        RemoteSyncTraceCheck.run(trace);
        String remote = flush();
        has(remote, "sync-accept=68", "sync-wait=1", "sync-deliver=3", "sync-drop=67");
        check(remote.contains("subject=-1 intent=42 sync=matching-installation"), "replay identity and reason");
        SyncTrace.remote(trace, SyncTrace.Stage.DROP, 2, 21, 43, "selection-or-intent");
        check(flush().contains("subject=21 intent=43 sync=selection-or-intent"), "intent mismatch");
        scripts();
        client.set(TraceCategory.ANIMATION, false);
        var target = new TraceSubject();
        var selected = trace.withSubject(target, false);
        client.panelTarget(target);
        SyncTrace.event(trace, SyncTrace.Stage.TRIGGER, 11);
        SyncTrace.event(selected, SyncTrace.Stage.TRIGGER, 1);
        SyncTrace.event(selected.withGui(), SyncTrace.Stage.TRIGGER, 5);
        has(flush(), "sync-trigger=1");
        client.set(TraceCategory.GUI, true);
        SyncTrace.event(selected.withGui(), SyncTrace.Stage.TRIGGER, 5);
        has(flush(), "sync-trigger=5");
        client.panelTarget(null);
        SyncTrace.failed(trace, "off", "player", "function/off", new IllegalStateException("off"), true);
        String off = flush();
        has(off, "animation.sync-handler=1");
        check(!off.contains("sync-fail="), "errors stay visible with ANIMATION disabled");
    }

    private void scripts() {
        var base = new ResourceLocation("ysmu", "sync_check");
        var main = ModelIdUtil.getMainId(base);
        String player = "trace-owner";
        var parser = GeckoLibCache.getInstance().parser;
        PackUserFunctions.installResolver(parser);
        var files = new LinkedHashMap<String, RawDataFile>();
        files.put("init@player_init.molang", script("v.sync_total=2;"));
        PackUserFunctions.register(base, files);
        try (var scope = MolangPhysicsRuntime.pushScope(null, main)) {
            PackUserFunctions.dispatchSync(main, new double[0], trace, player);
            has(flush(), "sync-no-handler=1");
            files.put("one@sync.molang", script("v.sync_total=v.sync_total+args[0];"));
            files.put("two@sync.molang", script("v.sync_total=v.sync_total*2;"));
            PackUserFunctions.register(base, files);
            try (var functions = new PackUserFunctions.Scope(main)) {
                PackUserFunctions.dispatchSync(main, new double[] { 3 }, trace, player);
                check(MolangPhysicsRuntime.getVariable("v.sync_total", -1) == 10, "init then ordered handlers");
                PackUserFunctions.dispatchSync(main, new double[] { 1 }, trace, player);
                check(MolangPhysicsRuntime.getVariable("v.sync_total", -1) == 22, "init runs once");
            }
            String success = flush();
            has(success, "sync-has-handler=2", "sync-call=4", "sync-return=4");
            check(!success.contains("sync-fail="), "successful handlers");

            files.clear();
            files.put("recurse.molang", script("return fn.recurse();"));
            files.put("deep@sync.molang", script("fn.recurse();v.sync_total=0;"));
            files.put("next@sync.molang", script("v.sync_total=v.sync_total+1;"));
            PackUserFunctions.register(base, files);
            try (var functions = new PackUserFunctions.Scope(main)) {
                PackUserFunctions.dispatchSync(main, new double[0], trace, player);
                check(MolangPhysicsRuntime.getVariable("v.sync_total", -1) == 23,
                    "depth failure aborts one handler without skipping its successor");
            }
            String depth = flush();
            has(depth, "sync-has-handler=1", "sync-call=2", "sync-return=1", "sync-fail=1",
                "animation.sync-user-depth=1");
            check(depth.contains("sync_check / player / function/deep@sync"), "original program identity");

            var failure = new IllegalArgumentException("probe");
            var linkage = new NoClassDefFoundError("probe");
            files.clear();
            files.put("bad@sync.molang", script("return q.sync_probe;"));
            PackUserFunctions.register(base, files);
            try (var functions = new PackUserFunctions.Scope(main)) {
                parser.setValue("q.sync_probe", () -> { throw failure; });
                try {
                    PackUserFunctions.dispatchSync(main, new double[0], trace, player);
                    throw new AssertionError("lost handler error");
                } catch (IllegalArgumentException ex) {
                    check(ex == failure, "execution failure preserved");
                }
                parser.setValue("q.sync_probe", () -> { throw linkage; });
                try {
                    PackUserFunctions.dispatchSync(main, new double[0], trace, player);
                    throw new AssertionError("lost linkage error");
                } catch (LinkageError ex) {
                    check(ex == linkage, "linkage failure preserved");
                }
            }
            SyncTrace.failed(trace, "already", "player", "prepared", failure, false);
            String failures = flush();
            has(failures, "sync-has-handler=2", "sync-call=2", "sync-fail=3", "animation.sync-handler=1",
                "animation.sync-linkage=1");
            check(!failures.contains("sync-return="), "no successful return on error");
            try (var functions = new PackUserFunctions.Scope(main); var remote = YsmSyncFunction.withoutPlayer()) {
                parser.setValue("q.sync_probe", () -> YsmSyncFunction.request(null, List.of(Double.MAX_VALUE)));
                try {
                    PackUserFunctions.dispatchSync(main, new double[0], trace, player);
                    throw new AssertionError("an invalid sync value escaped the remote handler");
                } catch (IllegalArgumentException ex) {
                    check(ex.getMessage().contains("finite"), "F32 conversion precedes producer selection");
                }
                parser.setValue("q.sync_probe", () -> YsmSyncFunction.request(null, List.of(1.0)));
                PackUserFunctions.dispatchSync(main, new double[0], trace, player);
                try (var denied = MolangActionPermission.push(false)) {
                    check(YsmSyncFunction.request(null, List.of(Double.NaN)) == 0, "inactive action window");
                }
            }
            String replay = flush();
            has(replay, "sync-call=2", "sync-return=1", "sync-fail=1", "animation.sync-handler=1");
            check(!replay.contains("sync-trigger="), "a remote handler cannot publish local events");
        } finally {
            parser.setValue("q.sync_probe", 0);
            PackUserFunctions.retirePlayer(player, main);
            PackUserFunctions.register(base, Map.of());
            MolangPhysicsRuntime.retireScope(null, main);
        }
    }

    private static RawDataFile script(String body) {
        return new RawDataFile("", body.getBytes(StandardCharsets.UTF_8));
    }

    private String flush() {
        clock.addAndGet(TraceRuntime.WINDOW_NANOS);
        runtime.flushDue();
        String text = " " + String.join(" ", lines) + " ";
        lines.clear();
        return text;
    }

    private static void has(String output, String... columns) {
        for (String column : columns) check(output.contains(" " + column + " "), column + " missing from " + output);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }
}

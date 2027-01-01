package com.fox.ysmu;

import com.fox.ysmu.command.YsmCommand;
import com.fox.ysmu.compat.ServerUtilitiesCompat;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.storage.CacheMaintenance;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.SyncPlayerMotionState;
import com.fox.ysmu.network.message.SyncStarModels;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.discovery.ASMDataTable;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLLoadCompleteEvent;
import cpw.mods.fml.common.event.FMLPostInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;

public class CommonProxy {

    // preInit "Run before anything else. Read your config, create blocks, items, etc, and register them with the
    // GameRegistry." (Remove if not needed)
    public void preInit(FMLPreInitializationEvent event) {
        Config.init(event.getSuggestedConfigurationFile());
        // 评审 13：目录由 NativeLoader.load 自己创建，所以它可以在扫描前加载。先加载再派发扫描，
        // 避免工作线程在扫描途中触发惰性加载和 attempted/available 的可见性竞态。
        NativeLoader.ensureLoaded();
        var roots = ServerModelManager.initializeModelRoots(
            event.getModConfigurationDirectory()
                .toPath()
                .toAbsolutePath()
                .normalize()
                .getParent(),
            System.getenv());
        CacheMaintenance.initialize();
        GlobalCache.initialize(roots.cacheGuard());
        if (FMLCommonHandler.instance()
            .getSide()
            .isServer()) {
            // 专服没有客户端 LocalModelLoader，可以让普通目录在后台扫描；扫描期间的登录先挂起，发布后补发同步。
            ServerModelManager.startDedicatedReload();
        } else {
            // 客户端/集成服必须在 init 前拿到本机目录，否则 LocalModelLoader 的一次性启动标记会读到空目录。
            ServerModelManager.reloadPacks();
        }
        ysmu.LOG.info("I am ysmu at version " + Tags.VERSION);
        if (Loader.isModLoaded("geckolib")) {
            ysmu.LOG.warn(
                "Old geckolib-*.jar found: this build embeds the engine itself, so DELETE that jar or the two copies will conflict.");
        }
    }

    // load "Do your mod setup. Build whatever data structures you care about. Register recipes." (Remove if not needed)
    public void init(FMLInitializationEvent event) {
        NetworkHandler.init();
    }

    // postInit "Handle interaction with other mods, complete your setup based on this." (Remove if not needed)
    public void postInit(FMLPostInitializationEvent event) {}

    public void loadComplete(FMLLoadCompleteEvent event, ASMDataTable scan) {}

    /**
     * 注册服务端命令，并在同一事件里把 {@code /ysm} 的各子命令权限节点登记给 ServerUtilities（若已安装）。
     *
     * <p>
     * {@code FMLServerStartingEvent} 是合法的登记点：ServerUtilities 的 {@code PermissionAPI.registerNode}
     * 要求 loader state 严格晚于 PREINITIALIZATION（{@code PermissionAPI.java:49-51}），而该事件分发时 state 仍
     * 是 AVAILABLE、分发完才 transition 到 SERVER_STARTING（{@code Loader.java:789-790}）；ServerUtilities 自己
     * 也在这个事件里给已注册命令生成根节点，所以两者重合。细节与节点表见 {@link ServerUtilitiesCompat} 类注释。
     * </p>
     */
    // register server commands in this event handler (Remove if not needed)
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new YsmCommand());
        ServerUtilitiesCompat.install();
    }

    public void handleStarModels(SyncStarModels message) {}

    public void handlePlayerMotionState(SyncPlayerMotionState message) {}
}

package com.fox.ysmu;

import net.minecraftforge.common.MinecraftForge;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.fox.ysmu.api.internal.event.ExtensionEventHandlerLoader;
import com.fox.ysmu.command.CacheCommand;
import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.model.ModelExportService;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.ServerPreviews;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor;
import com.fox.ysmu.network.sync.ServerMxcTransfers;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.SidedProxy;
import cpw.mods.fml.common.discovery.ASMDataTable;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLLoadCompleteEvent;
import cpw.mods.fml.common.event.FMLPostInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import cpw.mods.fml.common.eventhandler.Event;

@Mod(modid = ysmu.MODID, version = Tags.VERSION, name = "ysmu", acceptedMinecraftVersions = "[1.7.10]")
public class ysmu {

    public static final String MODID = "ysmu";
    public static final Logger LOG = LogManager.getLogger(MODID);
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping()
        .setPrettyPrinting()
        .create();

    @SidedProxy(clientSide = "com.fox.ysmu.client.ClientProxy", serverSide = "com.fox.ysmu.CommonProxy")
    public static CommonProxy proxy;

    private ASMDataTable extensionScan;

    /**
     * YesSteveModel.java:34-47,65-67 checks whether the mod can serve extensions. The 1.7 host remains usable
     * with its Java renderer when JNI is disabled or unsupported. FML injects the selected physical-side proxy
     * before pre-init (FMLModContainer.java:512). A native module's status belongs to NativeLoader.
     */
    public static boolean isAvailable() {
        return proxy != null;
    }

    public static void registerEventHandler(Object handler) {
        MinecraftForge.EVENT_BUS.register(handler);
    }

    public static boolean postEvent(Event event) {
        return MinecraftForge.EVENT_BUS.post(event);
    }

    @Mod.EventHandler
    // preInit "Run before anything else. Read your config, create blocks, items, etc, and register them with the
    // GameRegistry." (Remove if not needed)
    public void preInit(FMLPreInitializationEvent event) {
        proxy.preInit(event);
        extensionScan = event.getAsmData();
    }

    @Mod.EventHandler
    // load "Do your mod setup. Build whatever data structures you care about. Register recipes." (Remove if not needed)
    public void init(FMLInitializationEvent event) {
        proxy.init(event);
    }

    @Mod.EventHandler
    // postInit "Handle interaction with other mods, complete your setup based on this." (Remove if not needed)
    public void postInit(FMLPostInitializationEvent event) {
        proxy.postInit(event);
    }

    @Mod.EventHandler
    // register server commands in this event handler (Remove if not needed)
    public void serverStarting(FMLServerStartingEvent event) {
        var scope = RuntimeTrace.startServer();
        try {
            ServerModelTransferExecutor.start();
            ModelExportService.open(event.getServer());
            proxy.serverStarting(event);
        } catch (RuntimeException | Error failure) {
            ModelExportService.close();
            ServerMxcTransfers.clear();
            ServerModelTransferExecutor.stop();
            RuntimeTrace.stopServer(scope);
            throw failure;
        }
    }

    @Mod.EventHandler
    public void loadComplete(FMLLoadCompleteEvent event) {
        ASMDataTable scan = extensionScan;
        extensionScan = null;
        if (scan == null) return;
        ExtensionEventHandlerLoader.registerAll(MinecraftForge.EVENT_BUS, scan);
        proxy.loadComplete(event, scan);
    }

    @Mod.EventHandler
    public void serverStopping(FMLServerStoppingEvent event) {
        try {
            ModelExportService.close();
            CacheCommand.SERVER.close();
            ServerMxcTransfers.clear();
            ServerModelTransferExecutor.stop();
            ServerModelManager.cancelPendingReload();
            ServerPreviews.close();
        } finally {
            var scope = RuntimeTrace.server();
            if (scope != null) RuntimeTrace.stopServer(scope);
        }
    }
}

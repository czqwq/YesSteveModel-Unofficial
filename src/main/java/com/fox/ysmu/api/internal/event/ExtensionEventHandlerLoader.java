package com.fox.ysmu.api.internal.event;

import java.util.List;
import java.util.function.Predicate;

import com.fox.ysmu.api.annotation.YsmEventHandler;
import com.fox.ysmu.api.internal.ExtensionScan;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.discovery.ASMDataTable;
import cpw.mods.fml.common.discovery.ASMDataTable.ASMData;
import cpw.mods.fml.common.eventhandler.EventBus;

/**
 * Internal Forge discovery and registration bridge for {@link YsmEventHandler}.
 *
 * <p>
 * Execution: discovery and registration run in the load-complete listener's invocation window. Registration does not
 * grant render-thread access to constructors or later callbacks.
 *
 * <p>
 * Failure: qualification failures are isolated per handler. Failed registration is rolled back on the same bus and
 * handler instance. A rollback failure is retained with the original error; listeners may remain installed.
 *
 * <p>
 * Seam: implements [optional handler admission](docs/architecture/integration/overview.md#失败隔离与声明寿命); see the [rollback
 * verification boundary](docs/status/known-issues/integration.md#可选-handler-注册回滚).
 */
public final class ExtensionEventHandlerLoader {

    private static final String ANNOTATION_NAME = YsmEventHandler.class.getName();

    private ExtensionEventHandlerLoader() {}

    /** Forge 1.7 provides its shared scan table at pre-init and invokes load complete on the mod instance. */
    public static void registerAll(EventBus eventBus, ASMDataTable scanData) {
        List<String> handlerNames;
        try {
            handlerNames = discoverHandlerNames(scanData, Loader::isModLoaded);
        } catch (RuntimeException | LinkageError exception) {
            ysmu.LOG.error("Failed to discover @YsmEventHandler classes", exception);
            return;
        }

        ClassLoader loader = ExtensionEventHandlerLoader.class.getClassLoader();
        if (loader == null) {
            loader = ClassLoader.getSystemClassLoader();
        }
        for (String handlerName : handlerNames) {
            registerOne(eventBus, handlerName, loader);
        }
    }

    static List<String> discoverHandlerNames(ASMDataTable scanData, Predicate<String> active) {
        return ExtensionScan.files(scanData, ANNOTATION_NAME, active)
            .stream()
            .flatMap(
                file -> file.types()
                    .stream())
            .map(ASMData::getClassName)
            .distinct()
            .sorted()
            .toList();
    }

    static void registerOne(EventBus eventBus, String handlerName, ClassLoader loader) {
        ExtensionEventHandlerRegistration.Outcome outcome;
        try {
            outcome = ExtensionEventHandlerRegistration.prepare(handlerName, loader);
        } catch (ExtensionEventHandlerRegistration.Failure failure) {
            if (failure.stage() == ExtensionEventHandlerRegistration.Stage.CHECKER_MISSING) {
                ysmu.LOG.error(
                    "Skipping @YsmEventHandler {} because checker {} is missing. "
                        + "Add the YSMU JAR to annotationProcessor.",
                    handlerName,
                    failure.subject());
            } else {
                ysmu.LOG.error(
                    "Skipping @YsmEventHandler {}: {} ({})",
                    handlerName,
                    failure.getMessage(),
                    failure.subject(),
                    failure.getCause());
            }
            return;
        }

        if (!outcome.shouldRegister()) {
            ysmu.LOG.warn(
                "Skipping @YsmEventHandler {}: status={}, coverageComplete={}, issues={}",
                handlerName,
                outcome.status(),
                outcome.coverageComplete(),
                outcome.issues());
            return;
        }
        if (outcome.hasWarnings()) {
            ysmu.LOG.warn(
                "Registering @YsmEventHandler {} with compatibility warnings: "
                    + "status={}, coverageComplete={}, issues={}",
                handlerName,
                outcome.status(),
                outcome.coverageComplete(),
                outcome.issues());
        }

        try {
            eventBus.register(outcome.handler());
        } catch (RuntimeException | LinkageError exception) {
            try {
                eventBus.unregister(outcome.handler());
            } catch (RuntimeException | LinkageError rollbackFailure) {
                if (rollbackFailure != exception) exception.addSuppressed(rollbackFailure);
                ysmu.LOG.error(
                    "Failed to register @YsmEventHandler {} and roll back its listeners; residual listeners may remain",
                    handlerName,
                    exception);
                return;
            }
            ysmu.LOG.error("Failed to register @YsmEventHandler {}; rolled back its listeners", handlerName, exception);
            return;
        }
        ysmu.LOG.info("Registered @YsmEventHandler {}", handlerName);
    }
}

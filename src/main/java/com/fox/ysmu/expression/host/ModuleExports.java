package com.fox.ysmu.expression.host;

import java.lang.reflect.Method;

/**
 * Compatibility for ExpressionRegistry.Builder.java:594 in the Java 8 base entry. Module did not exist
 * on Java 8. On modular VMs use the actual defining module even when a loader ignores multi-release entries.
 */
public final class ModuleExports {

    private static final Method MODULE = moduleMethod();

    private ModuleExports() {}

    private static Method moduleMethod() {
        try {
            return Class.class.getMethod("getModule");
        } catch (NoSuchMethodException java8) {
            return null;
        }
    }

    public static boolean isExported(Class<?> type, String packageName) {
        if (MODULE == null) return true;
        try {
            Object module = MODULE.invoke(type);
            return (boolean) MODULE.getReturnType()
                .getMethod("isExported", String.class)
                .invoke(module, packageName);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot check Java module exports", failure);
        }
    }
}

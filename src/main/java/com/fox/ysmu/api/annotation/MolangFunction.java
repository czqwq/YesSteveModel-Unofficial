package com.fox.ysmu.api.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import com.fox.ysmu.api.molang.MolangEffect;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface MolangFunction {

    String value() default "";

    String namespace() default "";

    /** Uses the origin subject, context, and any component receiver. Arguments still use the current environment. */
    boolean alwaysOrigin() default false;

    MolangEffect effect() default MolangEffect.CONTEXT;

    int minArgs() default -1;

    int maxArgs() default -1;
}

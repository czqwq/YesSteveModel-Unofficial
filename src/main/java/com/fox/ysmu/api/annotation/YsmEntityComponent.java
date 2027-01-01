package com.fox.ysmu.api.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface YsmEntityComponent {

    String value();

    String modId() default "";

    MolangDependency[] dependencies() default {};

    MolangAdmissionMode mode() default MolangAdmissionMode.AUTO;
}

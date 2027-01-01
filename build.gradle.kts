plugins {
    id("com.messthings.messcollection") version "1.0.1"
    id("com.gtnewhorizons.gtnhconvention")
}

// 原生库默认用 native/<platform>/ 下预分发的二进制（随 jar 发布）；本机重编用 -PysmuNative=build（要求 cargo）。
apply(from = "gradle/native.gradle")
apply(from = "gradle/port-review.gradle")
apply(from = "gradle/declarations.gradle")
apply(from = "gradle/default-animations.gradle")

// GTNHGradle 2.0.34 JVMDowngraderModule.java:350-392 adds two class directory downgrades
// to test, even when it has no sources. The tools/ checks use their own classpaths.
// Restore Gradle's empty test inputs in that case, leaving downgradeJar and direct tasks intact.
tasks.named<Test>("test") {
    val tests = sourceSets["test"]
    if (tests.allSource.isEmpty && tests.allSource.buildDependencies.getDependencies(this).isEmpty()) {
        setDependsOn(dependsOn.filterNot {
            it is TaskProvider<*> && it.name in setOf("downgradeMainClasses", "downgradeTestClasses")
        })
        testClassesDirs = tests.output.classesDirs
        classpath = tests.runtimeClasspath
    }
}

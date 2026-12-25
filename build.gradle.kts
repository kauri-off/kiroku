import org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask
import java.time.Duration

buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        classpath(libs.kotlin.gradle.plugin)
        classpath(libs.ksp.gradle.plugin)
        // The check of :core runs on the ASM that AGP brings.
        classpath(libs.animal.sniffer) { exclude(group = "org.ow2.asm") }
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.ktlint)
}

abstract class TestSlot : BuildService<BuildServiceParameters.None>

val testSlot =
    gradle.sharedServices.registerIfAbsent("testSlot", TestSlot::class) {
        maxParallelUsages.set(1)
    }

allprojects {
    tasks.withType<BaseKtLintCheckTask>().configureEach {
        inputs.property("ktlintProjectDir", projectDir.absolutePath)
    }
}

subprojects {
    apply(plugin = "org.jlleitschuh.gradle.ktlint")

    tasks.withType<Test>().configureEach {
        usesService(testSlot)
        maxParallelForks = 1
        maxHeapSize = "1536m"
        timeout = Duration.ofMinutes(10)
        if (path != ":app:testDebugUnitTest") timeout.disallowChanges()
    }
}

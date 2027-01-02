import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.scpk"
version = "0.1.0-preview.10"
repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        testFramework(TestFrameworkType.Platform)
        pluginVerifier()
        val ideaHome = providers.environmentVariable("IDEA_HOME")
        if (ideaHome.isPresent) local(ideaHome.get()) else intellijIdea("2026.3.2")
        bundledPlugin("com.intellij.java")
        bundledPlugin("com.intellij.platform.testRunner")
        bundledPlugin("com.intellij.platform.vcs")
        bundledPlugin("Git4Idea")
        bundledPlugin("org.jetbrains.idea.maven")
        bundledPlugin("org.jetbrains.plugins.yaml")
        bundledPlugin("com.intellij.modules.json")
        val scala = providers.environmentVariable("SCALA_PLUGIN")
        if (scala.isPresent) localPlugin(scala.get()) else plugin("org.intellij.scala", "2026.3.34")
    }
    testImplementation("junit:junit:4.13.2")
}
kotlin {
    jvmToolchain(25)
    compilerOptions.jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
}
intellijPlatform {
    pluginVerification {
        ides {
            val localHome = providers.environmentVariable("IDEA_HOME")
            if (localHome.isPresent) local(localHome) else create("IU", "2026.3.2")
        }
    }
    pluginConfiguration {
        ideaVersion { sinceBuild = "263"; untilBuild = provider { null } }
    }
}
tasks.processResources {
    from("../schema") { include("*.json"); into("schema") }
}

tasks.test {
    inputs.file("../target/debug/scpk")
    systemProperty("scpk.withoutGit", providers.gradleProperty("withoutGit").isPresent)
    inputs.dir("../schema/examples")
    systemProperty("scpk.examples", file("../schema/examples").absolutePath)
    systemProperty("scpk.repair", file("../schema/examples/repair.json").absolutePath)
    inputs.dir("../crates/scpk/tests/fixtures/idea")
    environment.remove("CI")
    systemProperty("scpk.bin", file("../target/debug/scpk").absolutePath)
    systemProperty("scpk.fixture", file("../crates/scpk/tests/fixtures/idea").absolutePath)
    environment("SCPK_DAEMON_DIR", temporaryDir.resolve("daemon"))
    environment("SCPK_DAEMON_FALLBACK_DIR", temporaryDir.resolve("daemon"))
}

// The importer must work in POM-free projects without the bundled Maven plugin.
tasks.named<org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask>("prepareTestSandbox") {
    disabledPlugins.add("org.jetbrains.idea.maven")
    if (providers.gradleProperty("withoutGit").isPresent) disabledPlugins.add("Git4Idea")
}

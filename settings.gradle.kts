pluginManagement {
  repositories {
    maven("https://maven.kikugie.dev/releases")
    maven("https://maven.wagyourtail.xyz/releases")
    maven("https://maven.wagyourtail.xyz/snapshots")
    mavenCentral()
    gradlePluginPortal()
  }
}

// Stonecutter and unimined pull kotlinx-serialization at incompatible versions; use one that
// satisfies both.
buildscript {
  configurations.classpath { resolutionStrategy.force("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1") }
}

// unimined owns the mappings, the Minecraft classpath, the dev runs and the remap that turns the
// development jar into the one a launcher loads.
plugins {
  id("dev.kikugie.stonecutter") version "0.7.11"
  id("xyz.wagyourtail.unimined") version "1.4.1" apply false
  id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "RegistryExtractor"

stonecutter {
  create(rootProject) {
    version("1.19.2-forge", "1.19.2")
    vcsVersion = "1.19.2-forge"
  }
}

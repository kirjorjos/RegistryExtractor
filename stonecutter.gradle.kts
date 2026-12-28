import java.io.File
import net.minecheck.gradle.MinecheckLifecycleTest

plugins {
  base
  `maven-publish`
  id("dev.kikugie.stonecutter")
  id("net.minecheck")
}

val mcVersion: String = property("minecraft_version") as String
val nodeName = "$mcVersion-forge"
val nodeDir = layout.projectDirectory.dir("versions/$nodeName")
val minecheckVersion: String = property("minecheck_version") as String
val minecheckJarName = "MineCheck-forge-$mcVersion-$minecheckVersion-deobf.jar"
val minecheckJarUrl =
  "https://github.com/kirjorjos/Minecheck/releases/download/v$minecheckVersion/$minecheckJarName"
val clientRunDir = layout.projectDirectory.dir("src/forge/mod/run/client")
val minecheckModsDir = clientRunDir.dir("mods")

// One source for the mod version: the release workflow bumps `registryextractor.version` in
// gradle.properties, and the root and every node read it here.
version = property("registryextractor.version") as String

group = "com.kirjorjos.registry-extractor"

// The jar prefix the release names every asset with; `.github/metadata.json` declares the same one.
// The extractor's own post-run assertions. Applied here rather than to Minecheck's build, so they
// run in seconds against the files the suite copies back and need no harness checkout.
apply(from = "gradle/validate-extractor-output.gradle")

val artifactPrefix = "RegistryExtractor"

val loaderModules = listOf("forge")

fun loaderJarDir(): File =
  nodeDir.dir("build/libs").asFile

val artifactsVersion = "$mcVersion-$version"

tasks.register("buildAll") {
  group = "build"
  description = "Builds every loader's distributable jar (:$nodeName:productionJar)"
  dependsOn(":$nodeName:productionJar")
}

tasks.register("checkModule") {
  group = "verification"
  description = "Compiles the extractor module"
  dependsOn(":$nodeName:classes")
}

/**
 * The jars a release attaches: the remapped jar a launcher loads, and its `-deobf` twin - the same
 * code in development names, for reading stack traces. Both are named the way the release check
 * expects (`<prefix><loader>-<mc>-<version><variant>.jar`), so the staged set and the assets agree.
 */
tasks.register<Copy>("collectArtifacts") {
  group = "build"
  description = "Builds every loader jar and copies them into build/artifacts"
  dependsOn("buildAll")

  loaderModules.forEach { loader ->
    val name = "$artifactPrefix-$loader-$artifactsVersion"
    from(loaderJarDir()) { include("$name.jar", "$name-deobf.jar") }
  }

  val artifactsDir = layout.buildDirectory.dir("artifacts").get().asFile
  into(artifactsDir)

  // A Copy only adds files, so a jar from another version or an older SHA256SUMS.txt would ride
  // along into the release. Starting empty makes the staged tree describe this invocation alone.
  doFirst { delete(artifactsDir) }
}

// Stage the node's jars under build/libs where the shared build check looks.
tasks.register<Copy>("stageJars") {
  group = "build"
  description = "Stages the loader jars under build/libs for the shared build check"
  dependsOn("buildAll")

  loaderModules.forEach { loader ->
    from(loaderJarDir()) { include("$artifactPrefix-$loader-$artifactsVersion*.jar") }
  }

  into(layout.buildDirectory.dir("libs"))
}

// One version and group for the whole tree: a module's jar name carries the version a release bumps.
subprojects {
  group = rootProject.group
  version = rootProject.version
}

tasks.named("build") { dependsOn("stageJars") }

// The shared `lifecycle` check runs one task per loader, named `test<Loader>All`, and uploads
// `src/<loader>/mod/run` as that leg's artifact. The suite is driven by the published Minecheck
// Gradle plugin against this module's own dev client, so the build owns the run rather than
// shelling out to a cloned Minecheck checkout.
val stageMinecheckScripts =
  tasks.register<Sync>("stageMinecheckScripts") {
    group = "verification"
    description = "Stages the Minecheck Lua scripts with the Minecraft version substituted"
    from(layout.projectDirectory.dir("tests/minecheck/scripts")) {
      include("*.lua")
      filter { line -> line.replace("__EXPECTED_VERSION__", mcVersion) }
    }
    into(layout.buildDirectory.dir("minecheck-scripts"))
  }

val installMinecheckMod =
  tasks.register("installMinecheckMod") {
    group = "verification"
    description = "Installs the pinned Minecheck release jar into the client's mods folder"
    val modsDir = minecheckModsDir.asFile
    doLast {
      modsDir.mkdirs()
      modsDir
        .listFiles { file -> file.isFile && file.name.startsWith("MineCheck-forge-") && file.name.endsWith(".jar") }
        ?.filter { it.name != minecheckJarName }
        ?.forEach { it.delete() }
      val target = File(modsDir, minecheckJarName)
      if (!target.isFile || target.length() == 0L) {
        logger.lifecycle("Downloading Minecheck {} from {}", minecheckVersion, minecheckJarUrl)
        try {
          java.net.URI(minecheckJarUrl).toURL().openStream().use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
          }
        } catch (e: Exception) {
          target.delete()
          throw org.gradle.api.GradleException("Could not download $minecheckJarUrl", e)
        }
      }
    }
  }

// Forge creates config/fml.toml on first launch and corrects it while its file watcher is attached,
// which can race into a ConcurrentModificationException on a fresh run directory. Seed the file
// first so there is nothing for the watcher to reload during correction.
val seedForgeConfig =
  tasks.register("seedForgeConfig") {
    group = "verification"
    description = "Seeds the client's Forge config before launch"
    val fmlConfig = clientRunDir.file("config/fml.toml").asFile
    outputs.upToDateWhen { false }
    doLast {
      if (fmlConfig.isFile && fmlConfig.length() > 0L) return@doLast
      fmlConfig.parentFile.mkdirs()
      fmlConfig.writeText(
        """
        # Enable forge global version checking
        versionCheck = true
        # does the splashscreen run
        splashscreen = true
        # Disables Optimized DFU client-side.
        disableOptimizedDFU = true
        defaultConfigPath = "defaultconfigs"
        # max threads for parallel loading : -1 uses Runtime#availableProcessors
        maxThreads = -1
        """
          .trimIndent() + "\n"
      )
    }
  }

val clearExtractorOutputs =
  tasks.register("clearExtractorOutputs") {
    group = "verification"
    description = "Removes extraction outputs and verdicts from the previous suite run"
    val runDir = clientRunDir.asFile
    doLast {
      listOf(
          "extractor-test.json",
          "extractor-typed.json",
          "registry.json",
          "extractor-spaced file.json",
          "extractor-test.zip",
          "extractor-locale.zip",
          "extractor-locales.txt",
        )
        .forEach { File(runDir, it).delete() }
      listOf("run-result.json", "run-result-suite.json", "run-result-locale.json").forEach {
        File(runDir, "config/minecheck/$it").delete()
      }
      File(System.getProperty("user.home"), ".minecheck-extractor-home.json").delete()
    }
  }

val minecheckScriptsDir = layout.buildDirectory.dir("minecheck-scripts").get().asFile.absolutePath
val minecheckLaunchFile = nodeDir.file("build/minecheck/client-launch.txt")
val minecheckResultFile = clientRunDir.file("config/minecheck/run-result.json")

val testForgeSuite =
  tasks.register<MinecheckLifecycleTest>("testForgeSuite") {
    group = "verification"
    description = "Runs the Registry Extractor extraction suite under Minecheck"
    loaderTask.set(":$nodeName:runClient")
    dependsOn(
      ":$nodeName:devHelperClientLaunch",
      stageMinecheckScripts,
      installMinecheckMod,
      seedForgeConfig,
      clearExtractorOutputs,
    )
    script.set("extractor-client.lua")
    scriptsDir.set(minecheckScriptsDir)
    clientLaunchFile.set(minecheckLaunchFile)
    runDir.set(clientRunDir.asFile.absolutePath)
    resultFile.set(minecheckResultFile)
    worldName.set("minecheck_world")
    xvfbRun.set(true)
    outputs.upToDateWhen { false }
    doLast {
      val result = minecheckResultFile.asFile
      if (result.isFile) {
        result.copyTo(
          File(result.parentFile, "run-result-suite.json"),
          overwrite = true,
        )
      }
    }
  }

val testForgeLocale =
  tasks.register<MinecheckLifecycleTest>("testForgeLocale") {
    group = "verification"
    description = "Runs the locale+zip extraction suite under Minecheck"
    loaderTask.set(":$nodeName:runClient")
    dependsOn(
      ":$nodeName:devHelperClientLaunch",
      stageMinecheckScripts,
      installMinecheckMod,
      seedForgeConfig,
    )
    mustRunAfter(testForgeSuite)
    script.set("extractor-locale-client.lua")
    scriptsDir.set(minecheckScriptsDir)
    clientLaunchFile.set(minecheckLaunchFile)
    runDir.set(clientRunDir.asFile.absolutePath)
    resultFile.set(minecheckResultFile)
    worldName.set("extractor_locale")
    xvfbRun.set(true)
    outputs.upToDateWhen { false }
    val requestFile = clientRunDir.file("extractor-locales.txt").asFile
    doFirst {
      requestFile.parentFile.mkdirs()
      requestFile.writeText("fr_FR\n")
    }
  }

val afterForgeLocale =
  tasks.register("afterForgeLocale") {
    group = "verification"
    description = "Records the locale verdict, restores the suite verdict and removes the locale request"
    val configDir = File(clientRunDir.asFile, "config/minecheck")
    doLast {
      val result = File(configDir, "run-result.json")
      if (result.isFile) {
        result.copyTo(File(configDir, "run-result-locale.json"), overwrite = true)
      }
      val suite = File(configDir, "run-result-suite.json")
      if (suite.isFile) {
        suite.copyTo(result, overwrite = true)
      }
      File(clientRunDir.asFile, "extractor-locales.txt").delete()
    }
  }

testForgeLocale.configure { finalizedBy(afterForgeLocale) }

// A finalizer runs after the suite whether it passed or failed, which is what makes a red run still
// print its in-game verdict and check the files it managed to write.
val testForgeAll =
  tasks.register("testForgeAll") {
    group = "verification"
    description = "Runs the Registry Extractor Minecheck lifecycle suite and post-run assertions"
    dependsOn(testForgeSuite, testForgeLocale)
    finalizedBy("validateExtractorOutput")
  }

// The shared `node-matrix` check runs `test-<node>` per node; alias it to the full Forge suite.
tasks.register("test-$nodeName") {
  group = "verification"
  description = "Runs every suite for this node through the shared node-matrix entry point"
  dependsOn(testForgeAll)
}

publishing {
  publications {
    create<MavenPublication>("mavenJava") {
      artifactId = "registry-extractor"
      // `stageJars` is a `Copy` task, and a task's artifact is its output *directory*; Gradle refuses
      // to publish that (`Invalid publication 'mavenJava': artifact file is a directory`). Name the
      // two jars it stages instead, with a classifier on the `-deobf` twin so both fit under the one
      // artifact id. `builtBy` still makes the publication depend on the staging copy.
      loaderModules.forEach { loader ->
        val staged = "$artifactPrefix-$loader-$artifactsVersion"
        artifact(file("build/libs/$staged.jar")) { builtBy(tasks.named("stageJars")) }
        artifact(file("build/libs/$staged-deobf.jar")) {
          classifier = "deobf"
          builtBy(tasks.named("stageJars"))
        }
      }
    }
  }
  repositories {
    maven {
      name = "GitHubPackages"
      url = uri("https://maven.pkg.github.com/kirjorjos/RegistryExtractor")
      credentials {
        username = System.getenv("GITHUB_ACTOR") ?: "github-actions"
        password = System.getenv("GITHUB_TOKEN")
      }
    }
  }
}

stonecutter active "1.19.2-forge" /* [SC] DO NOT EDIT */

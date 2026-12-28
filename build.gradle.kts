import java.io.File
import net.minecheck.gradle.LaunchDescriptor

plugins {
  java
  id("xyz.wagyourtail.unimined")
  id("net.minecheck")
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(17)) } }

group = "com.kirjorjos.registry-extractor"
version = property("registryextractor.version") as String

val mcVersion = stonecutter.current.version

sourceSets.main.get().java.srcDir(
  rootProject.layout.projectDirectory.dir("src/forge/mod/src/main/java")
)
sourceSets.main.get().resources.srcDir(rootProject.file("src/forge/mod/resources"))

// The compatible range the mod metadata declares, from the same single source of truth: "1.18.2"
// accepts 1.18.x, "26.1" accepts 26.1.x. Hardcoding the range in mods.toml is how a build reports a
// plausible-looking wrong version once the branch moves.
val mcNext =
  mcVersion.split('.').let { parts ->
    if (parts.size >= 2) "${parts[0]}.${parts[1].toInt() + 1}" else mcVersion
  }

// The one licence identifier in the tree; mods.toml declares `${licence}` and processResources fills
// it in, so the metadata cannot drift from LICENSE.txt.
val licence = property("licence") as String

// The Forge line this version branch builds against; mods.toml accepts anything from 43 upwards.
val forgeVersion = "43.5.0"

unimined.minecraft {
  version(mcVersion)
  mappings { mojmap() }
  minecraftForge { loader(forgeVersion) }
  // The plain `jar` below is the development view (Mojmap names) that a dev client can load;
  // `productionJar` is that same code remapped into Forge's production namespace.
  defaultRemapJar = false
}

repositories { mavenCentral() }

// The client run directory the Minecheck lifecycle task also stages into. Keeping the run task and
// the harness on one working directory is what lets the Lua scripts' relative output paths land
// where validateExtractorOutput reads them.
val runClientDir = rootProject.layout.projectDirectory.dir("src/forge/mod/run/client").asFile

dependencies {
  // ForgeGradle put jsr305 on the compile classpath by itself; unimined's Minecraft classpath does
  // not carry it, and ExtractFluids imports `javax.annotation.Nullable`.
  compileOnly("com.google.code.findbugs:jsr305:3.0.2")
}

tasks.processResources {
  inputs.property("version", project.version)
  inputs.property("minecraftVersion", mcVersion)
  inputs.property("minecraftNext", mcNext)
  inputs.property("licence", licence)
  // mods.toml declares `${version}` once and this is the only place it is filled in; the old
  // `${file.jarVersion}` required a manifest attribute to exist or the mod loaded as version 0.0NONE.
  filesMatching("META-INF/mods.toml") {
    expand(
      "version" to project.version.toString(),
      "minecraft_version" to mcVersion,
      "minecraft_next" to mcNext,
      "licence" to licence,
    )
  }
}

val jarBaseName = "RegistryExtractor-forge"
val jarVersion = "$mcVersion-${project.version}"

tasks.jar {
  archiveBaseName.set(jarBaseName)
  archiveVersion.set(jarVersion)
  // The development view of the mod. The release attaches it beside the remapped jar.
  archiveClassifier.set("deobf")
}

// unimined's remap targets the plain `jar`, which is disabled for redistribution here because the
// jar a launcher loads has to carry Forge's `m_12345_` / `f_12345_` names: a jar built against
// Mojmap names runs in a dev client and dies in a production instance.
val minecraftConfig =
  extensions
    .getByType(xyz.wagyourtail.unimined.api.UniminedExtension::class.java)
    .minecrafts[sourceSets.main.get()]
    ?: error("unimined registered no minecraft config for the main source set")

val productionJar =
  minecraftConfig.remap(tasks.jar.get(), "productionJar") {
    asJar {
      archiveBaseName.set(jarBaseName)
      archiveVersion.set(jarVersion)
      archiveClassifier.set("")
    }
  }

// The shared release template builds `:node:productionJar` and `:node:shadowJar`; this project's
// loadable jars are `productionJar` and the deobf `jar`, so expose the expected name as an alias.
tasks.register("shadowJar") {
  group = "build"
  description = "Alias for the deobf jar the release stages"
  dependsOn(tasks.jar)
}

tasks.named("assemble") { dependsOn(productionJar) }

tasks.named<JavaExec>("runClient") { workingDir = runClientDir }

private val minecheckPlaceholderRegex = Regex("\\$\\{([^}]+)}")

private fun minecheckResolvePlaceholders(s: String, props: Map<String, () -> String>): String =
  minecheckPlaceholderRegex.replace(s) { match ->
    props[match.groupValues[1]]?.invoke() ?: match.value
  }

private fun minecheckJavaExecFields(task: JavaExec): Map<String, String> {
  val props =
    (task as? xyz.wagyourtail.unimined.api.runs.RunConfig)?.properties ?: emptyMap()
  fun join(values: List<String>): String =
    LaunchDescriptor.joinList(values.map { minecheckResolvePlaceholders(it, props) })
  return linkedMapOf(
    "classpath" to task.classpath.asPath,
    "javaExecutable" to task.javaLauncher.get().executablePath.asFile.absolutePath,
    "mainClass" to task.mainClass.get(),
    "args" to join(task.args.orEmpty()),
    "jvmArgs" to join(task.jvmArgs.orEmpty()),
    "systemProperties" to
      join(
        task.systemProperties.map { (key, value) ->
          "${minecheckResolvePlaceholders(key, props)}=${minecheckResolvePlaceholders(value?.toString() ?: "", props)}"
        }
      ),
    "environment" to
      LaunchDescriptor.encodeEnvironment(
        task.environment.mapValues { (_, value) ->
          minecheckResolvePlaceholders(value?.toString() ?: "", props)
        }
      ),
    "workingDir" to (task.workingDir as File).absolutePath,
  )
}

private fun writeMinecheckDescriptor(task: JavaExec, out: File) {
  out.parentFile.mkdirs()
  val sb = StringBuilder()
  minecheckJavaExecFields(task).forEach { (key, value) ->
    sb.append(key).append('=').append(value).append('\n')
  }
  out.writeText(sb.toString())
}

tasks.register("devHelperDownloadAssets") {
  doLast {
    val ext =
      project.extensions.getByType(xyz.wagyourtail.unimined.api.UniminedExtension::class.java)
        as xyz.wagyourtail.unimined.UniminedExtensionImpl
    val mainSourceSet =
      project.extensions
        .getByType(org.gradle.api.tasks.SourceSetContainer::class.java)
        .named("main")
        .get()
    val mc = ext.minecrafts[mainSourceSet] ?: return@doLast
    val data =
      mc.minecraftData as? xyz.wagyourtail.unimined.internal.minecraft.resolver.MinecraftDownloader
        ?: return@doLast
    val assetIndex = data.metadata.assetIndex ?: return@doLast
    xyz.wagyourtail.unimined.internal.minecraft.resolver.AssetsDownloader.downloadAssets(
      project,
      assetIndex,
    )
  }
}

// The lifecycle plugin launches the client directly from this descriptor instead of running
// runClient through a nested Gradle build, so this task has to write the same classpath, main class,
// args and working directory the run task would use.
tasks.register("devHelperClientLaunch") {
  dependsOn(
    tasks.named("classes"),
    configurations.runtimeClasspath,
    tasks.named("devHelperDownloadAssets"),
  )
  dependsOn(tasks.named("preRunClient"))
  val out = layout.buildDirectory.file("minecheck/client-launch.txt")
  outputs.file(out)
  // The descriptor mirrors runClient's mutable classpath and arguments; always rewrite it.
  outputs.upToDateWhen { false }
  doLast {
    val client = tasks.named("runClient").get() as JavaExec
    writeMinecheckDescriptor(client, out.get().asFile)
  }
}

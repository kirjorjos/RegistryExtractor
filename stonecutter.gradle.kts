import java.io.File

plugins {
  base
  `maven-publish`
  id("dev.kikugie.stonecutter")
}

val mcVersion: String = property("minecraft_version") as String
val nodeName = "$mcVersion-forge"
val nodeDir = layout.projectDirectory.dir("versions/$nodeName")

// The release workflow bumps the literal version in build.gradle.kts; mirror it on the root.
val declaredVersion =
  Regex("^\\s*version\\s*=\\s*\"([^\"]+)\"", RegexOption.MULTILINE)
    .find(layout.projectDirectory.file("build.gradle.kts").asFile.readText())
    ?.groupValues?.get(1)
    ?: error("build.gradle.kts declares no version")
version = declaredVersion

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
// `src/<loader>/mod/run` as that leg's artifact. The suite itself is a Minecheck checkout - it
// drives a real client - so this task owns the build and hands the harness the deobf jar: a nested
// `./gradlew` against *this* project would contend for the locks of the invocation that started it.
val testForgeAll =
  tasks.register<Exec>("test-$nodeName") {
    group = "verification"
    description = "Runs the Minecheck lifecycle suite against the deobf extractor jar"
    dependsOn(":$nodeName:jar")

    workingDir = projectDir
    executable = "bash"
    args("tests/minecheck/run.sh")
    environment("LOADER", "forge")
    environment("EXPECTED_VERSION", mcVersion)
    environment(
      "EXTRACTOR_JAR",
      nodeDir.file("build/libs/$artifactPrefix-forge-$artifactsVersion-deobf.jar").asFile.absolutePath,
    )
    environment("REPORT_DIR", "src/forge/mod/run")
    outputs.upToDateWhen { false }
  }

// A finalizer runs after the suite whether it passed or failed, which is what makes a red run still
// print its in-game verdict and check the files it managed to write.
testForgeAll.configure { finalizedBy("validateExtractorOutput") }

tasks.register("testForgeAll") {
  group = "verification"
  description = "Alias for test-$nodeName"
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

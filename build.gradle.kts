plugins {
    id("net.fabricmc.fabric-loom") version "1.17.20"
}

version = providers.gradleProperty("mod_version").get()
group = "dev.kim2091.photondlssrr"

base {
    archivesName.set("phaserr")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

val localMods = file(providers.gradleProperty("local_mods_dir").get())

fun localModJar(prefix: String): ConfigurableFileCollection {
    val match = localMods.listFiles()?.filter { it.name.startsWith(prefix) && it.name.endsWith(".jar") }
        ?: emptyList()
    if (match.isEmpty()) {
        throw GradleException("No $prefix*.jar in $localMods; set local_mods_dir in gradle.properties")
    }
    return files(match)
}

dependencies {
    minecraft("com.mojang:minecraft:${providers.gradleProperty("minecraft_version").get()}")
    implementation("net.fabricmc:fabric-loader:${providers.gradleProperty("loader_version").get()}")

    compileOnly(localModJar("modmenu-"))
    compileOnly(localModJar("cloth-config-fabric-"))
    compileOnly(localModJar("iris-fabric-1.11"))
}

// The Iris 1.12 (Vulkan backend) half: mixins and glue compiled against the Iris 1.12 jar and packed into
// the same mod jar. The main source set never references it; its mixin config applies only with Iris 1.12.
val irisVulkanDir = file(providers.gradleProperty("iris_vulkan_dir").orElse(localMods.path).get())
val irisVulkanJar = files(irisVulkanDir.listFiles()?.filter {
    it.name.startsWith("iris-fabric-1.12") && it.name.endsWith(".jar")
} ?: emptyList<File>())
if (irisVulkanJar.isEmpty) {
    throw GradleException("No iris-fabric-1.12*.jar in $irisVulkanDir; set iris_vulkan_dir in gradle.properties")
}
val irisvk: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output + irisVulkanJar +
        sourceSets.main.get().compileClasspath.filter { !it.name.startsWith("iris-fabric-") }
}

tasks.jar {
    from(irisvk.output)
    // Every copy of the jar carries LICENSE and NOTICE, as Apache-2.0 section 4 asks.
    from(files("LICENSE", "NOTICE")) {
        into("META-INF")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(25)
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") {
        expand(mapOf("version" to project.version))
    }
}

// Offline harness: runs the probe, interop self-test and RR test frame on a hidden SDL window.
// It is a separate source set, so nothing of it goes into the mod jar.
val harness: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
}

val lwjglDir = file(providers.gradleProperty("harness_lwjgl_dir").orElse("harness-libs/lwjgl").get())
val isWindowsHost = System.getProperty("os.name").lowercase().startsWith("windows")
val lwjglNatives = if (isWindowsHost) "natives-windows" else "natives-linux"
// The shim the harness loads: native/build/Release (Windows) or native/build-linux/Release (Linux, build.sh).
val harnessShimDir = providers.gradleProperty("harness_shim_dir")
    .orElse(if (isWindowsHost) "native/build/Release" else "native/build-linux/Release")
val lwjglVersion = "3.4.3"
val harnessLwjgl = files(listOf("lwjgl", "lwjgl-opengl", "lwjgl-vulkan", "lwjgl-sdl").flatMap { m ->
    listOf(
        lwjglDir.resolve("$m/$lwjglVersion/$m-$lwjglVersion.jar"),
        lwjglDir.resolve("$m-$lwjglNatives/$lwjglVersion/$m-$lwjglNatives-$lwjglVersion.jar"),
    )
})

tasks.register<JavaExec>("runHarness") {
    group = "verification"
    description = "Runs the offline Vulkan + GL + NGX harness"
    dependsOn(tasks.named("harnessClasses"), tasks.named("classes"))
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    classpath = harness.output + sourceSets.main.get().output + harnessLwjgl +
        sourceSets.main.get().compileClasspath.filter { it.name.startsWith("joml-") || it.name.startsWith("fastutil-") }
    mainClass.set("dev.kim2091.photondlssrr.harness.Harness")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val logDir = layout.buildDirectory.dir("harness").get().asFile
    args(
        file(providers.gradleProperty("harness_dll_dir").orElse("harness-libs/dlss").get()).absolutePath,
        file(harnessShimDir.get()).absolutePath,
        logDir.absolutePath,
        providers.gradleProperty("harness_validation").get(),
    )
    isIgnoreExitValue = false
}

// The jitter check on the CPU (no GPU, no shim): the Halton table is exact and matches Phase Shaders'
// core/jitter.glsl bit for bit for every Iris frame counter. Part of check, so build runs it.
val checkJitter = tasks.register<JavaExec>("checkJitter") {
    group = "verification"
    description = "Checks the jitter table against Halton (2, 3) and the pack's digests"
    dependsOn(tasks.named("harnessClasses"), tasks.named("classes"))
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    classpath = harness.output + sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    mainClass.set("dev.kim2091.photondlssrr.harness.JitterCheck")
    isIgnoreExitValue = false
}
tasks.named("check") { dependsOn(checkJitter) }

// Offline harness of the Vulkan backend path: NGX DLSS-RR on a Vulkan device made with Minecraft's
// extension set plus the ones the mod adds, fed from buffers and images the way Iris 1.12 holds them.
tasks.register<JavaExec>("runVulkanHarness") {
    group = "verification"
    description = "Runs the offline Vulkan-backend RR harness (no OpenGL)"
    dependsOn(tasks.named("harnessClasses"), tasks.named("classes"))
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    classpath = harness.output + sourceSets.main.get().output + harnessLwjgl +
        sourceSets.main.get().compileClasspath.filter { it.name.startsWith("joml-") || it.name.startsWith("fastutil-") }
    mainClass.set("dev.kim2091.photondlssrr.harness.VulkanHarness")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val logDir = layout.buildDirectory.dir("harness-vulkan").get().asFile
    args(
        file(providers.gradleProperty("harness_dll_dir").orElse("harness-libs/dlss").get()).absolutePath,
        file(harnessShimDir.get()).absolutePath,
        logDir.absolutePath,
        providers.gradleProperty("harness_validation").get(),
    )
    isIgnoreExitValue = false
}

// gradlew runClient -PdevIris applies Iris's and Sodium's access wideners (merged by hand into the
// untracked run/dev-iris.accesswidener) to the dev game jar, which Loader does not do for mods in
// run/mods. The built jar never contains it.
if (project.hasProperty("devIris")) {
    loom.accessWidenerPath.set(file("run/dev-iris.accesswidener"))
}

// gradlew runClient -Pautotest queues the interop self-test and the RR test frame at start-up.
loom {
    runs {
        named("client") {
            if (project.hasProperty("autotest")) {
                vmArg("-Dphotondlssrr.autotest=true")
            }
            // gradlew runClient -PquickPlay="World name" opens that world from run/saves.
            providers.gradleProperty("quickPlay").orNull?.let { programArgs("--quickPlaySingleplayer", it) }
        }
    }
}

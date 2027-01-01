import java.io.DataOutputStream
import java.util.zip.ZipFile
import kotlin.math.abs

plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }
val production = providers.gradleProperty("playProduction").orNull == "true"
if (production) {
    val labOptions = listOf("labNdk30", "labRelease", "labTransfers", "readerBench", "profileReader",
        "rustDev", "sceneChecks", "snapReplay", "ramFirst", "parallelPrepare")
    check(labOptions.none { providers.gradleProperty(it).isPresent }) {
        "Build Play bundles without lab or profiling overrides"
    }
    layout.buildDirectory.set(layout.projectDirectory.dir("build/play"))
    androidComponents.beforeVariants(androidComponents.selector().withBuildType("debug")) { it.enable = false }
}
val writerAbis = listOf("arm64-v8a")
val writerLibraries = listOf("cgwriterio", "cgmarkup", "cgmarkupcontainer")
android {
 sourceSets.getByName("main").jniLibs.setSrcDirs(emptyList<String>())
 namespace = "com.opencadcloud.bench"
 compileSdk = 36
 ndkVersion = if (production || providers.gradleProperty("labNdk30").orNull == "true")
     "30.0.16248370" else "27.2.12479018"
 defaultConfig {
  applicationId = if (production) "com.opencadcloud.dwgviewer" else "com.opencadcloud.acadrust.lab"
  buildConfigField("boolean", "PRODUCTION", production.toString())
  testInstrumentationRunner = "com.opencadcloud.bench.DrawingDeviceChecks"
  manifestPlaceholders["appLabel"] = "OpenCadCloud DWG Viewer"
  minSdk = 26
  targetSdk = 36
  versionCode = if (production) 10107 else 2
  versionName = "1.1.7"
  val readerBench = !production && providers.gradleProperty("readerBench").orNull == "true"
  buildConfigField("boolean", "READER_BENCH", readerBench.toString())
  buildConfigField("boolean", "RAM_FIRST", providers.gradleProperty("ramFirst").orElse("true").get())
  buildConfigField("boolean", "PARALLEL_PREPARE", providers.gradleProperty("parallelPrepare").orElse("true").get())

  externalNativeBuild {
   cmake {
    arguments += "-DOCC_PRODUCTION=" + (if (production) "ON" else "OFF")
    arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
   }
  }
 }
 // Dependencies must not introduce incomplete 32-bit ABIs into the App Bundle.
 packaging { jniLibs.excludes += setOf("**/armeabi-v7a/**", "**/x86/**", "**/x86_64/**") }
 splits {
  abi {
   isEnable = true
   reset()
   include("arm64-v8a")
   isUniversalApk = false
  }
 }
 buildFeatures { compose = true; buildConfig = true; aidl = true }

 sourceSets.getByName("main").java.srcDirs("../OpenCadCloud-Viewer/text/java", "../OpenCadCloud-Viewer/text/android")
 sourceSets.getByName("main").java.srcDir(if (production) "src/play/java" else "src/lab/java")
 if (!production) {
  for (variant in listOf("debug", "release")) {
   sourceSets.getByName(variant).assets.srcDir("src/lab/assets")
  }
 }
 sourceSets.getByName("debug").jniLibs.setSrcDirs(emptyList<String>())
 externalNativeBuild { cmake { path = file("../OpenCadCloud-Viewer/CMakeLists.txt"); version = "3.22.1" } }
 buildTypes {
  getByName("release") {
   isDebuggable = providers.gradleProperty("profileReader").orNull == "true"
   isMinifyEnabled = true
   isShrinkResources = true
   proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
   if (production) ndk.debugSymbolLevel = "SYMBOL_TABLE"
   // Optional release-mode benchmark, signed only with the isolated lab key.
   if (providers.gradleProperty("labRelease").orNull == "true") {
    check(!isDebuggable)
    signingConfig = signingConfigs.getByName("debug")
   }
  }
 }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
}
dependencies {
 val cameraVersion = if (production) "1.4.2" else "1.7.0"
 val graphicsPathVersion = if (production) "1.0.1" else "1.1.0"
 implementation("androidx.camera:camera-camera2:$cameraVersion")
 implementation("androidx.camera:camera-view:$cameraVersion")
 implementation("androidx.exifinterface:exifinterface:1.3.7")
 implementation("androidx.graphics:graphics-path:$graphicsPathVersion")
 testImplementation("junit:junit:4.13.2")
 testImplementation("org.json:json:20240303")
 implementation("androidx.activity:activity-compose:1.10.1")
 implementation(platform("androidx.compose:compose-bom:2025.04.01"))
 implementation("androidx.compose.material3:material3")
 implementation("androidx.compose.ui:ui")
}

fun registerLabVerification(variant: String) {
 val suffix = variant.lowercase()
 tasks.register("verify${variant}WriterApks") {
    group = "verification"
    dependsOn("assemble$variant")
    val apkDir = layout.buildDirectory.dir("outputs/apk/$suffix")
    val abis = writerAbis
    val libraries = listOf("cad_core", "opencadcloud", "cgretained")
    val excluded = writerLibraries
    doLast {
        for (abi in abis) {
            ZipFile(apkDir.get().file("app-$abi-$suffix.apk").asFile).use { apk ->
                val entries = apk.entries().asSequence().groupBy { it.name }
                check(entries.keys.none { path -> excluded.any { path.endsWith("/lib$it.so") } }) {
                    "Legacy DWG writer in ACadRust APK"
                }
                for (library in libraries) {
                    val path = "lib/$abi/lib$library.so"
                    val entry = entries[path]?.singleOrNull()
                    check(entry != null && entry.size > 0) { "Missing, empty or duplicate $path" }
                }
            }
        }
    }
 }
}
if (!production) {
 registerLabVerification("Debug")
 registerLabVerification("Release")
}

// Keep the canonical font JSON and notices in source. Ship the exact float
// payload used by the renderer, without a second copy of the JSON in the APK.
val strokeSource = layout.projectDirectory.file("src/main/assets/fonts/cad-strokes.json")
val strokeAssets = layout.buildDirectory.dir("generated/strokeAssets")
val compileStrokes by tasks.registering {
    val source = strokeSource.asFile
    val target = strokeAssets.get().file("fonts/cad-strokes.bin").asFile
    inputs.file(source)
    outputs.file(target)
    doLast {
        val bundle = groovy.json.JsonSlurper().parse(source, "UTF-8") as Map<*, *>
        val styles = bundle["textGlyphs"] as Map<*, *>
        var total = 0
        target.parentFile.mkdirs()
        DataOutputStream(target.outputStream().buffered()).use { out ->
            out.writeInt(0x43475331) // CGS1
            out.writeInt(styles.size)
            for ((name, family) in styles) {
                val glyphs = (family as Map<*, *>)["glyphs"] as Map<*, *>
                out.writeUTF(name as String)
                out.writeInt(glyphs.size)
                for ((key, value) in glyphs) {
                    val char = key as String
                    require(char.codePointCount(0, char.length) == 1)
                    val glyph = value as Map<*, *>
                    val advance = (glyph["advance"] as Number).toDouble()
                    require(abs(advance) <= 1e6)
                    val segments = glyph["segments"] as List<*>
                    require(segments.size % 4 == 0 && segments.size <= 32768)
                    total += segments.size
                    require(total <= 4000000)
                    out.writeInt(char.codePointAt(0))
                    out.writeFloat(advance.toFloat())
                    out.writeInt(segments.size)
                    for (item in segments) {
                        val coordinate = (item as Number).toDouble()
                        require(abs(coordinate) <= 1e9)
                        out.writeFloat(coordinate.toFloat())
                    }
                }
            }
        }
    }
}
android.sourceSets.getByName("main").assets.srcDir(strokeAssets)
// Replay the two isolated decoder outputs only when a tablet capture is available.
if (providers.gradleProperty("snapReplay").isPresent) {
    android.sourceSets.getByName("test").java.srcDir(rootProject.file("../verification/snap-replay"))
    val snapshots = rootProject.file("../.local/snaps")
    tasks.withType<Test>().configureEach {
        inputs.dir(snapshots)
        val crossings = rootProject.file("../.local/crossings")
        inputs.dir(crossings)
        val ellipses = rootProject.file("../.local/ellipses")
        inputs.dir(ellipses)
        systemProperty("ellipseReplay", ellipses.absolutePath)
        systemProperty("crossingReplay", crossings.absolutePath)
        systemProperty("snapReplay", snapshots.absolutePath)
    }
}
// Optional self-instrumentation keeps the tablet on one isolated application ID.
val labTransfers = providers.gradleProperty("labTransfers").orNull == "true"
// The old batch packet and serial checks have no regular APK callers.
if (!labTransfers) android.sourceSets.getByName("test").java.srcDir("src/writerChecks/java")
android.sourceSets.getByName(if (labTransfers) "debug" else "androidTest").apply {
    java.srcDir("src/writerChecks/java")
    java.srcDir("src/transferChecks/java")
    if (labTransfers) {
        java.srcDir("src/labTransfers/java")
        if (providers.gradleProperty("sceneChecks").orNull == "true") {
            assets.srcDir(layout.buildDirectory.dir("syntheticSceneChecks"))
        }
        manifest.srcFile("src/labTransfers/AndroidManifest.xml")
    }
}
// Keep native reader comparisons optimized even in the separately installed lab APK.
val rustProfile = if (providers.gradleProperty("rustDev").orNull == "true") "debug" else "release"
val rustOutput = layout.buildDirectory.dir("rustJni")
android.sourceSets.getByName("main").jniLibs.srcDir(rustOutput)
// Keep the build and APK input in sync even when the host sets CARGO_TARGET_DIR.
val cadTarget = rootProject.file("../cad-core/target")
val buildCadCore = tasks.register<Exec>("buildCadCore") {
    workingDir(rootProject.file("../cad-core"))
    val ndk = android.sdkDirectory.resolve("ndk/" + requireNotNull(android.ndkVersion))
    val linker = ndk.resolve("toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang.cmd")
    // Use the same physical NDK path as direct ARM64 builds. A junction
    // spelling change invalidates Cargo's linker fingerprint for all crates.
    environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", linker.toPath().toRealPath().toString())
    // Keep the dependency cache's absolute host path out of panic locations.
    val cargoHome = providers.environmentVariable("CARGO_HOME").orNull?.let { file(it) }
        ?: File(System.getProperty("user.home"), ".cargo")
    val remap = groovy.json.JsonOutput.toJson(listOf("--remap-path-prefix=" + cargoHome.absolutePath + "=/cargo"))
    val cargoConfig = layout.buildDirectory.file("cargo/paths.toml").get().asFile
    doFirst {
        cargoConfig.parentFile.mkdirs()
        cargoConfig.writeText("target.aarch64-linux-android.rustflags=$remap")
    }
    commandLine("cargo", "build", "--locked", "--target-dir", cadTarget.absolutePath, "--target", "aarch64-linux-android",
        "--config", cargoConfig.absolutePath)
    if (labTransfers) args("--features", "lab-fixtures")
    if (rustProfile == "release") args("--release")
}
val packageCadCore = tasks.register<Copy>("packageCadCore") {
    dependsOn(buildCadCore)
    from(cadTarget.resolve("aarch64-linux-android/$rustProfile/libcad_core.so"))
    into(rustOutput.map { it.dir("arm64-v8a") })
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
    .configureEach { dependsOn(packageCadCore) }
android.androidResources.ignoreAssetsPatterns.add("cad-strokes.json")
tasks.named("preBuild").configure { dependsOn(compileStrokes) }
tasks.withType<Test>().configureEach {
    dependsOn(compileStrokes)
    inputs.dir(strokeAssets)
    systemProperty("strokeAssets", strokeAssets.get().asFile.absolutePath)
}

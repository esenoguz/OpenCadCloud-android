import java.io.DataOutputStream
import java.util.zip.ZipFile
import kotlin.math.abs

plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }
val writerJni = layout.buildDirectory.dir("generated/markupJni")
val writerAbis = listOf("arm64-v8a", "x86_64")
val writerLibraries = listOf("cgwriterio", "cgmarkup", "cgmarkupcontainer")
android {
 // The owner's in-place signed test install uses the release variant.
 if (providers.gradleProperty("ownerDeviceChecks").orNull == "true") {
  testBuildType = "release"
 }
 sourceSets.getByName("main").jniLibs.setSrcDirs(listOf(writerJni.get().asFile))
 namespace = "com.opencadcloud.bench"
 compileSdk = 36
 ndkVersion = "27.2.12479018"
 defaultConfig {
  applicationId = "com.opencadcloud.android"
  testInstrumentationRunner = "com.opencadcloud.bench.DrawingDeviceChecks"
  manifestPlaceholders["appLabel"] = "OpenCadCloud DWG Viewer"
  minSdk = 26
  targetSdk = 36
  versionCode = 10100
  versionName = "1.1.0"
  buildConfigField("boolean", "RAM_FIRST", providers.gradleProperty("ramFirst").orElse("true").get())
  buildConfigField("boolean", "PARALLEL_PREPARE", providers.gradleProperty("parallelPrepare").orElse("true").get())

  externalNativeBuild { cmake { arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" } }
 }
 // Dependencies must not introduce incomplete 32-bit ABIs into the App Bundle.
 packaging { jniLibs.excludes += setOf("**/armeabi-v7a/**", "**/x86/**") }
 splits {
  abi {
   isEnable = true
   reset()
   include("arm64-v8a", "x86_64")
   isUniversalApk = false
  }
 }
 buildFeatures { compose = true; buildConfig = true; aidl = true }

 sourceSets.getByName("main").java.srcDirs("../OpenCadCloud-Viewer/text/java", "../OpenCadCloud-Viewer/text/android")
 // Historical qualification libraries must not shadow the production writer in normal debug builds.
 if (providers.gradleProperty("qualificationJni").orNull != "true") {
  sourceSets.getByName("debug").jniLibs.setSrcDirs(emptyList<String>())
 }
 externalNativeBuild { cmake { path = file("../OpenCadCloud-Viewer/CMakeLists.txt"); version = "3.22.1" } }
 buildTypes {
  getByName("debug") {
   applicationIdSuffix = ".debug"
  }
  getByName("release") { isDebuggable = providers.gradleProperty("profileReader").orNull == "true"; isMinifyEnabled = false }
 }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
}
dependencies {
 implementation("androidx.camera:camera-camera2:1.4.2")
 implementation("androidx.camera:camera-lifecycle:1.4.2")
 implementation("androidx.camera:camera-view:1.4.2")
 implementation("androidx.exifinterface:exifinterface:1.3.7")
 implementation("androidx.graphics:graphics-path:1.0.1")
 testImplementation("junit:junit:4.13.2")
 testImplementation("org.json:json:20240303")
 implementation("androidx.activity:activity-compose:1.10.1")
 implementation(platform("androidx.compose:compose-bom:2025.04.01"))
 implementation("androidx.compose.material3:material3")
 implementation("androidx.compose.ui:ui")
}

// Writer libraries are independent of libopencadcloud and loaded only in :markup.
val buildMarkupWriter by tasks.registering(Exec::class) {
 inputs.files(fileTree("../OpenCadCloud-Writer") {
  include("**/*.cs", "**/*.csproj", "**/*.projitems", "**/*.c", "**/*.cpp", "**/*.h", "**/*.spec", "**/*.inc", "**/CMakeLists.txt", "build.ps1")
  exclude("**/bin/**", "**/obj/**", "**/build/**")
 })
 inputs.file("../platform/android/io/decoder_io.cpp")
 outputs.files(writerAbis.flatMap { abi ->
  writerLibraries.map { lib ->
   writerJni.map { it.file("$abi/lib$lib.so") }
  }
 })
 commandLine("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", file("../OpenCadCloud-Writer/build.ps1").absolutePath,
             "-JniRoot", writerJni.get().asFile.absolutePath)
}
tasks.register("verifyDebugWriterApks") {
    group = "verification"
    dependsOn("assembleDebug")
    val apkDir = layout.buildDirectory.dir("outputs/apk/debug")
    val abis = writerAbis
    val libraries = writerLibraries
    doLast {
        for (abi in abis) {
            ZipFile(apkDir.get().file("app-$abi-debug.apk").asFile).use { apk ->
                val entries = apk.entries().asSequence().groupBy { it.name }
                for (library in libraries) {
                    val path = "lib/$abi/lib$library.so"
                    val entry = entries[path]?.singleOrNull()
                    check(entry != null && entry.size > 0) { "Missing, empty or duplicate $path" }
                }
            }
        }
    }
}

// JVM checks do not package JNI libraries and must remain host-independent.
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
 .configureEach { dependsOn(buildMarkupWriter) }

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
android.androidResources.ignoreAssetsPatterns.add("cad-strokes.json")
tasks.named("preBuild").configure { dependsOn(compileStrokes) }
tasks.withType<Test>().configureEach {
    dependsOn(compileStrokes)
    inputs.dir(strokeAssets)
    systemProperty("strokeAssets", strokeAssets.get().asFile.absolutePath)
}

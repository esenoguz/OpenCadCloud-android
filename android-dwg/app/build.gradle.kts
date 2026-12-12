plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }
val acadSharpPreview = false
android {
 namespace = "com.opencadcloud.bench"
 compileSdk = 36
 ndkVersion = "27.2.12479018"
 defaultConfig {
  applicationId = "com.opencadcloud.android"
  manifestPlaceholders["appLabel"] = "OpenCadCloud"
  minSdk = 26
  targetSdk = 36
  versionCode = 10000
  versionName = "1.0.0"
  buildConfigField("boolean", "ACADSHARP_READER", acadSharpPreview.toString())
  externalNativeBuild { cmake { arguments += "-DCG_ACADSHARP_PREVIEW=" + if (acadSharpPreview) "ON" else "OFF" } }
  buildConfigField("boolean", "RAM_FIRST", providers.gradleProperty("ramFirst").orElse("true").get())
  buildConfigField("boolean", "PARALLEL_PREPARE", providers.gradleProperty("parallelPrepare").orElse("true").get())
  buildConfigField("boolean", "INDEPENDENT_ANNOTATIONS", providers.gradleProperty("independentAnnotations").orElse("false").get())

  externalNativeBuild { cmake { arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" } }
  externalNativeBuild { cmake { arguments += "-DCG_APP_INDEPENDENT_ANNOTATIONS=" + if (providers.gradleProperty("independentAnnotations").orNull == "true") "ON" else "OFF" } }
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
 if (acadSharpPreview) sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/acadsharpJni"))

 sourceSets.getByName("main").java.srcDirs("../independent-engine/java", "../independent-engine/android")
 // Historical qualification libraries must not shadow the production writer in normal debug builds.
 if (providers.gradleProperty("qualificationJni").orNull != "true") {
  sourceSets.getByName("debug").jniLibs.setSrcDirs(emptyList<String>())
 }
 externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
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
 inputs.files(fileTree("../markup-writer") {
  include("**/*.cs", "**/*.csproj", "**/*.projitems", "**/*.c", "**/*.cpp", "**/*.h", "**/*.spec", "**/*.inc", "**/CMakeLists.txt", "build.ps1")
  exclude("**/bin/**", "**/obj/**", "**/build/**")
 })
 inputs.file("src/main/cpp/decoder_io.cpp")
 outputs.files(listOf("arm64-v8a", "x86_64").flatMap { abi ->
  listOf("cgmarkup", "cgmarkupcontainer").map { lib -> file("src/main/jniLibs/$abi/lib$lib.so") }
 })
 commandLine("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", file("../markup-writer/build.ps1").absolutePath)
}
// JVM checks do not package JNI libraries and must remain host-independent.
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
 .configureEach { dependsOn(buildMarkupWriter) }


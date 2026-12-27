// Minimal Android sample app embedding the lua-parser LSP like the
// sora-editor Lua LSP sample (sora-editor 0.23.6 app/LspTestActivity.kt +
// app/LspLanguageServerService.kt):
//
//   CodeEditor (layout) -> CustomLanguageServerDefinition over an abstract
//   LocalSocket ("lua-lsp") -> LspProject -> LspEditor (wrapperLanguage =
//   LuaHighlightLanguage) -> connectWithTimeout -> didChangeWorkspaceFolders /
//   didChangeConfiguration -> dispose in onDestroy.
//
// The SERVER side lives in LspServerService.kt: it opens an
// android.net.LocalServerSocket and launches ONE
// io.github.dingyi222666.luaparser.lsp.LuaLanguageServer per accepted
// connection via LuaLanguageServerLauncher.launch (the per-connection contract
// documented on LuaLspServerHost in :android).

import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File

plugins {
    // Versions pinned in settings.gradle.kts pluginManagement (AGP 8.10.0,
    // Kotlin Android 2.2.0) so this file stays declarative like android/build.gradle.kts.
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val generatedAndroidFrameworkDexDir = layout.buildDirectory.dir("generated/assets/androidFrameworkDex")

android {
    namespace = "io.github.dingyi222666.luaparser.sample"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.dingyi222666.luaparser.sample"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    testBuildType = providers.gradleProperty("androidE2eBuildType").orElse("debug").get()

    // Java 17 + jvmTarget 17: a transitive sora dep ships Java 16+ records,
    // and D8's Record desugaring fails with "Invalid build configuration ...
    // without a global synthetic" unless the app's dex pipeline runs with a
    // matching (>= 17) class file target.
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += "META-INF/{AL2.0,LGPL2.1}"
    }
    sourceSets {
        getByName("main") {
            assets.srcDir(generatedAndroidFrameworkDexDir)
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// ---------------------------------------------------------------------------
// Generate android.dex from the installed Android SDK's platform android.jar
// using build-tools d8 so the 6MB generated binary does not need to be
// committed into source control.
// ---------------------------------------------------------------------------
val generateAndroidFrameworkDex = tasks.register("generateAndroidFrameworkDex") {
    group = "build"
    description = "Converts the Android SDK platform android.jar to assets/android.dex via d8"

    val outputDexFile = generatedAndroidFrameworkDexDir.map { it.file("android.dex") }
    val sdkDirProvider = provider {
        val agpSdk = runCatching { android.sdkDirectory }.getOrNull()?.takeIf { it.isDirectory }
        val envSdk = listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")
            .mapNotNull { System.getenv(it)?.trim()?.takeIf(String::isNotEmpty) }
            .map { file(it) }
            .firstOrNull { it.isDirectory }
        agpSdk ?: envSdk ?: error(
            "Android SDK directory not found; set ANDROID_HOME, ANDROID_SDK_ROOT, or sdk.dir in local.properties"
        )
    }

    val d8ExecutableProvider = sdkDirProvider.map { sdkDir ->
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val exeName = if (isWindows) "d8.bat" else "d8"
        val buildToolsDir = sdkDir.resolve("build-tools")
        val candidates = buildToolsDir.listFiles()
            ?.filter { it.isDirectory && it.resolve(exeName).isFile }
            ?.sortedWith(compareBy { dir ->
                val parts = dir.name.split('.', '-', '_').map { it.toIntOrNull() ?: 0 }
                parts.fold(0L) { acc, part -> acc * 1000L + part }
            })
            .orEmpty()
        candidates.lastOrNull()?.resolve(exeName)
            ?: error("No $exeName found under ${buildToolsDir.absolutePath}")
    }

    val androidJarProvider = sdkDirProvider.map { sdkDir ->
        val platformsDir = sdkDir.resolve("platforms")
        val preferred = platformsDir.resolve("android-${android.compileSdk ?: 35}/android.jar")
        if (preferred.isFile) {
            preferred
        } else {
            val candidates = platformsDir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("android-") && it.resolve("android.jar").isFile }
                ?.sortedBy { it.name.removePrefix("android-").toIntOrNull() ?: 0 }
                .orEmpty()
            candidates.lastOrNull()?.resolve("android.jar")
                ?: error("No platforms/android-*/android.jar found under ${platformsDir.absolutePath}")
        }
    }

    inputs.file(androidJarProvider).withPropertyName("androidPlatformJar")
    outputs.file(outputDexFile).withPropertyName("androidFrameworkDex")

    doLast {
        val d8 = d8ExecutableProvider.get()
        val androidJar = androidJarProvider.get()
        val outFile = outputDexFile.get().asFile
        val tmpDir = temporaryDir.resolve("d8-out")
        tmpDir.deleteRecursively()
        tmpDir.mkdirs()

        val javaHome = System.getProperty("java.home")
        val processBuilder = ProcessBuilder(
            d8.absolutePath,
            "--release",
            "--min-api", "26",
            "--lib", androidJar.absolutePath,
            "--output", tmpDir.absolutePath,
            androidJar.absolutePath
        ).redirectErrorStream(true)
        if (!javaHome.isNullOrBlank()) {
            val env = processBuilder.environment()
            env["JAVA_HOME"] = javaHome
            val javaBin = file(javaHome).resolve("bin").absolutePath
            val currentPath = env["PATH"].orEmpty()
            env["PATH"] = if (currentPath.isEmpty()) javaBin else "$javaBin${File.pathSeparator}$currentPath"
        }

        val process = processBuilder.start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            error("d8 failed with exit code $exitCode:\n$output")
        }

        val produced = tmpDir.resolve("classes.dex")
        check(produced.isFile) { "d8 did not produce ${produced.absolutePath}" }
        outFile.parentFile.mkdirs()
        produced.copyTo(outFile, overwrite = true)
        tmpDir.deleteRecursively()
    }
}

tasks.matching {
    it.name == "preBuild" || (it.name.startsWith("merge") && it.name.endsWith("Assets"))
}.configureEach {
    dependsOn(generateAndroidFrameworkDex)
}

dependencies {
    // The embedded language server itself (commonMain + jvmMain union AAR,
    // which exposes org.eclipse.lsp4j:0.24.0 transitively via api()).
    implementation(project(":android"))

    // sora-editor stack, single version pin (0.23.6; uses lsp4j 0.24.0).
    val soraVersion = "0.23.6"
    implementation("io.github.Rosemoe.sora-editor:editor:$soraVersion")
    implementation("io.github.Rosemoe.sora-editor:editor-lsp:$soraVersion")

    // Coroutines for the service accept loop and the connect lifecycle
    // (LspEditor.connectWithTimeout() is suspend at 0.23.6).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // AppCompatActivity + lifecycleScope (same hosts the sora sample uses).
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    // Material 3, View-based (NOT Compose): the app hosts sora's View-based
    // CodeEditor, so the M3 surface comes from MaterialComponents —
    // Theme.Material3.DayNight.NoActionBar, MaterialToolbar and
    // BottomSheetDialogFragment for the workspace file browser.
    implementation("com.google.android.material:material:1.12.0")

    // RecyclerView for the file browser (material ships it transitively; the
    // explicit pin keeps the compile classpath independent of material's
    // internal dependency resolution).
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}

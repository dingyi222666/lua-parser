# lua-parser

A Lua 5.3/5.4 and Android-Lua/LuaJava lexer, parser, AST, semantic-analysis toolkit, and JVM Language Server (LSP) written in pure Kotlin.

The library supports Kotlin Multiplatform (JVM, JS, and Kotlin/Native), JVM reflection and Android DEX interop, an embeddable Android AAR (`:android`), a sora-editor Android sample app (`:android:sample`), a Monaco web demo (`tools/monaco-lsp-demo`), and a VS Code extension (`editors/vscode`).

## Features

- [x] Kotlin Multiplatform support (JVM / JS / Native)
- [x] Parse Lua 5.3, Lua 5.4, and AndroLua 5.3 source to AST with error recovery
- [x] Transform AST back to formatted Lua source (`AST2Lua`)
- [x] Semantic analysis (`SemanticPipeline` & `LuaWorkspaceEngine`) with EmmyLua annotations, `---@diagnostic` suppression, module resolution, and type inference
- [x] Precompiled builtin overlay catalog (`BuiltinOverlayCatalogCodec`) for fast cold starts across JVM, JS, Native, and Android
- [x] JVM reflection & lazy pure-Kotlin DEX/APK class metadata mounting (`JvmWorkspaceEngine`, `DexLibraryMounter`, `DexFile`)
- [x] Full JVM Language Server (LSP4J over stdio or sockets) with QuickFix `codeAction` (ALua+ auto-import, unused-local prefix, diagnostic suppression), `linkedEditingRange`, semantic tokens, inlay hints, and Android embedding AAR

## Setup

Use **JDK 17** for building the repository with Gradle (JVM bytecode targets Java 11).

Android subprojects (`:android`, `:android:sample`) are included automatically when an Android SDK is detected via `ANDROID_HOME`, `ANDROID_SDK_ROOT`, or `local.properties` (`sdk.dir`), and skipped automatically otherwise. Override with `-PincludeAndroid=true` or `-PincludeAndroid=false`.

For Android framework metadata:

- **Desktop / JVM**: configure `jvm.androidJar` (or `JvmWorkspaceConfiguration.androidJar`) with the platform `android.jar` for your target API level.
- **Android on-device**: configure `jvm.androidDex` with a D8-converted `android.dex` (see [android/EMBEDDING.md](android/EMBEDDING.md)). The `:android:sample` app auto-generates `android.dex` from the local Android SDK's `android.jar` at build time via `generateAndroidFrameworkDex`.
- Keep application/library jars and `.dex`/`.apk` files in `jvm.classpath`.

See [docs/android-platform-setup.md](docs/android-platform-setup.md) for details.

## Usage

Add the dependency to your Gradle file:

```kotlin
implementation("io.github.dingyi222666:luaparser:1.0.4")
```

**Requires Kotlin 2.1 or newer** — the library is compiled with Kotlin 2.2.0, and older Kotlin toolchains reject its metadata.

### Parser round-trip

```kotlin
import io.github.dingyi222666.luaparser.lexer.LuaLexer
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.source.AST2Lua

fun main() {
    val lexer = LuaLexer("print('hello world')")
    val parser = LuaParser()

    val root = parser.parse(lexer)

    println(AST2Lua().asCode(root))
}
```

### Parser version policy

The no-argument `LuaParser()` constructor defaults to `LuaVersion.ANDROLUA_5_3`, keeping Android-Lua/AndroLua 5.3 syntax available by default. For strict Lua 5.3 grammar:

```kotlin
val parser = LuaParser(luaVersion = LuaVersion.LUA_5_3)
```

In strict Lua 5.3 mode, Android-Lua keywords such as `continue`, `when`, `switch`, `case`, `default`, and `lambda` are not enabled as parser keywords.

### Semantic analysis

Use `SemanticPipeline` as the primary file-local semantic entry point. For workspace-level module resolution and path-based queries, use `LuaWorkspaceEngine` plus `LuaWorkspaceQueryFacade`.

```kotlin
import io.github.dingyi222666.luaparser.parser.LuaParser
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.semantic.SemanticPipeline

fun main() {
    val chunk = LuaParser().parse(
        """
        ---@type string
        local name = "lua"
        return name
        """.trimIndent()
    )

    val result = SemanticPipeline().analyze(chunk)
    val symbol = result.model.getSymbolAt(Position(3, 8))

    println(symbol?.name)
    println(result.summary.diagnosticCount)
}
```

The returned `SemanticAnalysisResult` exposes the `SemanticModel` plus a lightweight summary. Checker diagnostics can be suppressed inline with LuaLS-compatible `---@diagnostic` directives (`disable-next-line`, `disable-line`, `disable` / `enable`). See [docs/semantic-compat.md](docs/semantic-compat.md) for API migration notes.

### JVM workspace interop

`JvmWorkspaceEngine` reflects JVM classes and parses Android `.dex`/`.apk` libraries into synthetic Lua modules so `import`, `luajava.bindClass`, and `require(...)` resolve through the workspace graph.

Metadata-driven integration keys:

- `jvm.classes`: fully-qualified class names to mount directly
- `androlua.imports`: AndroLua-style simple import names resolved through JVM import prefixes
- `jvm.classpath`: newline-separated or array entries of jars, class directories, `.dex`, or `.apk` libraries
- `jvm.androidJar`: optional path to an Android platform `android.jar` (JVM reflection)
- `jvm.androidDex`: optional path to a D8-converted Android platform `android.dex` (pure-Kotlin DEX reader, ideal on Android devices)
- `jvm.importPrefixes`: prefix list used for simple-name import resolution

Or configure the JVM engine directly:

```kotlin
val engine = JvmWorkspaceEngine(
    configuration = JvmWorkspaceConfiguration(
        classes = linkedSetOf("java.util.Locale"),
        androluaImports = listOf("String"),
        classpathEntries = listOf("libs/example.jar", "libs/classes.dex"),
        androidJar = "/path/to/android-sdk/platforms/android-35/android.jar",
        importPrefixes = listOf("java.lang", "android.widget")
    )
)
```

Minimal workspace query example:

```kotlin
import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceConfiguration
import io.github.dingyi222666.luaparser.interop.jvm.JvmWorkspaceEngine
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceInput
import io.github.dingyi222666.luaparser.semantic.workspace.LuaWorkspaceQueryFacade
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath

fun main() {
    val path = VirtualPath.of("main.lua")
    val configuration = JvmWorkspaceConfiguration(
        androidJar = "/path/to/android-sdk/platforms/android-35/android.jar",
        androluaImports = listOf("TextView"),
        importPrefixes = listOf("java.lang", "android.widget")
    )
    val input = LuaWorkspaceInput(
        files = mapOf(
            path to """
            require "import"
            import "android.widget.TextView"
            local view = TextView(activity)
            return view
            """.trimIndent()
        ),
        metadata = configuration.applyToMetadata(emptyMap())
    )

    val snapshot = JvmWorkspaceEngine(configuration = configuration).build(input).snapshot
    val queries = LuaWorkspaceQueryFacade(snapshot)

    println(queries.diagnostics(path))
    println(queries.hover(path, Position(4, 8))?.typeInfo?.displayName)
}
```

Source-level Android-Lua patterns recognized by the JVM workspace layer:

- `import "java.lang.String"` exposes `String` as a visible reflected module symbol.
- `import "java.util.*"` resolves top-level classes discoverable from that package on the active JVM classpath/runtime image or mounted DEX libraries.
- `local import = require("import")` followed by `import("java.util.Locale")` resolves the reflected class type for the assigned local.
- `luajava.bindClass("java.util.Locale")` resolves the reflected class type for the assigned local.

### Language server

A JVM `lsp4j` server lives under `io.github.dingyi222666.luaparser.lsp`. Build a self-contained runnable fat jar or launch directly via Gradle:

```bash
# Build runnable fat jar (recommended for VS Code, Monaco demo, and editors)
./gradlew lspFatJar
java -jar build/libs/luaparser-lsp-all.jar

# Or stage thin jar + runtime dependencies into build/lsp/lib/
./gradlew stageLspServer

# Or run directly over stdio via Gradle
./gradlew runLuaLanguageServer
```

Example client `workspace/didChangeConfiguration` settings payload:

```json
{
  "androlua.imports": ["String", "LinearLayout"],
  "jvm.classpath": ["libs/app.jar", "libs/classes.dex"],
  "jvm.androidJar": "/path/to/android-sdk/platforms/android-35/android.jar",
  "jvm.importPrefixes": ["java.lang", "android.widget"]
}
```

See [docs/language-server-usage.md](docs/language-server-usage.md), [editors/vscode/README.md](editors/vscode/README.md), [tools/monaco-lsp-demo/README.md](tools/monaco-lsp-demo/README.md), and [android/EMBEDDING.md](android/EMBEDDING.md) for editor and embedding setup.

## Validation

```bash
./gradlew jvmTest          # JVM unit, semantic, interop, and LSP tests
./gradlew jsNodeTest       # Kotlin/JS Node.js test suite
./gradlew linuxX64Test     # Kotlin/Native test suite on Linux x64 (or macosArm64Test on Apple Silicon)
./gradlew lspFatJar        # Runnable LSP fat jar
```

- Windows Kotlin/Native host tests (`mingwX64Test`) are opt-in with `-PrunNativeHostTests=true`.
- When an Android SDK is available, build the Android library and sample app with `./gradlew :android:assembleRelease :android:sample:assembleDebug :android:sample:assembleRelease`.
- JVM interop coverage lives in `src/jvmTest/kotlin/interop/jvm/`; LSP coverage lives in `src/jvmTest/kotlin/lsp/`.

## Documentation

- [JVM language-server usage](docs/language-server-usage.md)
- [Android embedding guide](android/EMBEDDING.md)
- [Android sample app](android/sample/README.md)
- [VS Code extension](editors/vscode/README.md)
- [Monaco LSP web demo](tools/monaco-lsp-demo/README.md)
- [Production readiness guide](docs/production-readiness.md)
- [Android-Lua architecture notes](docs/android-lua-architecture.md)
- [Android-Lua import and LuaJava behavior](docs/android-lua-import-luajava.md)
- [Android-Lua compatibility matrix](docs/android-lua-compatibility-matrix.md)
- [Android platform setup](docs/android-platform-setup.md)
- [Java interop model guide](docs/java-interop-model.md)
- [JVM reflection and classloader design](docs/jvm-reflection-classloader-design.md)
- [Semantic compatibility policy](docs/semantic-compat.md)

## Publishing

Releases go to Maven Central through the manual `publish` workflow (`.github/workflows/publish.yml`, "Run workflow" only). Bump `publishVersion` in `build.gradle.kts` before every run — Maven Central forbids re-uploading an existing version.

## License

[Apache License 2.0](LICENSE)

## Special thanks

- [GavinHigham/lpil53](https://github.com/GavinHigham/lpil53)
- [fstirlitz/luaparse](https://github.com/fstirlitz/luaparse)
- [Rosemoe/sora-editor](https://github.com/Rosemoe/sora-editor/blob/main/language-java/src/main/java/io/github/rosemoe/sora/langs/java/JavaTextTokenizer.java)

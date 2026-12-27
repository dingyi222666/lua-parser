# JVM Language Server Usage

This document describes the JVM LSP entry point, workspace configuration, supported request surface, and Android-Lua / JVM / DEX metadata behavior.

## Scope

The language server is a JVM LSP4J server for Lua 5.3/5.4 and Android-Lua/LuaJava workspace analysis. It exposes analysis results from `LuaWorkspaceQueryFacade` through standard LSP text-document and workspace requests over stdio or local sockets.

The server is not an Android or Lua execution runtime. Android framework and JVM class support is metadata-oriented: configured classes and `.dex`/`.apk` libraries are reflected from the JDK, jars, class directories, `android.jar`, or parsed directly from DEX bytecode (`jvm.androidDex` / `jvm.classpath`), then exposed as synthetic workspace providers.

## Launch

The stdio entry point is:

```text
io.github.dingyi222666.luaparser.lsp.LuaLanguageServerLauncherKt
```

`LuaLanguageServerLauncher.main()` calls `LuaLanguageServerLauncher.startAndWait()`, which creates a `LuaLanguageServer`, wires it to an LSP4J JSON-RPC launcher over standard input and output, connects the remote `LanguageClient`, and blocks while the launcher listens.

### Runnable fat jar (recommended)

```bash
./gradlew lspFatJar
java -jar build/libs/luaparser-lsp-all.jar
```

### Thin jar + staged dependency directory

```bash
./gradlew stageLspServer
java -cp "build/lsp/lib/*" io.github.dingyi222666.luaparser.lsp.LuaLanguageServerLauncherKt
```

### Direct Gradle launcher

```bash
./gradlew runLuaLanguageServer
```

For in-process embedding (e.g., Android apps with sora-editor), use `LuaLanguageServerLauncher.launch(input, output)` or `serveSocket(...)` — see [android/EMBEDDING.md](../android/EMBEDDING.md).

## Lifecycle

The server accepts one lifecycle per connection:

1. `initialize`
2. `initialized`
3. text-document and workspace notifications/requests
4. `shutdown`
5. `exit`

`initialize` registers configured workspace folders (falling back to `rootUri`), returns `ServerCapabilities` immediately, and schedules background workspace indexing. A second `initialize`, `initialize` after `shutdown`/`exit`, and `shutdown` before `initialize` complete exceptionally. `shutdown` after successful initialization returns `0`; repeated `shutdown` returns `0`.

After `shutdown` or `exit`, text-document and workspace requests are rejected, and after `exit` the connected client reference is cleared so diagnostics are no longer published.

## Capabilities

`initialize` advertises:

| Capability | LSP behavior |
| --- | --- |
| Text document sync | `TextDocumentSyncKind.Incremental` (also accepts full-text changes) |
| Hover | Markdown hover content through `textDocument/hover` |
| Completion | `CompletionList` through `textDocument/completion` (triggers `.` and `:`) plus `completionItem/resolve` |
| Signature help | Trigger characters `(` and `,`; retrigger `)` |
| Declaration | `textDocument/declaration` returns location lists |
| Definition | `textDocument/definition` dual-path: `LocationLink` when client advertises `definition.linkSupport`, otherwise `Location` lists |
| References | `textDocument/references` (honors `context.includeDeclaration`) |
| Document highlight | `textDocument/documentHighlight` with `Read` / `Write` kinds |
| Document symbols | `textDocument/documentSymbol` dual-path: hierarchical `DocumentSymbol` when client advertises `hierarchicalDocumentSymbolSupport`, otherwise flattened `SymbolInformation` |
| Workspace symbols | `workspace/symbol` dual-path: modern `WorkspaceSymbol` when client advertises `workspace.symbol.resolveSupport`, otherwise flattened `SymbolInformation` |
| Folding ranges | `textDocument/foldingRange` for multi-line functions and table constructors |
| Selection ranges | `textDocument/selectionRange` nested AST parent chains |
| Semantic tokens | `textDocument/semanticTokens/full` and `textDocument/semanticTokens/full/delta` |
| Inlay hints | `textDocument/inlayHint` parameter-name hints for call arguments |
| Formatting | `textDocument/formatting` and `textDocument/rangeFormatting` (via `AST2Lua` with clean re-parse guard) |
| Call hierarchy | `textDocument/prepareCallHierarchy`, `callHierarchy/incomingCalls`, `callHierarchy/outgoingCalls` (same-file local functions) |
| Rename | `textDocument/prepareRename` and `textDocument/rename` (same-file lexical symbols) |
| Linked editing ranges | `textDocument/linkedEditingRange` for synchronized same-file lexical identifier edits |
| Code actions | `textDocument/codeAction` (`quickfix`): ALua+ auto-import (`Import '<fqn>'`) for Java/Android/DEX classes, unused-local `_` prefixing, and `---@diagnostic disable-next-line` insertion |
| Workspace folders | `workspace.workspaceFolders` supported with `workspace/didChangeWorkspaceFolders` |

## Workspace Folders, `rootUri`, and Watched Files

### Folder selection and `rootUri` fallback

1. If `InitializeParams.workspaceFolders` is present and non-empty, those folders are used as workspace roots.
2. Otherwise, a non-blank `rootUri` is promoted to a single synthetic `WorkspaceFolder`.
3. If both are absent, only open documents and synthetic providers participate in the snapshot.

For each resolvable directory root, `.lua` and `.aly` files (case-insensitive) are indexed relative to the folder root so `require("dep")` resolves `dep.lua` at the root while LSP locations and diagnostics preserve the real `file:` URI.

Open documents overlay the disk index until `textDocument/didClose`, which removes the overlay, restores the disk source if present, and publishes an empty diagnostic list for the closed URI.

### Watched files and folder changes

- `workspace/didChangeWatchedFiles` updates the disk index for `.lua`/`.aly` create/change/delete events without overwriting open-document overlays, then incrementally refreshes the snapshot and republishes diagnostics.
- `workspace/didChangeWorkspaceFolders` adds/removes folder roots dynamically without restarting the server.

### URI normalization

- Unix absolute `file:` URIs preserve their leading `/` (`/path/to/workspace/...`).
- Windows drive-letter URIs normalize to `C:/...`.
- Percent-encoded segments decode and round-trip cleanly.
- Non-file schemes (`untitled:`, custom schemes) map to stable internal virtual paths while diagnostics and navigation preserve the original client URI.
- Synthetic JVM/Android providers use virtual `file:///__jvm__/...` URIs.

## Diagnostics

Diagnostics combine parser recovery diagnostics (`lua-parse`, `Error`) with semantic diagnostics (`Error`, `Warning`, `Information`, plus `Unnecessary` / `Deprecated` tags when applicable). Payloads are capped at 300 diagnostics per document with a trailing `diagnostics.truncated` hint if exceeded.

Semantic checker diagnostics support inline `---@diagnostic` suppression comments (also accepting `--@diagnostic` and LuaLS aliases such as `unused-local`, `undefined-global`, `return-type-mismatch`, or canonical checker codes):

- `---@diagnostic disable-next-line: unused-local, undefined-global`
- `---@diagnostic disable-line: unused-local`
- `---@diagnostic disable: undefined-global` / `---@diagnostic enable: undefined-global`

Builtin standard/AndroLua overlays load from a precompiled binary catalog (`BuiltinOverlayCatalogCodec`), and `.dex`/`.apk` class tables are indexed lazily (`DexFile` / `DexLibraryMounter`) to keep cold-start latency and memory footprint low.

Verbose device/diagnostic timing logs are disabled by default and can be enabled with `-Dlua.parser.debug.lsp=true`.

## Workspace Configuration

JVM, DEX, and Android-Lua behavior is configured through `workspace/didChangeConfiguration`. Both flat keys and nested sections are accepted; list values may be JSON arrays or newline-separated strings.

Flat settings example:

```json
{
  "jvm.classes": ["java.util.Arrays", "java.util.Locale"],
  "androlua.imports": ["Context", "TextView"],
  "jvm.classpath": ["/path/to/app.jar", "/path/to/libs/classes.dex"],
  "jvm.androidJar": "/path/to/android-sdk/platforms/android-35/android.jar",
  "jvm.importPrefixes": ["java.lang", "java.util", "android.content", "android.widget"]
}
```

Nested settings example:

```json
{
  "jvm": {
    "classes": ["java.util.Arrays", "java.util.Locale"],
    "classpath": ["/path/to/app.jar", "/path/to/libs/classes.dex"],
    "androidJar": "/path/to/android-sdk/platforms/android-35/android.jar",
    "androidDex": "/path/to/android.dex",
    "importPrefixes": ["java.lang", "android.content", "android.widget"]
  },
  "androlua": {
    "imports": ["Context", "TextView"]
  }
}
```

Configuration keys:

| Key | Purpose |
| --- | --- |
| `jvm.classes` | Fully qualified or resolvable class names to mount as reflected providers. |
| `androlua.imports` | Android-Lua import targets to pre-resolve into reflected providers. |
| `jvm.classpath` | Additional `.jar` files, class directories, or `.dex`/`.apk` libraries. |
| `jvm.androidJar` | Android platform `android.jar` used for JVM reflection of Android framework classes. |
| `jvm.androidDex` | D8-converted Android platform `android.dex` parsed directly by the pure-Kotlin DEX reader (recommended on Android devices). |
| `jvm.importPrefixes` | Prefixes used to resolve simple import names such as `TextView`. |
| `lua.layout.properties` | Multi-line layout-completion extension: one `ClassName: prop\|detail, prop2\|detail2` line per project-defined view class. |

Default import prefixes:

```text
java.lang
java.util
java.io
android.app
android.content
android.view
android.widget
com.androlua
```

## Android Jar, DEX, and Classpath Discovery

When neither `jvm.androidJar` nor `jvm.androidDex` is set, the JVM engine checks `ANDROID_HOME`, `ANDROID_SDK_ROOT`, and standard host Android SDK locations for the highest installed `platforms/android-*/android.jar`. Production clients and embedded Android hosts should configure `jvm.androidJar` or `jvm.androidDex` explicitly for reproducible resolution.

`.dex` and `.apk` files supplied in `jvm.androidDex`, `jvm.classpath`, or `androlua.imports` are mounted via `DexLibraryMounter` without requiring a desktop JDK.

Synthetic provider URIs use the shape:

```text
file:///__jvm__/classes/java/util/Arrays.lua
file:///__jvm__/classes/android/widget/TextView.lua
file:///__jvm__/packages/android/widget.lua
```

## Android-Lua and LuaJava Metadata

Supported source patterns include:

- `import "android.widget.TextView"`
- `import "android.widget.*"`
- `import { "android.content.Context", "android.view.View" }`
- `import "libs/classes.dex:android.content.Context"`
- `luajava.bindClass("android.content.Context")`
- `luajava.newInstance("android.widget.TextView", ...)`
- `luajava.createProxy("android.view.View.OnClickListener", table)`
- `luajava.loadLib("java.lang.System", "currentTimeMillis")`

Inner classes resolve via JVM binary names (`View$OnClickListener`), dotted nested names (`View.OnClickListener`), or AndroLua underscore aliases (`View_OnClickListener`).

## Client Message Examples

### `initialize`

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "initialize",
  "params": {
    "processId": null,
    "rootUri": "file:///path/to/workspace",
    "workspaceFolders": [
      {
        "uri": "file:///path/to/workspace",
        "name": "workspace"
      }
    ],
    "capabilities": {}
  }
}
```

### `workspace/didChangeConfiguration`

```json
{
  "jsonrpc": "2.0",
  "method": "workspace/didChangeConfiguration",
  "params": {
    "settings": {
      "jvm": {
        "androidJar": "/path/to/android-sdk/platforms/android-35/android.jar",
        "classpath": ["/path/to/workspace/libs/classes.dex"],
        "importPrefixes": [
          "java.lang",
          "java.util",
          "android.app",
          "android.content",
          "android.view",
          "android.widget"
        ]
      },
      "androlua": {
        "imports": ["Activity", "Context", "View", "TextView", "LinearLayout"]
      }
    }
  }
}
```

### `textDocument/didOpen` and `textDocument/hover`

```json
{
  "jsonrpc": "2.0",
  "method": "textDocument/didOpen",
  "params": {
    "textDocument": {
      "uri": "file:///path/to/workspace/main.lua",
      "languageId": "lua",
      "version": 1,
      "text": "import \"android.widget.TextView\"\nlocal view = TextView(activity)\nreturn view.setText"
    }
  }
}
```

```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "method": "textDocument/hover",
  "params": {
    "textDocument": {
      "uri": "file:///path/to/workspace/main.lua"
    },
    "position": {
      "line": 2,
      "character": 12
    }
  }
}
```

## Testing

```bash
./gradlew jvmTest --tests "lsp.*"
./gradlew lspFatJar
cd tools/monaco-lsp-demo && npm ci && npm run smoke
```

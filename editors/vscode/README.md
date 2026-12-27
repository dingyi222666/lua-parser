# AndroLua Lua Support (VSCode)

A **thin launcher** extension: all language intelligence lives in the
[luaparser](https://github.com/dingyi222666/luaparser) JVM language server
(`io.github.dingyi222666.luaparser.lsp.LuaLanguageServerLauncherKt`), which this
extension spawns and drives over LSP stdio.

Features come straight from the server: diagnostics (with `---@diagnostic`
suppression), quick fixes (`codeAction`: ALua+ auto-import, unused-local `_`
prefix, diagnostic suppression), completion, hover, signature help,
definition/declaration, references, document highlight, linked editing ranges,
document & workspace symbols, rename, call hierarchy, folding ranges,
selection ranges, semantic tokens, inlay hints, and formatting — for `.lua`
and `.aly` (AndroLua layout) files.

## Prerequisites

- VSCode ^1.85.0
- A JDK 11+ (`java` on PATH, or point `luaparser.javaPath` at one)
- Node.js / npm (for installing dependencies and packaging)

## 1. Build the language server fat jar

From the repository root:

```sh
./gradlew lspFatJar
```

This builds a self-contained runnable jar at:

```text
build/libs/luaparser-lsp-all.jar
```

That matches the default `luaparser.jarPath`, so the extension launches it
directly via `java -jar build/libs/luaparser-lsp-all.jar`.

*(Alternative thin-jar layout: `./gradlew stageLspServer` copies `jvmJar` and
its runtime dependencies into `build/lsp/lib/`. If the fat jar is absent, the
extension automatically falls back to `build/libs/luaparser-jvm-*.jar` + `lib/`
or `build/lsp/lib/luaparser-jvm-*.jar` and launches via `-cp`.)*

## 2. Install or debug the extension

```sh
cd editors/vscode
npm install
npm test                         # syntax check on extension.js
npm run package                  # creates androlua-lua-support-*.vsix
```

Then in VSCode: *Extensions* view → `...` → *Install from VSIX...* and pick the
generated `.vsix`.

For local development, open the `editors/vscode` folder in VSCode and press
**F5** ("Run AndroLua Lua Support Extension", configured in
`.vscode/launch.json`) to launch an Extension Development Host.

## 3. Configuration

| Setting | Default | Description |
| --- | --- | --- |
| `luaparser.jarPath` | `build/libs/luaparser-lsp-all.jar` | Server jar. Relative paths resolve against workspace folders, the extension directory, and (in-repo) the repo root, auto-falling back to thin-jar + `lib/` layouts. |
| `luaparser.javaPath` | `java` | Java launcher (JDK 11+). |
| `luaparser.jvmArgs` | `[]` | Extra JVM args, e.g. `["-Xmx2g"]`. |
| `luaparser.serverSettings` | `{}` | Forwarded verbatim to the server via `workspace/didChangeConfiguration` (see below). |

Exact launch command constructed (stdio transport, no CLI args needed —
the workspace reaches the server inside `initialize`):

```text
# fat jar (default):
<javaPath> <jvmArgs...> -jar <jarPath>

# thin jar + lib fallback:
<javaPath> <jvmArgs...> -cp <jarPath><:|;><libDir>/* io.github.dingyi222666.luaparser.lsp.LuaLanguageServerLauncherKt
```

## 4. Android / AndroLua (dex and android.jar mounting)

Java interop features need the Android surface mounted. Set
`luaparser.serverSettings` in your workspace/user settings — keys are read by
the server's `workspace/didChangeConfiguration` handler:

```jsonc
{
  "luaparser.serverSettings": {
    "jvm.androidJar": "/path/to/android.jar",
    "jvm.androidDex": "/path/to/android.dex",
    "jvm.classpath": ["/path/to/classes.dex", "/path/to/more/classes.jar"],
    "jvm.importPrefixes": ["android.widget", "android.view"],
    "androlua.imports": ["android.app.*"],
    "lua.layout.properties": "android.widget.Button: text|onClick"
  }
}
```

Changes apply live (the extension re-pushes settings; the server rebuilds).

## Known limits

- Relative `luaparser.jarPath` searches workspace folders in order; multi-root
  setups outside this repository should configure an absolute path.
- Semantic token colors follow VSCode's standard TextMate/semantic theming;
  no custom token legend configuration is exposed.
- Formatting uses the server's built-in `AST2Lua` formatter.

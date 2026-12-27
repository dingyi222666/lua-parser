# Instrumentation uses this field to inspect the real active LSP bridge.
-keep class androidx.tracing.** { *; }
-keep class kotlin.** { *; }
-dontwarn kotlin.Cloneable$DefaultImpls
# Keep original names in the parser/LSP package so device-side stack samples
# (the live-diagnostics watchdog prints the checker thread's frames) stay
# attributable; shrinking and optimization still apply to method bodies.
-keepnames class io.github.dingyi222666.luaparser.** { *; }
# Keep LSP service endpoints (dispatched reflectively by lsp4j jsonrpc) and
# core quick-fix / suppression / lazy-DEX / precompiled-builtin components.
-keep class io.github.dingyi222666.luaparser.lsp.LuaLanguageServer { *; }
-keep class io.github.dingyi222666.luaparser.lsp.LuaTextDocumentService { *; }
-keep class io.github.dingyi222666.luaparser.lsp.LuaWorkspaceService { *; }
-keep class io.github.dingyi222666.luaparser.lsp.LspCodeActionProvider { *; }
-keep class io.github.dingyi222666.luaparser.semantic.checker.DiagnosticSuppression* { *; }
-keep class io.github.dingyi222666.luaparser.interop.dex.** { *; }
-keep class io.github.dingyi222666.luaparser.semantic.workspace.std.BuiltinOverlayCatalogCodec { *; }
-keep class io.github.dingyi222666.luaparser.sample.R$* { *; }
-keep class io.github.dingyi222666.luaparser.sample.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.activity.** { *; }
-keep class androidx.arch.** { *; }
-keep class androidx.test.** { *; }
-keep class io.github.rosemoe.sora.** { *; }
-keep class io.github.dingyi222666.luaparser.sample.LuaHighlightAnalyzer { *; }
# The separate instrumentation APK calls these editor/LSP APIs.
-keep class io.github.rosemoe.sora.lsp.editor.LspEditor { *; }
-keep class io.github.rosemoe.sora.widget.CodeEditor { *; }
-keep class io.github.rosemoe.sora.text.Content { *; }
-keep interface io.github.rosemoe.sora.text.Indexer { *; }
-keep class io.github.rosemoe.sora.text.CharPosition { *; }
-keep class io.github.rosemoe.sora.lang.styling.Styles { *; }
-keep interface io.github.rosemoe.sora.lang.styling.Spans { *; }
-keep interface io.github.rosemoe.sora.lang.styling.Spans$Reader { *; }
-keep interface io.github.rosemoe.sora.lang.styling.Span { *; }
-keep class io.github.rosemoe.sora.widget.component.EditorAutoCompletion { *; }
-keep class io.github.rosemoe.sora.widget.component.DefaultCompletionLayout { *; }
-keep class io.github.rosemoe.sora.lang.completion.CompletionItem { *; }
-keepclassmembers class io.github.dingyi222666.luaparser.sample.MainActivity {
    private io.github.rosemoe.sora.lsp.editor.LspEditor lspEditor;
    private java.util.List latestDiagnostics;
    public void onFileSelected(java.lang.String);
}

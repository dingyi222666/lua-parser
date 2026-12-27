'use strict';

/**
 * AndroLua Lua Support — thin VSCode launcher for the luaparser JVM language server.
 *
 * All intelligence lives in the jar. This file only:
 *   1. spawns `java` with the server jar and talks LSP over stdio
 *      (io.github.dingyi222666.luaparser.lsp.LuaLanguageServerLauncherKt reads
 *      LSP messages from System.in and writes responses to System.out; it takes
 *      no command line arguments — the workspace arrives inside `initialize`),
 *   2. forwards `luaparser.serverSettings` verbatim via
 *      workspace/didChangeConfiguration (the server is push-configuration).
 *
 * Launch modes, chosen automatically per server start:
 *   - fat jar mode (default, built by `./gradlew lspFatJar`):
 *         java <jvmArgs> -jar <jarPath>
 *   - thin jar + classpath mode (fallback when using `./gradlew jvmJar` +
 *     `./gradlew stageLspServer` or a sibling `lib` directory):
 *         java <jvmArgs> -cp <jarPath><sep><lib>/* io.github...LuaLanguageServerLauncherKt
 */

const vscode = require('vscode');
const path = require('path');
const fs = require('fs');
const { execFile } = require('child_process');
const {
    LanguageClient,
    TransportKind,
    DidChangeConfigurationNotification,
} = require('vscode-languageclient/node');

const CLIENT_ID = 'androluaLuaSupport';
const CLIENT_NAME = 'AndroLua Lua Support';
const DEFAULT_JAR_PATH = 'build/libs/luaparser-lsp-all.jar';
const SERVER_MAIN_CLASS =
    'io.github.dingyi222666.luaparser.lsp.LuaLanguageServerLauncherKt';

/** @type {LanguageClient | null} */
let client = null;
/** True once client.start() resolved; guards settings pushes on a dead client. */
let clientRunning = false;
/** @type {vscode.Disposable | null} */
let configListener = null;

/**
 * @param {string} message
 */
function showLaunchError(message) {
    vscode.window.showErrorMessage(`${CLIENT_NAME}: ${message}`);
}

function readConfig() {
    const config = vscode.workspace.getConfiguration('luaparser');
    return {
        jarPath: config.get('jarPath', DEFAULT_JAR_PATH),
        javaPath: config.get('javaPath', 'java'),
        jvmArgs: config.get('jvmArgs', []),
        serverSettings: config.get('serverSettings', {}),
    };
}

/**
 * Scans a directory for a thin `luaparser-jvm-*.jar` fallback when the fat jar
 * has not been built yet.
 */
function findFallbackThinJar(baseDir) {
    const searchDirs = [
        path.join(baseDir, 'build', 'libs'),
        path.join(baseDir, 'build', 'lsp', 'lib'),
    ];
    for (const dir of searchDirs) {
        try {
            const entries = fs.readdirSync(dir)
                .filter((name) => /^luaparser-jvm-.*\.jar$/i.test(name))
                .sort()
                .reverse();
            if (entries.length > 0) {
                return path.join(dir, entries[0]);
            }
        } catch {
            // Directory does not exist.
        }
    }
    return null;
}

/**
 * Resolves the configured jar path. Absolute paths are used as-is; relative
 * paths are resolved against the workspace folders, the extension install
 * directory, and (for in-repo development) the repository root. If the default
 * fat jar is absent, falls back to `build/libs/luaparser-jvm-*.jar` or
 * `build/lsp/lib/luaparser-jvm-*.jar` when present.
 */
function resolveServerJar(extensionPath) {
    const raw = readConfig().jarPath.trim();
    if (raw.length === 0) {
        return { jarPath: '', error: '"luaparser.jarPath" is empty.' };
    }
    if (path.isAbsolute(raw)) {
        return { jarPath: raw };
    }
    const bases = (vscode.workspace.workspaceFolders || [])
        .map((folder) => folder.uri.fsPath);
    bases.push(extensionPath);
    const repoRootCandidate = path.resolve(extensionPath, '..', '..');
    if (fs.existsSync(path.join(repoRootCandidate, 'build.gradle.kts'))) {
        bases.push(repoRootCandidate);
    }
    const uniqueBases = [...new Set(bases)];
    const candidates = uniqueBases.map((base) => path.join(base, raw));
    const existing = candidates.find((candidate) => fs.existsSync(candidate));
    if (existing) {
        return { jarPath: existing };
    }
    if (raw === DEFAULT_JAR_PATH) {
        for (const base of uniqueBases) {
            const fallback = findFallbackThinJar(base);
            if (fallback) {
                return { jarPath: fallback };
            }
        }
    }
    return { jarPath: candidates[0] };
}

function isFatJar(jarPath) {
    return path.basename(jarPath).toLowerCase().endsWith('-all.jar');
}

function dirHasJars(dir, excludeFileName) {
    try {
        const entries = fs.readdirSync(dir);
        return entries.some((entry) =>
            entry.toLowerCase().endsWith('.jar') && entry !== excludeFileName);
    } catch {
        return false;
    }
}

/**
 * For thin jars (no Main-Class manifest attribute), locate dependency jars in a
 * sibling `lib` folder (e.g. `build/libs/lib`), or in the jar's own directory
 * when staged via `./gradlew stageLspServer` (`build/lsp/lib/`).
 */
function findDependencyLibDir(jarPath) {
    if (isFatJar(jarPath)) {
        return null;
    }
    const jarDir = path.dirname(jarPath);
    const siblingLib = path.join(jarDir, 'lib');
    if (dirHasJars(siblingLib, null)) {
        return siblingLib;
    }
    if (path.basename(jarDir).toLowerCase() === 'lib' && dirHasJars(jarDir, path.basename(jarPath))) {
        return jarDir;
    }
    return null;
}

/**
 * Exact command line (stdio transport; the launcher reads LSP from stdin and
 * writes LSP to stdout, and needs no extra CLI arguments):
 *   fat jar mode:   <java> <jvmArgs...> -jar <jarPath>
 *   classpath mode: <java> <jvmArgs...> -cp <jarPath><sep><lib>/* <MAIN_CLASS>
 */
function buildServerOptions(javaPath, jvmArgs, jarPath, libDir, cwd) {
    const args = jvmArgs.slice();
    if (libDir) {
        const classpath = libDir === path.dirname(jarPath)
            ? path.join(libDir, '*')
            : jarPath + path.delimiter + path.join(libDir, '*');
        args.push('-cp', classpath, SERVER_MAIN_CLASS);
    } else {
        args.push('-jar', jarPath);
    }
    return {
        command: javaPath,
        args,
        transport: TransportKind.stdio,
        options: { cwd },
    };
}

function buildClientOptions() {
    return {
        documentSelector: [
            // The `lua` language id covers both contributed extensions (.lua, .aly).
            { language: 'lua', scheme: 'file' },
            { language: 'lua', scheme: 'untitled' },
        ],
        synchronize: {
            fileEvents: vscode.workspace.createFileSystemWatcher('**/*.{lua,aly}'),
        },
        outputChannelName: CLIENT_NAME,
    };
}

/** Forwards luaparser.serverSettings verbatim; the server is push-configuration. */
function pushServerSettings() {
    if (!client || !clientRunning) {
        return;
    }
    const { serverSettings } = readConfig();
    client.sendNotification(DidChangeConfigurationNotification.type, {
        settings: serverSettings || {},
    });
}

function checkJava(javaPath) {
    return new Promise((resolve, reject) => {
        // `java -version` reports on stderr but exits 0 on success.
        execFile(javaPath, ['-version'], (error) => {
            if (error) {
                reject(error);
            } else {
                resolve();
            }
        });
    });
}

/**
 * @returns {Promise<boolean>} whether the client was started
 */
async function startServer(context) {
    const config = readConfig();

    const resolved = resolveServerJar(context.extensionPath);
    if (resolved.error || !resolved.jarPath || !fs.existsSync(resolved.jarPath)) {
        showLaunchError(
            `Lua language server jar not found at "${resolved.jarPath || ''}". ` +
                'Build the runnable fat jar with "./gradlew lspFatJar", or point ' +
                '"luaparser.jarPath" at an existing server jar.',
        );
        return false;
    }

    try {
        await checkJava(config.javaPath);
    } catch (error) {
        showLaunchError(
            `Could not run Java at "${config.javaPath}" (${error && error.message ? error.message : error}). ` +
                'Install a JDK 11+ or fix "luaparser.javaPath".',
        );
        return false;
    }

    const libDir = findDependencyLibDir(resolved.jarPath);
    const workspaceFolder = vscode.workspace.workspaceFolders
        && vscode.workspace.workspaceFolders.length > 0
        ? vscode.workspace.workspaceFolders[0].uri.fsPath
        : path.dirname(resolved.jarPath);
    const serverOptions = buildServerOptions(
        config.javaPath,
        config.jvmArgs,
        resolved.jarPath,
        libDir,
        workspaceFolder,
    );
    const clientOptions = buildClientOptions();

    client = new LanguageClient(CLIENT_ID, CLIENT_NAME, serverOptions, clientOptions);
    context.subscriptions.push(client);
    try {
        await client.start();
    } catch (error) {
        showLaunchError(
            `Failed to start the Lua language server (${error && error.message ? error.message : error}).`,
        );
        client = null;
        clientRunning = false;
        return false;
    }
    clientRunning = true;
    pushServerSettings();
    return true;
}

async function stopServer() {
    if (client) {
        clientRunning = false;
        const current = client;
        client = null;
        try {
            await current.stop();
        } catch {
            // The server exits with the client pipe closed either way.
        }
    }
}

async function restartServer(context) {
    await stopServer();
    return startServer(context);
}

/** @param {vscode.ExtensionContext} context */
function activate(context) {
    configListener = vscode.workspace.onDidChangeConfiguration((event) => {
        if (!event.affectsConfiguration('luaparser')) {
            return;
        }
        const launchKeys = ['jarPath', 'javaPath', 'jvmArgs'];
        const launchChanged = launchKeys.some((key) =>
            event.affectsConfiguration(`luaparser.${key}`));
        if (launchChanged) {
            restartServer(context);
        } else if (event.affectsConfiguration('luaparser.serverSettings')) {
            pushServerSettings();
        }
    });
    context.subscriptions.push(configListener);

    return startServer(context);
}

function deactivate() {
    clientRunning = false;
    if (configListener) {
        configListener.dispose();
        configListener = null;
    }
    if (client) {
        const current = client;
        client = null;
        return current.stop();
    }
    return undefined;
}

module.exports = {
    activate,
    deactivate,
};

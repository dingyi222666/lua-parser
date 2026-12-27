#!/usr/bin/env node
/**
 * Monaco LSP demo bridge:
 *  - HTTP static files + /api/*
 *  - WebSocket /lsp  (one JSON-RPC object per WS message)
 *  - Launches the JVM lua-parser LSP over stdio (Content-Length framing),
 *    preferring the prebuilt fat jar (build/libs/luaparser-lsp-all.jar) for
 *    fast multi-client startup and falling back to Gradle wrapper when absent.
 *
 * Usage (from repo root or this dir):
 *   ./gradlew lspFatJar                      # optional, enables instant startup
 *   node tools/monaco-lsp-demo/server.mjs
 *   # or: cd tools/monaco-lsp-demo && npm start
 *
 * Env:
 *   PORT=3099
 *   JAVA_HOME=...                  JDK used to run java (11+) or Gradle (17-21)
 *   LUA_PARSER_LSP_JAR=...         explicit path to luaparser-lsp-all.jar
 *   LUA_PARSER_LSP_CLASSPATH_FILE=... explicit classpath file (java -cp mode)
 *   ANDROID_JAR=...                optional override
 *   DEMO_DEX=...                   optional dex classpath override
 *   LUA_PARSER_ROOT=...            repo root (auto-detected)
 */
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { spawn, spawnSync } from 'node:child_process';
import { WebSocketServer } from 'ws';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const DEMO_ROOT = __dirname;
const PUBLIC_DIR = path.join(DEMO_ROOT, 'public');
const WORKSPACE_DIR = path.join(DEMO_ROOT, 'workspace');

function findRepoRoot() {
  if (process.env.LUA_PARSER_ROOT) return path.resolve(process.env.LUA_PARSER_ROOT);
  let dir = DEMO_ROOT;
  for (let i = 0; i < 6; i++) {
    if (fs.existsSync(path.join(dir, 'build.gradle.kts')) &&
        fs.existsSync(path.join(dir, 'src', 'jvmMain'))) {
      return dir;
    }
    const parent = path.dirname(dir);
    if (parent === dir) break;
    dir = parent;
  }
  return path.resolve(DEMO_ROOT, '../..');
}

const REPO_ROOT = findRepoRoot();
const PORT = Number(process.env.PORT || 3099);

/**
 * Dex library shipped with the demo workspace (or fallback in the Android sample
 * corpus when gitignored workspace/libs/classes.dex is absent). The bridge injects
 * its path as a "jvm.classpath" entry on workspace/didChangeConfiguration so the
 * LSP mounts it through JvmWorkspaceConfiguration/DexLibraryMounter.
 */
const DEMO_DEX_PATH = path.join(WORKSPACE_DIR, 'libs', 'classes.dex');
const SAMPLE_DEX_FALLBACK = path.join(
  REPO_ROOT, 'android', 'sample', 'src', 'main', 'assets', 'project', 'libs', 'classes.dex'
);

function resolveDexClasspath() {
  if (process.env.DEMO_DEX && fs.existsSync(process.env.DEMO_DEX)) {
    return path.resolve(process.env.DEMO_DEX);
  }
  if (fs.existsSync(DEMO_DEX_PATH)) return DEMO_DEX_PATH;
  if (fs.existsSync(SAMPLE_DEX_FALLBACK)) return SAMPLE_DEX_FALLBACK;
  return '';
}

function resolveAndroidJar() {
  if (process.env.ANDROID_JAR && fs.existsSync(process.env.ANDROID_JAR)) {
    return process.env.ANDROID_JAR;
  }
  const sdkRoots = [
    process.env.ANDROID_HOME,
    process.env.ANDROID_SDK_ROOT,
    process.env.HOME && path.join(process.env.HOME, 'Library', 'Android', 'sdk'),
    process.env.HOME && path.join(process.env.HOME, 'Android', 'Sdk'),
    process.env.LOCALAPPDATA && path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk'),
  ].filter(Boolean);
  for (const sdkRoot of sdkRoots) {
    const platforms = path.join(sdkRoot, 'platforms');
    if (!fs.existsSync(platforms)) continue;
    const versions = fs.readdirSync(platforms, { withFileTypes: true })
      .filter((entry) => entry.isDirectory() && /^android-\d+$/.test(entry.name))
      .sort((a, b) => Number(b.name.slice(8)) - Number(a.name.slice(8)));
    for (const version of versions) {
      const candidate = path.join(platforms, version.name, 'android.jar');
      if (fs.existsSync(candidate)) return candidate;
    }
  }
  return '';
}

function fileUri(absPath) {
  return pathToFileURL(path.resolve(absPath)).href;
}

function listWorkspaceFiles() {
  if (!fs.existsSync(WORKSPACE_DIR)) return [];
  /** Recursive .lua/.aly under workspace (AndroLua .alp projects use subdirs). */
  const out = [];
  const walk = (dir, relBase = '') => {
    for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
      if (ent.name.startsWith('.')) continue;
      const abs = path.join(dir, ent.name);
      const rel = relBase ? `${relBase}/${ent.name}` : ent.name;
      if (ent.isDirectory()) {
        // Skip heavy binary/native trees from .alp packages
        if (ent.name === 'libs' || ent.name === 'image' || ent.name === 'oat') continue;
        walk(abs, rel);
        continue;
      }
      if (!ent.name.endsWith('.lua') && !ent.name.endsWith('.aly')) continue;
      out.push({
        name: rel,
        path: abs,
        uri: fileUri(abs),
        text: fs.readFileSync(abs, 'utf8'),
      });
    }
  };
  walk(WORKSPACE_DIR);
  return out.sort((a, b) => a.name.localeCompare(b.name));
}

function javaMajor(javaCommand) {
  const result = spawnSync(javaCommand, ['-version'], { encoding: 'utf8' });
  const output = `${result.stdout || ''}\n${result.stderr || ''}`;
  const match = /version\s+"(?:1\.)?(\d+)/.exec(output);
  return match ? Number(match[1]) : null;
}

function javaHomeCandidates(parent, suffix = '') {
  if (!parent || !fs.existsSync(parent)) return [];
  return fs.readdirSync(parent, { withFileTypes: true })
    .filter((entry) => entry.isDirectory())
    .map((entry) => path.join(parent, entry.name, suffix))
    .filter((candidate) => fs.existsSync(candidate));
}

function isSupportedJavaMajor(major, minMajor, maxMajor) {
  if (major == null || major < minMajor) return false;
  if (maxMajor != null && major > maxMajor) return false;
  return true;
}

function resolveJavaHome({ minMajor = 11, maxMajor = null } = {}) {
  const executable = process.platform === 'win32' ? 'java.exe' : 'java';
  const candidates = [];
  if (process.env.JAVA_HOME) candidates.push(process.env.JAVA_HOME);

  if (process.platform === 'darwin' && fs.existsSync('/usr/libexec/java_home')) {
    for (const ver of ['17', '21', '11']) {
      const result = spawnSync('/usr/libexec/java_home', ['-v', ver], { encoding: 'utf8' });
      if (result.status === 0 && result.stdout.trim()) candidates.push(result.stdout.trim());
    }
    candidates.push(...javaHomeCandidates(
      path.join(process.env.HOME || '', 'Library', 'Java', 'JavaVirtualMachines'),
      path.join('Contents', 'Home')
    ));
  } else if (process.platform === 'win32') {
    candidates.push(...javaHomeCandidates(path.join(process.env.USERPROFILE || '', '.jdks')));
    candidates.push(...javaHomeCandidates(path.join(process.env.ProgramFiles || '', 'Java')));
    candidates.push(...javaHomeCandidates(path.join(process.env.ProgramFiles || '', 'Eclipse Adoptium')));
  } else {
    candidates.push(...javaHomeCandidates('/usr/lib/jvm'));
    candidates.push(...javaHomeCandidates(path.join(process.env.HOME || '', '.jdks')));
  }
  candidates.push(...javaHomeCandidates(path.join(process.env.HOME || '', '.sdkman', 'candidates', 'java')));

  const matches = [];
  for (const candidate of [...new Set(candidates.map((home) => path.resolve(home)))]) {
    const java = path.join(candidate, 'bin', executable);
    if (!fs.existsSync(java)) continue;
    const major = javaMajor(java);
    if (isSupportedJavaMajor(major, minMajor, maxMajor)) {
      // Honor explicit JAVA_HOME immediately if compatible.
      if (process.env.JAVA_HOME && path.resolve(process.env.JAVA_HOME) === candidate) {
        return { javaHome: candidate, major };
      }
      matches.push({ javaHome: candidate, major });
    }
  }
  // Prefer JDK 17 when multiple compatible JDKs are installed.
  const preferred17 = matches.find((m) => m.major === 17);
  if (preferred17) return preferred17;
  if (matches.length > 0) return matches[0];

  const pathMajor = javaMajor('java');
  if (isSupportedJavaMajor(pathMajor, minMajor, maxMajor)) {
    return { javaHome: null, major: pathMajor };
  }
  const requirement = maxMajor ? `JDK ${minMajor}-${maxMajor}` : `JDK ${minMajor}+`;
  throw new Error(
    `${requirement} is required to start the Monaco LSP demo. Set JAVA_HOME to a compatible JDK.`
  );
}

function javaEnvAndBinary(resolvedJava) {
  const executable = process.platform === 'win32' ? 'java.exe' : 'java';
  const env = { ...process.env };
  if (resolvedJava.javaHome) {
    env.JAVA_HOME = resolvedJava.javaHome;
    env.PATH = `${path.join(resolvedJava.javaHome, 'bin')}${path.delimiter}${env.PATH || ''}`;
  }
  const java = resolvedJava.javaHome ? path.join(resolvedJava.javaHome, 'bin', executable) : 'java';
  return { env, java, javaHome: resolvedJava.javaHome || env.JAVA_HOME || 'PATH java', major: resolvedJava.major };
}

function resolveFatJarPath() {
  if (process.env.LUA_PARSER_LSP_JAR) {
    const configured = path.resolve(process.env.LUA_PARSER_LSP_JAR);
    if (fs.existsSync(configured)) return configured;
  }
  const defaultFatJar = path.join(REPO_ROOT, 'build', 'libs', 'luaparser-lsp-all.jar');
  if (fs.existsSync(defaultFatJar)) return defaultFatJar;
  return null;
}

/**
 * Remote-build launch: when LUA_PARSER_LSP_CLASSPATH_FILE is set, the LSP server
 * starts with plain `java -cp <contents> <main>` instead of the Gradle wrapper.
 */
function resolvePlainJavaClasspathLaunch() {
  const classpathFile = process.env.LUA_PARSER_LSP_CLASSPATH_FILE;
  if (!classpathFile || !fs.existsSync(classpathFile)) return null;
  const classpath = fs.readFileSync(classpathFile, 'utf8').trim();
  if (!classpath) return null;
  const mainClass = process.env.LUA_PARSER_LSP_MAIN || 'io.github.dingyi222666.luaparser.lsp.LuaLanguageServerLauncherKt';
  const resolved = javaEnvAndBinary(resolveJavaHome({ minMajor: 11 }));
  return {
    mode: 'classpath',
    usesGradle: false,
    command: resolved.java,
    args: ['-cp', classpath, mainClass],
    shell: false,
    env: resolved.env,
    javaHome: resolved.javaHome,
    javaMajor: resolved.major,
    description: 'java -cp <LUA_PARSER_LSP_CLASSPATH_FILE>',
  };
}

/**
 * Fast local launch: when `build/libs/luaparser-lsp-all.jar` (built by
 * `./gradlew lspFatJar`) exists, spawn `java -jar` directly with no Gradle lock
 * so multiple browser tabs can connect concurrently.
 */
function resolveFatJarLaunch() {
  const fatJar = resolveFatJarPath();
  if (!fatJar) return null;
  const resolved = javaEnvAndBinary(resolveJavaHome({ minMajor: 11 }));
  return {
    mode: 'fatJar',
    usesGradle: false,
    command: resolved.java,
    args: ['-jar', fatJar],
    shell: false,
    env: resolved.env,
    javaHome: resolved.javaHome,
    javaMajor: resolved.major,
    description: `java -jar ${path.relative(REPO_ROOT, fatJar) || fatJar}`,
  };
}

function resolveGradleLaunch() {
  const wrapper = path.join(REPO_ROOT, process.platform === 'win32' ? 'gradlew.bat' : 'gradlew');
  if (!fs.existsSync(wrapper)) {
    throw new Error(`Missing Gradle wrapper: ${wrapper}`);
  }
  const resolved = javaEnvAndBinary(resolveJavaHome({ minMajor: 17, maxMajor: 21 }));
  return {
    mode: 'gradle',
    usesGradle: true,
    command: wrapper,
    args: ['--no-daemon', '--console=plain', '-q', 'runLuaLanguageServer'],
    shell: process.platform === 'win32',
    env: resolved.env,
    javaHome: resolved.javaHome,
    javaMajor: resolved.major,
    description: process.platform === 'win32'
      ? 'gradlew.bat --no-daemon --console=plain -q runLuaLanguageServer'
      : './gradlew --no-daemon --console=plain -q runLuaLanguageServer',
  };
}

function resolveLspLaunch() {
  return resolvePlainJavaClasspathLaunch() ?? resolveFatJarLaunch() ?? resolveGradleLaunch();
}

function describeConfiguredLaunch() {
  if (process.env.LUA_PARSER_LSP_CLASSPATH_FILE && fs.existsSync(process.env.LUA_PARSER_LSP_CLASSPATH_FILE)) {
    return {
      usesGradle: false,
      description: 'java -cp <LUA_PARSER_LSP_CLASSPATH_FILE contents>',
    };
  }
  const fatJar = resolveFatJarPath();
  if (fatJar) {
    return {
      usesGradle: false,
      description: `java -jar ${path.relative(REPO_ROOT, fatJar) || fatJar}`,
    };
  }
  return {
    usesGradle: true,
    description: process.platform === 'win32'
      ? 'gradlew.bat --no-daemon --console=plain -q runLuaLanguageServer'
      : './gradlew --no-daemon --console=plain -q runLuaLanguageServer',
  };
}

/** Content-Length framed JSON-RPC reader from a stream. */
class LspFramer {
  constructor() {
    this.buffer = Buffer.alloc(0);
    this.headers = null;
    this.contentLength = null;
  }

  push(chunk) {
    this.buffer = Buffer.concat([this.buffer, chunk]);
    const messages = [];
    while (true) {
      if (this.contentLength == null) {
        const sep = this.buffer.indexOf('\r\n\r\n');
        if (sep < 0) break;
        const headerText = this.buffer.slice(0, sep).toString('utf8');
        this.buffer = this.buffer.slice(sep + 4);
        let len = null;
        for (const line of headerText.split(/\r\n/)) {
          const m = /^Content-Length:\s*(\d+)/i.exec(line);
          if (m) len = Number(m[1]);
        }
        if (len == null) {
          continue;
        }
        this.contentLength = len;
      }
      if (this.buffer.length < this.contentLength) break;
      const body = this.buffer.slice(0, this.contentLength).toString('utf8');
      this.buffer = this.buffer.slice(this.contentLength);
      this.contentLength = null;
      try {
        messages.push(JSON.parse(body));
      } catch (e) {
        console.error('[bridge] bad JSON from LSP', e.message);
      }
    }
    return messages;
  }
}

function frameMessage(obj) {
  const body = Buffer.from(JSON.stringify(obj), 'utf8');
  const header = Buffer.from(`Content-Length: ${body.length}\r\n\r\n`, 'utf8');
  return Buffer.concat([header, body]);
}

function injectDexClasspath(message) {
  const dexPath = resolveDexClasspath();
  if (!dexPath) return message;
  if (
    message &&
    message.method === 'workspace/didChangeConfiguration' &&
    message.params &&
    typeof message.params.settings === 'object' &&
    message.params.settings !== null
  ) {
    const settings = message.params.settings;
    const current = settings['jvm.classpath'];
    if (current == null || current === '') {
      settings['jvm.classpath'] = dexPath;
    } else if (Array.isArray(current)) {
      if (!current.some((entry) => String(entry).trim() === dexPath)) {
        settings['jvm.classpath'] = [...current, dexPath];
      }
    } else if (typeof current === 'string') {
      const entries = current.split('\n').map((entry) => entry.trim()).filter(Boolean);
      if (!entries.includes(dexPath)) {
        settings['jvm.classpath'] = [...entries, dexPath].join('\n');
      }
    }
  }
  return message;
}

function mime(filePath) {
  if (filePath.endsWith('.html')) return 'text/html; charset=utf-8';
  if (filePath.endsWith('.js')) return 'text/javascript; charset=utf-8';
  if (filePath.endsWith('.css')) return 'text/css; charset=utf-8';
  if (filePath.endsWith('.json')) return 'application/json; charset=utf-8';
  if (filePath.endsWith('.lua') || filePath.endsWith('.aly')) return 'text/plain; charset=utf-8';
  return 'application/octet-stream';
}

function apiInfo() {
  const androidJar = resolveAndroidJar();
  const demoDex = resolveDexClasspath();
  const launchInfo = describeConfiguredLaunch();
  return {
    repoRoot: REPO_ROOT,
    workspaceDir: WORKSPACE_DIR,
    workspaceUri: fileUri(WORKSPACE_DIR),
    androidJar,
    androidJarPresent: !!(androidJar && fs.existsSync(androidJar)),
    demoDex,
    demoDexPresent: !!(demoDex && fs.existsSync(demoDex)),
    sampleFiles: listWorkspaceFiles().map((f) => ({ name: f.name, uri: f.uri })),
    lspMain: 'io.github.dingyi222666.luaparser.lsp.LuaLanguageServerLauncherKt',
    lspLaunch: launchInfo.description,
    multiClient: !launchInfo.usesGradle,
    port: PORT,
    transport: 'websocket-json (one JSON-RPC object per message) → stdio Content-Length',
  };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url || '/', `http://127.0.0.1:${PORT}`);
  if (url.pathname === '/api/info') {
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(apiInfo(), null, 2));
    return;
  }
  if (url.pathname === '/api/files') {
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(listWorkspaceFiles(), null, 2));
    return;
  }
  if (url.pathname === '/api/health') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true }));
    return;
  }

  let rel = url.pathname === '/' ? '/index.html' : url.pathname;
  rel = path.normalize(rel).replace(/^(\.\.[/\\])+/, '');
  const filePath = path.join(PUBLIC_DIR, rel);
  if (!filePath.startsWith(PUBLIC_DIR) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
    res.writeHead(404, { 'Content-Type': 'text/plain' });
    res.end('not found');
    return;
  }
  res.writeHead(200, { 'Content-Type': mime(filePath), 'Cache-Control': 'no-cache' });
  const stream = fs.createReadStream(filePath);
  stream.on('error', () => {
    try {
      res.destroy();
    } catch { /* client already gone */ }
  });
  stream.pipe(res);
});

const wss = new WebSocketServer({ server, path: '/lsp', maxPayload: 4 * 1024 * 1024 });
const lspChildren = new Set();

function stopLspChild(session) {
  if (!session || !session.child) return;
  session.shuttingDown = true;
  const child = session.child;
  if (child.exitCode != null) return;
  try {
    child.stdin.end();
  } catch { /* ignore */ }
  const forceTimer = setTimeout(() => {
    if (child.exitCode == null) child.kill('SIGTERM');
  }, 5000);
  const killTimer = setTimeout(() => {
    if (child.exitCode == null) child.kill('SIGKILL');
  }, 10000);
  forceTimer.unref();
  killTimer.unref();
  child.once('exit', () => {
    clearTimeout(forceTimer);
    clearTimeout(killTimer);
  });
}

// Gradle mode (`gradlew runLuaLanguageServer`) holds the Gradle project lock for
// its lifetime, so only one client can own a Gradle-launched child at a time.
// Fat-jar (`java -jar`) and classpath (`java -cp`) modes have no project lock,
// so each WebSocket client receives its own dedicated LSP child process.
let gradleSession = null;

function sendBridgeStatus(client, type, message, extra = {}) {
  if (!client || client.readyState !== client.OPEN) return;
  client.send(JSON.stringify({ jsonrpc: '2.0', method: '$/bridge', params: { type, message, ...extra } }));
}

wss.on('connection', (ws) => {
  console.log('[bridge] client connected');

  const sendStatus = (type, message, extra = {}) => sendBridgeStatus(ws, type, message, extra);

  let launch;
  try {
    launch = resolveLspLaunch();
  } catch (e) {
    console.error('[bridge] failed to resolve LSP launch', e);
    sendStatus('error', String(e.message || e));
    ws.close();
    return;
  }

  if (launch.usesGradle && gradleSession) {
    const ownerConnected = gradleSession.client && gradleSession.client.readyState === gradleSession.client.OPEN;
    sendStatus(
      'busy',
      ownerConnected
        ? 'Another editor holds the Gradle-launched language server; build ./gradlew lspFatJar for multi-tab support'
        : 'Language server is shutting down; reconnect in a moment'
    );
    ws.close();
    return;
  }

  let session;
  try {
    console.log(`[bridge] JDK ${launch.javaMajor ?? '?'}:`, launch.javaHome);
    console.log('[bridge] spawn', launch.command, ...launch.args);
    const child = spawn(launch.command, launch.args, {
      cwd: REPO_ROOT,
      env: launch.env,
      shell: launch.shell,
      stdio: ['pipe', 'pipe', 'pipe'],
    });
    session = { child, client: ws, framer: new LspFramer(), shuttingDown: false, usesGradle: launch.usesGradle };
    lspChildren.add(session);
    if (launch.usesGradle) {
      gradleSession = session;
    }

    child.stdin.on('error', (error) => {
      console.error('[bridge] lsp stdin error', error.code || error.message);
    });
    child.stdout.on('error', (error) => {
      console.error('[bridge] lsp stdout error', error.code || error.message);
    });
    child.stderr.on('error', (error) => {
      console.error('[bridge] lsp stderr error', error.code || error.message);
    });
    child.once('spawn', () => {
      sendBridgeStatus(session.client, 'spawn', `LSP started (${launch.mode})`, { pid: child.pid });
    });
    child.once('error', (error) => {
      console.error('[bridge] failed to start LSP process', error);
      sendBridgeStatus(session.client, 'error', String(error.message || error));
      if (child.pid == null) {
        lspChildren.delete(session);
        if (gradleSession === session) gradleSession = null;
        if (session.client && session.client.readyState === session.client.OPEN) {
          session.client.close();
        }
      }
    });
    child.stdout.on('data', (chunk) => {
      const client = session.client;
      if (!client || client.readyState !== client.OPEN) return;
      for (const msg of session.framer.push(chunk)) {
        if (client.readyState === client.OPEN) {
          client.send(JSON.stringify(msg));
        }
      }
    });
    child.stderr.on('data', (chunk) => {
      const text = chunk.toString('utf8');
      process.stderr.write('[lsp-stderr] ' + text);
      sendBridgeStatus(session.client, 'stderr', text.slice(0, 2000));
    });
    child.on('exit', (code, signal) => {
      lspChildren.delete(session);
      console.log('[bridge] lsp exit', code, signal);
      session.shuttingDown = true;
      sendBridgeStatus(session.client, 'exit', `LSP process exited code=${code} signal=${signal}`);
      if (gradleSession === session) {
        gradleSession = null;
      }
      if (session.client && session.client.readyState === session.client.OPEN) {
        session.client.close();
      }
    });
  } catch (e) {
    console.error('[bridge] failed to spawn LSP', e);
    sendStatus('error', String(e.message || e));
    ws.close();
    return;
  }

  ws.on('message', (data) => {
    if (!session || session.shuttingDown || !session.child || !session.child.stdin.writable) return;
    const text = Buffer.isBuffer(data) ? data.toString('utf8') : String(data);
    try {
      const obj = JSON.parse(text);
      session.child.stdin.write(frameMessage(injectDexClasspath(obj)));
    } catch {
      if (session.client && session.client.readyState === session.client.OPEN) {
        session.client.send(JSON.stringify({
          jsonrpc: '2.0', id: null,
          error: { code: -32700, message: 'Parse error: message is not valid JSON' },
        }));
      }
    }
  });

  ws.on('close', () => {
    if (session.client === ws) session.client = null;
    console.log('[bridge] client disconnected; stopping LSP');
    stopLspChild(session);
  });
});

function shutdownBridge() {
  wss.clients.forEach((ws) => ws.close());
  lspChildren.forEach(stopLspChild);
  server.close();
}

process.once('SIGINT', shutdownBridge);
process.once('SIGTERM', shutdownBridge);

server.listen(PORT, '127.0.0.1', () => {
  const info = apiInfo();
  console.log(`[monaco-lsp-demo] http://127.0.0.1:${PORT}/`);
  console.log(`[monaco-lsp-demo] launch: ${info.lspLaunch} (multiClient=${info.multiClient})`);
  console.log(`[monaco-lsp-demo] workspace: ${info.workspaceDir}`);
  console.log(`[monaco-lsp-demo] android.jar: ${info.androidJar} present=${info.androidJarPresent}`);
  console.log(`[monaco-lsp-demo] dex classpath: ${info.demoDex || '(none)'} present=${info.demoDexPresent}`);
  console.log(`[monaco-lsp-demo] repo: ${REPO_ROOT}`);
});

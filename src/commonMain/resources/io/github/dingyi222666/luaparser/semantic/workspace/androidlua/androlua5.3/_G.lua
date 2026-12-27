-- AndroLua 5.3 LuaJava helper globals overlay.
-- Models the symbols commonly installed after require "import".

---@class JavaObject
local JavaObject = {}

---@class JavaClass<T>: JavaObject
local JavaClass = {}

---@class JavaArray<T>: JavaObject
local JavaArray = {}

---@class JavaProxy: JavaObject
local JavaProxy = {}

---@class AndroidView: JavaObject
---@java-class android.view.View
local AndroidView = {}

---@class AndroidMenu: JavaObject
---@java-class android.view.Menu
local AndroidMenu = {}

---@class AndroidMenuItem: JavaObject
---@java-class android.view.MenuItem
local AndroidMenuItem = {}

---@class Bitmap: JavaObject
---@java-class android.graphics.Bitmap
local Bitmap = {}

---@class LuaAsyncTask: JavaObject
---@java-class com.androlua.LuaAsyncTask
local LuaAsyncTask = {}

---@class LuaThread: JavaObject
---@java-class com.androlua.LuaThread
local LuaThread = {}

---@class LuaTimer: JavaObject
---@java-class com.androlua.LuaTimer
local LuaTimer = {}

---@class Ticker: JavaObject
---@java-class com.androlua.Ticker
local Ticker = {}

---@class LuaLayoutIds: table<string, integer|AndroidView>
---@field [string] AndroidView|integer

---@class LuaLayoutSpec: table
---@field [1] JavaClass<AndroidView>|string
---@field id? string
---@field text? string
---@field title? string
---@field src? string
---@field onClick? fun(view: AndroidView)|JavaProxy|string|table

---@class AndroidLuaContext
---@field luaDir string
---@field luaPath string
---@field Width integer
---@field Height integer
---@method AndroidLuaContext.getContext fun(): any
---@method AndroidLuaContext.getLuaDir fun(): string
---@method AndroidLuaContext.getLuaPath fun(): string
---@method AndroidLuaContext.getLuaExtDir fun(): string
---@method AndroidLuaContext.getLuaExtPath fun(...: any): string
---@method AndroidLuaContext.getClassLoaders fun(): table
---@method AndroidLuaContext.getLibrarys fun(): table<string, string>
---@method AndroidLuaContext.loadDex fun(name: string): JavaObject
---@method AndroidLuaContext.sendMsg fun(message: any)
---@method AndroidLuaContext.sendError fun(title: string, error: any)
---@method AndroidLuaContext.newActivity fun(path: string, arg?: table)
---@method AndroidLuaContext.newTask fun(src: string|function, callback?: function): JavaObject
---@method AndroidLuaContext.newThread fun(src: string|function): JavaObject
---@method AndroidLuaContext.setContentView fun(view: AndroidView|LuaLayoutSpec|any)
---@method AndroidLuaContext.getMenu fun(): AndroidMenu
---@method AndroidLuaContext.getSystemService fun(name: string): any
local AndroidLuaContext = {}

---@class android.content.Context
---@java-class android.content.Context
local AndroidContentContext = {}

--- Android-Lua adapter constructors, preloaded into the project global environment
--- (layout `adapter = LuaMultiAdapter(activity, {...})` idiom). Reflected from the
--- bundled runtime jar, so add/addAll/clear and the rest of the real surface resolve.
---@class LuaAdapter
---@java-class com.androlua.LuaAdapter
---@type LuaAdapter
LuaAdapter = LuaAdapter

---@class LuaArrayAdapter: LuaAdapter
---@java-class com.androlua.LuaArrayAdapter
---@type LuaArrayAdapter
LuaArrayAdapter = LuaArrayAdapter

---@class LuaExAdapter: LuaAdapter
---@java-class com.androlua.LuaExAdapter
---@type LuaExAdapter
LuaExAdapter = LuaExAdapter

---@class LuaExpandableListAdapter
---@java-class com.androlua.LuaExpandableListAdapter
---@type LuaExpandableListAdapter
LuaExpandableListAdapter = LuaExpandableListAdapter

---@class LuaMultiAdapter
---@java-class com.androlua.LuaMultiAdapter
---@type LuaMultiAdapter
LuaMultiAdapter = LuaMultiAdapter

--- android.app.Activity parent gives framework members (getPackageManager,
--- startActivity, ...): on desktop via reflection, on device via the dex mount.
---@class LuaActivity: AndroidLuaContext|android.app.Activity
--- Reflected from the Android-Lua runtime jar bundled with the JVM engine: the real
--- com.androlua.LuaActivity surface extends android.app.Activity, so inherited framework
--- methods (getPackageManager, startActivity, ...) resolve through reflection too.
---@java-class com.androlua.LuaActivity
--- Reads the Lua global `name` from the activity Lua state
--- (runtime LuaActivity.get; `activity.get("_taskFinlshFunction")(data)` idiom).
---@method LuaActivity.get fun(name: string): any
local LuaActivity = {}

---@class LuaService: AndroidLuaContext|android.app.Service
--- Reflected from the Android-Lua runtime jar bundled with the JVM engine
--- (extends android.app.Service).
---@java-class com.androlua.LuaService
local LuaService = {}

---@type LuaActivity
activity = activity

---@type LuaService
service = service

---@type LuaActivity|LuaService|AndroidLuaContext
this = this

---@type android.content.Context
context = context

---@type luajava
luajava = luajava

--- Imports Java classes, Lua modules, dex classes, or wildcard package prefixes
--- into the target environment. String imports return the resolved class/module
--- or a lazy package proxy; table imports return an array of resolved entries.
---@param package string|string[]
---@param env? table
---@return any
function import(package, env) end

--- Installs Android-Lua import helpers and lazy Java class lookup on an
--- environment. The runtime module calls this for _G when require "import" is
--- loaded, and returns this installer as the module value.
---@param env? table|string
---@return table|JavaClass<any>
function env_import(env) end

---@param name string
function compile(name) end

---@param enumeration JavaObject
---@return fun(): any
function enum(enumeration) end

---@param iterable JavaObject
---@return fun(): any
function each(iterable) end

---@param value any
---@return string
function dump(value) end

function printstack() end

---@return LuaLayoutIds
function getids() end

---@param src string|function
---@return LuaThread
function thread(src, ...) end

---@param src string|function
---@return LuaAsyncTask
function task(src, ...) end

---@param callback string|function
---@param delay integer
---@param period? integer
---@return LuaTimer
function timer(callback, delay, period, ...) end

---@param callback string|function
---@param period? integer
---@return Ticker
function ticker(callback, period, ...) end

---@param path string
---@return Bitmap
function loadbitmap(path) end

---@param layout LuaLayoutSpec|table|string
---@param ids? LuaLayoutIds
---@param group? JavaClass<any>
---@return AndroidView
function loadlayout(layout, ids, group) end

---@param menu AndroidMenu|JavaObject|table
---@param spec? table
---@param root? table
---@param actionCount? integer
---@return AndroidMenu
function loadmenu(menu, spec, root, actionCount) end

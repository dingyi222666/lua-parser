require "import"
import "android.app.AlertDialog"
import "android.content.Intent"
import "android.graphics.drawable.GradientDrawable"
import "android.net.Uri"
import "android.os.Bundle"
import "android.os.Handler"
import "android.os.Looper"
import "android.text.InputType"
import "android.view.Gravity"
import "android.view.View"
import "android.widget.LinearLayout"
import "android.widget.PopupMenu"
import "android.widget.Toast"

local ArrayList = luajava.bindClass("java.util.ArrayList")
local HashMap = luajava.bindClass("java.util.HashMap")
local StringBuilder = luajava.bindClass("java.lang.StringBuilder")
local JavaFile = luajava.bindClass("java.io.File")
local Pattern = luajava.bindClass("java.util.regex.Pattern")
local JavaString = luajava.bindClass("java.lang.String")
local JSONObject = luajava.bindClass("org.json.JSONObject")
local JSONArray = luajava.bindClass("org.json.JSONArray")
local currentTimeMillis = luajava.loadLib("java.lang.System", "currentTimeMillis")

---@class LuaJavaInteropModule
local M = {}

---@param tasks TaskItem[]
---@return string
function M.buildStatusLine(tasks)
  local sb = luajava.newInstance("java.lang.StringBuilder", "TaskPulse:")
  local extra = StringBuilder(" [ok]")
  sb.append(" count=").append(#tasks).append(" ts=").append(currentTimeMillis()).append(extra.toString())
  return sb.toString()
end

---@param entries string[]
---@return table
function M.collectAndConvertList(entries)
  local list = luajava.new(ArrayList)
  for i = 1, #entries do
    list.add(entries[i])
  end
  local luaTable = luajava.astable(list)
  return luaTable
end

---@param pairsMap table<string, string>
---@return table
function M.roundTripHashMap(pairsMap)
  local map = HashMap()
  for k, v in pairs(pairsMap) do
    map.put(k, v)
  end
  -- AndroLua+ astable supports optional recursive flag as 2nd argument
  return luajava.astable(map, true)
end

---@param dir string
---@param tasks TaskItem[]
---@return boolean
function M.exportSnapshot(dir, tasks)
  local rootDir = luajava.newInstance("java.io.File", dir, "exports")
  if not rootDir.exists() then
    rootDir.mkdirs()
  end

  local isFileInstance = luajava.instanceof(rootDir, JavaFile)
  local payload = JSONObject()
  local array = JSONArray()
  for i = 1, #tasks do
    local obj = JSONObject()
    obj.put("id", tasks[i].id)
    obj.put("title", tasks[i].title)
    array.put(obj)
  end
  payload.put("tasks", array)

  local encoded = luajava.coding(payload.toString(), "UTF-8", "GBK")
  local nameArray = luajava.newArray(JavaString, 2)
  nameArray[0] = rootDir.getAbsolutePath()
  nameArray[1] = tostring(encoded)

  luajava.clear(payload)
  return isFileInstance and #nameArray > 0
end

---@param rawText string
---@return boolean
function M.matchesTagPattern(rawText)
  local regex = Pattern.compile("^[a-z0-9_-]+$")
  local matcher = regex.matcher(rawText)
  return matcher.matches()
end

---@param message string
function M.showShortToast(message)
  Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
end

---@param callback fun()
---@return JavaObject
function M.postOnMainHandler(callback)
  local mainHandler = luajava.override(Handler, {
    handleMessage = function(msg)
      callback()
    end
  })
  local directHandler = Handler(Looper.getMainLooper())
  local runnable = luajava.createProxy("java.lang.Runnable", {
    run = function()
      callback()
    end
  })
  directHandler.post(runnable)
  return mainHandler
end

---@param anchor AndroidView
---@param onSelect fun(title: string)
function M.openQuickPopup(anchor, onSelect)
  local popup = PopupMenu(activity, anchor)
  local menu = popup.getMenu()
  menu.add("Pin")
  menu.add("Archive")
  popup.show()
  local clickProxy = luajava.createProxy("android.view.View$OnClickListener", {
    onClick = function(v)
      onSelect("clicked")
    end
  })
  anchor.setOnClickListener(clickProxy)
end

---@param targetUrl string
---@param extraTitle string
---@return JavaObject
function M.buildViewIntent(targetUrl, extraTitle)
  local bundle = Bundle()
  bundle.putString("title", extraTitle)
  bundle.putInt("gravity", Gravity.CENTER)
  bundle.putInt("orientation", LinearLayout.VERTICAL)
  bundle.putInt("visibility", View.GONE)
  bundle.putInt("inputType", InputType.TYPE_CLASS_TEXT)

  local intent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl))
  intent.putExtras(bundle)
  return intent
end

---@param title string
---@param message string
function M.showNativeAlert(title, message)
  local builder = AlertDialog.Builder(activity)
  builder
    .setTitle(title)
    .setMessage(message)
    .setCancelable(true)
    .show()
end

---@return JavaObject
function M.createBadgeDrawable()
  return GradientDrawable()
    .setShape(GradientDrawable.OVAL)
    .setColor(0xFF4CAF50)
    .setStroke(2, 0xFFFFFFFF)
end

---@return string
function M.inspectHostContext()
  local ctx = luajava.getContext()
  local pkgHelper = luajava.package
  local dir = ctx.getLuaDir()
  return tostring(dir) .. ":" .. tostring(pkgHelper ~= nil)
end

return M

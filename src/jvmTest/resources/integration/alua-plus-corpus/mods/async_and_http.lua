require "import"
import "com.androlua.Http"
import "com.androlua.LuaTimer"
import "com.androlua.LuaThread"
import "com.androlua.LuaRunnable"
import "com.androlua.Ticker"

local cjson = require("cjson")
local json = require("json")
local models = require("mods.models")

---@class AsyncHttpModule
local M = {}

---@param endpoint string
---@param onComplete fun(code: integer, items?: TaskItem[])
function M.fetchTasksAsync(endpoint, onComplete)
  Http.get(endpoint, function(code, content, cookie, header)
    if code == 200 and content ~= nil then
      local parsed = cjson.decode(content)
      local list = {}
      if type(parsed) == "table" then
        for i = 1, #parsed do
          local row = parsed[i]
          list[#list + 1] = models.createTask(i, tostring(row.title or "Untitled"), tonumber(row.priority) or 1, row.done == true)
        end
      end
      onComplete(code, list)
    else
      onComplete(code or -1, nil)
    end
  end)
end

---@param endpoint string
---@param payload table
---@param onDone fun(code: integer, body: string)
function M.postTaskPayload(endpoint, payload, onDone)
  local encoded = cjson.encode(payload)
  Http.post(endpoint, encoded, function(code, body)
    onDone(code, tostring(body or ""))
  end)
end

---@param url string
---@param destination string
---@param onDone fun(code: integer)
function M.downloadAttachment(url, destination, onDone)
  Http.download(url, destination, function(code, path)
    onDone(code)
  end)
end

---@param raw string
---@return any
function M.decodeWithFallbackJson(raw)
  return json.decode(raw)
end

---@param input string
---@param onResult fun(result: string)
function M.runBackgroundTask(input, onResult)
  task(function(arg)
    return string.upper(tostring(arg))
  end, input, onResult)
end

---@param label string
---@return JavaObject
function M.spawnWorkerThread(label)
  local worker = thread(function(tag)
    require "import"
    return "worker:" .. tostring(tag)
  end, label)
  return worker
end

---@param delayMs integer
---@param periodMs integer
---@param onFire fun()
---@return JavaObject
function M.schedulePeriodicTimer(delayMs, periodMs, onFire)
  return timer(onFire, delayMs, periodMs)
end

---@param periodMs integer
---@param onTick fun()
---@return JavaObject
function M.startUiTicker(periodMs, onTick)
  local t = ticker(onTick, periodMs)
  return t
end

---@return table
function M.createLowLevelRunners()
  local luaTimer = LuaTimer(activity, function() end)
  luaTimer.start(500, 1000)

  local luaThread = LuaThread(activity, function() end)
  luaThread.start()

  local luaRunnable = LuaRunnable(activity, function() end)
  luaRunnable.start()

  local nativeTicker = Ticker()
  nativeTicker.setPeriod(1000)
  nativeTicker.start()

  return {
    timer = luaTimer,
    thread = luaThread,
    runnable = luaRunnable,
    ticker = nativeTicker,
  }
end

return M

require "import"
import "android.app.*"
import "android.os.*"
import "android.widget.*"
import "android.view.*"
import "android.content.Intent"
import "android.net.Uri"
import "android.text.InputType"
import "android.text.TextWatcher"
import "android.graphics.drawable.GradientDrawable"

local models = require("mods.models")
local interop = require("mods.luajava_interop")
local syntaxDemo = require("mods.alua_syntax_showcase")
local asyncHttp = require("mods.async_and_http")
local adapterKit = require("mods.adapter_and_dialog")
local dexPlugin = require("mods.dex_plugin_usage")

activity.setTheme(android.R.style.Theme_Material_Light)
activity.setTitle("TaskPulse")
activity.setContentView(loadlayout("layout/main_home"))

local actionBar = activity.actionBar
if actionBar ~= nil then
  actionBar.setSubtitle("AndroLua+ Workspace")
end

local workspaceDir = activity.getLuaDir()
local savedQuery = activity.getSharedData("last_query") or ""

---@type TaskItem[]
local allTasks = {
  models.createTask(1, "Inspect DEX plugins", 3, false),
  models.createTask(2, "Sync remote backlog", 2, false),
  models.createTask(3, "Archive weekly report", 1, true),
}

local filterState = models.createFilter(tostring(savedQuery), false)
local listAdapter = adapterKit.buildTaskAdapter(allTasks)
local cardDrawable = GradientDrawable()
  .setShape(GradientDrawable.RECTANGLE)
  .setCornerRadius(16)
  .setColor(0xFFFFFFFF)
  .setStroke(2, 0x1F000000)

-- JavaBean property sugar on loadlayout-injected views
titleTv.text = "TaskPulse (" .. syntaxDemo.priorityLabel(3) .. ")"
titleTv.textColor = 0xFF1976D2
subtitleTv.text = workspaceDir
searchEd.hint = "Search tasks..."
searchEd.inputType = InputType.TYPE_CLASS_TEXT
statusTv.visibility = View.VISIBLE
summaryCard.background = cardDrawable
taskListView.setAdapter(listAdapter)

---@param visible TaskItem[]
local function renderTasks(visible)
  statusTv.text = string.format("%d / %d tasks visible", #visible, #allTasks)
  adapterKit.refreshAdapter(listAdapter, visible)
end

---@param query string
local function applySearch(query)
  filterState.query = query
  activity.setSharedData("last_query", query)
  local filtered = models.applyFilter(allTasks, filterState)
  renderTasks(filtered)
end

-- Event bindings: property lambda, direct callback, TextWatcher, and SAM proxy
submitBtn.onClick = function(v)
  local current = tostring(searchEd.text)
  applySearch(current)
  asyncHttp.fetchTasksAsync("https://example.invalid/api/tasks", function(code, items)
    activity.runOnUiThread(function()
      if code == 200 and items ~= nil then
        allTasks = items
        renderTasks(models.applyFilter(allTasks, filterState))
      else
        interop.showShortToast("Offline mode (" .. tostring(code) .. ")")
      end
    end)
  end)
end

refreshBtn.onClick = lambda v: applySearch(tostring(searchEd.text))

local manualClickListener = View.OnClickListener {
  onClick = function(v)
    local summary = interop.buildStatusLine(allTasks)
    adapterKit.showConfirmDialog("Workspace Summary", summary, function()
      activity.newActivity("mods/dex_plugin_usage", { workspaceDir })
    end)
  end
}
bannerIv.setOnClickListener(manualClickListener)

searchEd.addTextChangedListener(TextWatcher {
  beforeTextChanged = function(s, start, count, after) end,
  onTextChanged = function(s, start, before, count)
    applySearch(tostring(s))
  end,
  afterTextChanged = function(editable) end,
})

onlyActiveCb.onClick = function(v)
  filterState.onlyActive = onlyActiveCb.isChecked()
  renderTasks(models.applyFilter(allTasks, filterState))
end

local dexSummary = dexPlugin.describeRecyclerSetup(activity)
subtitleTv.text = dexSummary

-- Android Activity lifecycle & menu callbacks
function onCreateOptionsMenu(menu)
  adapterKit.populateActionMenu(menu)
  return true
end

function onOptionsItemSelected(item)
  local title = tostring(item.getTitle())
  if title == "Export" then
    interop.exportSnapshot(workspaceDir, allTasks)
    return true
  elseif title == "Open Docs" then
    local uri = Uri.parse("https://androlua.example.invalid/docs")
    local intent = Intent(Intent.ACTION_VIEW, uri)
    activity.startActivity(intent)
    return true
  end
  return false
end

function onKeyDown(keyCode, event)
  if keyCode == KeyEvent.KEYCODE_BACK then
    if #filterState.query > 0 then
      searchEd.text = ""
      applySearch("")
      return true
    end
  end
  return false
end

function onResult(name, resultCode, payload)
  if name == "editor" and resultCode == 1 then
    statusTv.text = "Updated: " .. tostring(payload)
  end
end

renderTasks(models.applyFilter(allTasks, filterState))

require "import"
import "android.widget.*"
import "android.view.*"
import "com.androlua.LuaDialog"
import "com.androlua.LuaDrawable"

local models = require("mods.models")

---@class AdapterDialogModule
local M = {}

local itemCardLayout = {
  LinearLayout,
  orientation = "vertical",
  layout_width = "fill",
  layout_height = "wrap",
  {
    TextView,
    id = "itemTitle",
    textSize = "15sp",
  },
  {
    TextView,
    id = "itemMeta",
    textSize = "12sp",
  },
}

---@param tasks TaskItem[]
---@return LuaAdapter
function M.buildTaskAdapter(tasks)
  local rows = {}
  for i = 1, #tasks do
    rows[i] = {
      itemTitle = tasks[i].title,
      itemMeta = models.formatTaskSummary(tasks[i], true),
    }
  end
  local adapter = LuaAdapter(activity, rows, itemCardLayout)
  return adapter
end

---@param adapter LuaAdapter
---@param tasks TaskItem[]
function M.refreshAdapter(adapter, tasks)
  adapter.clear()
  for i = 1, #tasks do
    adapter.add({
      itemTitle = tasks[i].title,
      itemMeta = models.formatTaskSummary(tasks[i]),
    })
  end
  adapter.notifyDataSetChanged()
end

---@param labels string[]
---@return LuaArrayAdapter
function M.buildSimpleArrayAdapter(labels)
  return LuaArrayAdapter(activity, itemCardLayout, labels)
end

---@param title string
---@param message string
---@param onConfirm fun()
function M.showConfirmDialog(title, message, onConfirm)
  local holder = {}
  local contentView = loadlayout("layout/item_card", holder)
  holder.itemTitle.setText(title)
  holder.itemMeta.setText(message)

  local dialog = LuaDialog(activity)
  dialog.setTitle(title)
  dialog.setMessage(message)
  dialog.setView(contentView)
  dialog.setPosButton("OK")
  dialog.setNegButton("Cancel")
  dialog.show()
  onConfirm()
end

---@param tintColor integer
---@return JavaObject
function M.buildCustomDrawable(tintColor)
  local drawable = LuaDrawable(function(canvas, paint, selfDrawable)
    paint.setColor(tintColor)
    canvas.drawCircle(24, 24, 20, paint)
  end)
  return drawable
end

---@param path string
---@return Bitmap
function M.loadAvatarBitmap(path)
  return loadbitmap(path)
end

---@param menu AndroidMenu
function M.populateActionMenu(menu)
  local menuIds = {}
  local menuSpec = {
    {
      MenuItem,
      id = "menuExport",
      title = "Export",
    },
    {
      MenuItem,
      id = "menuDocs",
      title = "Open Docs",
    },
  }
  loadmenu(menu, menuSpec, menuIds, 2)
end

---@param parent JavaObject
---@return AndroidView, table
function M.inflateInlineCard(parent)
  local rootTable = {}
  local view = loadlayout({
    LinearLayout,
    id = "inlineRoot",
    orientation = "horizontal",
    {
      TextView,
      id = "inlineCaption",
      text = "Inline",
    },
  }, rootTable, parent)
  rootTable.inlineCaption.setText("Ready")
  return view, rootTable
end

return M

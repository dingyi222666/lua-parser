require "import"
import "android.support.v7.widget.RecyclerView"
import "android.support.v7.widget.StaggeredGridLayoutManager"
import "android.support.v4.content.ContextCompat"
import "com.LuaRecyclerAdapter"
import "com.LuaRecyclerHolder"
import "com.AdapterCreator"

---@class DexPluginModule
local M = {}

---@param ctx LuaActivity
---@param rows table[]
---@return table
function M.createRecyclerPlugin(ctx, rows)
  local state = {
    data = rows,
    layoutManager = StaggeredGridLayoutManager(2, StaggeredGridLayoutManager.VERTICAL),
    adapter = nil,
  }

  local creator = AdapterCreator({
    getItemCount = function()
      return #state.data
    end,
    getItemViewType = function(position)
      return 0
    end,
    onCreateViewHolder = function(parent, viewType)
      local holderIds = {}
      local holder = LuaRecyclerHolder(loadlayout("layout/item_card", holderIds, parent.class))
      holder.view.setTag(holderIds)
      return holder
    end,
    onBindViewHolder = function(holder, position)
      local ids = holder.view.getTag()
      local row = state.data[position + 1]
      if row ~= nil and ids ~= nil then
        ids.itemTitle.text = tostring(row.title)
      end
    end,
  })

  state.adapter = LuaRecyclerAdapter(creator)
  state.adapter:notifyDataSetChanged()
  state.adapter.notifyItemChanged(0)
  return state
end

---@param ctx LuaActivity
---@return string
function M.describeRecyclerSetup(ctx)
  local grid = StaggeredGridLayoutManager(2, StaggeredGridLayoutManager.VERTICAL)
  local spanCount = grid:getSpanCount()
  local orientation = grid.getOrientation()
  local hasCompat = ContextCompat ~= nil
  return string.format("grid=%d orient=%d compat=%s", spanCount, orientation, tostring(hasCompat))
end

return M

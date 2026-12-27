---@class TaskItem
---@field id integer
---@field title string
---@field priority integer
---@field completed boolean
---@field tags string[]

---@class FilterState
---@field query string
---@field onlyActive boolean
---@field minPriority integer

---@class ModelsModule
local M = {}

---@param id integer
---@param title string
---@param priority? integer
---@param completed? boolean
---@return TaskItem
function M.createTask(id, title, priority, completed)
  return {
    id = id,
    title = title,
    priority = priority or 1,
    completed = completed == true,
    tags = {},
  }
end

---@param query? string
---@param onlyActive? boolean
---@return FilterState
function M.createFilter(query, onlyActive)
  return {
    query = query or "",
    onlyActive = onlyActive == true,
    minPriority = 0,
  }
end

---@generic T
---@param items T[]
---@param predicate fun(item: T, index: integer): boolean
---@return T[]
function M.filterItems(items, predicate)
  local out = {}
  for i = 1, #items do
    local entry = items[i]
    if predicate(entry, i) then
      out[#out + 1] = entry
    end
  end
  return out
end

---@overload fun(item: TaskItem): string
---@overload fun(item: TaskItem, includeId: boolean): string
---@param item TaskItem
---@param includeId? boolean
---@return string
function M.formatTaskSummary(item, includeId)
  local badge = item.completed and "[done]" or "[open]"
  if includeId then
    return string.format("#%d %s %s (p%d)", item.id, badge, item.title, item.priority)
  end
  return string.format("%s %s (p%d)", badge, item.title, item.priority)
end

---@param tasks TaskItem[]
---@param filter FilterState
---@return TaskItem[]
function M.applyFilter(tasks, filter)
  local needle = string.lower(filter.query)
  return M.filterItems(tasks, function(item)
    if filter.onlyActive and item.completed then
      return false
    end
    if item.priority < filter.minPriority then
      return false
    end
    if #needle == 0 then
      return true
    end
    return string.find(string.lower(item.title), needle, 1, true) ~= nil
  end)
end

return M

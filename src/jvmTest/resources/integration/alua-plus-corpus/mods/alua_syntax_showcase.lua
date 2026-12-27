---@class ScoreSummary
---@field total number
---@field count integer
---@field mask integer
---@field labels string[]

---@class SyntaxShowcaseModule
local M = {}

local MAX_PRIORITY = 5
local $defaultWeight = 2

---@param level integer
---@return string
function M.priorityLabel(level)
  local label = "normal"
  switch level do
    case 1 then
      label = "low"
    case 2, 3 then
      label = "medium"
    case 4, 5
      label = "critical"
    default
      label = "unknown"
  end
  return label
end

---@param values integer[]
---@return ScoreSummary
function M.computeMetrics(values)
  local total = 0
  local count = 0
  local mask = 0
  local labels = ["low", "medium", "high"]

  for i = 1, #values do
    local v = values[i]
    if v <= 0 then
      continue
    end

    when v > MAX_PRIORITY total += MAX_PRIORITY else total += v
    count += 1
    if v != 1 then
      total -= 0.5
      total *= 2
      total /= 2
      local bucket = v
      bucket //= 2
      mask = (mask | (1 << (bucket & 7))) ~ (mask >> 1)
    end
  end

  local doubleIt = lambda x: x * 2
  local combine = lambda(a, b) => a + b
  local scale = lambda(a, b) -> a * b

  local adjusted = combine(doubleIt(defaultWeight), scale(count, 1))
  if adjusted ~= 0 then
    total += adjusted
  end

  return {
    total = total,
    count = count,
    mask = mask,
    labels = labels,
  }
end

---@generic T
---@param items T[]
---@param mapper fun(item: T): string
---@return string[]
function M.mapToStrings(items, mapper)
  local out = {}
  for i = 1, #items do
    out[i] = mapper(items[i])
  end
  return out
end

---@overload fun(flag: integer): boolean
---@overload fun(flag: integer, bit: integer): boolean
---@param flag integer
---@param bit? integer
---@return boolean
function M.hasBit(flag, bit)
  local shift = bit or 0
  return (flag & (1 << shift)) ~= 0
end

return M

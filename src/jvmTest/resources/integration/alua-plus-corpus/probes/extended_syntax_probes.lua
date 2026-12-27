-- Extended ALua+ / Lua-dialect syntax probes.
-- Each snippet in this file is probed individually by AluaPlusLuaJavaCorpusTddTest
-- to audit parser & AST2Lua support vs real gaps.

-- PROBE:MOD_ASSIGN
local a = 10
a %= 3

-- PROBE:CONCAT_ASSIGN
local s = "hello"
s ..= " world"

-- PROBE:BIT_AND_ASSIGN
local m = 0xFF
m &= 0x0F

-- PROBE:BIT_OR_ASSIGN
local m2 = 0x01
m2 |= 0x02

-- PROBE:BIT_XOR_ASSIGN
local m3 = 0x0F
m3 ^= 0x03

-- PROBE:SHL_ASSIGN
local sh1 = 1
sh1 <<= 2

-- PROBE:SHR_ASSIGN
local sh2 = 16
sh2 >>= 1

-- PROBE:DEFER_STATEMENT
local function withDefer()
  local f = io.open("tmp.txt", "r")
  defer if f then f:close() end
  return f
end

-- PROBE:INCREMENT_DECREMENT
local idx = 0
idx++
idx--

-- PROBE:STANDALONE_ARROW_LAMBDA
local add = (x, y) => x + y

-- PROBE:ANDROLUA_CONST_ATTRIBUTE
local MAX_PRIORITY <const> = 5
return MAX_PRIORITY

-- PROBE:DOLLAR_LOCAL_EXPRESSION_REF
local $weight = 2
return $weight

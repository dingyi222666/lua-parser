---@class PacketHeader
---@field magic integer
---@field flags integer
---@field seq integer
---@field payload string

---@class BinaryBitopsModule
local M = {}

local MAGIC_TAG = 0x414C

---@param flags integer
---@param seq integer
---@param payload string
---@return string
function M.packFrame(flags, seq, payload)
  local cleanFlags = (flags & 0xFFFF) | 0x0001
  local maskedSeq = (seq << 1) ~ (seq >> 3)
  return string.pack(">HHI4s2", MAGIC_TAG, cleanFlags, maskedSeq & 0xFFFFFFFF, payload)
end

---@param frame string
---@return PacketHeader?
function M.unpackFrame(frame)
  local magic, flags, seq, payload = string.unpack(">HHI4s2", frame)
  if magic != MAGIC_TAG then
    return nil
  end
  return {
    magic = magic,
    flags = flags,
    seq = seq,
    payload = payload,
  }
end

---@param text string
---@return integer, string
function M.inspectUtf8Text(text)
  local count = 0
  local rebuilt = ""
  for _, cp in utf8.codes(text) do
    count += 1
    if cp == 0 then
      continue
    end
    rebuilt ..= utf8.char(cp)
  end
  return count, rebuilt
end

---@param seed integer
---@param samples integer[]
---@return integer, string
function M.accumulateAllCompoundOps(seed, samples)
  local acc = seed
  local mask = 0x00FF
  local trace = "init"
  local cleanupRan = false

  defer cleanupRan = true

  local clamp = lambda x: x > 100 and 100 or x
  local mix = lambda(a, b) => (a ~ b) & 0xFFFF

  for i = 1, #samples do
    local v = samples[i]
    if v < 0 then
      continue
    end

    when v > 50 acc += clamp(v) else acc += v
    acc -= 1
    acc *= 2
    acc /= 2
    acc //= 1
    acc %= 997

    mask &= 0xFFFF
    mask |= (v & 0x0F)
    mask ^= 0x0055
    mask <<= 1
    mask >>= 1

    switch (v & 3) do
      case 0 then
        trace ..= ":z"
      case 1, 2 then
        trace ..= ":m"
      default
        trace ..= ":h"
    end
  end

  local finalCode = mix(acc, mask)
  if finalCode != 0 and cleanupRan == false then
    trace ..= ":ok"
  end
  return finalCode, trace
end

return M

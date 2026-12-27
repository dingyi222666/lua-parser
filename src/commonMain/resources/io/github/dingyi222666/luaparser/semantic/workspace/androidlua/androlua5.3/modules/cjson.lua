-- Module model for AndroLua+ bundled cjson C library.

---@class cjson
---@field null any JSON null sentinel userdata.
---@field _NAME string Module name ("cjson").
---@field _VERSION string Module version string.
local cjson = {}

--- Encodes a Lua value into a JSON string.
---@param value any
---@return string
function cjson.encode(value) end

--- Decodes a JSON string into a Lua value.
---@param text string
---@return any
function cjson.decode(text) end

--- Creates a new independent cjson module instance with default configuration.
---@return cjson
function cjson.new() end

--- Configures sparse array conversion during encoding.
---@param convert? boolean
---@param ratio? integer
---@param safe? integer
---@return boolean, integer, integer
function cjson.encode_sparse_array(convert, ratio, safe) end

--- Gets or sets the maximum nesting depth allowed during encoding.
---@param depth? integer
---@return integer
function cjson.encode_max_depth(depth) end

--- Gets or sets the maximum nesting depth allowed during decoding.
---@param depth? integer
---@return integer
function cjson.decode_max_depth(depth) end

--- Gets or sets the number of significant digits used when encoding numbers.
---@param precision? integer
---@return integer
function cjson.encode_number_precision(precision) end

--- Gets or sets whether the internal encode buffer is reused between calls.
---@param keep? boolean
---@return boolean
function cjson.encode_keep_buffer(keep) end

--- Controls encoding of NaN/Infinity numbers.
---@param setting? boolean|"null"
---@return boolean|string
function cjson.encode_invalid_numbers(setting) end

--- Controls decoding of NaN/Infinity numbers.
---@param setting? boolean
---@return boolean
function cjson.decode_invalid_numbers(setting) end

return cjson

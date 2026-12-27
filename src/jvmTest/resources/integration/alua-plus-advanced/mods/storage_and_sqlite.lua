require "import"
import "android.content.ContentValues"
import "android.content.Context"
import "android.database.Cursor"
import "android.database.sqlite.SQLiteDatabase"
import "android.util.Base64"
import "java.io.BufferedReader"
import "java.io.File"
import "java.io.FileInputStream"
import "java.io.InputStreamReader"
import "java.security.MessageDigest"

local JavaString = luajava.bindClass("java.lang.String")

---@class StorageSqliteModule
local M = {}

---@param streamId string
---@param positionMs integer
---@param hdEnabled boolean
function M.savePlaybackPrefs(streamId, positionMs, hdEnabled)
  local prefs = activity.getSharedPreferences("player_overlay_prefs", Context.MODE_PRIVATE)
  prefs:edit()
    :putString("last_stream_id", streamId)
    :putInt("last_position_ms", positionMs)
    :putBoolean("hd_enabled", hdEnabled)
    :apply()
end

---@return string, integer, boolean
function M.loadPlaybackPrefs()
  local prefs = activity.getSharedPreferences("player_overlay_prefs", Context.MODE_PRIVATE)
  local streamId = prefs.getString("last_stream_id", "default")
  local pos = prefs.getInt("last_position_ms", 0)
  local hd = prefs.getBoolean("hd_enabled", true)
  return tostring(streamId), pos, hd
end

---@param dbPath string
---@param streamId string
---@param title string
---@param positionMs integer
---@return integer
function M.upsertBookmark(dbPath, streamId, title, positionMs)
  local db = SQLiteDatabase.openOrCreateDatabase(dbPath, nil)
  defer db.close()

  db.execSQL("CREATE TABLE IF NOT EXISTS bookmarks (id TEXT PRIMARY KEY, title TEXT, pos INTEGER)")

  local values = ContentValues()
  values.put("id", streamId)
  values.put("title", title)
  values.put("pos", positionMs)

  return db.replace("bookmarks", nil, values)
end

---@param dbPath string
---@return table[]
function M.listBookmarks(dbPath)
  local db = SQLiteDatabase.openOrCreateDatabase(dbPath, nil)
  defer db.close()

  local cursor = db.query("bookmarks", { "id", "title", "pos" }, nil, nil, nil, nil, "pos DESC")
  defer if cursor ~= nil then cursor.close() end

  local rows = {}
  if cursor ~= nil and cursor.moveToFirst() then
    repeat
      local idIdx = cursor.getColumnIndex("id")
      local titleIdx = cursor.getColumnIndex("title")
      local posIdx = cursor.getColumnIndex("pos")
      rows[#rows + 1] = {
        id = cursor.getString(idIdx),
        title = cursor.getString(titleIdx),
        pos = cursor.getInt(posIdx),
      }
    until not cursor.moveToNext()
  end
  return rows
end

---@param path string
---@return string
function M.readUtf8FileWithDefer(path)
  local file = File(path)
  if not file.exists() then
    return ""
  end

  local fis = FileInputStream(file)
  defer fis.close()
  local isr = InputStreamReader(fis, "UTF-8")
  defer isr.close()
  local reader = BufferedReader(isr)
  defer reader.close()

  local lines = {}
  local line = reader.readLine()
  while line ~= nil do
    lines[#lines + 1] = tostring(line)
    line = reader.readLine()
  end
  return table.concat(lines, "\n")
end

---@param text string
---@return string, string
function M.encodeAndHash(text)
  local rawBytes = JavaString(text).getBytes("UTF-8")
  local encoded = Base64.encodeToString(rawBytes, Base64.NO_WRAP)
  local decodedBytes = Base64.decode(encoded, Base64.DEFAULT)

  local digest = MessageDigest.getInstance("SHA-256")
  digest.update(decodedBytes)
  local hashBytes = digest.digest()
  local hashB64 = Base64.encodeToString(hashBytes, Base64.NO_WRAP)
  return tostring(encoded), tostring(hashB64)
end

return M

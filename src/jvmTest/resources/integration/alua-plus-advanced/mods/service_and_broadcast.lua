require "import"
import "android.app.NotificationManager"
import "android.app.PendingIntent"
import "android.content.ClipData"
import "android.content.ClipboardManager"
import "android.content.Context"
import "android.content.Intent"
import "android.content.IntentFilter"
import "android.net.ConnectivityManager"
import "android.os.Handler"
import "android.os.Looper"
import "com.androlua.LuaBroadcastReceiver"
import "java.lang.Runnable"

---@class ServiceBroadcastModule
local M = {}

---@param onConnectivityChanged fun(action: string)
---@return LuaBroadcastReceiver
function M.registerConnectivityWatcher(onConnectivityChanged)
  local filter = IntentFilter()
  filter.addAction(ConnectivityManager.CONNECTIVITY_ACTION)
  filter.addAction(Intent.ACTION_BATTERY_LOW)

  local receiver = LuaBroadcastReceiver(LuaBroadcastReceiver.OnReceiveListener {
    onReceive = function(context, intent)
      local action = intent.getAction()
      if action ~= nil then
        onConnectivityChanged(tostring(action))
      end
    end,
  })
  activity.registerReceiver(receiver, filter)
  return receiver
end

---@param label string
---@param text string
function M.copyToClipboard(label, text)
  local cm = activity.getSystemService(Context.CLIPBOARD_SERVICE)
  local clip = ClipData.newPlainText(label, text)
  if cm ~= nil then
    cm.setPrimaryClip(clip)
  end
end

---@return boolean
function M.isNetworkConnected()
  local cm = activity.getSystemService(Context.CONNECTIVITY_SERVICE)
  if cm == nil then
    return false
  end
  local info = cm.getActiveNetworkInfo()
  return info ~= nil and info.isConnected()
end

---@param requestCode integer
---@param streamId string
---@return PendingIntent
function M.createResumePendingIntent(requestCode, streamId)
  local intent = Intent(Intent.ACTION_VIEW)
  intent.putExtra("stream_id", streamId)
  intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
  return PendingIntent.getActivity(activity, requestCode, intent, PendingIntent.FLAG_IMMUTABLE)
end

---@param notificationId integer
function M.cancelPlaybackNotification(notificationId)
  local nm = activity.getSystemService(Context.NOTIFICATION_SERVICE)
  if nm ~= nil then
    nm.cancel(notificationId)
  end
end

---@param delayMs integer
---@param taskFn fun()
---@return Handler
function M.postDelayedOnMain(delayMs, taskFn)
  local mainHandler = Handler(Looper.getMainLooper())
  local taskRunnable = Runnable {
    run = function()
      taskFn()
    end,
  }
  mainHandler.postDelayed(taskRunnable, delayMs)
  return mainHandler
end

return M

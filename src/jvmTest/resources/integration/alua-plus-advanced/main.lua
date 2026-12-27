require "import"
import "android.app.*"
import "android.os.*"
import "android.view.*"
import "android.widget.*"

local canvasKit = require("mods.canvas_drawable")
local animatorKit = require("mods.animator_and_gestures")
local storageKit = require("mods.storage_and_sqlite")
local serviceKit = require("mods.service_and_broadcast")
local webKit = require("mods.webview_and_js_bridge")
local binaryKit = require("mods.binary_and_bitops")

activity.setTitle("StreamOverlayPro")
activity.setContentView(loadlayout("layout/player_overlay"))

local streamId, lastPos, hdEnabled = storageKit.loadPlaybackPrefs()
hdSwitch.setChecked(hdEnabled)
seekSlider.setProgress(lastPos)

local badgeDrawable = canvasKit.createOverlayBadgeDrawable("#FF1E88E5", "#FF1565C0", 10)
statusBadgeTv.setBackground(badgeDrawable)
local thumbBitmap = canvasKit.renderMaskedWaveformBitmap(96, "#FF26A69A")
playPauseBtn.setImageBitmap(thumbBitmap)

local signedUrl = webKit.buildSignedStreamUrl("https://stream.example.invalid/info", streamId, "tok_01")
webKit.configureOverlayWebView(infoWebView, signedUrl, function(percent)
  progressSpinner.visibility = percent < 100 and View.VISIBLE or View.GONE
end, function(url)
  timeLabelTv.text = "Ready: " .. url
end)

local controlVisible = true
animatorKit.attachTouchAndGestures(playerCanvasHost, function(vx, vy)
  local score, trace = binaryKit.accumulateAllCompoundOps(17, { math.floor(math.abs(vx)), math.floor(math.abs(vy)) })
  statusBadgeTv.text = trace .. "#" .. tostring(score)
end, function()
  controlVisible = not controlVisible
  animatorKit.animateControlBar(bottomControlBar, controlVisible)
end)

animatorKit.playEntranceAnimation(bottomControlBar, function()
  storageKit.savePlaybackPrefs(streamId, seekSlider.getProgress(), hdSwitch.isChecked())
end)

local receiver = serviceKit.registerConnectivityWatcher(function(action)
  local online = serviceKit.isNetworkConnected()
  timeLabelTv.text = action .. " (" .. tostring(online) .. ")"
end)

local packed = binaryKit.packFrame(0x02, 42, "hello")
local header = binaryKit.unpackFrame(packed)
if header ~= nil then
  local count, text = binaryKit.inspectUtf8Text(header.payload)
  serviceKit.copyToClipboard("frame", text .. ":" .. tostring(count))
end

local pendingIntent = serviceKit.createResumePendingIntent(101, streamId)
local handler = serviceKit.postDelayedOnMain(500, function()
  if pendingIntent ~= nil then
    serviceKit.cancelPlaybackNotification(101)
  end
end)

function onDestroy()
  if receiver ~= nil then
    activity.unregisterReceiver(receiver)
  end
  if handler ~= nil then
    handler.removeCallbacksAndMessages(nil)
  end
end

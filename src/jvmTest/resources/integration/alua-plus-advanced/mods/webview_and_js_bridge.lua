require "import"
import "android.content.Context"
import "android.net.Uri"
import "android.webkit.CookieManager"
import "android.webkit.WebChromeClient"
import "android.webkit.WebSettings"
import "android.webkit.WebView"
import "android.webkit.WebViewClient"
import "com.androlua.LuaWebView"
import "java.net.URLEncoder"

---@class WebViewBridgeModule
local M = {}

---@param baseUrl string
---@param streamId string
---@param token string
---@return string
function M.buildSignedStreamUrl(baseUrl, streamId, token)
  local encodedId = URLEncoder.encode(streamId, "UTF-8")
  local encodedToken = URLEncoder.encode(token, "UTF-8")
  local parsed = Uri.parse(baseUrl)
  local builder = parsed.buildUpon()
  builder.appendQueryParameter("stream", encodedId)
  builder.appendQueryParameter("sig", encodedToken)
  return tostring(builder.build().toString())
end

---@param webView WebView
---@param targetUrl string
---@param onProgress fun(percent: integer)
---@param onPageReady fun(url: string)
function M.configureOverlayWebView(webView, targetUrl, onProgress, onPageReady)
  local settings = webView.getSettings()
  settings.setJavaScriptEnabled(true)
  settings.setDomStorageEnabled(true)
  settings.setCacheMode(WebSettings.LOAD_DEFAULT)

  local cookies = CookieManager.getInstance()
  cookies.setAcceptCookie(true)
  cookies.setCookie(targetUrl, "overlay_mode=compact; Path=/")

  webView.setWebViewClient(luajava.override(WebViewClient, {
    onPageFinished = function(view, url)
      onPageReady(tostring(url))
    end,
  }))

  webView.setWebChromeClient(luajava.override(WebChromeClient, {
    onProgressChanged = function(view, newProgress)
      onProgress(newProgress)
    end,
  }))

  webView.loadUrl(targetUrl)
end

---@param initialUrl string
---@return LuaWebView
function M.createDetachedLuaWebView(initialUrl)
  local lwv = LuaWebView(activity)
  local settings = lwv.getSettings()
  settings.setJavaScriptEnabled(true)
  lwv.loadUrl(initialUrl)
  return lwv
end

---@return string
function M.readClipboardText()
  local clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE)
  if clipboard == nil then
    return ""
  end
  local clip = clipboard.getPrimaryClip()
  if clip == nil or clip.getItemCount() == 0 then
    return ""
  end
  local text = clip.getItemAt(0).getText()
  return text ~= nil and tostring(text) or ""
end

return M

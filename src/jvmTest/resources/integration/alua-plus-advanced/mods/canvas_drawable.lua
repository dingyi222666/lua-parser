require "import"
import "android.graphics.Bitmap"
import "android.graphics.Canvas"
import "android.graphics.Color"
import "android.graphics.LinearGradient"
import "android.graphics.Paint"
import "android.graphics.Path"
import "android.graphics.PorterDuff"
import "android.graphics.PorterDuffXfermode"
import "android.graphics.RectF"
import "android.graphics.Shader"
import "android.util.TypedValue"
import "com.androlua.LuaDrawable"

---@class CanvasDrawableModule
local M = {}

---@param dp number
---@return number
function M.dpToPx(dp)
  local metrics = activity.getResources().getDisplayMetrics()
  return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, metrics)
end

---@param startHex string
---@param endHex string
---@param cornerDp number
---@return LuaDrawable
function M.createOverlayBadgeDrawable(startHex, endHex, cornerDp)
  local startColor = Color.parseColor(startHex)
  local endColor = Color.parseColor(endHex)
  local radiusPx = M.dpToPx(cornerDp)

  local drawable = LuaDrawable(function(canvas, paint, selfDrawable)
    local bounds = selfDrawable.getBounds()
    local width = bounds.width()
    local height = bounds.height()
    if width <= 0 or height <= 0 then
      return
    end

    local rect = RectF(0, 0, width, height)
    local gradient = LinearGradient(
      0,
      0,
      width,
      height,
      startColor,
      endColor,
      Shader.TileMode.CLAMP
    )

    paint.setAntiAlias(true)
    paint.setStyle(Paint.Style.FILL)
    paint.setShader(gradient)
    canvas.drawRoundRect(rect, radiusPx, radiusPx, paint)

    local wave = Path()
    wave.moveTo(0, height * 0.72)
    wave.quadTo(width * 0.35, height * 0.50, width * 0.70, height * 0.75)
    wave.lineTo(width, height * 0.65)
    wave.lineTo(width, height)
    wave.lineTo(0, height)
    wave.close()

    local strokePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    strokePaint.setStyle(Paint.Style.STROKE)
    strokePaint.setStrokeWidth(M.dpToPx(1.5))
    strokePaint.setColor(Color.parseColor("#80FFFFFF"))
    canvas.drawPath(wave, strokePaint)
  end)

  return drawable
end

---@param sizePx integer
---@param accentHex string
---@return Bitmap
function M.renderMaskedWaveformBitmap(sizePx, accentHex)
  local bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
  local canvas = Canvas(bitmap)
  local fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
  fillPaint.setStyle(Paint.Style.FILL)
  fillPaint.setColor(Color.parseColor(accentHex))

  local frame = RectF(4, 4, sizePx - 4, sizePx - 4)
  canvas.drawOval(frame, fillPaint)

  local maskPaint = Paint(Paint.ANTI_ALIAS_FLAG)
  maskPaint.setXfermode(PorterDuffXfermode(PorterDuff.Mode.SRC_IN))
  maskPaint.setColor(Color.parseColor("#CC1E88E5"))

  local barPath = Path()
  barPath.moveTo(sizePx * 0.2, sizePx * 0.65)
  barPath.lineTo(sizePx * 0.4, sizePx * 0.35)
  barPath.lineTo(sizePx * 0.6, sizePx * 0.55)
  barPath.lineTo(sizePx * 0.8, sizePx * 0.25)
  canvas.drawPath(barPath, maskPaint)
  return bitmap
end

return M

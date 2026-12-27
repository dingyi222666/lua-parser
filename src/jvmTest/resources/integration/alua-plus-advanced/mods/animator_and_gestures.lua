require "import"
import "android.animation.AnimatorListenerAdapter"
import "android.animation.AnimatorSet"
import "android.animation.ObjectAnimator"
import "android.animation.ValueAnimator"
import "android.view.GestureDetector"
import "android.view.MotionEvent"
import "android.view.VelocityTracker"
import "android.view.View"
import "android.view.animation.AccelerateDecelerateInterpolator"

---@class AnimatorGesturesModule
local M = {}

---@param target View
---@param onFinished fun()
---@return AnimatorSet
function M.playEntranceAnimation(target, onFinished)
  local fadeIn = ObjectAnimator.ofFloat(target, "alpha", { 0.0, 1.0 })
  fadeIn.setDuration(260)

  local slideUp = ObjectAnimator.ofFloat(target, "translationY", { 48.0, 0.0 })
  slideUp.setDuration(260)

  local pulse = ValueAnimator.ofInt({ 0, 100 })
  pulse.setDuration(260)
  pulse.setInterpolator(AccelerateDecelerateInterpolator())

  local set = AnimatorSet()
  set.playTogether({ fadeIn, slideUp, pulse })
  set.setInterpolator(AccelerateDecelerateInterpolator())
  set.addListener(luajava.override(AnimatorListenerAdapter, {
    onAnimationEnd = function(anim)
      onFinished()
    end,
  }))
  set.start()
  return set
end

---@param view View
---@param visible boolean
function M.animateControlBar(view, visible)
  local targetAlpha = visible and 1.0 or 0.0
  local targetY = visible and 0.0 or 64.0
  view.animate():alpha(targetAlpha):translationY(targetY):setDuration(300):start()
end

---@param view View
function M.fadeInLiteral(view)
  view.animate():alpha(1.0):translationY(0.0):setDuration(300):start()
end

---@param hostView View
---@param onSwipe fun(vx: number, vy: number)
---@param onDoubleTap fun()
function M.attachTouchAndGestures(hostView, onSwipe, onDoubleTap)
  local tracker = VelocityTracker.obtain()
  local detector = GestureDetector(activity, luajava.override(GestureDetector.SimpleOnGestureListener, {
    onDoubleTap = function(ev)
      onDoubleTap()
      return true
    end,
  }))

  local downX = 0.0
  local downY = 0.0

  hostView.setOnTouchListener(View.OnTouchListener {
    onTouch = function(v, event)
      detector.onTouchEvent(event)
      local action = event.getActionMasked()
      if action == MotionEvent.ACTION_DOWN then
        tracker.clear()
        tracker.addMovement(event)
        downX = event.getX()
        downY = event.getY()
        return true
      elseif action == MotionEvent.ACTION_MOVE then
        tracker.addMovement(event)
        local dx = event.getX() - downX
        local dy = event.getY() - downY
        if math.abs(dx) > 12 or math.abs(dy) > 12 then
          v.setTranslationX(dx * 0.1)
        end
        return true
      elseif action == MotionEvent.ACTION_UP then
        tracker.addMovement(event)
        tracker.computeCurrentVelocity(1000)
        local vx = tracker.getXVelocity()
        local vy = tracker.getYVelocity()
        onSwipe(vx, vy)
        v.animate():translationX(0.0):setDuration(180):start()
        return true
      end
      return false
    end,
  })
end

return M

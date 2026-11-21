package com.tjz.padguard.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.ui.KidsLauncherActivity
import kotlin.math.abs

/**
 * LockTaskMode 专用内置边缘手势引擎（TYPE_ACCESSIBILITY_OVERLAY）：
 * - 左/右屏幕边缘 20dp 极窄透明感应条：向内滑触发 GLOBAL_ACTION_BACK，并弹出不抢焦点的半透明箭头反馈胶囊；
 * - 底部居中 20dp 感应条 + 极简 iPadOS 风格小白条：上滑直接把受控儿童桌面拉回前台；
 * - 仅在 GuardMode.LOCKED 且家长开启开关时挂载，切回小米原桌面时自动卸载以免与原生手势冲突。
 */
class EdgeGestureOverlayManager(private val service: AccessibilityService) {

    private enum class EdgeSide { LEFT, RIGHT, BOTTOM }

    private val wm: WindowManager = service.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density: Float get() = service.resources.displayMetrics.density

    private var attached = false
    private var leftStrip: View? = null
    private var rightStrip: View? = null
    private var bottomStrip: BottomHomeStripView? = null
    private var indicatorView: EdgeFeedbackIndicatorView? = null
    private var indicatorParams: WindowManager.LayoutParams? = null

    fun syncState() {
        mainHandler.post {
            val store = PolicyStore.get(service)
            val shouldAttach = store.guardMode == GuardMode.LOCKED && store.edgeGestureInLockedMode
            if (shouldAttach && !attached) {
                attachOverlays()
            } else if (!shouldAttach && attached) {
                detachOverlays()
            }
        }
    }

    fun onConfigurationChanged(@Suppress("UNUSED_PARAMETER") newConfig: Configuration) {
        mainHandler.post {
            if (attached) {
                detachOverlays()
                attachOverlays()
            }
        }
    }

    fun destroy() {
        mainHandler.post { detachOverlays() }
    }

    private fun attachOverlays() {
        if (attached) return
        val dm = service.resources.displayMetrics
        val sideStripWidth = dp(20)
        val sideStripHeight = (dm.heightPixels * 0.68f).toInt().coerceAtLeast(dp(240))
        val bottomStripWidth = (dm.widthPixels * 0.42f).toInt().coerceAtLeast(dp(220))
        val bottomStripHeight = dp(22)

        val left = createEdgeTouchStrip(EdgeSide.LEFT)
        val right = createEdgeTouchStrip(EdgeSide.RIGHT)
        val bottom = BottomHomeStripView(service).also { bindTouchHandler(it, EdgeSide.BOTTOM) }
        val indicator = EdgeFeedbackIndicatorView(service).apply { visibility = View.GONE }

        val indParams = WindowManager.LayoutParams(
            dp(54),
            dp(96),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.START or Gravity.TOP
            x = 0
            y = dm.heightPixels / 2 - dp(48)
        }

        val ok = runCatching {
            wm.addView(left, buildStripParams(sideStripWidth, sideStripHeight, Gravity.START or Gravity.CENTER_VERTICAL))
            wm.addView(right, buildStripParams(sideStripWidth, sideStripHeight, Gravity.END or Gravity.CENTER_VERTICAL))
            wm.addView(bottom, buildStripParams(bottomStripWidth, bottomStripHeight, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            wm.addView(indicator, indParams)
            true
        }.getOrDefault(false)

        if (ok) {
            leftStrip = left
            rightStrip = right
            bottomStrip = bottom
            indicatorView = indicator
            indicatorParams = indParams
            attached = true
        } else {
            runCatching { wm.removeViewImmediate(left) }
            runCatching { wm.removeViewImmediate(right) }
            runCatching { wm.removeViewImmediate(bottom) }
            runCatching { wm.removeViewImmediate(indicator) }
        }
    }

    private fun detachOverlays() {
        leftStrip?.let { runCatching { wm.removeViewImmediate(it) } }
        rightStrip?.let { runCatching { wm.removeViewImmediate(it) } }
        bottomStrip?.let { runCatching { wm.removeViewImmediate(it) } }
        indicatorView?.let { runCatching { wm.removeViewImmediate(it) } }
        leftStrip = null
        rightStrip = null
        bottomStrip = null
        indicatorView = null
        indicatorParams = null
        attached = false
    }

    private fun buildStripParams(width: Int, height: Int, gravityVal: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = gravityVal
        }
    }

    private fun createEdgeTouchStrip(side: EdgeSide): View {
        return View(service).apply {
            setBackgroundColor(Color.TRANSPARENT)
            bindTouchHandler(this, side)
        }
    }

    private fun bindTouchHandler(view: View, side: EdgeSide) {
        val backThresholdPx = dp(42).toFloat()
        val homeThresholdPx = dp(44).toFloat()

        var downX = 0f
        var downY = 0f
        var triggeredHaptic = false
        var armed = false

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    triggeredHaptic = false
                    armed = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    when (side) {
                        EdgeSide.LEFT -> {
                            val progress = (dx / backThresholdPx).coerceIn(0f, 1.25f)
                            val valid = dx >= backThresholdPx && abs(dx) > abs(dy) * 1.15f
                            if (dx > dp(10) && abs(dx) > abs(dy)) {
                                showSideIndicator(isLeft = true, rawY = event.rawY, progress = progress, ready = valid)
                            } else {
                                hideSideIndicator()
                            }
                            if (valid && !triggeredHaptic) {
                                triggeredHaptic = true
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            }
                            armed = valid
                        }

                        EdgeSide.RIGHT -> {
                            val progress = (-dx / backThresholdPx).coerceIn(0f, 1.25f)
                            val valid = -dx >= backThresholdPx && abs(dx) > abs(dy) * 1.15f
                            if (-dx > dp(10) && abs(dx) > abs(dy)) {
                                showSideIndicator(isLeft = false, rawY = event.rawY, progress = progress, ready = valid)
                            } else {
                                hideSideIndicator()
                            }
                            if (valid && !triggeredHaptic) {
                                triggeredHaptic = true
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            }
                            armed = valid
                        }

                        EdgeSide.BOTTOM -> {
                            val lift = (-dy).coerceIn(0f, homeThresholdPx * 1.4f)
                            val valid = -dy >= homeThresholdPx && abs(dy) > abs(dx) * 1.15f
                            bottomStrip?.setLiftProgress((lift / homeThresholdPx).coerceIn(0f, 1f), valid)
                            if (valid && !triggeredHaptic) {
                                triggeredHaptic = true
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            }
                            armed = valid
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    hideSideIndicator()
                    bottomStrip?.setLiftProgress(0f, false)
                    if (armed) {
                        when (side) {
                            EdgeSide.LEFT, EdgeSide.RIGHT -> {
                                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            }
                            EdgeSide.BOTTOM -> {
                                navigateToKidsHome()
                            }
                        }
                    }
                    armed = false
                    triggeredHaptic = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    hideSideIndicator()
                    bottomStrip?.setLiftProgress(0f, false)
                    armed = false
                    triggeredHaptic = false
                    true
                }

                else -> false
            }
        }
    }

    private fun navigateToKidsHome() {
        val homeIntent = Intent(service, KidsLauncherActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        val launched = runCatching {
            service.startActivity(homeIntent)
            true
        }.getOrDefault(false)
        if (!launched) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }
    }

    private fun showSideIndicator(isLeft: Boolean, rawY: Float, progress: Float, ready: Boolean) {
        val ind = indicatorView ?: return
        val params = indicatorParams ?: return
        val dm = service.resources.displayMetrics
        params.gravity = (if (isLeft) Gravity.START else Gravity.END) or Gravity.TOP
        params.x = 0
        params.y = (rawY.toInt() - params.height / 2).coerceIn(dp(36), dm.heightPixels - params.height - dp(36))
        ind.updateState(isLeft = isLeft, progress = progress, ready = ready)
        if (ind.visibility != View.VISIBLE) {
            ind.visibility = View.VISIBLE
        }
        runCatching { wm.updateViewLayout(ind, params) }
    }

    private fun hideSideIndicator() {
        indicatorView?.let { ind ->
            if (ind.visibility != View.GONE) {
                ind.visibility = View.GONE
            }
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    /**
     * 底部极简 iPadOS 风格 Home Indicator 小白条（上滑时微微抬起高亮）。
     */
    private class BottomHomeStripView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
            color = Color.argb(72, 255, 255, 255)
        }
        private val rect = RectF()
        private var liftProgress = 0f
        private var ready = false

        fun setLiftProgress(progress: Float, isReady: Boolean) {
            if (liftProgress != progress || ready != isReady) {
                liftProgress = progress
                ready = isReady
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // 平时完全隐形，仅在手指从底部上滑时浮现极简视觉反馈，避免与系统手势条重叠发黑
            if (liftProgress <= 0.02f) return
            val barW = 118f * density
            val barH = 4f * density
            val cx = width / 2f
            val baseBottom = height - 6f * density - liftProgress * 7f * density
            rect.set(cx - barW / 2f, baseBottom - barH, cx + barW / 2f, baseBottom)
            val alpha = if (ready) 225 else (liftProgress * 180f).toInt().coerceIn(30, 180)
            fillPaint.color = if (ready) {
                Color.argb(alpha, 0, 122, 255) // Apple Blue ready cue
            } else {
                Color.argb(alpha, 28, 28, 30)
            }
            val r = barH / 2f
            canvas.drawRoundRect(rect, r, r, fillPaint)
            canvas.drawRoundRect(rect, r, r, strokePaint)
        }
    }

    /**
     * 左右边缘侧滑返回指示胶囊（不拦截点击，仅视觉反馈）。
     */
    private class EdgeFeedbackIndicatorView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 2.6f * density
            color = Color.WHITE
        }
        private val bubblePath = Path()
        private val arrowPath = Path()

        private var isLeft = true
        private var progress = 0f
        private var ready = false

        fun updateState(isLeft: Boolean, progress: Float, ready: Boolean) {
            this.isLeft = isLeft
            this.progress = progress
            this.ready = ready
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val clamped = progress.coerceIn(0.15f, 1.15f)
            val w = width.toFloat()
            val h = height.toFloat()
            val cy = h / 2f
            val bulge = (w * 0.72f) * (clamped / 1.15f)

            bgPaint.color = if (ready) {
                Color.argb(220, 0, 122, 255)
            } else {
                Color.argb(175, 28, 28, 30)
            }

            bubblePath.reset()
            if (isLeft) {
                bubblePath.moveTo(0f, 0f)
                bubblePath.cubicTo(0f, h * 0.25f, bulge, h * 0.30f, bulge, cy)
                bubblePath.cubicTo(bulge, h * 0.70f, 0f, h * 0.75f, 0f, h)
                bubblePath.close()
            } else {
                bubblePath.moveTo(w, 0f)
                bubblePath.cubicTo(w, h * 0.25f, w - bulge, h * 0.30f, w - bulge, cy)
                bubblePath.cubicTo(w - bulge, h * 0.70f, w, h * 0.75f, w, h)
                bubblePath.close()
            }
            canvas.drawPath(bubblePath, bgPaint)

            val arrowSize = 6.5f * density
            val arrowCx = if (isLeft) bulge * 0.48f else w - bulge * 0.48f
            arrowPath.reset()
            if (isLeft) {
                arrowPath.moveTo(arrowCx + arrowSize * 0.45f, cy - arrowSize)
                arrowPath.lineTo(arrowCx - arrowSize * 0.45f, cy)
                arrowPath.lineTo(arrowCx + arrowSize * 0.45f, cy + arrowSize)
            } else {
                arrowPath.moveTo(arrowCx - arrowSize * 0.45f, cy - arrowSize)
                arrowPath.lineTo(arrowCx + arrowSize * 0.45f, cy)
                arrowPath.lineTo(arrowCx - arrowSize * 0.45f, cy + arrowSize)
            }
            canvas.drawPath(arrowPath, arrowPaint)
        }
    }
}

/*
 * MicYou — Turns your Android device into a high-quality PC microphone.
 * Copyright (C) 2026 LanRhyme <https://github.com/MicYou-Dev/MicYou>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version, with the MicYou Plugin Exception.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */

package com.lanrhyme.micyou.ui.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import com.lanrhyme.micyou.R
import com.lanrhyme.micyou.audio.AudioEngine
import com.lanrhyme.micyou.network.KEY_EVENT_BACKSPACE
import com.lanrhyme.micyou.network.KEY_EVENT_ENTER
import com.lanrhyme.micyou.util.ContextHelper
import com.lanrhyme.micyou.util.Logger
import com.lanrhyme.micyou.viewmodel.StreamState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Draggable two-button overlay pill for sending Backspace and Enter keystrokes
 * to the connected desktop PC while another app is in the foreground.
 */
object FloatingKeyOverlay {

    private const val PREFS_NAME = "android_mic_prefs"
    private const val KEY_ENABLED = "floating_key_overlay"
    private const val KEY_X = "floating_key_x"
    private const val KEY_Y = "floating_key_y"

    private const val PILL_WIDTH_DP = 112
    private const val PILL_HEIGHT_DP = 48
    private const val EDGE_MARGIN_DP = 8
    private const val DISPLAY_CHANGE_SETTLE_MS = 120L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var appVisible = false
    private var anchorView: FloatingKeyView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var windowManager: WindowManager? = null
    private var stateJob: Job? = null

    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var lastWidthPx = 0
    private var lastHeightPx = 0

    private val remapRunnable = Runnable { remapForDisplayChange() }

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun onAppVisibilityChanged(context: Context, visible: Boolean) {
        appVisible = visible
        Logger.i("FloatingKeyOverlay", "App visible=$visible")
        sync(context)
    }

    /** Re-evaluates every condition and shows or hides the overlay pill. */
    fun sync(context: Context? = ContextHelper.getContext()) {
        val ctx = context?.applicationContext ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            syncInternal(ctx)
        } else {
            mainHandler.post { syncInternal(ctx) }
        }
    }

    /** Removes the overlay unconditionally (streaming stopped, app swiped away). */
    fun dismiss() {
        mainHandler.post { hide() }
    }

    fun isShowing(): Boolean = anchorView != null

    private fun syncInternal(context: Context) {
        val shouldShow = !appVisible &&
            AudioEngine.isStreaming() &&
            isEnabled(context) &&
            FloatingMuteOverlay.canDrawOverlays(context)
        Logger.d(
            "FloatingKeyOverlay",
            "sync: show=$shouldShow streaming=${AudioEngine.isStreaming()} appVisible=$appVisible"
        )
        if (shouldShow) show(context) else hide()
    }

    private fun show(context: Context) {
        if (anchorView != null) return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val width = dp(context, PILL_WIDTH_DP)
        val height = dp(context, PILL_HEIGHT_DP)
        val margin = dp(context, EDGE_MARGIN_DP)
        val metrics = context.resources.displayMetrics
        val maxX = (metrics.widthPixels - width - margin).coerceAtLeast(margin)
        val maxY = (metrics.heightPixels - height).coerceAtLeast(0)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedX = prefs.getInt(KEY_X, maxX)
        val savedY = prefs.getInt(KEY_Y, (metrics.heightPixels * 2) / 3 - height / 2)
        val x = savedX.coerceIn(0, maxX)
        val y = savedY.coerceIn(0, maxY)

        val params = WindowManager.LayoutParams(
            width,
            height,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }

        val view = FloatingKeyView(context).apply {
            contentDescription = context.getString(R.string.floatingKeyOverlayContentDescription)
            onKeyTap = { key ->
                val sent = AudioEngine.sendKeyEventFromExternal(key)
                Logger.i("FloatingKeyOverlay", "Key tap key=$key sent=$sent")
                if (!sent && !AudioEngine.isStreaming()) {
                    hide()
                }
            }
            onDrag = { dx, dy -> moveBy(dx, dy) }
            onDragFinished = { persistPosition() }
        }

        try {
            wm.addView(view, params)
        } catch (e: Exception) {
            Logger.e("FloatingKeyOverlay", "Failed to add overlay window", e)
            return
        }

        windowManager = wm
        layoutParams = params
        anchorView = view
        lastWidthPx = metrics.widthPixels
        lastHeightPx = metrics.heightPixels
        Logger.i("FloatingKeyOverlay", "Overlay shown at x=$x y=$y")
        observeSession()
        registerDisplayListener(context)
    }

    @Suppress("DEPRECATION")
    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun observeSession() {
        stateJob?.cancel()
        stateJob = scope.launch {
            val streamFlow = AudioEngine.observeStreamState()
            if (streamFlow == null) {
                hide()
                return@launch
            }
            streamFlow.collect { state ->
                if (state != StreamState.Streaming && state != StreamState.Connecting) {
                    mainHandler.post { hide() }
                }
            }
        }
    }

    private fun registerDisplayListener(context: Context) {
        unregisterDisplayListener()
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                mainHandler.removeCallbacks(remapRunnable)
                mainHandler.postDelayed(remapRunnable, DISPLAY_CHANGE_SETTLE_MS)
            }
        }
        dm.registerDisplayListener(listener, mainHandler)
        displayManager = dm
        displayListener = listener
    }

    private fun unregisterDisplayListener() {
        displayListener?.let { listener ->
            try {
                displayManager?.unregisterDisplayListener(listener)
            } catch (_: Exception) {
                // Display service may already be gone while shutting down.
            }
        }
        displayListener = null
        displayManager = null
    }

    private fun remapForDisplayChange() {
        val view = anchorView ?: return
        val params = layoutParams ?: return
        val metrics = view.context.resources.displayMetrics
        val newWidth = metrics.widthPixels
        val newHeight = metrics.heightPixels
        if (newWidth == lastWidthPx && newHeight == lastHeightPx) return
        val oldWidth = lastWidthPx.takeIf { it > 0 } ?: newWidth
        val oldHeight = lastHeightPx.takeIf { it > 0 } ?: newHeight
        val width = view.width.takeIf { it > 0 } ?: dp(view.context, PILL_WIDTH_DP)
        val height = view.height.takeIf { it > 0 } ?: dp(view.context, PILL_HEIGHT_DP)
        val maxX = (newWidth - width).coerceAtLeast(0)
        val maxY = (newHeight - height).coerceAtLeast(0)

        params.x = ((params.x.toFloat() / oldWidth) * newWidth).roundToInt().coerceIn(0, maxX)
        params.y = ((params.y.toFloat() / oldHeight) * newHeight).roundToInt().coerceIn(0, maxY)
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (e: Exception) {
            Logger.w("FloatingKeyOverlay", "Failed to remap overlay: ${e.message}")
        }
        lastWidthPx = newWidth
        lastHeightPx = newHeight
        persistPosition()
    }

    private fun moveBy(dx: Float, dy: Float) {
        val view = anchorView ?: return
        val params = layoutParams ?: return
        val metrics = view.context.resources.displayMetrics
        val width = view.width.takeIf { it > 0 } ?: dp(view.context, PILL_WIDTH_DP)
        val height = view.height.takeIf { it > 0 } ?: dp(view.context, PILL_HEIGHT_DP)
        val maxX = (metrics.widthPixels - width).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - height).coerceAtLeast(0)
        params.x = (params.x + dx.roundToInt()).coerceIn(0, maxX)
        params.y = (params.y + dy.roundToInt()).coerceIn(0, maxY)
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (e: Exception) {
            Logger.w("FloatingKeyOverlay", "Failed to move overlay: ${e.message}")
        }
    }

    private fun persistPosition() {
        val params = layoutParams ?: return
        val context = anchorView?.context ?: ContextHelper.getContext() ?: return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_X, params.x)
            .putInt(KEY_Y, params.y)
            .apply()
    }

    private fun hide() {
        unregisterDisplayListener()
        mainHandler.removeCallbacks(remapRunnable)
        stateJob?.cancel()
        stateJob = null
        val view = anchorView ?: return
        persistPosition()
        try {
            windowManager?.removeView(view)
        } catch (e: Exception) {
            Logger.w("FloatingKeyOverlay", "Failed to remove overlay: ${e.message}")
        }
        Logger.i("FloatingKeyOverlay", "Overlay hidden")
        anchorView = null
        layoutParams = null
        windowManager = null
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()
}

/**
 * Compact horizontal capsule with two touch targets:
 * left = Backspace (⌫), right = Enter (↵).
 */
@SuppressLint("ViewConstructor")
internal class FloatingKeyView(context: Context) : View(context) {

    var onKeyTap: ((key: String) -> Unit)? = null
    var onDrag: ((dx: Float, dy: Float) -> Unit)? = null
    var onDragFinished: (() -> Unit)? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_BG
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_HIGHLIGHT
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = COLOR_BORDER
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = COLOR_DIVIDER
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val pillRect = RectF()
    private val clipPath = Path()
    private val iconPath = Path()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var lastRawX = 0f
    private var lastRawY = 0f
    private var dragging = false
    private var repeatingBackspace = false
    /** -1 = none, 0 = backspace (left), 1 = enter (right). */
    private var pressedSide = -1

    private val fadeRunnable = Runnable { applyRestAlpha() }
    private val backspaceRepeatRunnable: Runnable = object : Runnable {
        override fun run() {
            if (dragging || pressedSide != 0) return
            repeatingBackspace = true
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onKeyTap?.invoke(KEY_EVENT_BACKSPACE)
            postDelayed(this, BACKSPACE_REPEAT_INTERVAL_MS)
        }
    }

    init {
        isClickable = true
        isHapticFeedbackEnabled = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        alpha = REST_ALPHA
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(backspaceRepeatRunnable)
        repeatingBackspace = false
        removeCallbacks(fadeRunnable)
        animate().cancel()
        super.onDetachedFromWindow()
    }

    private fun undim() {
        removeCallbacks(fadeRunnable)
        animate().cancel()
        alpha = 1f
    }

    private fun scheduleRestFade(delayMs: Long) {
        removeCallbacks(fadeRunnable)
        postDelayed(fadeRunnable, delayMs)
    }

    private fun applyRestAlpha() {
        if (dragging || pressedSide != -1) return
        animate().cancel()
        animate()
            .alpha(REST_ALPHA)
            .setDuration(FADE_DURATION_MS)
            .start()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastRawX = event.rawX
                lastRawY = event.rawY
                dragging = false
                repeatingBackspace = false
                removeCallbacks(backspaceRepeatRunnable)
                pressedSide = if (event.x < width / 2f) 0 else 1
                if (pressedSide == 0) {
                    postDelayed(backspaceRepeatRunnable, BACKSPACE_REPEAT_INITIAL_DELAY_MS)
                }
                undim()
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - lastRawX
                val dy = event.rawY - lastRawY
                if (!dragging && !repeatingBackspace && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    dragging = true
                    removeCallbacks(backspaceRepeatRunnable)
                    pressedSide = -1
                    invalidate()
                }
                if (dragging) {
                    onDrag?.invoke(dx, dy)
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(backspaceRepeatRunnable)
                val wasDragging = dragging
                val wasRepeating = repeatingBackspace
                val side = pressedSide
                dragging = false
                repeatingBackspace = false
                pressedSide = -1
                invalidate()
                if (wasDragging) {
                    onDragFinished?.invoke()
                    scheduleRestFade(300L)
                } else if (wasRepeating) {
                    scheduleRestFade(900L)
                } else {
                    performClick()
                    if (side == 0 || side == 1) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        val key = if (side == 0) KEY_EVENT_BACKSPACE else KEY_EVENT_ENTER
                        onKeyTap?.invoke(key)
                    }
                    scheduleRestFade(900L)
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(backspaceRepeatRunnable)
                dragging = false
                repeatingBackspace = false
                pressedSide = -1
                invalidate()
                scheduleRestFade(300L)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val stroke = (h * 0.03f).coerceAtLeast(1f)
        val inset = stroke
        pillRect.set(inset, inset, w - inset, h - inset)
        val radius = pillRect.height() / 2f

        clipPath.reset()
        clipPath.addRoundRect(pillRect, radius, radius, Path.Direction.CW)

        canvas.drawRoundRect(pillRect, radius, radius, bgPaint)

        if (pressedSide == 0 || pressedSide == 1) {
            val saveCount = canvas.save()
            canvas.clipPath(clipPath)
            if (pressedSide == 0) {
                canvas.drawRect(0f, 0f, w / 2f, h, highlightPaint)
            } else {
                canvas.drawRect(w / 2f, 0f, w, h, highlightPaint)
            }
            canvas.restoreToCount(saveCount)
        }

        borderPaint.strokeWidth = stroke
        canvas.drawRoundRect(pillRect, radius, radius, borderPaint)

        dividerPaint.strokeWidth = stroke
        canvas.drawLine(w / 2f, h * 0.24f, w / 2f, h * 0.76f, dividerPaint)

        iconPaint.strokeWidth = (h * 0.055f).coerceAtLeast(2f)
        drawBackspaceIcon(canvas, w * 0.26f, h / 2f, h * 0.22f)
        drawEnterIcon(canvas, w * 0.74f, h / 2f, h * 0.20f)
    }

    private fun drawBackspaceIcon(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val left = cx - r * 1.15f
        val right = cx + r * 1.05f
        val tip = left - r * 0.45f
        iconPath.reset()
        iconPath.moveTo(tip, cy)
        iconPath.lineTo(left + r * 0.15f, cy - r * 0.75f)
        iconPath.lineTo(right, cy - r * 0.75f)
        iconPath.lineTo(right, cy + r * 0.75f)
        iconPath.lineTo(left + r * 0.15f, cy + r * 0.75f)
        iconPath.close()
        canvas.drawPath(iconPath, iconPaint)

        val xCenter = (left + right) / 2f + r * 0.1f
        val xHalf = r * 0.30f
        canvas.drawLine(xCenter - xHalf, cy - xHalf, xCenter + xHalf, cy + xHalf, iconPaint)
        canvas.drawLine(xCenter + xHalf, cy - xHalf, xCenter - xHalf, cy + xHalf, iconPaint)
    }

    private fun drawEnterIcon(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val right = cx + r * 0.85f
        val left = cx - r * 0.85f
        val top = cy - r * 0.65f
        val bottom = cy + r * 0.45f
        iconPath.reset()
        iconPath.moveTo(right, top)
        iconPath.lineTo(right, bottom)
        iconPath.lineTo(left, bottom)
        canvas.drawPath(iconPath, iconPaint)

        val head = r * 0.45f
        canvas.drawLine(left + head, bottom - head, left, bottom, iconPaint)
        canvas.drawLine(left + head, bottom + head, left, bottom, iconPaint)
    }

    companion object {
        private const val COLOR_BG = 0xCC1E242E.toInt()
        private const val COLOR_HIGHLIGHT = 0x55FFFFFF
        private const val COLOR_BORDER = 0x33FFFFFF
        private const val COLOR_DIVIDER = 0x33FFFFFF
        private const val REST_ALPHA = 0.72f
        private const val FADE_DURATION_MS = 180L
        private const val BACKSPACE_REPEAT_INITIAL_DELAY_MS = 400L
        private const val BACKSPACE_REPEAT_INTERVAL_MS = 65L
    }
}

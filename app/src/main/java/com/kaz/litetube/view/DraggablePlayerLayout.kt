package com.kaz.litetube.view

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

class DraggablePlayerLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var canDragDown: (() -> Boolean)? = null
    var videoZoneBottomProvider: (() -> Float)? = null
    var onVideoZoneTouchDown: (() -> Unit)? = null
    var onDragOffset: ((deltaY: Float) -> Unit)? = null
    var onDragFinished: ((shouldCollapse: Boolean) -> Unit)? = null

    private var touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop

    private var downRawX = 0f
    private var downRawY = 0f
    private var dragStartRawY = 0f
    private var touchStartedInVideoZone = false
    private var gestureLockedOtherAxis = false
    private var isDraggingDown = false
    private var velocityTracker: VelocityTracker? = null

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    }

    override fun onDetachedFromWindow() {
        resetTouchState()
        super.onDetachedFromWindow()
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (touchStartedInVideoZone && !gestureLockedOtherAxis) return
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (canDragDown?.invoke() != true) {
            resetTouchState()
            return false
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                dragStartRawY = ev.rawY
                isDraggingDown = false
                gestureLockedOtherAxis = false

                val zoneBottom = videoZoneBottomProvider?.invoke() ?: (width * 9f / 16f)
                touchStartedInVideoZone = ev.y >= 0f && ev.y <= zoneBottom

                recycleVelocityTracker()
                if (touchStartedInVideoZone) {
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                    onVideoZoneTouchDown?.invoke()
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (!touchStartedInVideoZone || gestureLockedOtherAxis) return false
                velocityTracker?.addMovement(ev)

                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY

                if ((abs(dx) > touchSlop && abs(dx) >= abs(dy)) || dy < -touchSlop) {
                    gestureLockedOtherAxis = true
                    recycleVelocityTracker()
                    return false
                }

                if (dy > touchSlop && dy > abs(dx) * 1.25f) {
                    isDraggingDown = true
                    dragStartRawY = ev.rawY
                    return true
                }
                return false
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                resetTouchState()
                return false
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!isDraggingDown) return super.onTouchEvent(ev)

        velocityTracker?.addMovement(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val deltaY = (ev.rawY - dragStartRawY).coerceAtLeast(0f)
                onDragOffset?.invoke(deltaY)
                return true
            }

            MotionEvent.ACTION_UP -> {
                val totalDragY = (ev.rawY - dragStartRawY).coerceAtLeast(0f)
                val vt = velocityTracker
                vt?.computeCurrentVelocity(1000)
                val yVelocity = vt?.yVelocity ?: 0f

                val currentDensity = resources.displayMetrics.density
                val collapseDistanceThreshold = 72f * currentDensity
                val flingVelocityThreshold = 650f * currentDensity
                val minFlingDrag = 20f * currentDensity

                val shouldCollapse = totalDragY > collapseDistanceThreshold ||
                    (totalDragY > minFlingDrag && yVelocity > flingVelocityThreshold)

                resetTouchState()
                onDragFinished?.invoke(shouldCollapse)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                resetTouchState()
                onDragFinished?.invoke(false)
                return true
            }
        }
        return true
    }

    private fun resetTouchState() {
        touchStartedInVideoZone = false
        gestureLockedOtherAxis = false
        isDraggingDown = false
        recycleVelocityTracker()
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}

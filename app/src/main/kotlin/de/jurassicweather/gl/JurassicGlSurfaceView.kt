package de.jurassicweather.gl

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.view.MotionEvent
import android.view.ScaleGestureDetector

class JurassicGlSurfaceView(
    context: Context,
    val sceneRenderer: JurassicSceneRenderer
) : GLSurfaceView(context) {

    private val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
    private var prevX = 0f
    private var prevY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                sceneRenderer.cancelPresetAnimation()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor.coerceIn(0.85f, 1.18f)
                sceneRenderer.setImmediateDistance(
                    (sceneRenderer.cameraDistanceKm / factor).coerceIn(75f, 520f)
                )
                return true
            }
        }
    )

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        preserveEGLContextOnPause = true
        setRenderer(sceneRenderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                sceneRenderer.cancelPresetAnimation()
                activePointerId = event.getPointerId(0)
                prevX = event.getX(0)
                prevY = event.getY(0)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Reset anchor cleanly when a second finger touches down so no camera jump occurs!
                val idx = event.actionIndex
                activePointerId = event.getPointerId(idx)
                prevX = event.getX(idx)
                prevY = event.getY(idx)
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIndex = event.actionIndex
                val pointerId = event.getPointerId(pointerIndex)
                if (pointerId == activePointerId) {
                    val newIdx = if (pointerIndex == 0) 1 else 0
                    if (newIdx < event.pointerCount) {
                        activePointerId = event.getPointerId(newIdx)
                        prevX = event.getX(newIdx)
                        prevY = event.getY(newIdx)
                    } else {
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                    }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                // Pure 1-finger dp-normalized orbit/pitch; never fight 2-finger pinch-zoom!
                if (!scaleDetector.isInProgress && event.pointerCount == 1) {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val x = event.getX(idx)
                        val y = event.getY(idx)
                        val dxDp = (x - prevX) / density
                        val dyDp = (y - prevY) / density
                        // Ignore impossible multi-touch transition spikes
                        if (kotlin.math.abs(dxDp) < 80f && kotlin.math.abs(dyDp) < 80f) {
                            sceneRenderer.orbitByDp(dxDp, dyDp)
                        }
                        prevX = x
                        prevY = y
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
            }
        }
        return true
    }
}

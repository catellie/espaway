package se.petersson.hasper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.AttributeSet
import android.util.Log
import androidx.core.graphics.createBitmap
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.HapticFeedbackConstants
import android.view.SurfaceView
import kotlin.math.abs

class LvglSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    companion object {
        private const val TAG = "ESPAway-Surface"
        init {
            System.loadLibrary("hasper")
        }
    }

    var onAction: ((type: String, entityId: String, domain: String, service: String, data: String) -> Unit)? = null

    private var lvglWidth = 480
    private var lvglHeight = 480
    private var bitmap: Bitmap? = null
    private var renderThread: RenderThread? = null
    private var initialized = false
    private var swipeHandled = false

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        private val SWIPE_VELOCITY_THRESHOLD = 400

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (e1 == null) return false
            // Don't swipe if LVGL is handling a slider/arc/roller/dropdown interaction
            if (NativeBridge.isInteractiveWidgetPressed()) return false
            val dx = e2.x - e1.x
            val dy = e2.y - e1.y
            val minDistance = width * 0.25f
            if (abs(dx) > abs(dy) * 2 && abs(dx) > minDistance && abs(velocityX) > SWIPE_VELOCITY_THRESHOLD) {
                if (dx < 0) {
                    NativeBridge.navigateNext()
                } else {
                    NativeBridge.navigatePrev()
                }
                swipeHandled = true
                return true
            }
            return false
        }
    })

    init {
        holder.addCallback(this)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = MeasureSpec.getSize(widthMeasureSpec)
        val availH = MeasureSpec.getSize(heightMeasureSpec)
        val aspect = lvglWidth.toFloat() / lvglHeight.toFloat()

        // Fit LVGL canvas into available space preserving aspect ratio
        val w: Int
        val h: Int
        if (availW.toFloat() / availH.toFloat() > aspect) {
            // Available space is wider than content → height-limited
            h = availH
            w = (availH * aspect).toInt()
        } else {
            // Available space is taller than content → width-limited
            w = availW
            h = (availW / aspect).toInt()
        }
        setMeasuredDimension(w, h)
    }

    fun initialize(width: Int, height: Int) {
        lvglWidth = width
        lvglHeight = height
        bitmap = createBitmap(width, height)
        NativeBridge.init(width, height)
        initialized = true
    }

    fun resetAndReload(loadLayout: () -> Unit) {
        stopRenderThread()
        NativeBridge.resetLayout()
        loadLayout()
        startRenderThread()
    }

    fun reinitializeAndReload(width: Int, height: Int, loadLayout: () -> Unit) {
        stopRenderThread()
        NativeBridge.destroy()
        lvglWidth = width
        lvglHeight = height
        bitmap = createBitmap(width, height)
        NativeBridge.init(width, height)
        loadLayout()
        startRenderThread()
    }

    fun onResume() {
        if (initialized) {
            startRenderThread()
        }
    }

    fun onPause() {
        stopRenderThread()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (initialized) {
            startRenderThread()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopRenderThread()
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!initialized) return false

        if (event.action == MotionEvent.ACTION_DOWN) {
            swipeHandled = false
        }

        gestureDetector.onTouchEvent(event)

        // If a swipe was detected, send a release to LVGL and skip further touch forwarding
        if (swipeHandled) {
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                val scaleX = lvglWidth.toFloat() / width
                val scaleY = lvglHeight.toFloat() / height
                val lvglX = (event.x * scaleX).toInt().coerceIn(0, lvglWidth - 1)
                val lvglY = (event.y * scaleY).toInt().coerceIn(0, lvglHeight - 1)
                NativeBridge.touchEvent(lvglX, lvglY, false)
            }
            return true
        }

        val scaleX = lvglWidth.toFloat() / width
        val scaleY = lvglHeight.toFloat() / height
        val lvglX = (event.x * scaleX).toInt().coerceIn(0, lvglWidth - 1)
        val lvglY = (event.y * scaleY).toInt().coerceIn(0, lvglHeight - 1)

        val pressed = when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> true
            else -> false
        }

        NativeBridge.touchEvent(lvglX, lvglY, pressed)
        return true
    }

    private fun startRenderThread() {
        if (renderThread?.running == true) return
        renderThread = RenderThread().also { it.start() }
    }

    private fun stopRenderThread() {
        renderThread?.running = false
        renderThread?.join(500)
        renderThread = null
    }

    private inner class RenderThread : Thread("LVGL-Render") {
        @Volatile
        var running = true

        override fun run() {
            while (running) {
                NativeBridge.timerHandler()

                // Poll for actions from LVGL button clicks
                var action = NativeBridge.pollAction()
                while (action != null) {
                    val parts = action.split("|", limit = 5)
                    if (parts.size >= 4) {
                        val data = if (parts.size >= 5) parts[4] else ""
                        Log.d(TAG, "Action: ${parts[0]} ${parts[1]} data=$data")
                        post {
                            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        }
                        onAction?.invoke(parts[0], parts[1], parts[2], parts[3], data)
                    }
                    action = NativeBridge.pollAction()
                }

                val bmp = bitmap ?: continue
                NativeBridge.flushToBitmap(bmp)

                val canvas: Canvas? = try {
                    holder.lockCanvas()
                } catch (e: Exception) {
                    null
                }
                if (canvas != null) {
                    try {
                        val dst = Rect(0, 0, canvas.width, canvas.height)
                        canvas.drawBitmap(bmp, null, dst, null)
                    } finally {
                        holder.unlockCanvasAndPost(canvas)
                    }
                }

                sleep(16) // ~60fps
            }
        }
    }
}

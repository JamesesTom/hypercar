package io.github.hypercar.carui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import android.app.KeyguardManager
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.ui.theme.HyperCarTheme

/**
 * D1 车机首页（自绘）。由 `CarUiCaster` 通过 Shizuku shell 启动到 1920×720 的副屏上，
 * 它的窗口内容就是编码器采集的画面。
 *
 * 触摸不走系统注入：Rust 收到车机 HID 后用 [dispatchCarTouch] 直接派发给本 Activity 的
 * View 树（D1 是我们自己的内容，零权限）。D2 的高德才需要 Shizuku 注入。
 */
class CarHomeActivity : ComponentActivity() {

    private var downTime = 0L
    private var touchLogs = 0
    private lateinit var focusAnchor: View
    /** 本 Activity 应所在的虚显 id（2026-10-31）。 */
    private var expectedDisplayId = -1
    private var displayListener: android.hardware.display.DisplayManager.DisplayListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dId = display?.displayId ?: 0
        // **绝不在手机主屏显示车机界面**（2026-10-31）：两个来源会让它跑到主屏——
        // ① `am start --display N` 失败时系统回退到 display 0；
        // ② 虚显被销毁（会话结束 / 建屏失败 / shell 重建）后，系统把残留 task 迁回默认屏。
        // 这里直接结束自己：手机端只应有 MainActivity，车机 UI 只存在于虚显上。
        if (dId == android.view.Display.DEFAULT_DISPLAY) {
            HyperCarRepo.log("CARUI: CarHomeActivity 落在主屏（display=0）→ 立即结束，避免手机端出现车机界面")
            finishAndRemoveTask()
            return
        }
        expectedDisplayId = dId
        // 锁屏/息屏保活（2026-12-01）：首页窗口必须声明“锁屏也要显示”，
        // 否则 keyguard 弹起时 WindowManager 直接把虚显上的窗口判为不可见，
        // 车机侧随之黑屏（日志 nowVisible=false / visibleRequested=false）。
        showOverKeyguard("onCreate")
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
        if (dm != null) {
            val listener = object : android.hardware.display.DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) {
                    if (displayId == expectedDisplayId) {
                        HyperCarRepo.log("CARUI: 虚显 $displayId 已移除 → 结束车机界面")
                        runOnUiThread { finishAndRemoveTask() }
                    }
                }
            }
            dm.registerDisplayListener(listener, null)
            displayListener = listener
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            HyperCarTheme {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                    CarHomeScreen()
                    CarSpeechPanel(androidx.compose.ui.Modifier.align(androidx.compose.ui.Alignment.TopCenter)
                        .fillMaxWidth(0.8f).padding(top = 16.dp))
                    CarHomeCallPopup(this@CarHomeActivity, androidx.compose.ui.Modifier.fillMaxSize())
                }
            }
        }
        // Compose reuses its current focus when the host already has focus. Temporarily move
        // focus outside the Compose tree so its spatial search starts at the receiver's rectangle.
        focusAnchor = View(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable = false
        }
        addContentView(focusAnchor, FrameLayout.LayoutParams(1, 1))
        instance = this
        HyperCarRepo.log(
            "CARUI: CarHomeActivity onCreate display=${display?.displayId} " +
                "mode=${display?.mode?.physicalWidth}x${display?.mode?.physicalHeight}",
        )
    }

    internal fun ownsCallPopup(): Boolean =
        instance === this && expectedDisplayId > 0 && expectedDisplayId == CarUiCaster.currentDisplayId &&
            !MapController.mapActive && CarReceiverUi.state.value.screenOwned != false

    internal fun transferFocus(host: View, request: ReceiverFocus): Boolean {
        if (host.width <= 0 || host.height <= 0 || !host.isAttachedToWindow) return false
        val box = request.onCanvas(host.width, host.height)
        focusAnchor.isFocusableInTouchMode = true
        return try {
            focusAnchor.requestFocus() && host.requestFocus(request.direction,
                android.graphics.Rect(box.x, box.y, box.right, box.bottom))
        } finally {
            focusAnchor.isFocusableInTouchMode = false
            focusAnchor.isFocusable = false
        }
    }

    /**
     * 让首页窗口在锁屏状态下继续可见。keyguard 弹起时系统会按 Activity 的
     * showWhenLocked 决定窗口是否可见；虚显上的首页没有这个标志就会被隐藏，
     * 编码器依旧在推流，但画面内容不再渲染 → 车机黑屏。
     */
    private fun showOverKeyguard(source: String) {
        runCatching {
            setShowWhenLocked(true)
            setTurnScreenOn(false)
        }.onFailure { HyperCarRepo.log("CARUI: 锁屏保活($source) 设置失败 ${it.message}") }
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        val keyguard = getSystemService(KeyguardManager::class.java)
        HyperCarRepo.log(
            "CARUI: 锁屏保活($source) showWhenLocked=true display=${display?.displayId} " +
                "locked=${keyguard?.isDeviceLocked} keyguard=${keyguard?.isKeyguardLocked}",
        )
    }

    override fun onResume() {
        super.onResume()
        HyperCarRepo.log("CARUI: onResume display=${display?.displayId}")
        MusicBridge.refresh()
    }

    override fun onPause() {
        super.onPause()
        // 暂停往往正好发生在锁屏瞬间，这里再补一次窗口标志，避免恢复时窗口已被摘掉。
        showOverKeyguard("onPause")
    }

    override fun onStop() {
        super.onStop()
        val keyguard = getSystemService(KeyguardManager::class.java)
        HyperCarRepo.log(
            "CARUI: onStop display=${display?.displayId} locked=${keyguard?.isDeviceLocked} " +
                "keyguard=${keyguard?.isKeyguardLocked}（由 CarUiCaster 负责重新拉回前台）",
        )
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        displayListener?.let { l ->
            runCatching {
                getSystemService(android.hardware.display.DisplayManager::class.java)
                    ?.unregisterDisplayListener(l)
            }
        }
        displayListener = null
        HyperCarRepo.log("CARUI: CarHomeActivity onDestroy display=${display?.displayId}")
        super.onDestroy()
    }

    internal fun dispatchCarTouch(frame: CarTouchFrame) {
        val now = SystemClock.uptimeMillis()
        if (frame.masked == MotionEvent.ACTION_DOWN) downTime = now
        if (downTime == 0L) return
        dispatchCarEvent(frame.obtain(downTime, now), frame.action, frame.x.toFloat(), frame.y.toFloat())
    }

    private fun dispatchCarEvent(ev: MotionEvent, action: Int, x: Float, y: Float) {
        val masked = ev.actionMasked
        if (touchLogs++ < 12) {
            HyperCarRepo.log("CARUI: dispatch($action $x,$y) display=${display?.displayId}")
        }
        runCatching {
            window.decorView.dispatchTouchEvent(ev)
            // 副屏静止时 RenderThread 可能休眠：触摸后立即请求一帧，别等 1s 时钟。
            window.decorView.postInvalidateOnAnimation()
        }
        ev.recycle()
        if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) downTime = 0L
    }

    companion object {
        @Volatile
        var instance: CarHomeActivity? = null
            private set
    }
}

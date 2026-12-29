package com.all.yt.service

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.all.yt.MainActivity
import kotlin.math.roundToInt

class OverlayController(private val context: Context) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var root: LinearLayout? = null
    private var textView: TextView? = null
    private var dotView: View? = null
    private var paramsRef: WindowManager.LayoutParams? = null
    private var currentThemeMode: String = "system"

    private val dp: Float get() = context.resources.displayMetrics.density

    private fun isDarkTheme(): Boolean = when (currentThemeMode) {
        "dark" -> true
        "light" -> false
        else -> {
            val uiMode = context.getSystemService(UiModeManager::class.java)?.nightMode
            val systemDark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            when (uiMode) {
                UiModeManager.MODE_NIGHT_YES -> true
                UiModeManager.MODE_NIGHT_NO -> false
                else -> systemDark
            }
        }
    }

    private fun applyColors(rowView: LinearLayout? = root, label: TextView? = textView, dot: View? = dotView) {
        val targetRow = rowView ?: return
        val dark = isDarkTheme()
        val bgColor = if (dark) Color.parseColor("#E626262B") else Color.parseColor("#F2FFFFFF")
        val strokeColor = if (dark) Color.parseColor("#40FFFFFF") else Color.parseColor("#33000000")
        val textColor = if (dark) Color.parseColor("#F2F2F7") else Color.parseColor("#1C1C1E")
        val dotColor = if (dark) Color.parseColor("#30D158") else Color.parseColor("#34C759")

        val bgDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 22 * dp
            setColor(bgColor)
            setStroke((1 * dp).roundToInt(), strokeColor)
        }.mutate()
        targetRow.background = bgDrawable
        (dot ?: dotView)?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }.mutate()
        (label ?: textView)?.setTextColor(textColor)
        targetRow.invalidate()
    }

    /** 悬浮窗真实在屏幕上的可用区域 [left, top, right, bottom]（屏幕像素，含挖孔/状态栏与导航栏 inset 修正）。 */
    private fun usableBounds(): IntArray {
        val rect = Rect()
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windowManager.currentWindowMetrics
            rect.set(metrics.bounds)
            // 使用系统窗口 Insets 精确拿到状态栏/挖孔下沿与手势条上沿（比 resources dimen 更准）
            val insets = metrics.windowInsets
            val sysTop = insets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.displayCutout()).top
            val sysBottom = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
            return intArrayOf(rect.left, rect.top + sysTop, rect.right, rect.bottom - sysBottom)
        } else {
            val metrics = context.resources.displayMetrics
            val statusBarRes = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            val statusBar = if (statusBarRes > 0) context.resources.getDimensionPixelSize(statusBarRes) else (24 * dp).roundToInt()
            return intArrayOf(0, statusBar, metrics.widthPixels, metrics.heightPixels)
        }
    }

    /**
     * 按「屏幕实际坐标」夹紧悬浮窗位置。
     * 不用 params.x/y 直接与屏幕像素比较（避免不同 ROM 下窗口父容器原点偏移导致上下限位不准），
     * 而是通过 row.getLocationOnScreen() 读取当前真实屏幕位置，把偏差 delta 累加到 params.x/y 上。
     */
    private fun clampExistingPosition() {
        val row = root ?: return
        val params = paramsRef ?: return
        if (!row.isAttachedToWindow) return
        val (leftB, topB, rightB, bottomB) = usableBounds()
        val w = row.width.takeIf { it > 0 } ?: (130 * dp).roundToInt()
        val h = row.height.takeIf { it > 0 } ?: (34 * dp).roundToInt()
        // 横向：左右最多探出屏幕 1/2（至少保留 1/2 在屏内可拉回）；纵向：完全不超出屏幕上下边界。
        val minScreenX = leftB - w / 2
        val maxScreenX = (rightB - w / 2).coerceAtLeast(minScreenX)
        val minScreenY = topB
        val maxScreenY = (bottomB - h).coerceAtLeast(minScreenY)

        val loc = IntArray(2)
        row.getLocationOnScreen(loc)
        val curScreenX = loc[0]
        val curScreenY = loc[1]
        val clampedScreenX = curScreenX.coerceIn(minScreenX, maxScreenX)
        val clampedScreenY = curScreenY.coerceIn(minScreenY, maxScreenY)
        params.x += clampedScreenX - curScreenX
        params.y += clampedScreenY - curScreenY
    }

    fun show(port: Int) {
        if (!Settings.canDrawOverlays(context)) return
        val existing = root
        if (existing != null) {
            textView?.text = "127.0.0.1:$port"
            applyColors()
            clampExistingPosition()
            paramsRef?.let { p -> runCatching { windowManager.updateViewLayout(existing, p) } }
            return
        }
        val density = dp
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * density).roundToInt(), (7 * density).roundToInt(), (14 * density).roundToInt(), (7 * density).roundToInt())
            elevation = 8 * density
        }
        val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams((8 * density).roundToInt(), (8 * density).roundToInt()).apply {
                marginEnd = (7 * density).roundToInt()
            }
        }
        val label = TextView(context).apply {
            text = "127.0.0.1:$port"
            textSize = 12f
            includeFontPadding = false
        }
        row.addView(dot)
        row.addView(label)
        textView = label
        dotView = dot
        root = row
        applyColors(row, label, dot)

        // 使用 FLAG_LAYOUT_NO_LIMITS 放开系统默认的横向屏幕边界夹紧（允许左右探出 1/2），
        // x / y 的具体安全范围由下方 clampExistingPosition() 精确控制。
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * density).roundToInt()
            y = (180 * density).roundToInt()
        }
        paramsRef = params

        var downRawX = 0f
        var downRawY = 0f
        var downScreenX = 0
        var downScreenY = 0
        val locTmp = IntArray(2)
        var moved = false
        row.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    row.getLocationOnScreen(locTmp)
                    downScreenX = locTmp[0]
                    downScreenY = locTmp[1]
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (kotlin.math.abs(dx) > 4 || kotlin.math.abs(dy) > 4) moved = true
                    // 目标屏幕坐标 = 手指按下时屏幕位置 + 手指位移；把目标屏幕坐标转为对 params.x/y 的绝对修正
                    row.getLocationOnScreen(locTmp)
                    val targetScreenX = (downScreenX + dx).roundToInt()
                    val targetScreenY = (downScreenY + dy).roundToInt()
                    params.x += targetScreenX - locTmp[0]
                    params.y += targetScreenY - locTmp[1]
                    clampExistingPosition()
                    runCatching { windowManager.updateViewLayout(row, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    clampExistingPosition()
                    runCatching { windowManager.updateViewLayout(row, params) }
                    if (!moved) {
                        runCatching {
                            context.startActivity(
                                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                            )
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    clampExistingPosition()
                    runCatching { windowManager.updateViewLayout(row, params) }
                    true
                }
                else -> false
            }
        }
        runCatching {
            windowManager.addView(row, params)
            root = row
            applyColors(row, label, dot)
            row.post {
                applyColors(row, label, dot)
                clampExistingPosition()
                runCatching { windowManager.updateViewLayout(row, params) }
            }
        }
    }

    fun updateTheme(themeMode: String) {
        currentThemeMode = themeMode
        applyColors()
    }

    fun onConfigurationChanged() {
        applyColors()
        clampExistingPosition()
        val row = root ?: return
        val params = paramsRef ?: return
        runCatching { windowManager.updateViewLayout(row, params) }
    }

    fun hide() {
        root?.let { view -> runCatching { windowManager.removeView(view) } }
        root = null
        textView = null
        dotView = null
        paramsRef = null
    }
}

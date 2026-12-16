package com.jarvis.assistant

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * Small floating status pill. Besides being feedback, a visible overlay is what lets the app start
 * activities (maps, calls, music...) from the background on recent Android versions.
 */
class Overlay(private val ctx: Context) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private var view: TextView? = null

    fun show(text: String) {
        if (!Settings.canDrawOverlays(ctx)) return
        val v = view ?: create().also { view = it }
        v.text = text
    }

    private fun create(): TextView {
        val d = ctx.resources.displayMetrics.density
        val tv = TextView(ctx).apply {
            setTextColor(Color.parseColor("#BFF8FF"))
            textSize = 17f
            gravity = Gravity.CENTER
            maxLines = 4
            setPadding((22 * d).toInt(), (14 * d).toInt(), (22 * d).toInt(), (14 * d).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60B1622"))
                cornerRadius = 28 * d
                setStroke((2 * d).toInt(), Color.parseColor("#2EE6F6"))
            }
        }
        val lp = WindowManager.LayoutParams(
            (ctx.resources.displayMetrics.widthPixels * 0.88).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (96 * d).toInt()
        }
        wm.addView(tv, lp)
        return tv
    }

    fun hide() {
        view?.let { runCatching { wm.removeView(it) } }
        view = null
    }
}

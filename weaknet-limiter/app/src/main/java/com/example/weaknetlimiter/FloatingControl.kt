package com.example.weaknetlimiter

import android.graphics.Color
import android.graphics.PixelFormat
import android.view.*
import android.widget.Button
import android.widget.LinearLayout
import android.content.Context

class FloatingControl(private val context: Context, private val callbacks: Callbacks) {
    interface Callbacks { fun apply(); fun block(); fun normal() }
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: View? = null
    fun show() {
        if (root != null) return
        val panel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xee111827.toInt()) }
        fun button(text: String, action: () -> Unit) = Button(context).apply { this.text = text; setTextColor(Color.WHITE); setOnClickListener { action() } }
        panel.addView(button("套用限速") { callbacks.apply() })
        panel.addView(button("瞬斷 0") { callbacks.block() })
        panel.addView(button("恢復正常") { callbacks.normal() })
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            if (android.os.Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.END; lp.x = 16; lp.y = 180
        panel.setOnTouchListener(DragTouch(lp))
        root = panel; wm.addView(panel, lp)
    }
    fun remove() { root?.let { wm.removeView(it) }; root = null }
    private inner class DragTouch(private val lp: WindowManager.LayoutParams) : View.OnTouchListener {
        private var downX = 0f; private var downY = 0f; private var startX = 0; private var startY = 0
        override fun onTouch(v: View, e: MotionEvent): Boolean = when (e.action) {
            MotionEvent.ACTION_DOWN -> { downX=e.rawX; downY=e.rawY; startX=lp.x; startY=lp.y; true }
            MotionEvent.ACTION_MOVE -> { lp.x=startX+(downX-e.rawX).toInt(); lp.y=startY+(e.rawY-downY).toInt(); wm.updateViewLayout(v,lp); true }
            else -> true
        }
    }
}

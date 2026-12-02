package com.hpu.musicplayer.utils

import android.content.Context
import android.view.LayoutInflater
import android.widget.TextView
import android.widget.Toast
import com.hpu.musicplayer.R

/**
 * 应用内统一轻提示。
 *
 * 统一使用主题化的自定义 Toast，而不是系统 `Toast.makeText`：
 * - 系统 Toast 的底色由系统决定（浅色系统下为灰白圆角块 + 应用图标），与暖韵主题不协调；
 * - 自定义 Toast 由应用主题渲染（暖色 surface + 12dp 圆角 + 0.5dp 描边 + 深色正文），
 *   与弹框、弹出菜单、Snackbar 属于同一套视觉语言。
 *
 * 同时保留系统 Toast 的优势：可以显示在弹框之上，且不会因 Activity 重建而丢失。
 */
object UiFeedback {

    /** 统一轻提示 */
    @JvmStatic
    @JvmOverloads
    fun show(
        context: Context,
        text: CharSequence,
        duration: Int = Toast.LENGTH_SHORT
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.toast_feedback, null)
        view.findViewById<TextView>(R.id.tvToastText).text = text
        Toast(context).apply {
            setView(view)
            this.duration = duration
            show()
        }
    }

    /** 统一轻提示（字符串资源 ID） */
    @JvmStatic
    @JvmOverloads
    fun show(
        context: Context,
        resId: Int,
        duration: Int = Toast.LENGTH_SHORT
    ) {
        show(context, context.getString(resId), duration)
    }
}

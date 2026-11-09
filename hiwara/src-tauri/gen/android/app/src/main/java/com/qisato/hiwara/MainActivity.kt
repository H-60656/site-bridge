package com.qisato.hiwara

import android.os.Bundle
import android.view.View
import android.webkit.WebView
import androidx.activity.enableEdgeToEdge

class MainActivity : TauriActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    // 禁用 WebView 硬件加速以解决模拟器 Mesa 驱动问题
    WebView.setWebContentsDebuggingEnabled(true)
    
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    
    // 设置 WebView 背景色，与启动画面背景色保持一致
    window.decorView.setBackgroundColor(getColor(R.color.bg_color))
  }
  
  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    
    // 确保 WebView 背景色与启动画面一致，避免出现黑屏或白屏闪烁
    webView.setBackgroundColor(getColor(R.color.bg_color))

    // 锁定 WebView 的文字缩放为 100%。
    //
    // Android WebView 的 settings.textZoom 默认跟随系统的「字体大小」无障碍设置
    // （范围约 85~130）。它主要作用于**文本**，但它同时也是「默认字号」这条通道
    // 的入口 —— 而这条通道会通过 rem 放大一切基于 rem/em 的尺寸。
    //
    // 与 CSS 侧的分工（两条通道彼此独立，都要堵）：
    //   1) 本行：堵 textZoom 通道，避免文字被系统字号直接放大；
    //   2) src/assets/style.scss 里的 `html { font-size: 16px !important }`：
    //      堵「WebView 默认字号」通道。Vuetify 基础样式写的是
    //      `html { font-size: 1rem }`，而根元素上的 1rem 解析的是浏览器默认字号，
    //      Android 会把它跟着系统字体大小一起放大（实测用户机器上是 20px = 125%）。
    //      于是所有 rem/em 的东西（全部 FontAwesome 图标的 1em/1.25em、Vuetify
    //      的按钮高度/内边距/控件尺寸）整体放大 25%，而 px 写死的（头像 40px、
    //      搜索胶囊 32px）纹丝不动 —— 这就是「图标偏大、按钮和间距变粗壮，但拿
    //      截图量 px 元素却怎么量都对」的原因。
    //
    // 这也是为什么在桌面浏览器里排查不出来：Chrome（非 WebView）在 Android 上
    // 刻意不响应系统字体设置，只有 WebView 会。
    //
    // 代价：系统字体放大对本 App 不再生效。这是有意的取舍 —— 这是一个媒体浏览
    // 客户端，界面骨架是固定尺寸的（不是文档阅读器），跟着系统放大只会让控件
    // 重叠而不是更易读。若将来要做真正的无障碍适配，正确做法是引入一套随系统
    // 缩放的尺寸变量，而不是让 WebView 无差别缩放。
    webView.settings.textZoom = 100
  }
}

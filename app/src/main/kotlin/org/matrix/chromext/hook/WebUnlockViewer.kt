package org.matrix.chromext.hook

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.matrix.chromext.utils.Log

/**
 * User-initiated alternate rendering inside the browser process. This does not change
 * Quark's URL verdicts or redirect the original tab. Android WebView security remains active.
 */
internal object WebUnlockViewer {
  private fun allowed(url: String?): Boolean = runCatching {
    val uri = Uri.parse(url ?: "")
    (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
        !uri.host.isNullOrBlank() && uri.userInfo == null
  }.getOrDefault(false)

  fun show(context: Context, url: String) {
    require(allowed(url))
    if (Build.VERSION.SDK_INT < 27) {
      Log.toast(context, "独立网页访问需要 Android 8.1 或更高版本")
      return
    }
    val dialog = Dialog(context, android.R.style.Theme_Material_NoActionBar)
    val root = LinearLayout(dialog.context).apply { orientation = LinearLayout.VERTICAL }
    val bar = LinearLayout(dialog.context).apply { orientation = LinearLayout.HORIZONTAL }
    val address = TextView(dialog.context).apply {
      text = url
      textSize = 12f
      maxLines = 2
      ellipsize = android.text.TextUtils.TruncateAt.END
      gravity = android.view.Gravity.CENTER_VERTICAL
    }
    val status = TextView(dialog.context).apply {
      text = "正在初始化系统安全浏览…"
      setPadding(12, 8, 12, 8)
    }
    val web = WebView(dialog.context)
    var closed = false
    var terminalError = false
    val back = Button(dialog.context).apply {
      text = "返回"
      isAllCaps = false
      setOnClickListener { if (!closed && web.canGoBack()) web.goBack() else dialog.dismiss() }
    }
    val close = Button(dialog.context).apply {
      text = "关闭"
      isAllCaps = false
      setOnClickListener { dialog.dismiss() }
    }
    bar.addView(back)
    bar.addView(address, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
    bar.addView(close)
    root.addView(bar, LinearLayout.LayoutParams(-1, -2))
    root.addView(status, LinearLayout.LayoutParams(-1, -2))
    root.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
    dialog.setOnDismissListener {
      if (!closed) {
        closed = true
        runCatching { web.stopLoading() }
        runCatching { root.removeView(web) }
        runCatching { web.destroy() }
      }
    }
    try {
      web.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        safeBrowsingEnabled = true
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        setGeolocationEnabled(false)
        mediaPlaybackRequiresUserGesture = true
      }
      CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
      web.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            !allowed(request.url.toString())
        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = !allowed(url)
        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
          if (!allowed(url)) {
            view.stopLoading()
            terminalError = true
            status.text = "已拒绝非 HTTP(S) 或无效地址"
            return
          }
          terminalError = false
          address.text = url
          status.text = "正在加载…"
        }
        override fun onPageFinished(view: WebView, url: String?) {
          if (!terminalError) status.text = "页面加载完成 · 系统 WebView"
        }
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
          if (request.isForMainFrame) {
            terminalError = true
            status.text = "网页加载失败：${error.errorCode}"
          }
        }
        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
          if (request.isForMainFrame) {
            terminalError = true
            status.text = "服务器返回 HTTP ${errorResponse.statusCode}"
          }
        }
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
          handler.cancel()
          terminalError = true
          status.text = "证书验证失败，已停止访问"
        }
        override fun onSafeBrowsingHit(view: WebView, request: WebResourceRequest, threatType: Int, callback: SafeBrowsingResponse) {
          callback.backToSafety(false)
          terminalError = true
          status.text = "系统安全浏览检测到风险，已停止访问"
        }
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
          dialog.dismiss()
          Log.toast(context, "系统网页渲染进程已停止")
          return true
        }
      }
      dialog.setContentView(root)
      dialog.show()
      dialog.window?.setLayout(-1, -1)
      // Fail closed if the device cannot initialize the independent security service.
      WebView.startSafeBrowsing(context.applicationContext) { ready ->
        if (!closed) {
          if (ready) web.loadUrl(url)
          else status.text = "系统安全浏览不可用，已停止加载"
        }
      }
    } catch (error: Throwable) {
      if (dialog.isShowing) dialog.dismiss()
      else if (!closed) {
        closed = true
        runCatching { root.removeView(web) }
        runCatching { web.destroy() }
      }
      throw error
    }
  }
}

package org.matrix.chromext.hook

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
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
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import org.matrix.chromext.Chrome
import org.matrix.chromext.script.ScriptDbManager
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

  // UI-thread only. A view is eligible for bridge execution only after a successful
  // main-document load. Do not deliver late callbacks to a dismissed/error page.
  private class Session(val dialog: Dialog, val previous: Any?, val status: TextView) {
    var ready = false
    var securityReady = false
  }
  private val sessions = WeakHashMap<WebView, Session>()

  fun canEvaluate(view: WebView): Boolean =
      sessions[view]?.let { it.ready && it.securityReady } == true

  fun reportBridge(view: Any, message: String) {
    if (view is WebView && canEvaluate(view)) sessions[view]?.status?.text = message
  }

  fun close(view: WebView): Boolean {
    val session = sessions[view] ?: return false
    session.dialog.dismiss()
    return true
  }

  private fun promptUrl(context: Context, initialUrl: String?, open: (String) -> Unit) {
    val input = EditText(context).apply {
      hint = "https://example.com"
      inputType = android.text.InputType.TYPE_CLASS_TEXT or
          android.text.InputType.TYPE_TEXT_VARIATION_URI
      setSingleLine(true)
      if (allowed(initialUrl)) setText(initialUrl)
      setSelection(text.length)
    }
    val prompt = AlertDialog.Builder(context)
        .setTitle("独立网页访问")
        .setView(input)
        .setNegativeButton("取消", null)
        .setPositiveButton("打开", null)
        .create()
    prompt.setOnShowListener {
      prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val address = input.text.toString().trim()
        if (!allowed(address)) input.error = "请输入有效的 HTTP 或 HTTPS 地址"
        else {
          prompt.dismiss()
          open(address)
        }
      }
    }
    prompt.show()
  }

  fun prompt(context: Context, initialUrl: String?) {
    promptUrl(context, initialUrl) { url ->
      runCatching { show(context, url) }.onFailure {
        Log.ex(it, "[CX-VIEWER] unable to open")
        Log.toast(context, "独立网页打开失败")
      }
    }
  }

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
    val session = Session(dialog, Chrome.getTab(), status)
    sessions[web] = session
    fun deactivate() {
      session.ready = false
      QuarkBridge.release(web)
    }
    fun cleanup() {
      deactivate()
      sessions.remove(web)
      WebViewHook.records.removeAll { it.get() == null || it.get() === web }
      runCatching { ScriptDbManager.updateScriptStorage() }
          .onFailure { Log.ex(it, "[CX-VIEWER] storage flush failed") }
      if (Chrome.getTab() === web && session.previous != null) Chrome.updateTab(session.previous)
    }
    var closed = false
    var terminalError = false
    val back = Button(dialog.context).apply {
      text = "返回"
      isAllCaps = false
      setOnClickListener { if (!closed && session.securityReady && web.canGoBack()) web.goBack() else dialog.dismiss() }
    }
    val close = Button(dialog.context).apply {
      text = "关闭"
      isAllCaps = false
      setOnClickListener { dialog.dismiss() }
    }
    val menuButton = Button(dialog.context).apply {
      text = "脚本"
      isAllCaps = false
      setOnClickListener { anchor ->
        if (closed) return@setOnClickListener
        val popup = PopupMenu(dialog.context, anchor)
        popup.menu.add(0, 1, 0, "脚本管理")
        popup.menu.add(0, 2, 1, "安装当前脚本").isEnabled = session.ready
        popup.menu.add(0, 3, 2, "开发者控制台").isEnabled = session.ready
        popup.menu.add(0, 4, 3, "JavaScript 执行测试").isEnabled = session.ready
        popup.menu.add(0, 5, 4, "刷新网页").isEnabled = session.securityReady
        popup.setOnMenuItemClickListener { item ->
          if (closed) return@setOnMenuItemClickListener false
          when (item.itemId) {
            1 -> QuarkBridge.showManager(web)
            2 -> if (session.ready) web.url?.let { QuarkBridge.installCurrent(web, it) }
            3 -> if (session.ready) QuarkBridge.openEruda(web)
            4 -> if (session.ready) QuarkBridge.probe(web)
            5 -> if (session.securityReady) web.reload()
            else -> return@setOnMenuItemClickListener false
          }
          true
        }
        popup.show()
      }
    }
    address.setOnClickListener {
      if (!closed && session.securityReady) promptUrl(dialog.context, web.url ?: url) { next ->
        if (!closed && session.securityReady) web.loadUrl(next)
      }
    }
    bar.addView(back)
    bar.addView(address, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
    bar.addView(menuButton)
    bar.addView(close)
    root.addView(bar, LinearLayout.LayoutParams(-1, -2))
    root.addView(status, LinearLayout.LayoutParams(-1, -2))
    root.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
    dialog.setOnDismissListener {
      if (!closed) {
        closed = true
        cleanup()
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
      web.setDownloadListener { downloadUrl, _, disposition, mime, _ ->
        if (EnhancementConfig.enabled("download") && session.securityReady && !closed)
          EnhancedDownloads.choose(dialog.context, downloadUrl, disposition, mime)
        else Log.toast(dialog.context, "请在浏览器增强中开启下载功能")
      }
      web.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            !session.securityReady || !allowed(request.url.toString())
        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = !session.securityReady || !allowed(url)
        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
          if (closed) return
          deactivate()
          if (!session.securityReady || !allowed(url)) {
            view.stopLoading()
            terminalError = true
            status.text = "已拒绝非 HTTP(S) 或无效地址"
            return
          }
          terminalError = false
          address.text = url
          status.text = "正在加载…"
          // Register the navigation without injecting into the old document.
          QuarkBridge.pageStarted(view, url!!, prepareImmediately = false)
        }
        override fun onPageFinished(view: WebView, url: String?) {
          if (closed || !session.securityReady || terminalError || !allowed(url) || view.url != url) return
          session.ready = true
          status.text = "页面加载完成 · 正在匹配 ChromeXt 脚本"
          QuarkBridge.pageFinished(view, url!!)
          Log.d("[CX-VIEWER] document ready")
        }
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
          if (request.isForMainFrame) {
            terminalError = true
            deactivate()
            status.text = "网页加载失败：${error.errorCode}"
          }
        }
        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
          if (request.isForMainFrame) {
            terminalError = true
            deactivate()
            status.text = "服务器返回 HTTP ${errorResponse.statusCode}"
          }
        }
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
          handler.cancel()
          terminalError = true
          deactivate()
          status.text = "证书验证失败，已停止访问"
        }
        override fun onSafeBrowsingHit(view: WebView, request: WebResourceRequest, threatType: Int, callback: SafeBrowsingResponse) {
          callback.backToSafety(false)
          terminalError = true
          deactivate()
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
      WebViewHook.records.add(WeakReference<Any>(web))
      dialog.window?.setLayout(-1, -1)
      // Fail closed if the device cannot initialize the independent security service.
      WebView.startSafeBrowsing(context.applicationContext) { ready ->
        if (!closed) {
          session.securityReady = ready
          if (ready) web.loadUrl(url)
          else status.text = "系统安全浏览不可用，已停止加载"
        }
      }
    } catch (error: Throwable) {
      if (dialog.isShowing) dialog.dismiss()
      else if (!closed) {
        closed = true
        cleanup()
        runCatching { root.removeView(web) }
        runCatching { web.destroy() }
      }
      throw error
    }
  }
}

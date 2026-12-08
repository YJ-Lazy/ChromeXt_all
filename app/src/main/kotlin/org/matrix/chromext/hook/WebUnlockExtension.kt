package org.matrix.chromext.hook

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.view.View
import android.widget.EditText
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.hookAfter

/** WebUnlock 0.1.0: isolated read-only diagnostics and explicit external navigation. */
object WebUnlockExtension {
  private val installed = ConcurrentHashMap.newKeySet<java.lang.reflect.Method>()
  private val counts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

  fun install(loader: ClassLoader) {
    Log.i("[WebUnlock] Starting read-only navigation diagnostics")
    observe(loader, "com.ucpro.feature.urlsecurity.UrlScanManager", "i", "u", "p")
    observe(loader, "com.ucpro.feature.webwindow.nezha.plugin.f0", "f")
    observe(loader, "com.uc.webview.export.WebView", "loadUrl")
    observe(loader, "com.uc.webview.export.WebViewClient", "shouldOverrideUrlLoading")
    observe(loader, "android.webkit.WebView", "loadUrl")
    observe(loader, "android.webkit.WebViewClient", "shouldOverrideUrlLoading")
  }

  private fun observe(loader: ClassLoader, name: String, vararg names: String) {
    val type = runCatching { Class.forName(name, false, loader) }.getOrNull()
    if (type == null) {
      Log.d("[WebUnlock] Class unavailable: $name")
      return
    }
    runCatching {
      val methods = type.declaredMethods.filter {
        it.name in names && !Modifier.isAbstract(it.modifiers)
      }
      if (methods.isEmpty()) Log.w("[WebUnlock] No matching methods: $name")
      methods.forEach { method ->
        if (!installed.add(method)) return@forEach
        val key = "$name#${method.name}"
        runCatching {
          method.hookAfter { param ->
            val count = counts.computeIfAbsent(key) { java.util.concurrent.atomic.AtomicInteger() }
                .incrementAndGet()
            // Rate-limit hot navigation methods, never record argument values or URLs.
            if (count <= 10 || count % 100 == 0) {
              val status = if (param.throwable != null) "exception"
                  else if (param.result is Boolean) param.result.toString() else "completed"
              Log.d("[WebUnlock] $key argc=${param.args.size} result=$status count=$count")
            }
          }
          Log.i("[WebUnlock] Installed $key argc=${method.parameterCount}")
        }.onFailure {
          installed.remove(method)
          Log.w("[WebUnlock] Hook failed: $key ${it.javaClass.simpleName}")
        }
      }
    }.onFailure { Log.w("[WebUnlock] Unable to inspect $name") }
  }

  private fun parseHttp(value: String): Uri? {
    val uri = Uri.parse(value.trim())
    return uri.takeIf {
      (it.scheme.equals("https", true) || it.scheme.equals("http", true)) &&
          !it.host.isNullOrEmpty() && it.userInfo == null
    }
  }

  fun showDialog(view: View, currentUrl: String?) {
    val context = view.context
    Log.i("[WebUnlock] Navigation diagnostic dialog opened")
    val input = EditText(context).apply {
      hint = "https://example.org"
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
      setSingleLine(true)
      if (currentUrl != null && parseHttp(currentUrl) != null) setText(currentUrl)
    }
    val dialog = AlertDialog.Builder(context)
        .setTitle("WebUnlock · 网页访问工具")
        .setMessage("网页访问诊断已接入 ScriptHub → 日志 → 网页拦截。可手动填写原网址并选择其他浏览器打开；保留原应用安全检测。")
        .setView(input)
        .setNegativeButton("取消", null)
        .setPositiveButton("选择其他浏览器", null)
        .create()
    dialog.setOnShowListener {
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val uri = parseHttp(input.text.toString())
        if (uri == null) {
          input.error = "请输入有效的 HTTP(S) 网址"
        } else {
          runCatching {
            val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            context.startActivity(Intent.createChooser(intent, "选择浏览器")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
          }.onSuccess {
            Log.i("[WebUnlock] External browser chooser dispatched")
            dialog.dismiss()
          }.onFailure {
            Log.w("[WebUnlock] External browser chooser failed: ${it.javaClass.simpleName}")
            Log.toast(context, "无法打开外部浏览器")
          }
        }
      }
    }
    dialog.show()
  }
}

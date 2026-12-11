package org.matrix.chromext.hook

import android.app.AlertDialog
import android.net.Uri
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.widget.EditText
import java.net.URI
import java.util.Locale
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.hookMethod

/**
 * Explicit, short-lived exception to Quark's CMS URL policy for a single requested URL.
 * Only applies inside a network-enabled scan. Does not modify network scan responses,
 * warning dialogs, global risk switches, TLS validation or the UC navigation callbacks.
 */
object WebUnlockExtension {
  private data class Target(
      val scheme: String, val host: String, val port: Int, val path: String, val query: String?)
  private data class Retry(val target: Target, val expiresAt: Long)

  @Volatile private var retry: Retry? = null
  @Volatile private var ready = false
  private val scanScope = ThreadLocal<ArrayDeque<Boolean>>()

  private fun target(value: String?): Target? = runCatching {
    val uri = URI(value?.trim() ?: return null)
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    if (scheme !in setOf("http", "https") || uri.rawUserInfo != null ||
        host.isBlank() || uri.port !in -1..65535) return null
    val port = if (uri.port == -1) (if (scheme == "https") 443 else 80) else uri.port
    Target(scheme, host, port, uri.rawPath.orEmpty().ifEmpty { "/" }, uri.rawQuery)
  }.getOrNull()

  @Synchronized
  fun install(loader: ClassLoader) {
    if (ready) return
    runCatching {
      // Signatures verified in Quark 10.15.0.1125 classes5.dex.
      val manager = Class.forName("com.ucpro.feature.urlsecurity.UrlScanManager", false, loader)
      val callback = Class.forName("com.ucpro.feature.urlsecurity.a", false, loader)
      val policy = Class.forName("ha3.a", false, loader)
      val scan = manager.getDeclaredMethod("u", String::class.java,
          Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!, callback)
      val cmsRules = policy.getDeclaredMethod("a")
      check(scan.returnType == Void.TYPE && cmsRules.returnType == List::class.java)
      scan.hookMethod {
        before { param ->
          val stack = scanScope.get() ?: ArrayDeque<Boolean>().also { scanScope.set(it) }
          val chosen = retry
          stack.addLast(ready && chosen != null &&
              SystemClock.elapsedRealtime() < chosen.expiresAt &&
              param.args.getOrNull(1) == true &&
              target(param.args.firstOrNull() as? String) == chosen.target)
        }
        after {
          val stack = scanScope.get()
          stack?.removeLastOrNull()
          if (stack?.isEmpty() == true) scanScope.remove()
        }
      }
      cmsRules.hookMethod {
        after { param ->
          if (ready && scanScope.get()?.lastOrNull() == true &&
              param.throwable == null && param.result is List<*>) {
            // Return a temporary empty list to this scan only. Never mutate the stored CMS list.
            // Quark then proceeds through its own cache/network decision path.
            param.result = emptyList<Any>()
          }
        }
      }
      ready = true
    }.onFailure {
      retry = null
      Log.w("[WebUnlock] Native retry unavailable: ${it.javaClass.simpleName}")
    }
  }

  fun showDialog(view: View, currentUrl: String?) {
    val context = view.context
    val input = EditText(context).apply {
      hint = "https://example.org"
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
      setSingleLine(true)
      if (target(currentUrl) != null) setText(currentUrl)
    }
    val dialog = AlertDialog.Builder(context)
        .setTitle("WebUnlock · 网页访问")
        .setMessage("填写确认可信的原始网址。原标签页重试仅暂时跳过该网址的 CMS 本地规则，保留后续风险检测；不会放行其他网址或重定向目标。")
        .setView(input)
        .setNegativeButton("取消", null)
        .setNeutralButton("独立窗口", null)
        .setPositiveButton("原标签页重试", null)
        .create()
    dialog.setOnShowListener {
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val url = input.text.toString().trim()
        val selected = target(url)
        if (selected == null) {
          input.error = "请输入有效的 HTTP(S) 原始网址"
        } else if (!ready) {
          input.error = "当前夸克版本不支持原标签页重试"
        } else {
          val chosen = Retry(selected, SystemClock.elapsedRealtime() + 120_000L)
          retry = chosen
          runCatching {
            view.javaClass.getMethod("loadUrl", String::class.java).invoke(view, url)
          }.onSuccess {
            dialog.dismiss()
          }.onFailure {
            if (retry === chosen) retry = null
            input.error = "原标签页重试失败"
          }
        }
      }
      dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
        val url = input.text.toString().trim()
        if (target(url) == null) {
          input.error = "请输入有效的 HTTP(S) 原始网址"
        } else {
          runCatching { WebUnlockViewer.show(context, Uri.parse(url).toString()) }.onSuccess {
            dialog.dismiss()
          }.onFailure {
            input.error = "无法打开独立网页窗口"
          }
        }
      }
    }
    dialog.show()
  }
}

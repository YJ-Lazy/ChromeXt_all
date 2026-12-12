package org.matrix.chromext.hook

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.webkit.URLUtil
import java.lang.ref.WeakReference
import java.lang.reflect.Executable
import java.lang.reflect.Proxy
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import org.matrix.chromext.utils.*

/** Explicit user choice for normal public HTTP(S) downloads, preserving the native callback. */
internal object EnhancedDownloads {
  private fun safe(url: String): Boolean {
    val uri = Uri.parse(url)
    return uri.scheme in listOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null
  }
  fun choose(ctx: Context, url: String, disposition: String?, mime: String?, native: (() -> Unit)? = null) {
    if (!safe(url)) { native?.invoke(); return }
    val file = URLUtil.guessFileName(url, disposition, mime).replace(Regex("[/\\\\\\p{Cntrl}]"), "_").take(160).ifBlank { "download" }
    val options = if (native == null) arrayOf("系统下载管理器", "取消") else arrayOf("夸克原生下载", "系统下载管理器", "取消")
    AlertDialog.Builder(ctx).setTitle("下载：" + file)
        .setMessage("系统下载不会转发浏览器 Cookie、授权头或登录凭据；需要登录的文件请选择夸克原生下载。")
        .setPositiveButton("选择方式") { _, _ ->
          AlertDialog.Builder(ctx).setTitle("下载方式").setItems(options) { _, index ->
            if (native != null && index == 0) native()
            else if (index == (if (native == null) 0 else 1)) runCatching {
              val request = DownloadManager.Request(Uri.parse(url))
                  .setTitle(file).setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                  .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, file)
              if (!mime.isNullOrBlank()) request.setMimeType(mime)
              ctx.getSystemService(DownloadManager::class.java).enqueue(request)
              EnhancementRuntime.hit("下载增强"); Log.toast(ctx, "已加入系统下载")
            }.onFailure { Log.toast(ctx, "系统下载失败，请使用原生下载"); native?.invoke() }
          }.show()
        }.setNegativeButton("取消", null).show()
  }
  private class DownloadCallback(private val original: Any, private val callback: Method, owner: android.view.View) : InvocationHandler {
    private val weak = WeakReference(owner)
    override fun invoke(proxy: Any, method: Method, arguments: Array<out Any?>?): Any? {
      val args = arguments ?: emptyArray<Any?>()
      if (method != callback || !EnhancementConfig.enabled("download"))
        return method.invoke(original, *args)
      val target = weak.get()
      val url = args.getOrNull(0) as? String
      if (target == null || url == null || !safe(url) || !target.isAttachedToWindow)
        return method.invoke(original, *args)
      val forward = { callback.invoke(original, *args); Unit }
      if (!target.post {
        runCatching {
          if (EnhancementConfig.enabled("download")) choose(target.context, url, args.getOrNull(2) as? String, args.getOrNull(3) as? String, forward)
          else forward()
        }.onFailure { runCatching { forward() } }
      }) return method.invoke(original, *args)
      return null
    }
  }

  fun install(loader: ClassLoader, register: (Executable, () -> Unhook) -> Unit) {
    val view = Class.forName("com.uc.webview.export.WebView", false, loader)
    val setter = view.methods.single { it.name == "setDownloadListener" && it.parameterCount == 1 && it.parameterTypes[0].isInterface }
    val listener = setter.parameterTypes.single()
    val callback = listener.methods.single { it.name == "onDownloadStart" && it.parameterCount == 5 &&
        it.parameterTypes.take(4).all { t -> t == String::class.java } && it.returnType == Void.TYPE }
    register(setter) { setter.hookBefore { p ->
      if (!EnhancementConfig.enabled("download")) return@hookBefore
      val original = p.args.getOrNull(0) ?: return@hookBefore
      val owner = p.thisObject as? android.view.View ?: return@hookBefore
      if (Proxy.isProxyClass(original.javaClass) &&
          runCatching { Proxy.getInvocationHandler(original) is DownloadCallback }.getOrDefault(false)) return@hookBefore
      p.args[0] = Proxy.newProxyInstance(listener.classLoader, arrayOf(listener),
          DownloadCallback(original, callback, owner))

    } }
  }
}

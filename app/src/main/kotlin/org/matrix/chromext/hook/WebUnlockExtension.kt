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
import org.matrix.chromext.utils.hookMethod
import org.matrix.chromext.utils.LogRecorder
import org.matrix.chromext.BuildConfig
import org.matrix.chromext.Chrome
import android.os.SystemClock
import android.os.Process
import android.os.Build
import android.app.Application
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/** WebUnlock 0.1.0: isolated read-only diagnostics and explicit external navigation. */
object WebUnlockExtension {
  private val installed = ConcurrentHashMap.newKeySet<java.lang.reflect.Method>()
  private val counts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

  private val serial = AtomicLong()
  private val pid = Process.myPid()
  private val session = "$pid-${SystemClock.elapsedRealtime()}"
  private val processName = runCatching {
    if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else "unknown"
  }.getOrDefault("unknown")
  @Volatile private var detail = false
  private data class Navigation(val id: Long, val started: Long, var phase: String)
  private data class Trace(val id: Long, val parent: Long?, val nav: Long?, val start: Long, val method: String)
  private val pages = WeakHashMap<Any, Navigation>()
  private val stack = ThreadLocal<ArrayDeque<Trace>>()
  private val callbackNames = arrayOf("onPageStarted", "onPageFinished", "onPageCommitVisible",
      "onReceivedError", "onReceivedHttpError", "shouldOverrideUrlLoading")
  private fun diag(message: String) = Log.d("[WebUnlock] session=$session pid=$pid process=$processName $message")
  private fun event(message: String) = Log.i("[WebEvent] session=$session pid=$pid process=$processName $message")

  fun install(loader: ClassLoader) {
    val context = runCatching { Chrome.getContext() }.getOrNull()
    detail = context?.let { LogRecorder.readWebDetailFromBrowser(it) } ?: false
    val version = runCatching {
      context?.let { it.packageManager.getPackageInfo(it.packageName, 0).versionName }
    }.getOrNull() ?: "unknown"
    val info = "session=$session pid=$pid process=$processName browser=$version module=${BuildConfig.VERSION_NAME} code=${BuildConfig.VERSION_CODE} build=${BuildConfig.BUILD_TYPE} detail=$detail"
    Log.i("[WebUnlock] Starting read-only navigation diagnostics $info")
    Log.i("[WebEvent] SESSION $info")
    observe(loader, "com.ucpro.feature.urlsecurity.UrlScanManager", "i", "u", "p")
    observe(loader, "com.ucpro.feature.webwindow.nezha.plugin.f0", "f")
    observe(loader, "com.uc.webview.export.WebView", "loadUrl", "setWebViewClient")
    observe(loader, "com.uc.webview.export.WebViewClient", *callbackNames)
    observe(loader, "android.webkit.WebView", "loadUrl", "setWebViewClient")
    observe(loader, "android.webkit.WebViewClient", *callbackNames)
  }

  private fun observe(loader: ClassLoader, name: String, vararg names: String) {
    val type = runCatching { Class.forName(name, false, loader) }.getOrNull()
    if (type == null) {
      diag("Class unavailable: $name")
      return
    }
    observeType(type, *names)
  }

  private fun observeType(type: Class<*>, vararg names: String) {
    runCatching {
      val methods = type.declaredMethods.filter {
        it.name in names && !Modifier.isAbstract(it.modifiers) && !Modifier.isNative(it.modifiers)
      }
      methods.forEach { method ->
        if (!installed.add(method)) return@forEach
        val key = "${type.name}#${method.name}"
        val label = method.name
        runCatching {
          method.hookMethod {
            before { param ->
              val calls = stack.get() ?: ArrayDeque<Trace>().also { stack.set(it) }
              val parent = calls.lastOrNull()
              val view = when {
                label == "loadUrl" -> param.thisObject
                label in callbackNames -> param.args.firstOrNull()
                else -> null
              }
              val nav = synchronized(pages) {
                if (view == null) null else {
                  val old = pages[view]
                  val newLoad = label == "loadUrl" && (parent == null || parent.nav != old?.id)
                  val newStart = label == "onPageStarted" && (old == null || old.phase == "finished")
                  if (old == null || newLoad || newStart) {
                    Navigation(serial.incrementAndGet(), SystemClock.elapsedRealtime(), "pending").also { pages[view] = it }
                  } else old
                }
              }
              val trace = Trace(serial.incrementAndGet(), parent?.id, nav?.id ?: parent?.nav, SystemClock.elapsedRealtimeNanos(), label)
              calls.addLast(trace)
              if (label == "loadUrl" && nav != null && parent?.nav != nav.id)
                event("NAV_REQUEST nav=${nav.id} call=${trace.id} view=${System.identityHashCode(view)}")
            }
            after { param ->
              val calls = stack.get()
              val trace = calls?.removeLastOrNull()
              if (calls?.isEmpty() == true) stack.remove()
              if (trace != null) {
                val count = counts.computeIfAbsent(key) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
                val error = param.throwable
                val result = param.result
                val elapsed = (SystemClock.elapsedRealtimeNanos() - trace.start) / 1000
                val status = if (error != null) "exception:${error.javaClass.simpleName}" else if (result is Boolean) result.toString() else "completed"
                if (detail || count <= 10 || count % 100 == 0 || error != null) {
                  diag("$key call=${trace.id} parent=${trace.parent ?: "-"} nav=${trace.nav ?: "-"} argc=${param.args.size} declared=${method.returnType.name} actual=${result?.javaClass?.name ?: "null"} result=$status elapsed_us=$elapsed count=$count")
                }
                if (label in callbackNames && calls?.any { it.method == label && it.nav == trace.nav } != true) {
                  val view = param.args.firstOrNull()
                  val nav = synchronized(pages) {
                    val n = if (view != null) pages[view] else null
                    if (label == "onPageStarted") n?.phase = "started"
                    if (label == "onPageFinished") n?.phase = "finished"
                    n
                  }
                  val age = nav?.let { SystemClock.elapsedRealtime() - it.started } ?: -1
                  // Callback codes only; no URL, request data, error descriptions or response bodies.
                  val code = if (label == "onReceivedError") {
                    (param.args.getOrNull(1) as? Int) ?: (param.args.lastOrNull() as? android.webkit.WebResourceError)?.errorCode
                  } else if (label == "onReceivedHttpError") {
                    (param.args.lastOrNull() as? android.webkit.WebResourceResponse)?.statusCode
                  } else null
                  event("CALLBACK name=$label nav=${trace.nav ?: "-"} call=${trace.id} age_ms=$age code=${code ?: "unknown"} status=$status")
                }
                if (label == "loadUrl" && error != null) event("NAV_DISPATCH_ERROR nav=${trace.nav ?: "-"} call=${trace.id} status=$status")
              }
              if (label == "setWebViewClient" && param.throwable == null) {
                var client: Class<*>? = param.args.firstOrNull()?.javaClass
                while (client != null && client != Any::class.java) {
                  observeType(client, *callbackNames)
                  client = client.superclass
                }
              }
            }
          }
          Log.i("[WebUnlock] Installed $key argc=${method.parameterCount} return=${method.returnType.name}")
        }.onFailure {
          installed.remove(method)
          Log.w("[WebUnlock] Hook failed: $key ${it.javaClass.simpleName}")
        }
      }
    }.onFailure { Log.w("[WebUnlock] Unable to inspect ${type.name}") }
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

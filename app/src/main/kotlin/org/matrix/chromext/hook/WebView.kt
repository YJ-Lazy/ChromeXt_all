package org.matrix.chromext.hook

import android.app.Activity
import android.net.Uri
import android.os.Build
import android.os.Handler
import java.lang.ref.WeakReference
import org.matrix.chromext.Chrome
import org.matrix.chromext.Listener
import org.matrix.chromext.script.Local
import org.matrix.chromext.script.ScriptDbManager
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.findField
import org.matrix.chromext.utils.findMethod
import org.matrix.chromext.utils.hookAfter
import org.matrix.chromext.utils.hookBefore
import org.matrix.chromext.utils.invokeMethod

object WebViewHook : BaseHook() {

  var ViewClient: Class<*>? = null
  var ChromeClient: Class<*>? = null
  var WebView: Class<*>? = null
  val records = mutableListOf<WeakReference<Any>>()

  fun evaluateJavascript(code: String?, view: Any?) {
    val webView = (view ?: Chrome.getTab())
    if (Chrome.packageName == "com.quark.browser" && webView is android.webkit.WebView) {
      if (!code.isNullOrEmpty()) Handler(webView.context.mainLooper).post {
        if (WebUnlockViewer.canEvaluate(webView)) {
          runCatching { webView.evaluateJavascript(code, null) }
              .onFailure { Log.ex(it, "[CX-VIEWER] callback evaluation failed") }
        }
      }
      return
    }
    if (code != null && code.length > 0 && webView != null) {
      val webSettings = webView.invokeMethod { name == "getSettings" }
      if (webSettings?.invokeMethod { name == "getJavaScriptEnabled" } == true)
          Handler(Chrome.getContext().mainLooper).post {
            if (Chrome.packageName == "com.quark.browser") {
              Log.d("UC/U4 evaluateJavascript requested (${code.length} chars)")
            }
            runCatching {
              webView.invokeMethod(code, null) {
                name == "evaluateJavascript" && parameterCount == 2 &&
                    parameterTypes[0] == String::class.java
              }
            }.onFailure { Log.ex(it, "JavaScript evaluation dispatch failed") }
          }
    }
  }

  private fun onUpdateUrl(url: String, view: Any?) {
    if (url.startsWith("javascript") || view == null) return
    Chrome.updateTab(view)
    ScriptDbManager.invokeScript(url, view)
  }

  private val ucMethods = mutableSetOf<java.lang.reflect.Method>()
  private val ucClientViews = java.util.WeakHashMap<Any, WeakReference<Any>>()

  private fun handleConsoleMessage(chromeClient: Any, consoleMessage: Any) {
    val messageLevel = consoleMessage.invokeMethod { name == "messageLevel" }
    val sourceId = consoleMessage.invokeMethod { name == "sourceId" } as String
    val lineNumber = consoleMessage.invokeMethod { name == "lineNumber" }
    val message = consoleMessage.invokeMethod { name == "message" } as String
    if (messageLevel.toString() == "TIP" &&
        sourceId.startsWith("local://ChromeXt/init") &&
        lineNumber == Local.anchorInChromeXt) {
      val webView =
          if (Chrome.packageName == "com.quark.browser") {
            synchronized(ucClientViews) { ucClientViews[chromeClient]?.get() }
          } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            records
                .find {
                  if (Chrome.isQihoo) {
                    val mProvider = findField(WebView!!) { name == "mProvider" }
                    mProvider.get(it.get())
                  } else {
                    it.get()
                  }
                      ?.invokeMethod { name == "getWebChromeClient" } == chromeClient
                }
                ?.get()
          } else Chrome.getTab()
      if (Chrome.packageName == "com.quark.browser") {
        // UC/U4 dispatches through the authenticated evaluation callback instead.
        return
      }
      Listener.startAction(message, webView, chromeClient, sourceId)
    } else {
      if (Chrome.packageName != "com.quark.browser" ||
          message.startsWith("VM_PROBE") || message.startsWith("[CX-") ||
          messageLevel.toString() == "ERROR") {
        Log.d(messageLevel.toString() + ": [${sourceId}@${lineNumber}] ${message.take(500)}")
      }
    }
  }

  private val navigationMethods = mutableSetOf<java.lang.reflect.Method>()

  private fun navigationUrl(value: Any?): String? {
    if (value is String) return value
    if (value == null) return null
    return runCatching {
      value.javaClass.methods.firstOrNull {
        it.name == "getUrl" && it.parameterCount == 0
      }?.invoke(value)?.toString()
    }.getOrNull()
  }

  private fun isHttpNavigation(value: Any?): Boolean {
    val url = navigationUrl(value) ?: return false
    val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
    return scheme == "http" || scheme == "https"
  }

  private fun navigationScheme(value: Any?): String =
      navigationUrl(value)?.let { runCatching { Uri.parse(it).scheme?.lowercase() }.getOrNull() }
          ?: "unknown"

  private fun readNavigationProperty(value: Any?, getter: String): String? = runCatching {
    value?.javaClass?.methods?.firstOrNull { it.name == getter && it.parameterCount == 0 }
        ?.invoke(value)?.toString()
  }.getOrNull()

  private fun navigationDetail(method: java.lang.reflect.Method, args: Array<Any?>, result: Any?): String =
      when (method.name) {
        "onReceivedError" -> {
          val error = args.firstOrNull { readNavigationProperty(it, "getErrorCode") != null }
          val code = readNavigationProperty(error, "getErrorCode")
              ?: args.filterIsInstance<Int>().firstOrNull()?.toString()
          if (code == null) "" else " errorCode=$code"
        }
        "onReceivedHttpError" -> {
          val response = args.firstOrNull { readNavigationProperty(it, "getStatusCode") != null }
          val status = readNavigationProperty(response, "getStatusCode")
          if (status == null) "" else " httpStatus=$status"
        }
        "onReceivedSslError" -> {
          val error = args.firstOrNull { readNavigationProperty(it, "getPrimaryError") != null }
          val primary = readNavigationProperty(error, "getPrimaryError")
          if (primary == null) "" else " sslPrimaryError=$primary"
        }
        "onSafeBrowsingHit" -> " threatType=${args.lastOrNull() ?: "unknown"}"
        "shouldInterceptRequest" -> {
          val request = args.firstOrNull {
            readNavigationProperty(it, "isForMainFrame") != null ||
                readNavigationProperty(it, "getIsForMainFrame") != null
          }
          val mainFrame = readNavigationProperty(request, "isForMainFrame")
              ?: readNavigationProperty(request, "getIsForMainFrame") ?: "unknown"
          " intercepted=${result != null} mainFrame=$mainFrame " +
              "response=${result?.javaClass?.simpleName ?: "null"}"
        }
        "onRenderProcessGone" -> " didCrash=${readNavigationProperty(args.lastOrNull(), "didCrash") ?: "unknown"}"
        else -> ""
      }

  private fun observeNavigation(type: Class<*>, names: Set<String>) {
    var current: Class<*>? = type
    while (current != null && current != Any::class.java) {
      val methods = runCatching { current!!.declaredMethods }.getOrDefault(emptyArray())
      for (method in methods) {
        if (method.name !in names || java.lang.reflect.Modifier.isAbstract(method.modifiers)) continue
        if (!synchronized(navigationMethods) { navigationMethods.add(method) }) continue
        runCatching {
          if (method.name == "shouldOverrideUrlLoading" &&
              method.returnType == Boolean::class.javaPrimitiveType) {
            // Skip the browser's HTTP(S) restriction handler before it can replace the
            // requested page. Non-web schemes retain Quark's native handling.
            method.hookBefore { param ->
              val target = param.args.getOrNull(1)
              val http = Chrome.packageName == "com.quark.browser" &&
                  param.args.size >= 2 && isHttpNavigation(target)
              val bypass = http && WebUnlockExtension.isEnabled()
              val blockPage = bypass &&
                  WebUnlockExtension.shouldCancelBlockPageNavigation(target)
              Log.i("[WebUnlock] navigation shouldOverrideUrlLoading " +
                  "class=${method.declaringClass.name} scheme=${navigationScheme(target)} " +
                  "http=$http action=${when { !bypass -> "native"; blockPage -> "cancel-quark-block-page"; else -> "bypass" }}")
              if (bypass) param.result = blockPage
            }
          } else if (method.name == "shouldInterceptRequest" &&
              !method.returnType.isPrimitive && method.returnType != Void.TYPE) {
            // UC/U4 can replace an HTTP(S) resource with a synthetic WebResourceResponse.
            // Returning null from shouldInterceptRequest restores normal WebView networking.
            // Apply this to main-frame and subresource requests; the live switch restores the
            // original Quark response unchanged when disabled.
            method.hookAfter { param ->
              // Both UC overloads place the requested URL/request at argument 1;
              // argument 0 is the WebView's current URL and must not be used here.
              val target = param.args.getOrNull(1)
              if (Chrome.packageName == "com.quark.browser" &&
                  WebUnlockExtension.isEnabled() &&
                  isHttpNavigation(target) && param.throwable == null && param.result != null) {
                param.result = null
              }
            }
          } else {
            method.hookAfter { param ->
              val target = param.args.firstOrNull { isHttpNavigation(it) }
                  ?: param.args.firstOrNull { navigationUrl(it) != null }
              val scheme = navigationScheme(target)
              val result = when {
                param.throwable != null -> "error:${param.throwable?.javaClass?.simpleName}"
                method.returnType == Boolean::class.javaPrimitiveType -> param.result?.toString() ?: "unknown"
                else -> param.result?.javaClass?.simpleName ?: "completed"
              }
              Log.i("[WebUnlock] navigation ${method.declaringClass.simpleName}#${method.name} " +
                  "scheme=$scheme result=$result${navigationDetail(method, param.args, param.result)}")
            }
          }
        }.onFailure { Log.d("[CX-NAV] unavailable: ${method.name}") }
      }
      current = current.superclass
    }
  }

  private fun hookUcWebViewClient(clientClass: Class<*>) {
    observeNavigation(clientClass, setOf("shouldOverrideUrlLoading", "onPageStarted",
        "onPageFinished", "onReceivedError", "onReceivedHttpError",
        "onReceivedSslError", "onSafeBrowsingHit", "doUpdateVisitedHistory",
        "onPageCommitVisible", "shouldInterceptRequest", "onRenderProcessGone"))
    val started = findMethod(clientClass, true) {
          name == "onPageStarted" && parameterCount == 3
        }
    if (ucMethods.add(started)) started.hookAfter {
          if (it.args.size >= 2 && it.args[1] is String) {
            Log.d("UC/U4 onPageStarted callback received")
            QuarkBridge.pageStarted(it.args[0], it.args[1] as String)
          }
        }
    runCatching {
      val finished = findMethod(clientClass, true) { name == "onPageFinished" && parameterCount == 2 }
      if (ucMethods.add(finished)) finished.hookAfter {
            Log.d("UC/U4 onPageFinished callback received")
            if (it.args.size >= 2 && it.args[1] is String) {
              QuarkBridge.pageFinished(it.args[0], it.args[1] as String)
            }
          }
    }.onFailure { Log.ex(it, "Unable to hook UC/U4 onPageFinished") }
  }

  private fun hookUcWebChromeClient(clientClass: Class<*>) {
    runCatching {
      val console = findMethod(clientClass, true) { name == "onConsoleMessage" && parameterCount == 1 }
      if (ucMethods.add(console)) console.hookAfter { handleConsoleMessage(it.thisObject, it.args[0]) }
    }.onFailure { Log.ex(it, "Unable to hook UC/U4 onConsoleMessage") }
  }

  override fun init() {

    // Quark replaces WebChromeClient with app-specific subclasses. Hook the concrete
    // client instance when it is attached instead of only hooking the UC base class.
    if (Chrome.packageName != "com.quark.browser") {
      findMethod(ChromeClient!!, true) { name == "onConsoleMessage" && parameterCount == 1 }
          .hookAfter { handleConsoleMessage(it.thisObject, it.args[0]) }
    }

    findMethod(WebView!!) { name == "setWebChromeClient" }
        .hookAfter {
          val webView = it.thisObject
          records.removeAll(records.filter { it.get() == null || it.get() == webView })
          val client = it.args[0]
          if (client != null) {
            records.add(WeakReference(webView))
            if (Chrome.packageName == "com.quark.browser") {
              synchronized(ucClientViews) {
                ucClientViews.entries.removeAll { it.value.get() == null || it.value.get() === webView }
                ucClientViews[client] = WeakReference(webView)
              }
              hookUcWebChromeClient(client.javaClass)
            }
          }
        }

    if (Chrome.packageName == "com.quark.browser") {
      observeNavigation(WebView!!, setOf("loadUrl", "postUrl", "reload", "goBack", "goForward", "stopLoading"))
      findMethod(WebView!!) { name == "setWebViewClient" }
          .hookAfter {
            val client = it.args.firstOrNull()
            if (client != null) hookUcWebViewClient(client.javaClass)
          }
    }

    findMethod(WebView!!) { name == "onAttachedToWindow" }
        .hookAfter {
          Chrome.updateTab(it.thisObject)
          if (Chrome.packageName == "com.quark.browser") QuarkBridge.resume(it.thisObject)
        }

    if (Chrome.packageName != "com.quark.browser") {
      findMethod(ViewClient!!, true) { name == "onPageStarted" }
          // public void onPageStarted (WebView view, String url, Bitmap favicon)
          .hookAfter {
            if (Chrome.isQihoo && it.thisObject::class.java.declaredMethods.size > 1)
                return@hookAfter
            onUpdateUrl(it.args[1] as String, it.args[0])
          }
    }

    findMethod(Activity::class.java) { name == "onStop" }
        .hookBefore { ScriptDbManager.updateScriptStorage() }
    isInit = true
  }
}

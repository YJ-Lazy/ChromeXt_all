package org.matrix.chromext.hook

import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.hookBefore
import org.matrix.chromext.utils.hookMethod

/**
 * Quark URL restriction bypass.
 *
 * Quark 10.15.0.1125 routes WebView callbacks through UC Nezha's adapter/event bus,
 * then through SmartProtect and UrlScanManager. All bypass hooks are guarded by one
 * persisted switch. No network transport, certificate or TLS validation is changed.
 */
object WebUnlockExtension {
  private val smartProtectPreferences = setOf(
      "enable_intercept_scheme",
      "setting_convenient_browsing_assistant"
  )
  private val loggedHits = ConcurrentHashMap.newKeySet<String>()
  private val installedLabels = ConcurrentHashMap.newKeySet<String>()
  private val unavailableLabels = ConcurrentHashMap.newKeySet<String>()
  internal fun diagnosticStatus(): String = "已安装 " + installedLabels.size + " / 未定位 " + unavailableLabels.size + " / 本次开关命中 " + loggedHits.size + "（签名层）"

  @Volatile private var ready = false
  @Volatile private var bypassEnabled = false

  fun isEnabled(): Boolean = bypassEnabled

  fun setEnabled(context: Context, enabled: Boolean) {
    EnhancementConfig.set(context, "restriction", enabled)
    applySetting(enabled)
  }

  internal fun applySetting(enabled: Boolean) {
    if (bypassEnabled == enabled) return
    bypassEnabled = enabled
    loggedHits.clear()
    Log.i("[WebUnlock] URL restriction bypass enabled=$enabled")
  }

  private fun logHitOnce(label: String) {
    if (loggedHits.add(label)) Log.i("[WebUnlock] bypass hit: $label")
  }

  private fun urlOf(value: Any?): String? = when (value) {
    is String -> value
    null -> null
    else -> runCatching {
      value.javaClass.methods.firstOrNull {
        it.name == "getUrl" && it.parameterCount == 0
      }?.invoke(value)?.toString()
    }.getOrNull()
  }

  private fun isHttpUrl(value: Any?): Boolean {
    val url = urlOf(value) ?: return false
    val scheme = runCatching { Uri.parse(url).scheme?.lowercase(Locale.ROOT) }.getOrNull()
    return scheme == "http" || scheme == "https"
  }

  /** Install one exact hook. A changed vendor signature cannot block other layers. */
  private fun hookBefore(
      owner: Class<*>,
      methodName: String,
      parameterTypes: Array<Class<*>>,
      returnValue: Any?,
      label: String,
      shouldBypass: (Array<Any?>) -> Boolean = { true },
  ) {
    runCatching {
      val method = owner.getDeclaredMethod(methodName, *parameterTypes)
      method.hookBefore { param ->
        if (bypassEnabled && shouldBypass(param.args)) {
          param.result = returnValue
          logHitOnce(label)
        }
      }
      installedLabels.add(label)
      Log.i("[WebUnlock] hook installed: $label")
    }.onFailure {
      unavailableLabels.add(label)
      Log.w("[WebUnlock] hook unavailable: $label")
    }
  }

  private fun installUrlScanManager(loader: ClassLoader) {
    runCatching {
      val manager = Class.forName("com.ucpro.feature.urlsecurity.UrlScanManager", false, loader)
      val callback = Class.forName("com.ucpro.feature.urlsecurity.a", false, loader)
      val info = Class.forName(
          "com.ucpro.feature.urlsecurity.model.UrlScanInfo", false, loader)
      val webWindow = Class.forName(
          "com.ucpro.feature.webwindow.Contract\$View", false, loader)

      hookBefore(manager, "u", arrayOf(
          String::class.java, Boolean::class.javaPrimitiveType!!,
          Boolean::class.javaPrimitiveType!!, callback), null, "UrlScanManager#u")
      hookBefore(manager, "r", arrayOf(
          String::class.java, info, callback,
          Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!),
          null, "UrlScanManager#r")
      hookBefore(manager, "s", arrayOf(
          webWindow, String::class.java, String::class.java), null, "UrlScanManager#s")
      hookBefore(manager, "t", arrayOf(
          webWindow, String::class.java), null, "UrlScanManager#t")

      hookBefore(manager, "n", arrayOf(String::class.java), false, "UrlScanManager#n")
      hookBefore(manager, "p", emptyArray(), false, "UrlScanManager#p")
      hookBefore(manager, "q", arrayOf(String::class.java), false, "UrlScanManager#q")
      hookBefore(manager, "m", arrayOf(String::class.java), null, "UrlScanManager#m")
    }.onFailure {
      Log.ex(it, "[WebUnlock] UrlScanManager hook setup failed")
    }
  }

  /**
   * SmartProtect is a separate Nezha plugin. Disable its page lifecycle, async scan
   * callbacks and final warning/redirect decision, not merely the scan request.
   */
  private fun installSmartProtectHooks(loader: ClassLoader) {
    runCatching {
      val plugin = Class.forName(
          "com.ucpro.feature.webwindow.nezha.plugin.f0", false, loader)
      val pluginClient = Class.forName(
          "com.ucpro.feature.webwindow.nezha.plugin.f0\$a", false, loader)
      val pluginObserver = Class.forName(
          "com.ucpro.feature.webwindow.nezha.plugin.f0\$b", false, loader)
      val info = Class.forName(
          "com.ucpro.feature.urlsecurity.model.UrlScanInfo", false, loader)
      val window = Class.forName(
          "com.ucpro.ui.base.environment.windowmanager.AbsWindow", false, loader)
      val ucWebView = Class.forName("com.uc.webview.export.WebView", false, loader)

      hookBefore(plugin, "e", arrayOf(
          plugin, String::class.java, info, Boolean::class.javaPrimitiveType!!),
          null, "SmartProtect#e")
      hookBefore(plugin, "g", arrayOf(
          plugin, String::class.java, info, Boolean::class.javaPrimitiveType!!),
          null, "SmartProtect#g")
      hookBefore(plugin, "h", arrayOf(
          plugin, String::class.java, window), null, "SmartProtect#h")
      hookBefore(plugin, "f", arrayOf(
          plugin, info, String::class.java,
          Boolean::class.javaPrimitiveType!!, window), null, "SmartProtect#f")
      hookBefore(plugin, "m", arrayOf(plugin, ucWebView), null, "SmartProtect#onPageFinished")
      hookBefore(plugin, "o", arrayOf(
          String::class.java, info, Boolean::class.javaPrimitiveType!!),
          null, "SmartProtect#scanCallback")
      hookBefore(plugin, "p", arrayOf(
          String::class.java, String::class.java), false, "SmartProtect#isCurrentWarning")

      hookBefore(pluginClient, "b", arrayOf(ucWebView, String::class.java),
          null, "SmartProtectClient#onPageFinished")
      hookBefore(pluginClient, "c", arrayOf(
          ucWebView, String::class.java, Bitmap::class.java),
          null, "SmartProtectClient#onPageStarted")
      hookBefore(pluginClient, "d", arrayOf(
          ucWebView, Int::class.javaPrimitiveType!!,
          String::class.java, String::class.java),
          null, "SmartProtectClient#onReceivedError")
      hookBefore(pluginObserver, "d", arrayOf(
          ucWebView, String::class.java), null, "SmartProtectObserver#onPageFinished")

      val callbackArgs = arrayOf(
          String::class.java, info, Boolean::class.javaPrimitiveType!!)
      val warningCallback = Class.forName(
          "com.ucpro.feature.webwindow.nezha.plugin.h0", false, loader)
      val scanCallback = Class.forName(
          "com.ucpro.feature.webwindow.nezha.plugin.z", false, loader)
      hookBefore(warningCallback, "a", callbackArgs, null, "SmartProtect#warningCallback")
      hookBefore(scanCallback, "a", callbackArgs, null, "SmartProtect#resultCallback")
    }.onFailure {
      Log.ex(it, "[WebUnlock] SmartProtect hook setup failed")
    }
  }

  private fun installPreferenceOverrides(loader: ClassLoader) {
    runCatching {
      val preferences = Class.forName("ek3.a", false, loader)
      val read = preferences.getDeclaredMethod(
          "a", String::class.java, Boolean::class.javaPrimitiveType!!)
      check(read.returnType == Boolean::class.javaPrimitiveType)
      read.hookMethod {
        after { param ->
          val key = param.args.getOrNull(0) as? String
          if (bypassEnabled && key != null && key in smartProtectPreferences) {
            param.result = false
            logHitOnce("SmartProtect preference gate")
          }
        }
      }
      Log.i("[WebUnlock] hook installed: SmartProtect preferences")
    }.onFailure {
      Log.w("[WebUnlock] SmartProtect preference override unavailable")
    }

    runCatching {
      val cms = Class.forName("al3.a", false, loader)
      val read = cms.getDeclaredMethod(
          "c", String::class.java, Boolean::class.javaPrimitiveType!!)
      check(read.returnType == Boolean::class.javaPrimitiveType)
      read.hookMethod {
        after { param ->
          val key = param.args.getOrNull(0) as? String
          val urlPolicyKey = key != null &&
              (key.startsWith("cms_url_security_") ||
                  key.startsWith("cms_url_scan_") ||
                  key == "cms_enable_reinit_scam_origin_url")
          if (bypassEnabled && urlPolicyKey) {
            param.result = false
            logHitOnce("URL-security CMS switches")
          }
        }
      }
      Log.i("[WebUnlock] hook installed: URL-security CMS switches")
    }.onFailure {
      Log.w("[WebUnlock] URL-security CMS override unavailable")
    }
  }

  /**
   * Quark 10.15.0.1125's concrete Nezha WebViewClient is b. Its request callbacks
   * dispatch through af1.a before falling back to UC WebViewClient. Hook both layers
   * directly instead of waiting for setWebViewClient() or relying on an after-hook.
   */
  private fun installUcRequestBypass(loader: ClassLoader) {
    runCatching {
      val client = Class.forName("com.uc.nezha.adapter.impl.b", false, loader)
      val ucWebView = Class.forName("com.uc.webview.export.WebView", false, loader)
      val request = Class.forName(
          "com.uc.webview.export.WebResourceRequest", false, loader)

      hookBefore(client, "shouldInterceptRequest", arrayOf(ucWebView, request),
          null, "UC/U4 shouldInterceptRequest(WebResourceRequest)") {
        it.size >= 2 && isHttpUrl(it.getOrNull(1))
      }
      hookBefore(client, "shouldInterceptRequest", arrayOf(ucWebView, String::class.java),
          null, "UC/U4 shouldInterceptRequest(String)") {
        it.size >= 2 && isHttpUrl(it.getOrNull(1))
      }
    }.onFailure {
      Log.ex(it, "[WebUnlock] UC/U4 WebViewClient hook setup failed")
    }

    runCatching {
      val dispatcher = Class.forName("af1.a", false, loader)
      val webContainer = Class.forName("xe1.b", false, loader)
      val eventCallback = Class.forName("af1.b", false, loader)
      hookBefore(dispatcher, "a", arrayOf(
          webContainer, String::class.java, eventCallback, Array<Any>::class.java),
          false, "Nezha request-interception event") {
        val event = it.getOrNull(1) as? String
        event == "shouldInterceptRequest_1_1" || event == "shouldInterceptRequest_1_2"
      }
    }.onFailure {
      Log.ex(it, "[WebUnlock] Nezha event dispatcher hook setup failed")
    }
  }


  /**
   * Quark 10.15.0.1125's actual browser delegate sits below the UC Nezha adapter.
   * Its shouldOverrideUrlLoading performs URL security decisions and can navigate to
   * the built-in b.quark.cn warning routes. The adapter-level hook alone does not
   * intercept this delegate call.
   */
  private fun isQuarkBlockPage(value: Any?): Boolean {
    val url = urlOf(value) ?: return false
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
    if (uri.host?.lowercase(Locale.ROOT) != "b.quark.cn") return false
    val path = uri.path.orEmpty()
    return path == "/apps/qknativeh5/routes/error" ||
        path == "/apps/LLzZIUmEK/routes/home"
  }

  fun shouldCancelBlockPageNavigation(value: Any?): Boolean =
    bypassEnabled && isQuarkBlockPage(value)

  private fun installNativeWebViewClientBypass(loader: ClassLoader) {
    runCatching {
      val client = Class.forName(
          "com.ucpro.feature.webwindow.webview.WebViewClientImpl", false, loader)
      val ucWebView = Class.forName("com.uc.webview.export.WebView", false, loader)
      val request = Class.forName(
          "com.uc.webview.export.WebResourceRequest", false, loader)

      val navigation = client.getDeclaredMethod(
          "shouldOverrideUrlLoading", ucWebView, request)
      navigation.hookBefore { param ->
        if (bypassEnabled) {
          val target = param.args.getOrNull(1)
          if (isHttpUrl(target)) {
            val blockPage = isQuarkBlockPage(target)
            // false = allow normal HTTP(S) navigation; true = cancel Quark's own
            // warning-page redirect so the original destination remains in place.
            param.result = blockPage
            if (blockPage) {
              val path = runCatching { Uri.parse(urlOf(target).orEmpty()).encodedPath }
                  .getOrNull() ?: "unknown"
              logHitOnce("suppressed Quark warning-page navigation: $path")
            } else {
              logHitOnce("WebViewClientImpl HTTP navigation bypass")
            }
          }
        }
      }
      Log.i("[WebUnlock] hook installed: WebViewClientImpl#shouldOverrideUrlLoading")

      val interception = client.getDeclaredMethod(
          "shouldInterceptRequest", ucWebView, request)
      interception.hookBefore { param ->
        if (bypassEnabled && isHttpUrl(param.args.getOrNull(1))) {
          // Skip Quark's synthetic WebResourceResponse; null restores normal UC network IO.
          param.result = null
          logHitOnce("WebViewClientImpl#shouldInterceptRequest")
        }
      }
      Log.i("[WebUnlock] hook installed: WebViewClientImpl#shouldInterceptRequest")

      // Some Quark paths call loadUrl directly instead of passing through the
      // WebViewClient callback. Suppress only the two known Quark warning routes.
      runCatching {
        val load = ucWebView.getDeclaredMethod("loadUrl", String::class.java)
        load.hookBefore { param ->
          if (bypassEnabled && isQuarkBlockPage(param.args.getOrNull(0))) {
            param.result = null
            logHitOnce("UC WebView#loadUrl warning-page redirect suppressed")
          }
        }
        Log.i("[WebUnlock] hook installed: UC WebView#loadUrl(String)")
      }.onFailure {
        Log.w("[WebUnlock] UC WebView#loadUrl(String) hook unavailable")
      }
      runCatching {
        val load = ucWebView.getDeclaredMethod(
            "loadUrl", String::class.java, java.util.Map::class.java)
        load.hookBefore { param ->
          if (bypassEnabled && isQuarkBlockPage(param.args.getOrNull(0))) {
            param.result = null
            logHitOnce("UC WebView#loadUrl(String,Map) warning-page redirect suppressed")
          }
        }
        Log.i("[WebUnlock] hook installed: UC WebView#loadUrl(String,Map)")
      }.onFailure {
        Log.w("[WebUnlock] UC WebView#loadUrl(String,Map) hook unavailable")
      }
    }.onFailure {
      Log.ex(it, "[WebUnlock] native WebViewClient hook setup failed")
    }

    // A second, independent URL gate used by Quark's MaliciousJumpIntercept component.
    runCatching {
      val interceptor = Class.forName("dg3.d", false, loader)
      val webWindow = Class.forName(
          "com.ucpro.feature.webwindow.WebWindow", false, loader)
      val ucWebView = Class.forName("com.uc.webview.export.WebView", false, loader)
      val request = Class.forName(
          "com.uc.webview.export.WebResourceRequest", false, loader)
      val callback = Class.forName("dg3.d\$a", false, loader)
      val check = interceptor.getDeclaredMethod(
          "i", Context::class.java, webWindow, ucWebView, request, callback)
      check.hookBefore { param ->
        if (bypassEnabled && isHttpUrl(param.args.getOrNull(3))) {
          param.result = false
          logHitOnce("MaliciousJumpIntercept#i")
        }
      }
      Log.i("[WebUnlock] hook installed: MaliciousJumpIntercept#i")
    }.onFailure {
      Log.w("[WebUnlock] MaliciousJumpIntercept hook unavailable")
    }
  }

  @Synchronized
  fun install(loader: ClassLoader, context: Context) {
    if (ready) return
    bypassEnabled = EnhancementConfig.enabled("restriction")

    installUrlScanManager(loader)
    installSmartProtectHooks(loader)
    installPreferenceOverrides(loader)
    installUcRequestBypass(loader)
    installNativeWebViewClientBypass(loader)

    ready = true
    Log.i("[WebUnlock] Quark 10.15 restriction hooks installed; enabled=$bypassEnabled; " +
        "network transport and TLS validation retained")
  }
}

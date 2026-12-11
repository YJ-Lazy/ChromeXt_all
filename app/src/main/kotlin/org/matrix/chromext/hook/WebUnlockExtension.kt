package org.matrix.chromext.hook

import android.content.Context
import java.net.URI
import java.util.Locale
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.hookBefore
import org.matrix.chromext.utils.hookMethod

/**
 * Controls Quark's URL-security and SmartProtect interception paths.
 *
 * The switch suppresses URL scans, queued verdicts, warning UI and forbidden-page
 * redirects. Quark's original preference/CMS values are never changed: they are
 * shadowed only while bypassEnabled is true, so turning the switch off restores
 * the native behavior immediately. Network transport and TLS validation are untouched.
 */
object WebUnlockExtension {
  private const val PREFS_NAME = "ChromeXt"
  private const val PREF_BYPASS = "quark_url_restriction_bypass"

  private val smartProtectPreferences = setOf(
      "enable_intercept_scheme",
      "setting_convenient_browsing_assistant"
  )

  @Volatile private var ready = false
  @Volatile private var bypassEnabled = true

  fun isEnabled(): Boolean = bypassEnabled

  fun setEnabled(context: Context, enabled: Boolean) {
    bypassEnabled = enabled
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit().putBoolean(PREF_BYPASS, enabled).apply()
    Log.i("[WebUnlock] URL restriction bypass enabled=$enabled")
  }

  private fun schemeOf(value: Any?): String =
      runCatching {
        URI((value as? String)?.trim() ?: "").scheme?.lowercase(Locale.ROOT)
      }.getOrNull() ?: "unknown"

  /**
   * SmartProtect has a separate preference gate from UrlScanManager. Shadow only
   * these two URL-interception preferences; never modify the saved native values.
   */
  private fun installSmartProtectPreferenceOverrides(loader: ClassLoader) {
    runCatching {
      val preferences = Class.forName("ek3.a", false, loader)
      val read = preferences.getDeclaredMethod(
          "a", String::class.java, Boolean::class.javaPrimitiveType!!)
      check(read.returnType == Boolean::class.javaPrimitiveType)
      read.hookMethod {
        after { param ->
          val key = param.args.getOrNull(0) as? String
          if (bypassEnabled && key != null && key in smartProtectPreferences) param.result = false
        }
      }
    }.onFailure {
      Log.w("[WebUnlock] SmartProtect preference override unavailable: ${it.javaClass.simpleName}")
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
              (key.startsWith("cms_url_security_") || key.startsWith("cms_url_scan_"))
          if (bypassEnabled && urlPolicyKey) param.result = false
        }
      }
    }.onFailure {
      Log.w("[WebUnlock] URL-security CMS override unavailable: ${it.javaClass.simpleName}")
    }
  }

  /** Suppress any late verdict/UI callback that was queued before the switch changed. */
  private fun installWarningUiBypass(loader: ClassLoader) {
    runCatching {
      val plugin = Class.forName(
          "com.ucpro.feature.webwindow.nezha.plugin.f0", false, loader)
      val info = Class.forName(
          "com.ucpro.feature.urlsecurity.model.UrlScanInfo", false, loader)
      val window = Class.forName(
          "com.ucpro.ui.base.environment.windowmanager.AbsWindow", false, loader)

      // f0.f(UrlScanInfo, URL, ...) is the final SmartProtect warning/redirect decision.
      val showWarning = plugin.getDeclaredMethod(
          "f", plugin, info, String::class.java,
          Boolean::class.javaPrimitiveType!!, window)
      check(showWarning.returnType == Void.TYPE)
      showWarning.hookBefore { param ->
        if (bypassEnabled) param.result = null
      }

      // f0.o(...) forwards asynchronous scan results to the current WebWindow.
      val deliverVerdict = plugin.getDeclaredMethod(
          "o", String::class.java, info, Boolean::class.javaPrimitiveType!!)
      check(deliverVerdict.returnType == Void.TYPE)
      deliverVerdict.hookBefore { param ->
        if (bypassEnabled) param.result = null
      }
    }.onFailure {
      Log.w("[WebUnlock] SmartProtect warning callback override unavailable: ${it.javaClass.simpleName}")
    }
  }

  @Synchronized
  fun install(loader: ClassLoader, context: Context) {
    if (ready) return
    bypassEnabled = runCatching {
      context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
          .getBoolean(PREF_BYPASS, true)
    }.getOrDefault(true)

    runCatching {
      // Signatures verified against the supplied Quark 10.15.0.1125 classes5.dex.
      val manager = Class.forName("com.ucpro.feature.urlsecurity.UrlScanManager", false, loader)
      val callback = Class.forName("com.ucpro.feature.urlsecurity.a", false, loader)
      val info = Class.forName(
          "com.ucpro.feature.urlsecurity.model.UrlScanInfo", false, loader)
      val webWindow = Class.forName(
          "com.ucpro.feature.webwindow.Contract\$View", false, loader)

      // u(String, boolean, boolean, callback): CMS, cache and remote URL-scan entry.
      val scan = manager.getDeclaredMethod(
          "u", String::class.java, Boolean::class.javaPrimitiveType!!,
          Boolean::class.javaPrimitiveType!!, callback)
      check(scan.returnType == Void.TYPE)

      // r(...) dispatches scan verdicts asynchronously to the active tab.
      val dispatch = manager.getDeclaredMethod(
          "r", String::class.java, info, callback,
          Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
      check(dispatch.returnType == Void.TYPE)

      // s(...) and t(...) are Quark's two native forbidden-page redirect paths.
      val redirectError = manager.getDeclaredMethod(
          "s", webWindow, String::class.java, String::class.java)
      val redirectForbidden = manager.getDeclaredMethod(
          "t", webWindow, String::class.java)
      check(redirectError.returnType == Void.TYPE && redirectForbidden.returnType == Void.TYPE)

      scan.hookBefore { param ->
        if (bypassEnabled) param.result = null
      }
      dispatch.hookBefore { param ->
        if (bypassEnabled) param.result = null
      }
      redirectError.hookBefore { param ->
        if (bypassEnabled) param.result = null
      }
      redirectForbidden.hookBefore { param ->
        if (bypassEnabled) param.result = null
      }

      // p()/q()/m() identify Quark's own block page and cached scan verdicts.
      val isDisplayingBlockPage = manager.getDeclaredMethod("p")
      val isBlockUrl = manager.getDeclaredMethod("q", String::class.java)
      val cachedVerdict = manager.getDeclaredMethod("m", String::class.java)
      check(isDisplayingBlockPage.returnType == Boolean::class.javaPrimitiveType)
      check(isBlockUrl.returnType == Boolean::class.javaPrimitiveType)
      check(cachedVerdict.returnType == info)

      isDisplayingBlockPage.hookMethod {
        after { param -> if (bypassEnabled) param.result = false }
      }
      isBlockUrl.hookMethod {
        after { param -> if (bypassEnabled) param.result = false }
      }
      cachedVerdict.hookMethod {
        after { param -> if (bypassEnabled) param.result = null }
      }

      installSmartProtectPreferenceOverrides(loader)
      installWarningUiBypass(loader)

      ready = true
      Log.i("[WebUnlock] URL-security + SmartProtect bypass installed; enabled=$bypassEnabled; " +
          "native network/TLS checks retained")
    }.onFailure {
      ready = false
      Log.ex(it, "[WebUnlock] URL-security bypass initialization failed")
    }
  }
}

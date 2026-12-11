package org.matrix.chromext.hook

import android.content.Context
import java.net.URI
import java.util.Locale
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.hookBefore

/**
 * Controls Quark's complete URL-security scan path.
 *
 * When enabled, new URL scans, queued verdict callbacks and the browser's own
 * forbidden-page redirects are suppressed. Disabling the switch leaves the
 * original Quark implementation untouched. Network transport and TLS validation
 * are not modified.
 */
object WebUnlockExtension {
  private const val PREFS_NAME = "ChromeXt"
  private const val PREF_BYPASS = "quark_url_restriction_bypass"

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

      // u(String, boolean, boolean, callback): the single entry point for CMS,
      // memory-cache and remote URL scans. Return early before any of them run.
      val scan = manager.getDeclaredMethod(
          "u", String::class.java, Boolean::class.javaPrimitiveType!!,
          Boolean::class.javaPrimitiveType!!, callback)
      check(scan.returnType == Void.TYPE)

      // r(...) dispatches scan verdicts to the active tab asynchronously. Suppress
      // already-queued verdicts as well, so they cannot replace the current page.
      val dispatch = manager.getDeclaredMethod(
          "r", String::class.java, info, callback,
          Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
      check(dispatch.returnType == Void.TYPE)

      // s(...) and t(...) are the two native redirect paths to Quark's forbidden page.
      val redirectError = manager.getDeclaredMethod(
          "s", webWindow, String::class.java, String::class.java)
      val redirectForbidden = manager.getDeclaredMethod(
          "t", webWindow, String::class.java)
      check(redirectError.returnType == Void.TYPE && redirectForbidden.returnType == Void.TYPE)

      scan.hookBefore { param ->
        if (bypassEnabled) {
          val scheme = schemeOf(param.args.firstOrNull())
          param.result = null
          Log.i("[WebUnlock] full URL scan suppressed scheme=$scheme")
        }
      }

      dispatch.hookBefore { param ->
        if (bypassEnabled) {
          param.result = null
          Log.i("[WebUnlock] pending URL verdict suppressed")
        }
      }

      redirectError.hookBefore { param ->
        if (bypassEnabled) {
          param.result = null
          Log.i("[WebUnlock] forbidden-page redirect suppressed method=s")
        }
      }

      redirectForbidden.hookBefore { param ->
        if (bypassEnabled) {
          param.result = null
          Log.i("[WebUnlock] forbidden-page redirect suppressed method=t")
        }
      }

      ready = true
      Log.i("[WebUnlock] full URL-security bypass installed; enabled=$bypassEnabled; " +
          "native network/TLS checks retained")
    }.onFailure {
      ready = false
      Log.ex(it, "[WebUnlock] full URL-security bypass unavailable")
    }
  }
}

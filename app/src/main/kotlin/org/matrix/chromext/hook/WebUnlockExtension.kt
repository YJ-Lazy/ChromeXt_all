package org.matrix.chromext.hook

import android.os.SystemClock
import java.net.URI
import java.util.Locale
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.hookMethod

/**
 * Bypass Quark's local CMS URL rules for all URL-scan requests.
 *
 * The scan callback, network decision path, warning handling and TLS validation remain native.
 * Only the local CMS rule list returned during UrlScanManager.u() is suppressed.
 */
object WebUnlockExtension {
  private data class ScanContext(val network: Boolean, val flag2: Boolean)

  @Volatile private var ready = false
  private val scanScope = ThreadLocal<ArrayDeque<ScanContext>>()
  private val scanStartedAt = ThreadLocal<ArrayDeque<Long>>()

  private fun schemeOf(value: Any?): String =
      runCatching {
        URI((value as? String)?.trim() ?: "").scheme?.lowercase(Locale.ROOT)
      }.getOrNull() ?: "unknown"

  // i() may expose internal state text; record only its shape, never its contents.
  private fun stateShape(value: Any?): String = when (value) {
    null -> "null"
    is String -> {
      val kind = when {
        value.isBlank() -> "blank"
        value.length <= 16 && value.all { it.isDigit() } -> "numeric"
        schemeOf(value) in setOf("http", "https") -> "url"
        else -> "text"
      }
      "$kind(len=${value.length})"
    }
    else -> value.javaClass.simpleName
  }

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
          val now = SystemClock.elapsedRealtime()
          val stack = scanScope.get() ?: ArrayDeque<ScanContext>().also { scanScope.set(it) }
          val context = ScanContext(
              param.args.getOrNull(1) == true,
              param.args.getOrNull(2) == true)
          stack.addLast(context)
          val times = scanStartedAt.get() ?: ArrayDeque<Long>().also { scanStartedAt.set(it) }
          times.addLast(now)
          runCatching {
            Log.i("[WebUnlock] UrlScanManager#u start scheme=${schemeOf(param.args.firstOrNull())} " +
                "network=${context.network} flag2=${context.flag2} " +
                "callback=${param.args.getOrNull(3)?.javaClass?.simpleName ?: "null"}")
          }
        }
        after { param ->
          val times = scanStartedAt.get()
          val started = times?.removeLastOrNull()
          if (times?.isEmpty() == true) scanStartedAt.remove()
          val stack = scanScope.get()
          stack?.removeLastOrNull()
          if (stack?.isEmpty() == true) scanScope.remove()
          runCatching {
            val elapsed = started?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
            val error = param.throwable?.javaClass?.simpleName ?: "none"
            Log.i("[WebUnlock] UrlScanManager#u returned dispatchMs=${elapsed ?: -1} error=$error")
          }
        }
      }

      cmsRules.hookMethod {
        after { param ->
          val context = scanScope.get()?.lastOrNull()
          if (context != null && param.throwable == null && param.result is List<*>) {
            val count = (param.result as List<*>).size
            // Replace only this method's returned value for the active scan; never mutate
            // Quark's stored CMS rules or affect calls made outside URL scanning.
            param.result = emptyList<Any>()
            Log.i("[WebUnlock] CMS local rules bypassed count=$count " +
                "network=${context.network} flag2=${context.flag2}")
          }
        }
      }

      ready = true

      runCatching {
        val state = manager.getDeclaredMethod("i")
        check(state.parameterCount == 0 && state.returnType == String::class.java)
        state.hookMethod {
          after { param ->
            runCatching {
              Log.i("[WebUnlock] UrlScanManager#i resultShape=${stateShape(param.result)} " +
                  "error=${param.throwable?.javaClass?.simpleName ?: "none"}")
            }
          }
        }
      }.onFailure {
        Log.w("[WebUnlock] UrlScanManager#i observer unavailable: ${it.javaClass.simpleName}")
      }

      runCatching {
        val protection = manager.getDeclaredMethod("p")
        check(protection.parameterCount == 0 && protection.returnType == Boolean::class.javaPrimitiveType)
        protection.hookMethod {
          after { param ->
            runCatching {
              Log.i("[WebUnlock] UrlScanManager#p enabled=${param.result == true} " +
                  "error=${param.throwable?.javaClass?.simpleName ?: "none"}")
            }
          }
        }
      }.onFailure {
        Log.w("[WebUnlock] UrlScanManager#p observer unavailable: ${it.javaClass.simpleName}")
      }

      Log.i("[WebUnlock] global CMS URL-rule bypass installed; native network/TLS checks retained")
    }.onFailure {
      ready = false
      Log.w("[WebUnlock] URL policy bypass unavailable: ${it.javaClass.simpleName}")
    }
  }
}

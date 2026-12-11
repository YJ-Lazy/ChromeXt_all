package org.matrix.chromext.hook

import android.content.Context
import android.os.SystemClock
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import org.matrix.chromext.utils.Log
import org.matrix.chromext.utils.hookMethod

/**
 * Bypass Quark's local CMS URL rules for all URL-scan requests.
 *
 * The scan callback, network decision path, warning handling and TLS validation remain native.
 * Only the local CMS rule list returned during UrlScanManager.u() is suppressed.
 */
object WebUnlockExtension {
  private const val PREFS_NAME = "ChromeXt"
  private const val PREF_BYPASS = "quark_url_restriction_bypass"

  @Volatile private var ready = false
  @Volatile private var bypassEnabled = true
  private val scanStartedAt = ThreadLocal<ArrayDeque<Long>>()

  fun isEnabled(): Boolean = bypassEnabled

  fun setEnabled(context: Context, enabled: Boolean) {
    bypassEnabled = enabled
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit().putBoolean(PREF_BYPASS, enabled).apply()
    Log.i("[WebUnlock] URL restriction bypass enabled=$enabled")
  }
  private val observedCallbackClasses = ConcurrentHashMap.newKeySet<Class<*>>()
  private val observedCallbackMethods = ConcurrentHashMap.newKeySet<Method>()

  private fun callbackValueShape(value: Any?): String = when (value) {
    null -> "null"
    is String -> "String(len=${value.length},scheme=${schemeOf(value)})"
    is Boolean -> "Boolean($value)"
    is Number -> "${value.javaClass.simpleName}($value)"
    is Collection<*> -> "${value.javaClass.simpleName}(size=${value.size})"
    is Map<*, *> -> "Map(size=${value.size})"
    else -> value.javaClass.name
  }

  private fun callbackMethodShape(method: Method): String =
      "${method.declaringClass.simpleName}#${method.name}(${method.parameterTypes.joinToString { it.simpleName }}):${method.returnType.simpleName}"

  /**
   * URL scans with network=true dispatch asynchronously. Observe the concrete callback
   * object so the eventual allow/block decision is visible instead of treating u()'s
   * short dispatch return as the end of the scan.
   */
  private fun observeCallback(callback: Any?) {
    if (callback == null) {
      Log.w("[WebUnlock] URL scan callback is null")
      return
    }
    val type = callback.javaClass
    if (!observedCallbackClasses.add(type)) return

    val signatures = mutableListOf<String>()
    var current: Class<*>? = type
    while (current != null && current != Any::class.java) {
      for (method in runCatching { current!!.declaredMethods }.getOrDefault(emptyArray())) {
        signatures.add(callbackMethodShape(method))
        if (Modifier.isAbstract(method.modifiers) || Modifier.isNative(method.modifiers) ||
            Modifier.isStatic(method.modifiers) || method.isSynthetic || method.isBridge ||
            method.name in setOf("toString", "hashCode", "equals", "finalize", "clone")) continue
        if (!observedCallbackMethods.add(method)) continue
        runCatching {
          method.hookMethod {
            before { param ->
              Log.i("[WebUnlock] scan callback enter ${callbackMethodShape(method)} " +
                  "args=${param.args.joinToString { callbackValueShape(it) }}")
            }
            after { param ->
              Log.i("[WebUnlock] scan callback exit ${callbackMethodShape(method)} " +
                  "result=${callbackValueShape(param.result)} " +
                  "error=${param.throwable?.javaClass?.simpleName ?: "none"}")
            }
          }
        }.onFailure {
          Log.w("[WebUnlock] callback hook unavailable ${callbackMethodShape(method)}: ${it.javaClass.simpleName}")
        }
      }
      current = current.superclass
    }
    Log.i("[WebUnlock] scan callback class=${type.name} " +
        "methods=${signatures.distinct().joinToString(";").take(1800)}")
  }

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
  fun install(loader: ClassLoader, context: Context) {
    if (ready) return
    bypassEnabled = runCatching {
      context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
          .getBoolean(PREF_BYPASS, true)
    }.getOrDefault(true)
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
          val network = param.args.getOrNull(1) == true
          val flag2 = param.args.getOrNull(2) == true
          runCatching { observeCallback(param.args.getOrNull(3)) }
              .onFailure { Log.w("[WebUnlock] callback observation failed: ${it.javaClass.simpleName}") }
          val times = scanStartedAt.get() ?: ArrayDeque<Long>().also { scanStartedAt.set(it) }
          times.addLast(now)
          runCatching {
            Log.i("[WebUnlock] UrlScanManager#u start scheme=${schemeOf(param.args.firstOrNull())} " +
                "network=$network flag2=$flag2 " +
                "callback=${param.args.getOrNull(3)?.javaClass?.simpleName ?: "null"}")
          }
        }
        after { param ->
          val times = scanStartedAt.get()
          val started = times?.removeLastOrNull()
          if (times?.isEmpty() == true) scanStartedAt.remove()
          runCatching {
            val elapsed = started?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
            val error = param.throwable?.javaClass?.simpleName ?: "none"
            Log.i("[WebUnlock] UrlScanManager#u returned dispatchMs=${elapsed ?: -1} error=$error")
          }
        }
      }

      cmsRules.hookMethod {
        after { param ->
          if (bypassEnabled && param.throwable == null && param.result is List<*>) {
            val count = (param.result as List<*>).size
            // Suppress the returned CMS rule list regardless of which thread requests it.
            // The original rule store is untouched; disabling the switch restores the
            // unmodified native result immediately.
            param.result = emptyList<Any>()
            Log.i("[WebUnlock] CMS local rules bypassed count=$count")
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

      Log.i("[WebUnlock] URL policy hook installed; bypassEnabled=$bypassEnabled; native network/TLS checks retained")
    }.onFailure {
      ready = false
      Log.w("[WebUnlock] URL policy bypass unavailable: ${it.javaClass.simpleName}")
    }
  }
}

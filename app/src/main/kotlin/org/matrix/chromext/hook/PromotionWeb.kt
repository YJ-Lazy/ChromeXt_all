package org.matrix.chromext.hook

import android.net.Uri
import java.lang.reflect.Executable
import org.matrix.chromext.utils.*

/** Match only the known Quark checkout promotion frontend. Other pages are unchanged. */
internal object PromotionWeb {
  fun install(loader: ClassLoader, register: (Executable, () -> Unhook) -> Unit) {
    val extension = Class.forName("com.uc.webview.export.extension.UCExtension", false, loader)
    val provider = Class.forName("com.uc.webview.export.extension.UCExtension\$InjectJSProvider", false, loader)
    val node = provider.getField("TYPE_HEAD_START_NODES").getInt(null)
    require(node == 16)
    val setter = extension.getDeclaredMethod("setInjectJSProvider", provider, Int::class.javaPrimitiveType!!)
    register(setter) { setter.hookAfter { param ->
      if (!EnhancementConfig.enabled("web")) return@hookAfter
      val instance = param.args.getOrNull(0) ?: return@hookAfter
      val mask = param.args.getOrNull(1) as? Int ?: return@hookAfter
      if (mask and node == 0) return@hookAfter
      runCatching {
        val get = instance.javaClass.getMethod("getJS", Int::class.javaPrimitiveType!!, String::class.java)
        require(get.returnType == String::class.java)
        register(get) { get.hookAfter { call ->
          if (!EnhancementConfig.enabled("web") || call.args.getOrNull(0) != node ||
              !matches(call.args.getOrNull(1) as? String)) return@hookAfter
          val original = call.result as? String ?: return@hookAfter
          if (!original.contains("__cxPromotionV1")) {
            call.result = "<script>" + script + "</script>" + original
            Log.i("[CX-ENHANCE] 推广页面注入已尝试（不代表前端规则命中）")
          }
        } }
      }.onFailure { Log.w("[CX-ENHANCE] popup provider unavailable") }
    } }
  }
  private fun matches(raw: String?): Boolean {
    if (raw == null || raw.length > 8192) return false
    val uri = Uri.parse(raw)
    return uri.scheme == "https" && uri.host == "b.quark.cn" && uri.userInfo == null &&
        uri.port in listOf(-1, 443) && uri.encodedPath == "/apps/quark_cloudcheckoutsvipplus/routes/qkvipfull"
  }

  // The frontend contract is version-specific. Verify the factory before changing behavior.
  private val script = """
    (() => {
      try {
        if (window !== top || location.origin !== 'https://b.quark.cn' ||
            location.pathname !== '/apps/quark_cloudcheckoutsvipplus/routes/qkvipfull' ||
            window.__cxPromotionV1) return;
        window.__cxPromotionV1 = true;
        const tag = Symbol('cx');
        function wrap(chunk) {
          const modules = chunk && chunk[1], fn = modules && modules[370];
          if (typeof fn !== 'function' || fn[tag]) return;
          const src = Function.prototype.toString.call(fn);
          let checksum = 2166136261;
          for (const c of src) checksum = Math.imul(checksum ^ c.charCodeAt(0), 16777619);
          if (src.length !== 4450 || (checksum >>> 0) !== 3236232683) return;
          const adapter = function(module) {
            const ret = Reflect.apply(fn, this, arguments);
            const api = module.exports;
            if (!api || typeof api.showModal !== 'function' || typeof api.closeModal !== 'function') return ret;
            const show = api.showModal;
            api.showModal = function(name, details) {
              const p = details || {};
              const promotion = name === 'BaBaUpdate' ||
                  (name === 'FcRedEnvelope' && [undefined, 'old'].includes(p.m_type)) ||
                  (name === 'RedEnvelopeIsAboutToExpire' && [undefined, 'invalid'].includes(p.m_type));
              if (!promotion || (p.stem === 'exit' && typeof p.onClose !== 'function'))
                return Reflect.apply(show, this, arguments);
              if (typeof p.onClose === 'function') p.onClose('iconClose');
            };
            return ret;
          };
          adapter[tag] = true;
          modules[370] = adapter;
        }
        const q = window.webpackJsonp || [];
        if (!Array.isArray(q)) return;
        const transform = (push) => function(...args) {
          for (const entry of args) { try { wrap(entry); } catch (_) {} }
          return Reflect.apply(push, this, args);
        };
        let delegate = transform(q.push);
        Object.defineProperty(q, 'push', { configurable: true,
          get: () => delegate, set: (next) => { if (typeof next === 'function') delegate = transform(next); } });
        q.forEach(wrap);
        window.webpackJsonp = q;
      } catch (_) {}
    })();
  """.trimIndent()
}

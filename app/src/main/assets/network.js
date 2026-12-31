function installNetworkModule(config) {
  "use strict";
  if (location.protocol !== "https:" || !config.hosts.includes(location.hostname)) return;

  // A shared dispatcher avoids stacking XHR event handlers when several modules apply.
  const key = Symbol.for("ScriptHub.network.v1");
  if (window[key]) return window[key](config);
  const modules = [];
  const log = message => console.info("[CX-NET] " + message);
  const allowed = (mod, url) => {
    try {
      const u = new URL(url);
      return u.protocol === "https:" && !u.username && !u.password && mod.hosts.includes(u.hostname);
    } catch { return false; }
  };
  const spawn = parts => {
    const url = URL.createObjectURL(new Blob(parts, {type: "text/javascript"}));
    try { return new Worker(url); }
    finally { URL.revokeObjectURL(url); }
  };

  // Keep potentially expensive user regexes off the UI thread. Disable a broken
  // matcher for this document instead of repeatedly delaying subsequent traffic.
  function matcher(rules) {
    const pending = new Map();
    let serial = 0, worker;
    function stop() {
      if (worker) worker.terminate();
      worker = null;
      for (const finish of pending.values()) finish([]);
      log("matcher unavailable");
    }
    try {
      worker = spawn([`
        let rules;
        onmessage = ({data}) => {
          if (data.rules) {
            const invalid = [];
            rules = data.rules.map((pattern,i) => {
              try {
                // JavaScript does not accept PCRE-style leading mode switches.
                const flags = pattern.match(/^[(][?]([ims]+)[)]/);
                return flags ? new RegExp(pattern.slice(flags[0].length), flags[1]) : new RegExp(pattern);
              }
              catch { invalid.push(i+1); return null; }
            });
            if (invalid.length) postMessage({invalid});
            return;
          }
          const hits = [];
          rules.forEach((re,i) => { if (re && re.test(data.url)) hits.push(i); });
          postMessage({id:data.id, hits});
        };`]);
      worker.onmessage = ({data}) => {
        if (data.invalid) log("invalid pattern in rule(s) " + data.invalid.join(", "));
        else pending.get(data.id)?.(data.hits);
      };
      worker.onerror = stop;
      worker.postMessage({rules:rules.map(r => r.pattern)});
    } catch { stop(); }
    return url => new Promise(resolve => {
      if (!worker || pending.size >= 100 || url.length > 16384) return resolve([]);
      const id = ++serial;
      const timer = setTimeout(stop, 500);
      pending.set(id, hits => {
        clearTimeout(timer);
        pending.delete(id);
        resolve(hits.map(i => rules[i]));
      });
      worker.postMessage({id, url});
    });
  }
  function register(mod) {
    if (modules.some(m => m.id === mod.id)) return;
    modules.push({...mod, match: matcher(mod.rules)});
    log("registered " + mod.rules.length + " rules");
  }
  Object.defineProperty(window, key, {value: register});
  register(config);

  // Executed inside a short-lived browser Worker. No native, GM or certificate APIs.
  function workerMain() {
    self.onmessage = ({data}) => {
      const values = new Map(data.values);
      const changes = new Map();
      function setValue(value, key) {
        if (typeof key !== "string" || key.length > 160 || changes.size >= 64) return false;
        const text = value == null ? null : String(value);
        if (text && text.length > 8192) return false;
        changes.set(key, text);
        if (text === null) values.delete(key); else values.set(key, text);
        return true;
      }
      const getValue = key => values.get(key) ?? null;
      const task = async input => {
        const req = typeof input === "string" ? {url:input} : input;
        const url = new URL(req.url);
        if (url.protocol !== "https:" || !data.hosts.includes(url.hostname)) throw new Error("domain");
        const res = await fetch(url, {method:req.method || "GET", headers:req.headers,
          body:req.body, redirect:"error", credentials:"omit"});
        return {status:res.status, statusCode:res.status, headers:Object.fromEntries(res.headers),
          body:await res.text()};
      };
      const http = {};
      for (const method of ["get","post","put","patch","delete","head","options"]) {
        http[method] = (input, callback) => task({
          ...(typeof input === "string" ? {url:input} : input), method:method.toUpperCase()
        }).then(res => callback(null,res,res.body), () => callback("fetch failed"));
      }
      let done = false;
      const notify = () => postMessage({notify:true});
      Object.assign(self, {
        $request:data.request, $response:data.response, $argument:data.argument,
        $prefs:{valueForKey:getValue, setValueForKey:setValue, removeValueForKey:key=>setValue(null,key)},
        $persistentStore:{read:getValue, write:setValue}, $task:{fetch:task}, $httpClient:http,
        $notification:{post:notify}, $notify:notify,
        $done(value) {
          if (done) return;
          done = true;
          postMessage({value:value || {}, changes:[...changes]});
        }
      });
      runModule();
    };
  }
  function execute(mod, rule, request, response) {
    return new Promise(resolve => {
      let worker, timer;
      const finish = (value, status) => {
        clearTimeout(timer);
        if (worker) worker.terminate();
        log(rule.phase + " " + status);
        resolve(value || {});
      };
      const storage = "ScriptHub.net:" + mod.id;
      let values = new Map();
      try {
        const saved = localStorage.getItem(storage);
        if (saved && saved.length <= 65536) values = new Map(JSON.parse(saved));
      } catch {}
      try {
        worker = spawn(["(",workerMain.toString(),")();\nfunction runModule(){\n",
                         mod.scripts[rule.index],"\n}"]);
        timer = setTimeout(() => finish(null,"timeout"),rule.timeout);
        worker.onerror = e => { e.preventDefault(); finish(null,"error"); };
        worker.onmessage = ({data}) => {
          if (data?.notify) { log("notification"); return; }
          try {
            if (data.changes?.length) {
              for (const [k,v] of data.changes) {
                if (v === null) values.delete(k); else values.set(k,v);
              }
              const next = JSON.stringify([...values]);
              if (next.length <= 65536) localStorage.setItem(storage,next);
            }
          } catch {}
          finish(data?.value,"done");
        };
        worker.postMessage({request,response,argument:rule.argument,hosts:mod.hosts,values:[...values]});
      } catch { finish(null,"unavailable"); }
    });
  }

  const size = s => new TextEncoder().encode(s).length;
  const maxBody = 1024 * 1024;
  const textual = type => !type || /^(text\/(?!event-stream)|application\/(?:[\w.+-]*json|[\w.+-]*xml|javascript|x-www-form-urlencoded)\b)/i.test(type);
  async function readText(message) {
    if (!message.body || !textual(message.headers.get("content-type")) ||
        Number(message.headers.get("content-length")) > maxBody) return;
    const reader = message.clone().body.getReader();
    const decoder = new TextDecoder("utf-8",{fatal:true});
    let total = 0, text = "", expired = false;
    const timer = setTimeout(() => { expired = true; reader.cancel().catch(()=>{}); },2000);
    try {
      while (true) {
        const {value,done} = await reader.read();
        if (done) return expired ? undefined : text + decoder.decode();
        total += value.byteLength;
        if (total > maxBody) return;
        text += decoder.decode(value,{stream:true});
      }
    } finally {
      clearTimeout(timer);
      reader.cancel().catch(()=>{});
    }
  }
  async function matches(url,phase) {
    const groups = await Promise.all(modules.map(async mod => {
      if (!allowed(mod,url) || !mod.rules.some(r=>r.phase === phase)) return [];
      const hits = await mod.match(url);
      return hits.filter(rule=>rule.phase === phase).map(rule=>({mod,rule}));
    }));
    return groups.flat();
  }
  async function apply(hits, req, res, body) {
    const target = res || req;
    let changed = false;
    for (const {mod,rule} of hits) {
      if (!allowed(mod,req.url) || (res && !allowed(mod,res.url))) continue;
      if (rule.body && (typeof body !== "string" || size(body) > rule.limit)) {
        log(rule.phase + (typeof body === "string" ? " skipped: body too large" : " skipped: body unavailable"));
        continue;
      }
      const view = {...target};
      if (rule.body) view.body = body;
      const patch = await execute(mod,rule,res ? req : view,res ? view : undefined);
      if (typeof patch.body === "string" && size(patch.body) <= maxBody) {
        body = patch.body;
        changed = true;
      }
      if (patch.headers && typeof patch.headers === "object") {
        target.headers = Object.fromEntries(new Headers(patch.headers));
        target.changedHeaders = true;
      }
      if (!res && patch.url && allowed(mod,patch.url) && new URL(patch.url).origin === new URL(req.url).origin) {
        req.url = new URL(patch.url).href;
      }
      if (res && (patch.status || patch.statusCode)) {
        const code = Number(String(patch.status || patch.statusCode).match(/\b[2-5]\d\d\b/)?.[0]);
        if (code) res.status = res.statusCode = code;
      }
    }
    if (changed) target.body = body;
  }

  const nativeFetch = window.fetch;
  window.fetch = async function(input,init) {
    let url;
    try { url = new URL(input instanceof Request ? input.url : input, document.baseURI).href; }
    catch { return nativeFetch.call(this,input,init); }
    if (!modules.some(mod=>allowed(mod,url))) return nativeFetch.call(this,input,init);
    let request = new Request(input,init);
    const req = {url:request.url, method:request.method, headers:Object.fromEntries(request.headers)};
    try {
      const hits = await matches(req.url,"request");
      if (hits.length) {
        const body = hits.some(h=>h.rule.body) ? (request.body ? await readText(request) : "") : undefined;
        await apply(hits,req,null,body);
        const changes = {};
        if (req.changedHeaders) changes.headers = req.headers;
        if (req.body !== undefined && !/^(GET|HEAD)$/.test(req.method)) changes.body = req.body;
        if (req.url !== request.url) {
          // ReadableStream request bodies require duplex and cannot always be replayed.
          if (!request.body || changes.body !== undefined) {
            request = new Request(req.url, {method:request.method, headers:request.headers,
              credentials:request.credentials, mode:request.mode, cache:request.cache,
              redirect:request.redirect, referrer:request.referrer, referrerPolicy:request.referrerPolicy,
              signal:request.signal, integrity:request.integrity, keepalive:request.keepalive, ...changes});
          } else req.url = request.url;
        } else if (Object.keys(changes).length) request = new Request(request,changes);
      }
    } catch { log("request fallback"); }
    // Never retry a transaction on rewrite failure, especially a POST.
    const actual = {url:request.url,method:request.method,headers:Object.fromEntries(request.headers)};
    const result = await nativeFetch.call(this,request);
    if (!result.url || !result.status || result.redirected || request.signal.aborted) return result;
    try {
      const hits = await matches(result.url,"response");
      if (!hits.length) return result;
      const res = {url:result.url,status:result.status,statusCode:result.status,headers:Object.fromEntries(result.headers)};
      const body = hits.some(h=>h.rule.body) ? await readText(result) : undefined;
      await apply(hits,actual,res,body);
      if (res.body === undefined && !res.changedHeaders && res.status === result.status) return result;
      const headers = new Headers(res.headers);
      if (res.body !== undefined) {
        for (const h of ["content-length","content-encoding","content-md5","etag"]) headers.delete(h);
      }
      const noBody = req.method === "HEAD" || [204,205,304].includes(res.status);
      const next = new Response(noBody ? null : res.body ?? result.body,
          {status:res.status,statusText:res.status === result.status ? result.statusText : "",headers});
      for (const field of ["url","type","redirected"]) Object.defineProperty(next,field,{value:result[field]});
      return next;
    } catch { log("response fallback"); return result; }
  };

  // Keep native transport, upload events, cookies and CORS. Only delay completion
  // events while a matched asynchronous text/JSON response is being processed.
  const proto = XMLHttpRequest.prototype;
  const {open,send,abort,setRequestHeader} = proto;
  const states = new WeakMap();
  const events = ["readystatechange","load","loadend"];
  function reset(xhr) {
    const state = states.get(xhr);
    if (!state) return;
    states.delete(xhr);
    for (const type of events) xhr.removeEventListener(type,state.listener,true);
    if (state.patched) {
      delete xhr.response;
      delete xhr.responseText;
      delete xhr.status;
      delete xhr.statusText;
    }
  }
  proto.open = function(method,url,async = true,...rest) {
    reset(this);
    const result = open.call(this,method,url,async,...rest);
    if (!async) return result;
    const href = new URL(url,document.baseURI).href;
    if (!modules.some(mod=>allowed(mod,href))) return result;
    const req = {method:String(method).toUpperCase(),url:href,headers:Object.create(null)};
    const state = {req,queued:[],sent:false};
    states.set(this,state);
    state.listener = event => {
      if (this.readyState !== 4 || !this.status || state.complete || !event.isTrusted) return;
      if (!["","text","json"].includes(this.responseType) || !textual(this.getResponseHeader("Content-Type"))) return;
      if (this.responseURL !== href || !modules.some(m=>allowed(m,href) && m.rules.some(r=>r.phase==="response"))) return;
      state.queued.push(event);
      event.stopImmediatePropagation();
      if (state.queued.length > 1) return;
      (async () => {
        const hits = await matches(href,"response");
        if (!hits.length || states.get(this) !== state) return;
        const json = this.responseType === "json";
        const body = json ? JSON.stringify(this.response) : this.responseText;
        if (typeof body !== "string" || body.length > maxBody) return;
        const headers = Object.fromEntries(this.getAllResponseHeaders().trim().split(/\r?\n/)
          .filter(h=>h.includes(":")).map(h=>[h.slice(0,h.indexOf(":")),h.slice(h.indexOf(":")+1).trim()]));
        const res = {url:href,headers,status:this.status,statusCode:this.status};
        await apply(hits,req,res,body);
        if (states.get(this) !== state) return;
        if (res.body !== undefined) {
          const value = json ? JSON.parse(res.body) : res.body;
          Object.defineProperty(this,"response",{configurable:true,value});
          state.patched = true;
          if (!json) Object.defineProperty(this,"responseText",{configurable:true,value});
        }
        if (res.status !== this.status) {
          Object.defineProperty(this,"status",{configurable:true,value:res.status});
          state.patched = true;
          Object.defineProperty(this,"statusText",{configurable:true,value:""});
        }
      })().catch(()=>log("XHR response fallback")).finally(()=>{
        state.complete = true;
        for (const item of state.queued) {
          if (states.get(this) !== state) break;
          this.dispatchEvent(item.type === "readystatechange" ? new Event(item.type) : new ProgressEvent(item.type,item));
        }
        state.queued.length = 0;
      });
    };
    for (const type of events) this.addEventListener(type,state.listener,true);
    return result;
  };
  proto.setRequestHeader = function(name,value) {
    const result = setRequestHeader.call(this,name,value);
    const state = states.get(this);
    if (state) state.req.headers[String(name)] = String(value);
    return result;
  };
  proto.abort = function() {
    reset(this);
    return abort.call(this);
  };
  proto.send = function(body) {
    const state = states.get(this);
    if (!state || (body != null && typeof body !== "string") ||
        !modules.some(m=>allowed(m,state.req.url) && m.rules.some(r=>r.phase==="request"))) {
      return send.call(this,body);
    }
    if (state.sent || this.readyState !== 1) throw new DOMException("Already sent","InvalidStateError");
    state.sent = true;
    matches(state.req.url,"request").then(hits=>{
      if (states.get(this) === state) return apply(hits,state.req,null,body);
    })
      .catch(()=>log("XHR request fallback")).then(()=>{
        if (states.get(this) !== state || this.readyState !== 1) return;
        send.call(this,state.req.body ?? body);
      });
  };
}

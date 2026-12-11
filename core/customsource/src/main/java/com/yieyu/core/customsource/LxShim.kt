package com.yieyu.core.customsource

/**
 * 注入每个脚本上下文的兼容层：脚本看到的全部世界就是这里定义的 lx 对象
 * 加上标准 JS 内置。宿主桥函数（__host_*）在 shim 里被捕获进闭包后立刻
 * 从 globalThis 删除，脚本连名字都摸不到；即便摸到，也只有发请求/报结果
 * 这几件本来就允许的事。
 *
 * 兼容面按落雪公开格式：lx.request / lx.on / lx.send / EVENT_NAMES /
 * currentScriptInfo / env / version / utils.{crypto,buffer,zlib}，
 * 外加脚本常假设存在的 console、setTimeout、atob/btoa、TextEncoder、
 * URLSearchParams、fetch（转到 lx.request，同一条受限通道）。
 * process / require / module / fs 故意不存在——不存在就是最硬的沙箱。
 */
internal object LxShim {

    /** [scriptInfoJson] 是 currentScriptInfo 的 JSON 对象文本 */
    fun script(scriptInfoJson: String): String = SHIM.replace(SCRIPT_INFO_TOKEN, scriptInfoJson)

    private const val SCRIPT_INFO_TOKEN = "__LX_SCRIPT_INFO_JSON__"

    private val SHIM = """
(function () {
  'use strict';
  var hostSend = globalThis.__host_send;
  var hostRequest = globalThis.__host_request;
  var hostResult = globalThis.__host_result;
  var hostCrypto = globalThis.__host_crypto;
  var hostLog = globalThis.__host_log;
  var hostTimer = globalThis.__host_timer;
  var hostCancelTimer = globalThis.__host_cancel_timer;
  delete globalThis.__host_send;
  delete globalThis.__host_request;
  delete globalThis.__host_result;
  delete globalThis.__host_crypto;
  delete globalThis.__host_log;
  delete globalThis.__host_timer;
  delete globalThis.__host_cancel_timer;

  var requestCallbacks = {};
  var timers = {};
  var nextId = 1;
  var requestHandler = null;
  var resultSent = false;

  function safeText(value) {
    if (value === null) return 'null';
    if (value === undefined) return 'undefined';
    if (typeof value === 'string') return value;
    if (value instanceof Error) return value.message || String(value);
    try { return JSON.stringify(value); } catch (e) { return String(value); }
  }
  function log(level, args) {
    try { hostLog(level, Array.prototype.map.call(args, safeText).join(' ')); } catch (e) {}
  }
  globalThis.console = {
    log: function () { log('log', arguments); },
    info: function () { log('info', arguments); },
    warn: function () { log('warn', arguments); },
    error: function () { log('error', arguments); },
    debug: function () { log('debug', arguments); }
  };

  // ---- 字节工具：与宿主之间统一 base64 ----
  var B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  function bytesToB64(bytes) {
    var out = '';
    for (var i = 0; i < bytes.length; i += 3) {
      var a = bytes[i], b = i + 1 < bytes.length ? bytes[i + 1] : 0;
      var c = i + 2 < bytes.length ? bytes[i + 2] : 0;
      out += B64[a >> 2] + B64[((a & 3) << 4) | (b >> 4)] +
        (i + 1 < bytes.length ? B64[((b & 15) << 2) | (c >> 6)] : '=') +
        (i + 2 < bytes.length ? B64[c & 63] : '=');
    }
    return out;
  }
  function b64ToBytes(text) {
    var clean = String(text).replace(/[^A-Za-z0-9+/=]/g, '');
    var out = [];
    for (var i = 0; i < clean.length; i += 4) {
      var a = B64.indexOf(clean[i]), b = B64.indexOf(clean[i + 1]);
      var c = clean[i + 2] === '=' ? -1 : B64.indexOf(clean[i + 2]);
      var d = clean[i + 3] === '=' ? -1 : B64.indexOf(clean[i + 3]);
      out.push((a << 2) | (b >> 4));
      if (c >= 0) out.push(((b & 15) << 4) | (c >> 2));
      if (d >= 0) out.push(((c & 3) << 6) | d);
    }
    return new Uint8Array(out);
  }
  function cryptoCall(payload) {
    var resp = JSON.parse(hostCrypto(JSON.stringify(payload)));
    if (resp && resp.error) throw new Error(resp.error);
    return resp;
  }
  function wrapBytes(bytes) {
    try {
      Object.defineProperty(bytes, 'toString', {
        value: function (encoding) {
          return cryptoCall({ op: 'bufferToString', dataB64: bytesToB64(bytes), encoding: encoding || 'utf-8' }).text;
        },
        writable: true, configurable: true
      });
    } catch (e) {}
    return bytes;
  }
  function toBytes(data, encoding) {
    if (data instanceof Uint8Array) return data;
    if (data instanceof ArrayBuffer) return new Uint8Array(data);
    if (Array.isArray(data)) return new Uint8Array(data);
    if (typeof data === 'string') {
      return b64ToBytes(cryptoCall({ op: 'bufferFrom', text: data, encoding: encoding || 'utf-8' }).dataB64);
    }
    throw new Error('不支持的字节数据类型');
  }
  var bufferUtil = {
    from: function (data, encoding) { return wrapBytes(toBytes(data, encoding)); },
    bufToString: function (buf, encoding) {
      return cryptoCall({ op: 'bufferToString', dataB64: bytesToB64(toBytes(buf)), encoding: encoding || 'utf-8' }).text;
    }
  };
  globalThis.Buffer = {
    from: bufferUtil.from,
    alloc: function (size, fill) {
      var bytes = new Uint8Array(size || 0);
      if (typeof fill === 'number') bytes.fill(fill & 255);
      return wrapBytes(bytes);
    },
    concat: function (list) {
      var total = 0, i;
      for (i = 0; i < list.length; i++) total += list[i].length;
      var out = new Uint8Array(total), offset = 0;
      for (i = 0; i < list.length; i++) { out.set(toBytes(list[i]), offset); offset += list[i].length; }
      return wrapBytes(out);
    },
    isBuffer: function (value) { return value instanceof Uint8Array; },
    byteLength: function (text) { return toBytes(String(text)).length; }
  };
  globalThis.atob = function (text) { return bufferUtil.bufToString(b64ToBytes(text), 'binary'); };
  globalThis.btoa = function (text) { return bytesToB64(toBytes(String(text), 'binary')); };
  globalThis.TextEncoder = function () {};
  globalThis.TextEncoder.prototype.encode = function (text) { return toBytes(String(text)); };
  globalThis.TextDecoder = function () {};
  globalThis.TextDecoder.prototype.decode = function (bytes) {
    return bufferUtil.bufToString(bytes || new Uint8Array(0), 'utf-8');
  };

  // ---- 定时器：宿主计时，到点回调进上下文 ----
  function setTimer(fn, delay, interval, args) {
    var id = nextId++;
    var ms = Math.max(0, Math.min(Number(delay) || 0, 30000));
    timers[id] = { fn: fn, interval: interval ? ms : -1, args: args };
    hostTimer(id, ms);
    return id;
  }
  globalThis.setTimeout = function (fn, delay) {
    return setTimer(fn, delay, false, Array.prototype.slice.call(arguments, 2));
  };
  globalThis.setInterval = function (fn, delay) {
    return setTimer(fn, delay, true, Array.prototype.slice.call(arguments, 2));
  };
  globalThis.clearTimeout = function (id) { delete timers[id]; hostCancelTimer(id); };
  globalThis.clearInterval = globalThis.clearTimeout;
  globalThis.__lx_timer = function (id) {
    var timer = timers[id];
    if (!timer) return;
    if (timer.interval >= 0) hostTimer(id, Math.max(1, timer.interval));
    else delete timers[id];
    timer.fn.apply(null, timer.args);
  };

  // ---- lx.request：唯一网络通道 ----
  function encodeForm(obj) {
    var parts = [];
    for (var key in obj) {
      if (Object.prototype.hasOwnProperty.call(obj, key)) {
        parts.push(encodeURIComponent(key) + '=' + encodeURIComponent(String(obj[key])));
      }
    }
    return parts.join('&');
  }
  function buildMultipart(obj) {
    var boundary = '----YieYuCustomSource' + nextId++;
    var body = '';
    for (var key in obj) {
      if (!Object.prototype.hasOwnProperty.call(obj, key)) continue;
      var value = obj[key];
      if (typeof value !== 'string' && typeof value !== 'number') {
        throw new Error('formData 只支持文本字段');
      }
      body += '--' + boundary + '\r\nContent-Disposition: form-data; name="' + key +
        '"\r\n\r\n' + String(value) + '\r\n';
    }
    body += '--' + boundary + '--\r\n';
    return { body: body, contentType: 'multipart/form-data; boundary=' + boundary };
  }
  function lxRequest(url, options, callback) {
    if (typeof options === 'function') { callback = options; options = {}; }
    options = options || {};
    if (typeof callback !== 'function') throw new Error('lx.request 需要回调函数');
    var id = nextId++;
    var headers = {};
    var srcHeaders = options.headers || {};
    for (var name in srcHeaders) {
      if (Object.prototype.hasOwnProperty.call(srcHeaders, name)) headers[name] = String(srcHeaders[name]);
    }
    function hasHeader(target) {
      for (var n in headers) if (n.toLowerCase() === target) return true;
      return false;
    }
    var body = null, bodyBase64 = false;
    try {
      if (options.form) {
        body = encodeForm(options.form);
        if (!hasHeader('content-type')) headers['Content-Type'] = 'application/x-www-form-urlencoded';
      } else if (options.formData) {
        var multi = buildMultipart(options.formData);
        body = multi.body;
        if (!hasHeader('content-type')) headers['Content-Type'] = multi.contentType;
      } else if (options.body !== undefined && options.body !== null) {
        if (typeof options.body === 'string') body = options.body;
        else if (options.body instanceof Uint8Array || options.body instanceof ArrayBuffer) {
          body = bytesToB64(toBytes(options.body));
          bodyBase64 = true;
        } else {
          body = JSON.stringify(options.body);
          if (!hasHeader('content-type')) headers['Content-Type'] = 'application/json';
        }
      }
    } catch (e) {
      setTimeout(function () { callback(e); }, 0);
      return function () {};
    }
    requestCallbacks[id] = { callback: callback, binary: !!options.binary };
    hostRequest(id, JSON.stringify({
      url: String(url),
      method: String(options.method || 'GET'),
      headers: headers,
      body: body,
      bodyBase64: bodyBase64,
      timeoutMs: Number(options.timeout) || 0
    }));
    return function cancel() { delete requestCallbacks[id]; };
  }
  globalThis.__lx_deliver = function (id, payloadJson) {
    var entry = requestCallbacks[id];
    if (!entry) return;
    delete requestCallbacks[id];
    var callback = entry.callback;
    var payload = JSON.parse(payloadJson);
    if (payload.error) { callback(new Error(payload.error)); return; }
    var resp = payload.response;
    // 响应头名宿主统一小写；脚本可能按 Content-Type 这种写法查，
    // 两种形态都给（JS 对象里大小写不同的键互不冲突）
    if (resp.headers) {
      var names = Object.keys(resp.headers);
      for (var hi = 0; hi < names.length; hi++) {
        var titled = names[hi].replace(/(^|-)([a-z])/g, function (m, dash, ch) {
          return dash + ch.toUpperCase();
        });
        if (!(titled in resp.headers)) resp.headers[titled] = resp.headers[names[hi]];
      }
    }
    if (resp.bodyBase64) {
      resp.body = wrapBytes(b64ToBytes(resp.bodyBase64));
    } else if (entry.binary) {
      // 脚本显式要二进制（options.binary）：body 给字节而不是文本/JSON
      resp.body = wrapBytes(toBytes(resp.bodyText || ''));
    } else {
      var text = resp.bodyText || '';
      var trimmed = text.trim();
      if (trimmed.charAt(0) === '{' || trimmed.charAt(0) === '[') {
        try { resp.body = JSON.parse(text); } catch (e) { resp.body = text; }
      } else resp.body = text;
    }
    delete resp.bodyText;
    delete resp.bodyBase64;
    callback(null, resp, resp.body);
  };

  // ---- fetch：转到同一条受限通道 ----
  globalThis.fetch = function (url, options) {
    options = options || {};
    return new Promise(function (resolve, reject) {
      lxRequest(url, {
        method: options.method || 'GET',
        headers: options.headers || {},
        body: options.body
      }, function (err, resp) {
        if (err) { reject(err); return; }
        var body = resp.body;
        resolve({
          ok: resp.statusCode >= 200 && resp.statusCode < 300,
          status: resp.statusCode,
          statusText: resp.statusMessage || '',
          headers: {
            get: function (name) {
              for (var n in resp.headers) {
                if (n.toLowerCase() === String(name).toLowerCase()) return resp.headers[n];
              }
              return null;
            }
          },
          text: function () {
            return Promise.resolve(typeof body === 'string' ? body : JSON.stringify(body));
          },
          json: function () {
            return Promise.resolve(typeof body === 'string' ? JSON.parse(body) : body);
          },
          arrayBuffer: function () {
            var bytes = body instanceof Uint8Array ? body : toBytes(JSON.stringify(body));
            return Promise.resolve(bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength));
          }
        });
      });
    });
  };

  // ---- URL / URLSearchParams：够脚本拼参数用的最小实现 ----
  globalThis.URLSearchParams = function (init) {
    this._pairs = [];
    if (typeof init === 'string') {
      var text = init.charAt(0) === '?' ? init.slice(1) : init;
      if (text) {
        var parts = text.split('&');
        for (var i = 0; i < parts.length; i++) {
          var eq = parts[i].indexOf('=');
          if (eq < 0) this.append(decodeURIComponent(parts[i]), '');
          else this.append(decodeURIComponent(parts[i].slice(0, eq)),
            decodeURIComponent(parts[i].slice(eq + 1).replace(/\+/g, ' ')));
        }
      }
    } else if (init && typeof init === 'object') {
      for (var key in init) {
        if (Object.prototype.hasOwnProperty.call(init, key)) this.append(key, String(init[key]));
      }
    }
  };
  globalThis.URLSearchParams.prototype.append = function (k, v) { this._pairs.push([String(k), String(v)]); };
  globalThis.URLSearchParams.prototype.set = function (k, v) {
    this._pairs = this._pairs.filter(function (p) { return p[0] !== String(k); });
    this.append(k, v);
  };
  globalThis.URLSearchParams.prototype.get = function (k) {
    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === String(k)) return this._pairs[i][1];
    return null;
  };
  globalThis.URLSearchParams.prototype.has = function (k) { return this.get(k) !== null; };
  globalThis.URLSearchParams.prototype.delete = function (k) {
    this._pairs = this._pairs.filter(function (p) { return p[0] !== String(k); });
  };
  globalThis.URLSearchParams.prototype.toString = function () {
    return this._pairs.map(function (p) {
      return encodeURIComponent(p[0]) + '=' + encodeURIComponent(p[1]);
    }).join('&');
  };
  globalThis.URL = function (url) {
    var match = /^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(String(url));
    if (!match) throw new Error('Invalid URL: ' + url);
    this.protocol = match[1].toLowerCase();
    this.host = match[2];
    var colon = this.host.lastIndexOf(':');
    this.hostname = colon > 0 ? this.host.slice(0, colon) : this.host;
    this.port = colon > 0 ? this.host.slice(colon + 1) : '';
    this.pathname = match[3] || '/';
    this.search = match[4] || '';
    this.hash = match[5] || '';
    this.origin = this.protocol + '//' + this.host;
    this.href = String(url);
    this.searchParams = new globalThis.URLSearchParams(this.search);
  };
  globalThis.URL.prototype.toString = function () { return this.href; };

  // ---- lx 主对象 ----
  var lx = {
    EVENT_NAMES: { request: 'request', inited: 'inited', updateAlert: 'updateAlert' },
    env: 'mobile',
    version: '1.0.0',
    currentScriptInfo: __LX_SCRIPT_INFO_JSON__,
    request: lxRequest,
    on: function (eventName, handler) {
      if (eventName === 'request') {
        requestHandler = handler;
        // 通知宿主已注册：探活失败文案靠它区分「没注册」与「注册了
        // 但没发 inited」；脚本伪造这个事件也只影响错误文案，无能力
        try {
          hostSend(JSON.stringify({ event: '__handlerRegistered', data: {} }));
        } catch (e) {}
      }
      return lx;
    },
    send: function (eventName, data) {
      hostSend(JSON.stringify({ event: String(eventName), data: data || {} }));
      // 落雪宿主的 send 返回 Promise，个别脚本会 await/.then 它；
      // 返回 undefined 会让这类脚本在顶层直接 TypeError 被误杀
      return Promise.resolve();
    },
    utils: {
      crypto: {
        md5: function (text) { return cryptoCall({ op: 'md5', text: String(text) }).hex; },
        aesEncrypt: function (data, mode, key, iv) {
          return wrapBytes(b64ToBytes(cryptoCall({
            op: 'aesEncrypt',
            dataB64: bytesToB64(toBytes(data)),
            mode: String(mode),
            keyB64: bytesToB64(toBytes(key)),
            ivB64: iv ? bytesToB64(toBytes(iv)) : ''
          }).dataB64));
        },
        aesDecrypt: function (data, mode, key, iv) {
          return wrapBytes(b64ToBytes(cryptoCall({
            op: 'aesDecrypt',
            dataB64: bytesToB64(toBytes(data)),
            mode: String(mode),
            keyB64: bytesToB64(toBytes(key)),
            ivB64: iv ? bytesToB64(toBytes(iv)) : ''
          }).dataB64));
        },
        rsaEncrypt: function (data, key) {
          return wrapBytes(b64ToBytes(cryptoCall({
            op: 'rsaEncrypt', dataB64: bytesToB64(toBytes(data)), key: String(key)
          }).dataB64));
        },
        randomBytes: function (size) {
          return wrapBytes(b64ToBytes(cryptoCall({ op: 'randomBytes', size: Number(size) || 0 }).dataB64));
        }
      },
      buffer: bufferUtil,
      zlib: {
        inflate: function (data) {
          return Promise.resolve(wrapBytes(b64ToBytes(
            cryptoCall({ op: 'zlibInflate', dataB64: bytesToB64(toBytes(data)) }).dataB64)));
        },
        deflate: function (data) {
          return Promise.resolve(wrapBytes(b64ToBytes(
            cryptoCall({ op: 'zlibDeflate', dataB64: bytesToB64(toBytes(data)) }).dataB64)));
        }
      }
    }
  };
  globalThis.lx = lx;
  globalThis.window = globalThis;
  globalThis.global = globalThis;

  // ---- 宿主派发 musicUrl ----
  function sendResult(payload) {
    if (resultSent) return;
    resultSent = true;
    hostResult(JSON.stringify(payload));
  }
  globalThis.__lx_dispatch = function (envelopeJson) {
    var envelope = JSON.parse(envelopeJson);
    if (!requestHandler) {
      sendResult({ ok: false, error: '脚本未注册 request 处理器（lx.on）' });
      return;
    }
    var outcome;
    try {
      outcome = requestHandler(envelope);
    } catch (e) {
      sendResult({ ok: false, error: safeText(e) });
      return;
    }
    Promise.resolve(outcome).then(function (value) {
      var url = typeof value === 'string' ? value
        : (value && typeof value.url === 'string' ? value.url : null);
      if (url) sendResult({ ok: true, value: url });
      else sendResult({ ok: false, error: '脚本没有返回播放地址' });
    }, function (e) {
      sendResult({ ok: false, error: safeText(e) });
    });
  };
})();
""".trimIndent()
}

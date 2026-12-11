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
    var hostCancelRequest = globalThis.__host_cancel_request;
    var hostResult = globalThis.__host_result;
    var hostCrypto = globalThis.__host_crypto;
    var hostLog = globalThis.__host_log;
    var hostTimer = globalThis.__host_timer;
    var hostCancelTimer = globalThis.__host_cancel_timer;
    delete globalThis.__host_send;
    delete globalThis.__host_request;
    delete globalThis.__host_cancel_request;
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
      if (value instanceof Error) {
        // 带上错误名：只有 message 时用户分不清是 TypeError 还是脚本主动 reject
        var name = value.name && value.name !== 'Error' ? value.name + ': ' : '';
        return name + (value.message || String(value));
      }
      try { return JSON.stringify(value); } catch (e) { return String(value); }
    }
    function log(level, args) {
      // 宿主每行只留 500 字，shim 先截断，免得把几 MB 字符串白白过桥
      try {
        hostLog(level, Array.prototype.map.call(args, safeText).join(' ').slice(0, 2000));
      } catch (e) {}
    }
    globalThis.console = {
      log: function () { log('log', arguments); },
      info: function () { log('info', arguments); },
      warn: function () { log('warn', arguments); },
      error: function () { log('error', arguments); },
      debug: function () { log('debug', arguments); },
      trace: function () { log('debug', arguments); },
      dir: function () { log('log', arguments); },
      table: function () { log('log', arguments); },
      assert: function (cond) {
        if (!cond) log('error', Array.prototype.slice.call(arguments, 1));
      },
      count: function () {},
      time: function () {},
      timeEnd: function () {},
      group: function () {},
      groupEnd: function () {}
    };

    // ---- 字节工具：与宿主之间统一 base64 ----
    var B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    function bytesToB64(bytes) {
      var parts = [];
      for (var i = 0; i < bytes.length; i += 3) {
        var a = bytes[i], b = i + 1 < bytes.length ? bytes[i + 1] : 0;
        var c = i + 2 < bytes.length ? bytes[i + 2] : 0;
        parts.push(B64[a >> 2] + B64[((a & 3) << 4) | (b >> 4)] +
          (i + 1 < bytes.length ? B64[((b & 15) << 2) | (c >> 6)] : '=') +
          (i + 2 < bytes.length ? B64[c & 63] : '='));
      }
      return parts.join('');
    }
    // 宽容解码（缺填充、urlsafe 都认，与 Node Buffer 一致）；strict 时
    // （atob）非法字符直接抛错，不再把垃圾字节当解码结果
    function b64ToBytes(text, strict) {
      var clean = String(text).replace(/\s/g, '').replace(/-/g, '+').replace(/_/g, '/');
      if (strict && /[^A-Za-z0-9+/=]/.test(clean)) {
        throw new Error('atob: 输入不是合法的 base64');
      }
      clean = clean.replace(/[^A-Za-z0-9+/=]/g, '').replace(/=+$/, '');
      if (clean.length % 4 === 1) {
        if (strict) throw new Error('atob: 输入不是合法的 base64');
        clean = clean.slice(0, -1);
      }
      var out = [];
      for (var i = 0; i < clean.length; i += 4) {
        var a = B64.indexOf(clean[i]), b = B64.indexOf(clean[i + 1]);
        var c = i + 2 < clean.length ? B64.indexOf(clean[i + 2]) : -1;
        var d = i + 3 < clean.length ? B64.indexOf(clean[i + 3]) : -1;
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
        // slice/subarray 的结果也要带编码 toString：脚本拿 enc.slice(..)
        // .toString('hex') 是常见写法，以前拿到的是逗号数字串
        Object.defineProperty(bytes, 'slice', {
          value: function (begin, end) {
            return wrapBytes(Uint8Array.prototype.slice.call(bytes, begin, end));
          },
          writable: true, configurable: true
        });
        Object.defineProperty(bytes, 'subarray', {
          value: function (begin, end) {
            return wrapBytes(Uint8Array.prototype.subarray.call(bytes, begin, end));
          },
          writable: true, configurable: true
        });
        Object.defineProperty(bytes, 'toJSON', {
          value: function () {
            return { type: 'Buffer', data: Array.prototype.slice.call(bytes) };
          },
          writable: true, configurable: true
        });
      } catch (e) {}
      return bytes;
    }
    function toBytes(data, encoding) {
      if (data instanceof Uint8Array) return data;
      if (ArrayBuffer.isView(data)) {
        // Int8Array/DataView 等视图：按其窗口取字节，不能丢 offset
        return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
      }
      if (data instanceof ArrayBuffer) return new Uint8Array(data);
      if (Array.isArray(data)) return new Uint8Array(data);
      if (typeof data === 'string') {
        return b64ToBytes(cryptoCall({ op: 'bufferFrom', text: data, encoding: encoding || 'utf-8' }).dataB64);
      }
      throw new Error('不支持的字节数据类型');
    }
    var bufferUtil = {
      from: function (data, encoding) {
        // Buffer.from(arrayBuffer, offset, length) 三参形态
        if (data instanceof ArrayBuffer && typeof encoding === 'number') {
          var offset = encoding || 0;
          var length = arguments[2] === undefined
            ? data.byteLength - offset : arguments[2];
          return wrapBytes(new Uint8Array(data, offset, length));
        }
        return wrapBytes(toBytes(data, encoding));
      },
      bufToString: function (buf, encoding) {
        return cryptoCall({ op: 'bufferToString', dataB64: bytesToB64(toBytes(buf)), encoding: encoding || 'utf-8' }).text;
      }
    };
    globalThis.Buffer = {
      from: bufferUtil.from,
      alloc: function (size, fill) {
        var bytes = new Uint8Array(Math.max(0, Math.floor(Number(size) || 0)));
        if (typeof fill === 'number') bytes.fill(fill & 255);
        else if (typeof fill === 'string' && fill.length) {
          var pattern = toBytes(fill);
          for (var i = 0; i < bytes.length; i++) bytes[i] = pattern[i % pattern.length];
        } else if (fill instanceof Uint8Array && fill.length) {
          for (var j = 0; j < bytes.length; j++) bytes[j] = fill[j % fill.length];
        }
        return wrapBytes(bytes);
      },
      concat: function (list, totalLength) {
        var total = 0, i;
        for (i = 0; i < list.length; i++) total += list[i].length;
        var out = new Uint8Array(totalLength === undefined ? total : totalLength);
        var offset = 0;
        for (i = 0; i < list.length && offset < out.length; i++) {
          var chunk = toBytes(list[i]);
          out.set(chunk.subarray(0, out.length - offset), offset);
          offset += chunk.length;
        }
        return wrapBytes(out);
      },
      isBuffer: function (value) { return value instanceof Uint8Array; },
      byteLength: function (text, encoding) { return toBytes(String(text), encoding).length; }
    };
    globalThis.atob = function (text) {
      return bufferUtil.bufToString(b64ToBytes(text, true), 'binary');
    };
    globalThis.btoa = function (text) {
      var str = String(text);
      for (var i = 0; i < str.length; i++) {
        if (str.charCodeAt(i) > 255) throw new Error('btoa: 输入包含 Latin1 之外的字符');
      }
      return bytesToB64(toBytes(str, 'binary'));
    };
    globalThis.TextEncoder = function () { this.encoding = 'utf-8'; };
    globalThis.TextEncoder.prototype.encode = function (text) { return toBytes(String(text)); };
    globalThis.TextEncoder.prototype.encodeInto = function (text, dest) {
      var bytes = toBytes(String(text));
      var written = Math.min(bytes.length, dest.length);
      dest.set(bytes.subarray(0, written));
      return { read: String(text).length, written: written };
    };
    globalThis.TextDecoder = function (label) {
      var enc = String(label || 'utf-8').toLowerCase();
      if (['utf-8', 'utf8', 'utf-16le', 'utf16le', 'latin1', 'iso-8859-1'].indexOf(enc) < 0) {
        throw new RangeError('TextDecoder 不支持的编码: ' + label);
      }
      this.encoding = enc;
    };
    globalThis.TextDecoder.prototype.decode = function (bytes) {
      if (!bytes) return '';
      return bufferUtil.bufToString(toBytes(bytes), this.encoding);
    };
    if (typeof globalThis.queueMicrotask !== 'function') {
      globalThis.queueMicrotask = function (fn) {
        Promise.resolve().then(function () { fn(); });
      };
    }

    // ---- 定时器：宿主计时，到点回调进上下文 ----
    function setTimer(fn, delay, interval, args) {
      if (typeof fn !== 'function') {
        throw new TypeError('setTimeout/setInterval 需要函数回调');
      }
      var id = nextId++;
      var ms = Math.max(0, Math.min(Number(delay) || 0, 30000));
      timers[id] = { fn: fn, interval: interval ? Math.max(1, ms) : -1, args: args };
      // 宿主拒绝（数量超限）时同步抛错，脚本能 catch；以前静默丢弃，
      // 定时器永不触发、解析只能干等到总超时
      if (hostTimer(id, ms) === false) {
        delete timers[id];
        throw new Error('定时器数量超过沙箱上限');
      }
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
    function lxTimer(id) {
      var timer = timers[id];
      if (!timer) return;
      if (timer.interval >= 0) hostTimer(id, timer.interval);
      else delete timers[id];
      timer.fn.apply(null, timer.args);
    }

    // ---- URL / URLSearchParams / FormData / Headers：够脚本拼参数用的最小实现 ----
    function safeDecode(text) {
      try { return decodeURIComponent(text); } catch (e) { return text; }
    }
    globalThis.URLSearchParams = function (init) {
      this._pairs = [];
      if (typeof init === 'string') {
        var text = init.charAt(0) === '?' ? init.slice(1) : init;
        if (text) {
          var parts = text.split('&');
          for (var i = 0; i < parts.length; i++) {
            if (!parts[i]) continue;
            var eq = parts[i].indexOf('=');
            if (eq < 0) this.append(safeDecode(parts[i].replace(/\+/g, ' ')), '');
            else this.append(
              safeDecode(parts[i].slice(0, eq).replace(/\+/g, ' ')),
              safeDecode(parts[i].slice(eq + 1).replace(/\+/g, ' ')));
          }
        }
      } else if (Array.isArray(init)) {
        for (var j = 0; j < init.length; j++) this.append(init[j][0], init[j][1]);
      } else if (init && typeof init === 'object') {
        if (Array.isArray(init._pairs)) {
          for (var k = 0; k < init._pairs.length; k++) {
            this.append(init._pairs[k][0], init._pairs[k][1]);
          }
        } else {
          for (var key in init) {
            if (Object.prototype.hasOwnProperty.call(init, key)) this.append(key, String(init[key]));
          }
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
    globalThis.URLSearchParams.prototype.getAll = function (k) {
      return this._pairs.filter(function (p) { return p[0] === String(k); })
        .map(function (p) { return p[1]; });
    };
    globalThis.URLSearchParams.prototype.has = function (k) { return this.get(k) !== null; };
    globalThis.URLSearchParams.prototype.delete = function (k) {
      this._pairs = this._pairs.filter(function (p) { return p[0] !== String(k); });
    };
    globalThis.URLSearchParams.prototype.forEach = function (fn) {
      var self = this;
      this._pairs.forEach(function (p) { fn(p[1], p[0], self); });
    };
    globalThis.URLSearchParams.prototype.entries = function () {
      var pairs = this._pairs.slice(), i = 0;
      return { next: function () {
        return i < pairs.length
          ? { value: pairs[i++].slice(), done: false }
          : { value: undefined, done: true };
      } };
    };
    globalThis.URLSearchParams.prototype.keys = function () {
      var pairs = this._pairs.slice(), i = 0;
      return { next: function () {
        return i < pairs.length
          ? { value: pairs[i++][0], done: false }
          : { value: undefined, done: true };
      } };
    };
    globalThis.URLSearchParams.prototype.values = function () {
      var pairs = this._pairs.slice(), i = 0;
      return { next: function () {
        return i < pairs.length
          ? { value: pairs[i++][1], done: false }
          : { value: undefined, done: true };
      } };
    };
    globalThis.URLSearchParams.prototype.sort = function () {
      this._pairs.sort(function (a, b) { return a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0; });
    };
    globalThis.URLSearchParams.prototype.toString = function () {
      return this._pairs.map(function (p) {
        return encodeURIComponent(p[0]) + '=' + encodeURIComponent(p[1]);
      }).join('&');
    };
    globalThis.URL = function (url, base) {
      var text = String(url);
      if (base !== undefined && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(text)) {
        var baseUrl = new globalThis.URL(String(base));
        if (text.slice(0, 2) === '//') text = baseUrl.protocol + text;
        else if (text.charAt(0) === '/') text = baseUrl.origin + text;
        else if (text.charAt(0) === '?') text = baseUrl.origin + baseUrl.pathname + text;
        else if (text.charAt(0) === '#') text = baseUrl.origin + baseUrl.pathname + baseUrl.search + text;
        else {
          var dir = baseUrl.pathname.slice(0, baseUrl.pathname.lastIndexOf('/') + 1);
          text = baseUrl.origin + dir + text;
        }
      }
      var match = /^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(text);
      if (!match) throw new Error('Invalid URL: ' + url);
      this.protocol = match[1].toLowerCase();
      this.host = match[2];
      if (this.host.charAt(0) === '[') {
        var close = this.host.indexOf(']');
        this.hostname = close > 0 ? this.host.slice(0, close + 1) : this.host;
        this.port = close > 0 && this.host.charAt(close + 1) === ':'
          ? this.host.slice(close + 2) : '';
      } else {
        var colon = this.host.lastIndexOf(':');
        this.hostname = colon > 0 ? this.host.slice(0, colon) : this.host;
        this.port = colon > 0 ? this.host.slice(colon + 1) : '';
      }
      this.pathname = match[3] || '/';
      this.hash = match[5] || '';
      this.origin = this.protocol + '//' + this.host;
      this.searchParams = new globalThis.URLSearchParams(match[4] || '');
      var self = this;
      // search/href 随 searchParams 变更实时反映，脚本改参数后取 href 才对
      Object.defineProperty(this, 'search', {
        get: function () {
          var q = self.searchParams.toString();
          return q ? '?' + q : '';
        },
        enumerable: true
      });
      Object.defineProperty(this, 'href', {
        get: function () {
          return self.origin + self.pathname + self.search + self.hash;
        },
        enumerable: true
      });
    };
    globalThis.URL.prototype.toString = function () { return this.href; };

    globalThis.FormData = function () { this._pairs = []; };
    globalThis.FormData.prototype.append = function (k, v) { this._pairs.push([String(k), v]); };
    globalThis.FormData.prototype.set = function (k, v) {
      this._pairs = this._pairs.filter(function (p) { return p[0] !== String(k); });
      this.append(k, v);
    };
    globalThis.FormData.prototype.get = function (k) {
      for (var i = 0; i < this._pairs.length; i++) {
        if (this._pairs[i][0] === String(k)) return this._pairs[i][1];
      }
      return null;
    };
    globalThis.FormData.prototype.has = function (k) { return this.get(k) !== null; };
    globalThis.FormData.prototype.delete = function (k) {
      this._pairs = this._pairs.filter(function (p) { return p[0] !== String(k); });
    };
    globalThis.FormData.prototype.forEach = function (fn) {
      var self = this;
      this._pairs.forEach(function (p) { fn(p[1], p[0], self); });
    };

    globalThis.Headers = function (init) {
      this._map = {};
      var self = this;
      if (Array.isArray(init)) {
        init.forEach(function (pair) { self.append(pair[0], pair[1]); });
      } else if (init && typeof init === 'object') {
        if (typeof init.forEach === 'function') {
          init.forEach(function (v, k) { self.append(k, v); });
        } else {
          for (var key in init) {
            if (Object.prototype.hasOwnProperty.call(init, key)) this.append(key, init[key]);
          }
        }
      }
    };
    globalThis.Headers.prototype.append = function (k, v) {
      var name = String(k).toLowerCase();
      this._map[name] = name in this._map ? this._map[name] + ', ' + String(v) : String(v);
    };
    globalThis.Headers.prototype.set = function (k, v) {
      this._map[String(k).toLowerCase()] = String(v);
    };
    globalThis.Headers.prototype.get = function (k) {
      var name = String(k).toLowerCase();
      return name in this._map ? this._map[name] : null;
    };
    globalThis.Headers.prototype.has = function (k) {
      return String(k).toLowerCase() in this._map;
    };
    globalThis.Headers.prototype.delete = function (k) {
      delete this._map[String(k).toLowerCase()];
    };
    globalThis.Headers.prototype.forEach = function (fn) {
      for (var name in this._map) {
        if (Object.prototype.hasOwnProperty.call(this._map, name)) fn(this._map[name], name, this);
      }
    };

    function normalizeHeaders(src) {
      var headers = {};
      if (!src) return headers;
      if (Array.isArray(src)) {
        src.forEach(function (pair) { headers[String(pair[0])] = String(pair[1]); });
      } else if (typeof src.forEach === 'function' && src._map) {
        src.forEach(function (v, k) { headers[k] = v; });
      } else if (typeof src === 'object') {
        for (var name in src) {
          if (Object.prototype.hasOwnProperty.call(src, name)) headers[name] = String(src[name]);
        }
      }
      return headers;
    }

    // ---- lx.request：唯一网络通道 ----
    function encodeForm(obj) {
      var parts = [];
      for (var key in obj) {
        if (!Object.prototype.hasOwnProperty.call(obj, key)) continue;
        var value = obj[key];
        if (Array.isArray(value)) {
          value.forEach(function (item) {
            parts.push(encodeURIComponent(key) + '=' + encodeURIComponent(String(item)));
          });
        } else {
          parts.push(encodeURIComponent(key) + '=' + encodeURIComponent(String(value)));
        }
      }
      return parts.join('&');
    }
    function buildMultipart(pairs) {
      var boundary = '----YieYuCustomSource' + nextId++;
      var body = '';
      pairs.forEach(function (pair) {
        var value = pair[1];
        if (typeof value !== 'string' && typeof value !== 'number') {
          throw new Error('formData 只支持文本字段');
        }
        body += '--' + boundary + '\r\nContent-Disposition: form-data; name="' +
          String(pair[0]).replace(/"/g, '') + '"\r\n\r\n' + String(value) + '\r\n';
      });
      body += '--' + boundary + '--\r\n';
      return { body: body, contentType: 'multipart/form-data; boundary=' + boundary };
    }
    function formDataPairs(formData) {
      if (formData && Array.isArray(formData._pairs)) return formData._pairs;
      var pairs = [];
      for (var key in formData) {
        if (Object.prototype.hasOwnProperty.call(formData, key)) pairs.push([key, formData[key]]);
      }
      return pairs;
    }
    function lxRequest(url, options, callback) {
      if (typeof options === 'function') { callback = options; options = {}; }
      options = options || {};
      if (typeof callback !== 'function') throw new Error('lx.request 需要回调函数');
      var id = nextId++;
      var headers = normalizeHeaders(options.headers);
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
          var multi = buildMultipart(formDataPairs(options.formData));
          body = multi.body;
          if (!hasHeader('content-type')) headers['Content-Type'] = multi.contentType;
        } else if (options.body !== undefined && options.body !== null) {
          if (typeof options.body === 'string') body = options.body;
          else if (options.body instanceof globalThis.URLSearchParams) {
            body = options.body.toString();
            if (!hasHeader('content-type')) headers['Content-Type'] = 'application/x-www-form-urlencoded';
          } else if (options.body instanceof globalThis.FormData) {
            var multiBody = buildMultipart(formDataPairs(options.body));
            body = multiBody.body;
            if (!hasHeader('content-type')) headers['Content-Type'] = multiBody.contentType;
          } else if (ArrayBuffer.isView(options.body) || options.body instanceof ArrayBuffer) {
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
      return function cancel() {
        // 取消要真正通知宿主：只删回调的话宿主请求还在跑、pendingWork
        // 还占着，探活会为一个已取消的请求干等到超时
        if (requestCallbacks[id]) {
          delete requestCallbacks[id];
          if (hostCancelRequest) hostCancelRequest(id);
        }
      };
    }
    function lxDeliver(id, payloadJson) {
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
      resp.status = resp.statusCode;
      if (resp.bodyBase64) {
        resp.body = wrapBytes(b64ToBytes(resp.bodyBase64));
      } else if (entry.binary) {
        // 脚本显式要二进制（options.binary）：body 给字节而不是文本/JSON
        resp.body = wrapBytes(toBytes(resp.bodyText || ''));
      } else {
        var text = resp.bodyText || '';
        var trimmed = text.trim();
        var contentType = '';
        for (var hn in resp.headers) {
          if (hn.toLowerCase() === 'content-type') contentType = String(resp.headers[hn]);
        }
        // JSON 响应按 content-type 或形态解析，包括 123 / "str" / null
        // 这类标量体；以前只认 {/[ 开头，标量 JSON 回给脚本的是字符串
        if (contentType.indexOf('json') >= 0 ||
            trimmed.charAt(0) === '{' || trimmed.charAt(0) === '[') {
          try { resp.body = JSON.parse(trimmed); } catch (e) { resp.body = text; }
        } else resp.body = text;
      }
      delete resp.bodyText;
      delete resp.bodyBase64;
      callback(null, resp, resp.body);
    }

    // ---- fetch：转到同一条受限通道 ----
    globalThis.AbortController = function () {
      var listeners = [];
      this.signal = {
        aborted: false,
        reason: undefined,
        addEventListener: function (type, fn) {
          if (type === 'abort') listeners.push(fn);
        },
        removeEventListener: function (type, fn) {
          listeners = listeners.filter(function (item) { return item !== fn; });
          this._listeners = listeners;
        },
        throwIfAborted: function () {
          if (this.aborted) throw this.reason || new Error('AbortError');
        }
      };
      this.signal._listeners = listeners;
    };
    globalThis.AbortController.prototype.abort = function (reason) {
      if (this.signal.aborted) return;
      this.signal.aborted = true;
      this.signal.reason = reason || new Error('AbortError');
      this.signal._listeners.slice().forEach(function (fn) { fn(); });
      if (typeof this.signal.onabort === 'function') this.signal.onabort();
    };
    globalThis.fetch = function (url, options) {
      options = options || {};
      var signal = options.signal;
      return new Promise(function (resolve, reject) {
        if (signal && signal.aborted) {
          reject(signal.reason || new Error('AbortError'));
          return;
        }
        var settled = false;
        var cancel = lxRequest(url, {
          method: options.method || 'GET',
          headers: options.headers || {},
          body: options.body,
          // 始终按字节拿响应，text/json/arrayBuffer 都从同一份字节派生；
          // 以前 arrayBuffer 会把已解析的 body 再 JSON.stringify 一遍，
          // 文本响应拿到的是带引号的字节
          binary: true
        }, function (err, resp) {
          if (settled) return;
          settled = true;
          if (err) { reject(err); return; }
          var bytes = resp.body instanceof Uint8Array ? resp.body : toBytes(String(resp.body));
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
              },
              has: function (name) { return this.get(name) !== null; },
              forEach: function (fn) {
                for (var n in resp.headers) {
                  // 只迭代宿主给的小写名，标题形态是给脚本查的别名
                  if (Object.prototype.hasOwnProperty.call(resp.headers, n) &&
                      n === n.toLowerCase()) {
                    fn(resp.headers[n], n);
                  }
                }
              }
            },
            text: function () {
              return Promise.resolve(bufferUtil.bufToString(bytes, 'utf-8'));
            },
            json: function () {
              return Promise.resolve().then(function () {
                return JSON.parse(bufferUtil.bufToString(bytes, 'utf-8'));
              });
            },
            arrayBuffer: function () {
              return Promise.resolve(
                bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength));
            }
          });
        });
        if (signal && typeof signal.addEventListener === 'function') {
          signal.addEventListener('abort', function () {
            if (settled) return;
            settled = true;
            cancel();
            reject(signal.reason || new Error('AbortError'));
          });
        }
      });
    };

    // ---- lx 主对象 ----
    var lx = {
      EVENT_NAMES: Object.freeze({ request: 'request', inited: 'inited', updateAlert: 'updateAlert' }),
      env: 'mobile',
      version: '1.0.0',
      currentScriptInfo: __LX_SCRIPT_INFO_JSON__,
      request: lxRequest,
      on: function (eventName, handler) {
        if (eventName === 'request') {
          if (typeof handler !== 'function') {
            throw new TypeError('lx.on(request) 需要函数处理器');
          }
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
          md5: function (data) {
            if (ArrayBuffer.isView(data) || data instanceof ArrayBuffer) {
              return cryptoCall({ op: 'md5', dataB64: bytesToB64(toBytes(data)) }).hex;
            }
            return cryptoCall({ op: 'md5', text: String(data) }).hex;
          },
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
            var n = Number(size);
            if (!isFinite(n) || Math.floor(n) !== n || n < 0) {
              throw new TypeError('randomBytes 需要非负整数长度');
            }
            return wrapBytes(b64ToBytes(cryptoCall({ op: 'randomBytes', size: n }).dataB64));
          }
        },
        buffer: bufferUtil,
        zlib: {
          // 失败必须以 rejected Promise 呈现：同步 throw 会让
          // inflate(x).catch(...) 这类写法在拿到 Promise 前就炸
          inflate: function (data) {
            try {
              return Promise.resolve(wrapBytes(b64ToBytes(
                cryptoCall({ op: 'zlibInflate', dataB64: bytesToB64(toBytes(data)) }).dataB64)));
            } catch (e) { return Promise.reject(e); }
          },
          deflate: function (data) {
            try {
              return Promise.resolve(wrapBytes(b64ToBytes(
                cryptoCall({ op: 'zlibDeflate', dataB64: bytesToB64(toBytes(data)) }).dataB64)));
            } catch (e) { return Promise.reject(e); }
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
    function lxDispatch(envelopeJson) {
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
    }
    // 宿主入口不可写：脚本改掉它们只会让自己的回调/结果投递失效，
    // 锁住能把这类误伤变成明确的赋值失败而不是静默挂死
    Object.defineProperty(globalThis, '__lx_dispatch', { value: lxDispatch });
    Object.defineProperty(globalThis, '__lx_deliver', { value: lxDeliver });
    Object.defineProperty(globalThis, '__lx_timer', { value: lxTimer });
  })();
""".trimIndent()
}

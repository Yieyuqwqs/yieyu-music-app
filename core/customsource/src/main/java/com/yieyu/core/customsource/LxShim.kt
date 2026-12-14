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

    // intrinsics 捕获进闭包：脚本顶层跑在 shim 之后，若 shim 每次
    // 调用都现查全局序列化/属性定义等函数，脚本先猴子补丁
    // 就能劫持 shim 的结果
    // 序列化与宿主入口锁定。捕获的是函数本体，脚本改全局属性
    // 影响不到闭包里这份。实例方法（text.slice 等）不在此列：
    // 那是脚本自己数据的常规操作面，逐个捕获收益低、误杀面大。
    var jsonParse = JSON.parse;
    var jsonStringify = JSON.stringify;
    var objectKeys = Object.keys;
    var objectDefineProperty = Object.defineProperty;
    var objectHasOwn = Object.prototype.hasOwnProperty;
    // 锁键不锁形：既有键不可写不可配置（猴子补丁劫持不了），
    // 对象保持可扩展——严格模式脚本往 lx/子对象挂自己的缓存/
    // 辅助函数是常见写法，整形冻结会让它顶层 TypeError 整份误杀
    function lockKeys(obj) {
      objectKeys(obj).forEach(function (key) {
        objectDefineProperty(obj, key, {
          writable: false, configurable: false
        });
      });
      return obj;
    }
    var arrayIsArray = Array.isArray;
    var arrayMap = Array.prototype.map;
    var arraySlice = Array.prototype.slice;
    // Promise.resolve/reject 解绑调用会因 this 不是 Promise 抛错，
    // 必须 bind 住本体再捕获
    var promiseResolve = Promise.resolve.bind(Promise);
    var promiseReject = Promise.reject.bind(Promise);
    var PromiseCtor = Promise;
    var mathMax = Math.max;
    var mathMin = Math.min;
    var mathFloor = Math.floor;
    var encodeUriComponent = encodeURIComponent;
    var decodeUriComponent = decodeURIComponent;
    var isFiniteNum = isFinite;
    var stringCtor = String;
    var numberCtor = Number;
    var ErrorCtor = Error;
    var TypeErrorCtor = TypeError;
    var RangeErrorCtor = RangeError;
    var Uint8ArrayCtor = Uint8Array;
    var uint8Slice = Uint8Array.prototype.slice;
    var uint8Subarray = Uint8Array.prototype.subarray;
    var ArrayBufferCtor = ArrayBuffer;
    var arrayBufferIsView = ArrayBuffer.isView;
    // shim 自建构造器同理捕获（定义后赋值）：脚本替换
    // globalThis.URLSearchParams 不该改变请求体编码判定
    var URLCtor;
    var URLSearchParamsCtor;
    var FormDataCtor;

    var requestCallbacks = {};
    var timers = {};
    var nextId = 1;
    var requestHandler = null;
    var resultSent = false;
    var updateAlertSent = false;

    function safeText(value) {
      if (value === null) return 'null';
      if (value === undefined) return 'undefined';
      if (typeof value === 'string') return value;
      if (value instanceof ErrorCtor) {
        // 带上错误名：只有 message 时用户分不清是 TypeError 还是脚本主动 reject
        var name = value.name && value.name !== 'Error' ? value.name + ': ' : '';
        return name + (value.message || stringCtor(value));
      }
      try { return jsonStringify(value); } catch (e) { return stringCtor(value); }
    }
    function log(level, args) {
      // 宿主每行只留 500 字，shim 先截断，免得把几 MB 字符串白白过桥
      try {
        hostLog(level, arrayMap.call(args, safeText).join(' ').slice(0, 2000));
      } catch (e) {}
    }
    // console 方法表（顺序即键序）：方法名 -> 宿主日志级别，
    // null 表示吞掉（脚本调了不报错即可），函数表示自定义实现
    var CONSOLE_METHODS = [
      ['log', 'log'], ['info', 'info'], ['warn', 'warn'], ['error', 'error'],
      ['debug', 'debug'], ['trace', 'debug'], ['dir', 'log'], ['table', 'log'],
      ['assert', function (cond) {
        if (!cond) log('error', arraySlice.call(arguments, 1));
      }],
      ['count', null], ['time', null], ['timeEnd', null],
      ['group', null], ['groupEnd', null]
    ];
    globalThis.console = {};
    CONSOLE_METHODS.forEach(function (entry) {
      var level = entry[1];
      globalThis.console[entry[0]] = typeof level === 'function' ? level
        : level === null ? function () {}
        : function () { log(level, arguments); };
    });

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
      var clean = stringCtor(text).replace(/\s/g, '').replace(/-/g, '+').replace(/_/g, '/');
      if (strict && /[^A-Za-z0-9+/=]/.test(clean)) {
        throw new ErrorCtor('atob: 输入不是合法的 base64');
      }
      clean = clean.replace(/[^A-Za-z0-9+/=]/g, '').replace(/=+$/, '');
      if (clean.length % 4 === 1) {
        if (strict) throw new ErrorCtor('atob: 输入不是合法的 base64');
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
      return new Uint8ArrayCtor(out);
    }
    function cryptoCall(payload) {
      var resp = jsonParse(hostCrypto(jsonStringify(payload)));
      if (resp && resp.error) throw new ErrorCtor(resp.error);
      return resp;
    }
    function wrapBytes(bytes) {
      // slice/subarray 的结果也要带编码 toString：脚本拿 enc.slice(..)
      // .toString('hex') 是常见写法，以前拿到的是逗号数字串
      var methods = {
        toString: function (encoding) {
          return cryptoCall({ op: 'bufferToString', dataB64: bytesToB64(bytes), encoding: encoding || 'utf-8' }).text;
        },
        slice: function (begin, end) {
          return wrapBytes(uint8Slice.call(bytes, begin, end));
        },
        subarray: function (begin, end) {
          return wrapBytes(uint8Subarray.call(bytes, begin, end));
        },
        toJSON: function () {
          return { type: 'Buffer', data: arraySlice.call(bytes) };
        }
      };
      try {
        objectKeys(methods).forEach(function (name) {
          objectDefineProperty(bytes, name, {
            value: methods[name], writable: true, configurable: true
          });
        });
      } catch (e) {}
      return bytes;
    }
    // 字节归一策略表，顺序即语义：Uint8Array 必须排在通用视图之前，
    // 视图按其窗口取字节（Int8Array/DataView 不能丢 offset）
    var BYTE_CONVERTERS = [
      [function (d) { return d instanceof Uint8ArrayCtor; },
       function (d) { return d; }],
      [function (d) { return arrayBufferIsView(d); },
       function (d) { return new Uint8ArrayCtor(d.buffer, d.byteOffset, d.byteLength); }],
      [function (d) { return d instanceof ArrayBufferCtor; },
       function (d) { return new Uint8ArrayCtor(d); }],
      [function (d) { return arrayIsArray(d); },
       function (d) { return new Uint8ArrayCtor(d); }],
      [function (d) { return typeof d === 'string'; },
       function (d, encoding) {
         return b64ToBytes(cryptoCall({ op: 'bufferFrom', text: d, encoding: encoding || 'utf-8' }).dataB64);
       }]
    ];
    function toBytes(data, encoding) {
      for (var i = 0; i < BYTE_CONVERTERS.length; i++) {
        if (BYTE_CONVERTERS[i][0](data)) return BYTE_CONVERTERS[i][1](data, encoding);
      }
      throw new ErrorCtor('不支持的字节数据类型');
    }
    var bufferUtil = {
      from: function (data, encoding) {
        // Buffer.from(arrayBuffer, offset, length) 三参形态
        if (data instanceof ArrayBufferCtor && typeof encoding === 'number') {
          var offset = encoding || 0;
          var length = arguments[2] === undefined
            ? data.byteLength - offset : arguments[2];
          return wrapBytes(new Uint8ArrayCtor(data, offset, length));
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
        var bytes = new Uint8ArrayCtor(mathMax(0, mathFloor(numberCtor(size) || 0)));
        // 填充策略：数字填单字节，字符串/字节数组按图案循环，其余留零
        var pattern = typeof fill === 'string' && fill.length ? toBytes(fill)
          : fill instanceof Uint8ArrayCtor && fill.length ? fill : null;
        if (typeof fill === 'number') bytes.fill(fill & 255);
        else if (pattern) {
          for (var i = 0; i < bytes.length; i++) bytes[i] = pattern[i % pattern.length];
        }
        return wrapBytes(bytes);
      },
      concat: function (list, totalLength) {
        var total = 0, i;
        for (i = 0; i < list.length; i++) total += list[i].length;
        var out = new Uint8ArrayCtor(totalLength === undefined ? total : totalLength);
        var offset = 0;
        for (i = 0; i < list.length && offset < out.length; i++) {
          var chunk = toBytes(list[i]);
          out.set(chunk.subarray(0, out.length - offset), offset);
          offset += chunk.length;
        }
        return wrapBytes(out);
      },
      isBuffer: function (value) { return value instanceof Uint8ArrayCtor; },
      byteLength: function (text, encoding) { return toBytes(stringCtor(text), encoding).length; }
    };
    globalThis.atob = function (text) {
      return bufferUtil.bufToString(b64ToBytes(text, true), 'binary');
    };
    globalThis.btoa = function (text) {
      var str = stringCtor(text);
      if (/[^\x00-\xff]/.test(str)) throw new ErrorCtor('btoa: 输入包含 Latin1 之外的字符');
      return bytesToB64(toBytes(str, 'binary'));
    };
    globalThis.TextEncoder = function () { this.encoding = 'utf-8'; };
    globalThis.TextEncoder.prototype.encode = function (text) { return toBytes(stringCtor(text)); };
    globalThis.TextEncoder.prototype.encodeInto = function (text, dest) {
      var bytes = toBytes(stringCtor(text));
      var written = mathMin(bytes.length, dest.length);
      dest.set(bytes.subarray(0, written));
      return { read: stringCtor(text).length, written: written };
    };
    globalThis.TextDecoder = function (label) {
      var enc = stringCtor(label || 'utf-8').toLowerCase();
      if (['utf-8', 'utf8', 'utf-16le', 'utf16le', 'latin1', 'iso-8859-1'].indexOf(enc) < 0) {
        throw new RangeErrorCtor('TextDecoder 不支持的编码: ' + label);
      }
      this.encoding = enc;
    };
    globalThis.TextDecoder.prototype.decode = function (bytes) {
      if (!bytes) return '';
      return bufferUtil.bufToString(toBytes(bytes), this.encoding);
    };
    if (typeof globalThis.queueMicrotask !== 'function') {
      globalThis.queueMicrotask = function (fn) {
        promiseResolve().then(function () { fn(); });
      };
    }

    // ---- 定时器：宿主计时，到点回调进上下文 ----
    function setTimer(fn, delay, interval, args) {
      if (typeof fn !== 'function') {
        throw new TypeErrorCtor('setTimeout/setInterval 需要函数回调');
      }
      var id = nextId++;
      var ms = mathMax(0, mathMin(numberCtor(delay) || 0, 30000));
      timers[id] = { fn: fn, interval: interval ? mathMax(1, ms) : -1, args: args };
      // 宿主拒绝（数量超限）时同步抛错，脚本能 catch；以前静默丢弃，
      // 定时器永不触发、解析只能干等到总超时
      if (hostTimer(id, ms) === false) {
        delete timers[id];
        throw new ErrorCtor('定时器数量超过沙箱上限');
      }
      return id;
    }
    globalThis.setTimeout = function (fn, delay) {
      return setTimer(fn, delay, false, arraySlice.call(arguments, 2));
    };
    globalThis.setInterval = function (fn, delay) {
      return setTimer(fn, delay, true, arraySlice.call(arguments, 2));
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
      try { return decodeUriComponent(text); } catch (e) { return text; }
    }
    // 对象自有键值对（for-in 顺序）；多处「普通对象 -> pairs」共用
    function ownEntries(obj) {
      var pairs = [];
      for (var key in obj) {
        if (objectHasOwn.call(obj, key)) pairs.push([key, obj[key]]);
      }
      return pairs;
    }
    // URLSearchParams 与 FormData 共用的 pair-list 原型方法；
    // 唯一差异是 append 是否把值也 String 化（FormData 值原样保留）
    function installPairList(proto, stringifyValue) {
      proto.append = function (k, v) {
        this._pairs.push([stringCtor(k), stringifyValue ? stringCtor(v) : v]);
      };
      proto.set = function (k, v) {
        this._pairs = this._pairs.filter(function (p) { return p[0] !== stringCtor(k); });
        this.append(k, v);
      };
      proto.get = function (k) {
        for (var i = 0; i < this._pairs.length; i++) {
          if (this._pairs[i][0] === stringCtor(k)) return this._pairs[i][1];
        }
        return null;
      };
      proto.has = function (k) { return this.get(k) !== null; };
      proto.delete = function (k) {
        this._pairs = this._pairs.filter(function (p) { return p[0] !== stringCtor(k); });
      };
      proto.forEach = function (fn) {
        var self = this;
        this._pairs.forEach(function (p) { fn(p[1], p[0], self); });
      };
    }
    function pairIterator(pairs, pick) {
      var snapshot = pairs.slice(), i = 0;
      return { next: function () {
        return i < snapshot.length
          ? { value: pick(snapshot[i++]), done: false }
          : { value: undefined, done: true };
      } };
    }
    globalThis.URLSearchParams = function (init) {
      this._pairs = [];
      var self = this;
      // init 形态策略：查询串 / pairs 数组 / 另一个 pair-list / 普通对象
      var strategies = [
        [typeof init === 'string', function () {
          var text = init.charAt(0) === '?' ? init.slice(1) : init;
          text.split('&').forEach(function (part) {
            if (!part) return;
            var eq = part.indexOf('=');
            var rawKey = eq < 0 ? part : part.slice(0, eq);
            var rawValue = eq < 0 ? '' : part.slice(eq + 1);
            self.append(
              safeDecode(rawKey.replace(/\+/g, ' ')),
              safeDecode(rawValue.replace(/\+/g, ' ')));
          });
        }],
        [arrayIsArray(init), function () {
          init.forEach(function (pair) { self.append(pair[0], pair[1]); });
        }],
        [!!init && typeof init === 'object' && arrayIsArray(init._pairs), function () {
          init._pairs.forEach(function (pair) { self.append(pair[0], pair[1]); });
        }],
        [!!init && typeof init === 'object', function () {
          ownEntries(init).forEach(function (pair) { self.append(pair[0], stringCtor(pair[1])); });
        }]
      ];
      for (var i = 0; i < strategies.length; i++) {
        if (strategies[i][0]) { strategies[i][1](); break; }
      }
    };
    URLSearchParamsCtor = globalThis.URLSearchParams;
    installPairList(globalThis.URLSearchParams.prototype, true);
    globalThis.URLSearchParams.prototype.getAll = function (k) {
      return this._pairs.filter(function (p) { return p[0] === stringCtor(k); })
        .map(function (p) { return p[1]; });
    };
    globalThis.URLSearchParams.prototype.entries = function () {
      return pairIterator(this._pairs, function (p) { return p.slice(); });
    };
    globalThis.URLSearchParams.prototype.keys = function () {
      return pairIterator(this._pairs, function (p) { return p[0]; });
    };
    globalThis.URLSearchParams.prototype.values = function () {
      return pairIterator(this._pairs, function (p) { return p[1]; });
    };
    globalThis.URLSearchParams.prototype.sort = function () {
      this._pairs.sort(function (a, b) { return a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0; });
    };
    globalThis.URLSearchParams.prototype.toString = function () {
      return this._pairs.map(function (p) {
        return encodeUriComponent(p[0]) + '=' + encodeUriComponent(p[1]);
      }).join('&');
    };
    // 相对地址对 base 的解析表：前缀 -> 拼法（顺序即优先级，// 先于 /）
    var RELATIVE_RESOLVERS = [
      ['//', function (b, t) { return b.protocol + t; }],
      ['/', function (b, t) { return b.origin + t; }],
      ['?', function (b, t) { return b.origin + b.pathname + t; }],
      ['#', function (b, t) { return b.origin + b.pathname + b.search + t; }],
      ['', function (b, t) {
        var dir = b.pathname.slice(0, b.pathname.lastIndexOf('/') + 1);
        return b.origin + dir + t;
      }]
    ];
    function resolveAgainstBase(text, base) {
      var baseUrl = new URLCtor(stringCtor(base));
      for (var i = 0; i < RELATIVE_RESOLVERS.length; i++) {
        var prefix = RELATIVE_RESOLVERS[i][0];
        if (text.slice(0, prefix.length) === prefix) {
          return RELATIVE_RESOLVERS[i][1](baseUrl, text);
        }
      }
      return text;
    }
    function splitHostPort(host) {
      // IPv6 字面量 [..]:port 与普通 host:port 两种形态
      var bracketed = host.charAt(0) === '[';
      var close = bracketed ? host.indexOf(']') : -1;
      var colon = bracketed ? -1 : host.lastIndexOf(':');
      var hostnameEnd = bracketed ? (close > 0 ? close + 1 : host.length)
        : (colon > 0 ? colon : host.length);
      var portStart = bracketed
        ? (close > 0 && host.charAt(close + 1) === ':' ? close + 2 : -1)
        : (colon > 0 ? colon + 1 : -1);
      return {
        hostname: host.slice(0, hostnameEnd),
        port: portStart >= 0 ? host.slice(portStart) : ''
      };
    }
    globalThis.URL = function (url, base) {
      var text = stringCtor(url);
      if (base !== undefined && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(text)) {
        text = resolveAgainstBase(text, base);
      }
      var match = /^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(text);
      if (!match) throw new ErrorCtor('Invalid URL: ' + url);
      this.protocol = match[1].toLowerCase();
      this.host = match[2];
      var hostPort = splitHostPort(this.host);
      this.hostname = hostPort.hostname;
      this.port = hostPort.port;
      this.pathname = match[3] || '/';
      this.hash = match[5] || '';
      this.origin = this.protocol + '//' + this.host;
      this.searchParams = new URLSearchParamsCtor(match[4] || '');
      var self = this;
      // search/href 随 searchParams 变更实时反映，脚本改参数后取 href 才对
      objectDefineProperty(this, 'search', {
        get: function () {
          var q = self.searchParams.toString();
          return q ? '?' + q : '';
        },
        enumerable: true
      });
      objectDefineProperty(this, 'href', {
        get: function () {
          return self.origin + self.pathname + self.search + self.hash;
        },
        enumerable: true
      });
    };
    globalThis.URL.prototype.toString = function () { return this.href; };
    URLCtor = globalThis.URL;

    globalThis.FormData = function () { this._pairs = []; };
    FormDataCtor = globalThis.FormData;
    installPairList(globalThis.FormData.prototype, false);

    globalThis.Headers = function (init) {
      this._map = {};
      var self = this;
      // init 形态：pairs 数组 / 带 forEach 的 Headers 式对象 / 普通对象
      if (arrayIsArray(init)) {
        init.forEach(function (pair) { self.append(pair[0], pair[1]); });
      } else if (init && typeof init === 'object' && typeof init.forEach === 'function') {
        init.forEach(function (v, k) { self.append(k, v); });
      } else if (init && typeof init === 'object') {
        ownEntries(init).forEach(function (pair) { self.append(pair[0], pair[1]); });
      }
    };
    globalThis.Headers.prototype.append = function (k, v) {
      var name = stringCtor(k).toLowerCase();
      this._map[name] = name in this._map ? this._map[name] + ', ' + stringCtor(v) : stringCtor(v);
    };
    globalThis.Headers.prototype.set = function (k, v) {
      this._map[stringCtor(k).toLowerCase()] = stringCtor(v);
    };
    globalThis.Headers.prototype.get = function (k) {
      var name = stringCtor(k).toLowerCase();
      return name in this._map ? this._map[name] : null;
    };
    globalThis.Headers.prototype.has = function (k) {
      return stringCtor(k).toLowerCase() in this._map;
    };
    globalThis.Headers.prototype.delete = function (k) {
      delete this._map[stringCtor(k).toLowerCase()];
    };
    globalThis.Headers.prototype.forEach = function (fn) {
      var self = this;
      ownEntries(this._map).forEach(function (pair) { fn(pair[1], pair[0], self); });
    };

    function normalizeHeaders(src) {
      var headers = {};
      if (!src) return headers;
      // 来源形态：pairs 数组 / Headers 实例（_map）/ 普通对象
      if (arrayIsArray(src)) {
        src.forEach(function (pair) { headers[stringCtor(pair[0])] = stringCtor(pair[1]); });
      } else if (typeof src.forEach === 'function' && src._map) {
        src.forEach(function (v, k) { headers[k] = v; });
      } else if (typeof src === 'object') {
        ownEntries(src).forEach(function (pair) { headers[pair[0]] = stringCtor(pair[1]); });
      }
      return headers;
    }

    // ---- lx.request：唯一网络通道 ----
    function encodeForm(obj) {
      var parts = [];
      ownEntries(obj).forEach(function (pair) {
        var values = arrayIsArray(pair[1]) ? pair[1] : [pair[1]];
        values.forEach(function (item) {
          parts.push(encodeUriComponent(pair[0]) + '=' + encodeUriComponent(stringCtor(item)));
        });
      });
      return parts.join('&');
    }
    function buildMultipart(pairs) {
      var boundary = '----YieYuCustomSource' + nextId++;
      var body = '';
      pairs.forEach(function (pair) {
        var value = pair[1];
        if (typeof value !== 'string' && typeof value !== 'number') {
          throw new ErrorCtor('formData 只支持文本字段');
        }
        body += '--' + boundary + '\r\nContent-Disposition: form-data; name="' +
          stringCtor(pair[0]).replace(/"/g, '') + '"\r\n\r\n' + stringCtor(value) + '\r\n';
      });
      body += '--' + boundary + '--\r\n';
      return { body: body, contentType: 'multipart/form-data; boundary=' + boundary };
    }
    function formDataPairs(formData) {
      return formData && arrayIsArray(formData._pairs)
        ? formData._pairs : ownEntries(formData);
    }
    // 请求体编码策略表，顺序即优先级：form > formData > body 各形态；
    // 每条产出 { body, bodyBase64, contentType }，contentType 可为 null
    var BODY_ENCODERS = [
      [function (o) { return !!o.form; },
       function (o) {
         return { body: encodeForm(o.form), bodyBase64: false,
                  contentType: 'application/x-www-form-urlencoded' };
       }],
      [function (o) { return !!o.formData; },
       function (o) {
         var multi = buildMultipart(formDataPairs(o.formData));
         return { body: multi.body, bodyBase64: false, contentType: multi.contentType };
       }],
      [function (o) { return o.body === undefined || o.body === null; },
       function () { return { body: null, bodyBase64: false, contentType: null }; }],
      [function (o) { return typeof o.body === 'string'; },
       function (o) { return { body: o.body, bodyBase64: false, contentType: null }; }],
      [function (o) { return o.body instanceof URLSearchParamsCtor; },
       function (o) {
         return { body: o.body.toString(), bodyBase64: false,
                  contentType: 'application/x-www-form-urlencoded' };
       }],
      [function (o) { return o.body instanceof FormDataCtor; },
       function (o) {
         var multi = buildMultipart(formDataPairs(o.body));
         return { body: multi.body, bodyBase64: false, contentType: multi.contentType };
       }],
      [function (o) { return arrayBufferIsView(o.body) || o.body instanceof ArrayBufferCtor; },
       function (o) {
         return { body: bytesToB64(toBytes(o.body)), bodyBase64: true, contentType: null };
       }],
      [function () { return true; },
       function (o) {
         return { body: jsonStringify(o.body), bodyBase64: false,
                  contentType: 'application/json' };
       }]
    ];
    function encodeRequestBody(options) {
      for (var i = 0; i < BODY_ENCODERS.length; i++) {
        if (BODY_ENCODERS[i][0](options)) return BODY_ENCODERS[i][1](options);
      }
      throw new ErrorCtor('不支持的请求体类型');
    }
    function lxRequest(url, options, callback) {
      if (typeof options === 'function') { callback = options; options = {}; }
      options = options || {};
      if (typeof callback !== 'function') throw new ErrorCtor('lx.request 需要回调函数');
      var id = nextId++;
      var headers = normalizeHeaders(options.headers);
      var encoded;
      try {
        encoded = encodeRequestBody(options);
      } catch (e) {
        setTimeout(function () { callback(e); }, 0);
        return function () {};
      }
      // 策略给出的 contentType 只在脚本没自带时补上
      var hasContentType = objectKeys(headers).some(function (n) {
        return n.toLowerCase() === 'content-type';
      });
      if (encoded.contentType && !hasContentType) {
        headers['Content-Type'] = encoded.contentType;
      }
      var body = encoded.body, bodyBase64 = encoded.bodyBase64;
      requestCallbacks[id] = { callback: callback, binary: !!options.binary };
      hostRequest(id, jsonStringify({
        url: stringCtor(url),
        method: stringCtor(options.method || 'GET'),
        headers: headers,
        body: body,
        bodyBase64: bodyBase64,
        timeoutMs: numberCtor(options.timeout) || 0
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
    // 响应头名宿主统一小写；脚本可能按 Content-Type 这种写法查，
    // 两种形态都给（JS 对象里大小写不同的键互不冲突）
    function aliasTitledHeaders(headers) {
      if (!headers) return;
      objectKeys(headers).forEach(function (name) {
        var titled = name.replace(/(^|-)([a-z])/g, function (m, dash, ch) {
          return dash + ch.toUpperCase();
        });
        if (!(titled in headers)) headers[titled] = headers[name];
      });
    }
    function decodeResponseBody(resp, binary) {
      if (resp.bodyBase64) return wrapBytes(b64ToBytes(resp.bodyBase64));
      // 脚本显式要二进制（options.binary）：body 给字节而不是文本/JSON
      if (binary) return wrapBytes(toBytes(resp.bodyText || ''));
      var text = resp.bodyText || '';
      var trimmed = text.trim();
      var contentType = '';
      for (var hn in resp.headers) {
        if (hn.toLowerCase() === 'content-type') contentType = stringCtor(resp.headers[hn]);
      }
      // JSON 响应按 content-type 或形态解析，包括 123 / "str" / null
      // 这类标量体；以前只认 {/[ 开头，标量 JSON 回给脚本的是字符串
      var looksJson = contentType.indexOf('json') >= 0 ||
        trimmed.charAt(0) === '{' || trimmed.charAt(0) === '[';
      if (!looksJson) return text;
      try { return jsonParse(trimmed); } catch (e) { return text; }
    }
    function lxDeliver(id, payloadJson) {
      var entry = requestCallbacks[id];
      if (!entry) return;
      delete requestCallbacks[id];
      var callback = entry.callback;
      var payload = jsonParse(payloadJson);
      if (payload.error) { callback(new ErrorCtor(payload.error)); return; }
      var resp = payload.response;
      aliasTitledHeaders(resp.headers);
      resp.status = resp.statusCode;
      resp.body = decodeResponseBody(resp, entry.binary);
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
          if (this.aborted) throw this.reason || new ErrorCtor('AbortError');
        }
      };
      this.signal._listeners = listeners;
    };
    globalThis.AbortController.prototype.abort = function (reason) {
      if (this.signal.aborted) return;
      this.signal.aborted = true;
      this.signal.reason = reason || new ErrorCtor('AbortError');
      this.signal._listeners.slice().forEach(function (fn) { fn(); });
      if (typeof this.signal.onabort === 'function') this.signal.onabort();
    };
    globalThis.fetch = function (url, options) {
      options = options || {};
      var signal = options.signal;
      return new PromiseCtor(function (resolve, reject) {
        if (signal && signal.aborted) {
          reject(signal.reason || new ErrorCtor('AbortError'));
          return;
        }
        var settled = false;
        var cancel = lxRequest(url, {
          method: options.method || 'GET',
          headers: options.headers || {},
          body: options.body,
          // 始终按字节拿响应，text/json/arrayBuffer 都从同一份字节派生；
          // 以前 arrayBuffer 会把已解析的 body 再序列化一遍，
          // 文本响应拿到的是带引号的字节
          binary: true
        }, function (err, resp) {
          if (settled) return;
          settled = true;
          if (err) { reject(err); return; }
          var bytes = resp.body instanceof Uint8ArrayCtor ? resp.body : toBytes(stringCtor(resp.body));
          resolve({
            ok: resp.statusCode >= 200 && resp.statusCode < 300,
            status: resp.statusCode,
            statusText: resp.statusMessage || '',
            headers: {
              get: function (name) {
                for (var n in resp.headers) {
                  if (n.toLowerCase() === stringCtor(name).toLowerCase()) return resp.headers[n];
                }
                return null;
              },
              has: function (name) { return this.get(name) !== null; },
              forEach: function (fn) {
                for (var n in resp.headers) {
                  // 只迭代宿主给的小写名，标题形态是给脚本查的别名
                  if (objectHasOwn.call(resp.headers, n) &&
                      n === n.toLowerCase()) {
                    fn(resp.headers[n], n);
                  }
                }
              }
            },
            text: function () {
              return promiseResolve(bufferUtil.bufToString(bytes, 'utf-8'));
            },
            json: function () {
              return promiseResolve().then(function () {
                return jsonParse(bufferUtil.bufToString(bytes, 'utf-8'));
              });
            },
            arrayBuffer: function () {
              return promiseResolve(
                bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength));
            }
          });
        });
        if (signal && typeof signal.addEventListener === 'function') {
          signal.addEventListener('abort', function () {
            if (settled) return;
            settled = true;
            cancel();
            reject(signal.reason || new ErrorCtor('AbortError'));
          });
        }
      });
    };

    function aesCall(op, data, mode, key, iv) {
      return wrapBytes(b64ToBytes(cryptoCall({
        op: op,
        dataB64: bytesToB64(toBytes(data)),
        mode: stringCtor(mode),
        keyB64: bytesToB64(toBytes(key)),
        ivB64: iv ? bytesToB64(toBytes(iv)) : ''
      }).dataB64));
    }
    // zlib 失败必须以 rejected Promise 呈现：同步 throw 会让
    // inflate(x).catch(...) 这类写法在拿到 Promise 前就炸
    function zlibCall(op, data) {
      try {
        return promiseResolve(wrapBytes(b64ToBytes(
          cryptoCall({ op: op, dataB64: bytesToB64(toBytes(data)) }).dataB64)));
      } catch (e) { return promiseReject(e); }
    }

    // ---- lx 主对象 ----
    var lx = {
      EVENT_NAMES: lockKeys({ request: 'request', inited: 'inited', updateAlert: 'updateAlert' }),
      env: 'mobile',
      version: '1.0.0',
      currentScriptInfo: __LX_SCRIPT_INFO_JSON__,
      request: lxRequest,
      on: function (eventName, handler) {
        if (eventName !== 'request') return lx;
        if (typeof handler !== 'function') {
          throw new TypeErrorCtor('lx.on(request) 需要函数处理器');
        }
        requestHandler = handler;
        // 通知宿主已注册：探活失败文案靠它区分「没注册」与「注册了
        // 但没发 inited」；脚本伪造这个事件也只影响错误文案，无能力
        try {
          hostSend(jsonStringify({ event: '__handlerRegistered', data: {} }));
        } catch (e) {}
        return lx;
      },
      send: function (eventName, data) {
        var event = stringCtor(eventName);
        // updateAlert 只许一次：更新提示是展示文案，脚本反复发
        // 只会刷宿主状态/落盘；首份为准，后发静默吞掉（宿主同口径）
        if (event === 'updateAlert') {
          if (updateAlertSent) return promiseResolve();
          updateAlertSent = true;
        }
        hostSend(jsonStringify({ event: event, data: data || {} }));
        // 落雪宿主的 send 返回 Promise，个别脚本会 await/.then 它；
        // 返回 undefined 会让这类脚本在顶层直接 TypeError 被误杀
        return promiseResolve();
      },
      utils: {
        crypto: {
          md5: function (data) {
            var payload = arrayBufferIsView(data) || data instanceof ArrayBufferCtor
              ? { op: 'md5', dataB64: bytesToB64(toBytes(data)) }
              : { op: 'md5', text: stringCtor(data) };
            return cryptoCall(payload).hex;
          },
          aesEncrypt: function (data, mode, key, iv) {
            return aesCall('aesEncrypt', data, mode, key, iv);
          },
          aesDecrypt: function (data, mode, key, iv) {
            return aesCall('aesDecrypt', data, mode, key, iv);
          },
          rsaEncrypt: function (data, key) {
            return wrapBytes(b64ToBytes(cryptoCall({
              op: 'rsaEncrypt', dataB64: bytesToB64(toBytes(data)), key: stringCtor(key)
            }).dataB64));
          },
          randomBytes: function (size) {
            var n = numberCtor(size);
            if (!isFiniteNum(n) || mathFloor(n) !== n || n < 0) {
              throw new TypeErrorCtor('randomBytes 需要非负整数长度');
            }
            return wrapBytes(b64ToBytes(cryptoCall({ op: 'randomBytes', size: n }).dataB64));
          }
        },
        buffer: bufferUtil,
        zlib: {
          inflate: function (data) { return zlibCall('zlibInflate', data); },
          deflate: function (data) { return zlibCall('zlibDeflate', data); }
        }
      }
    };
    // 锁 lx 本体既有键（含 utils 子对象与 currentScriptInfo）：
    // 脚本猴子补丁 lx.request/lx.send 劫持不了后续派发；
    // globalThis.lx 本身也锁成不可写，换不掉整个对象。
    // 对象保持可扩展，脚本挂自己的属性不被误杀。
    [lx.utils.crypto, lx.utils.buffer, lx.utils.zlib, lx.utils,
      lx.currentScriptInfo, lx].forEach(lockKeys);
    objectDefineProperty(globalThis, 'lx', { value: lx });
    globalThis.window = globalThis;
    globalThis.global = globalThis;

    // ---- 宿主派发 musicUrl ----
    function sendResult(payload) {
      if (resultSent) return;
      resultSent = true;
      hostResult(jsonStringify(payload));
    }
    function lxDispatch(envelopeJson) {
      var envelope = jsonParse(envelopeJson);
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
      promiseResolve(outcome).then(function (value) {
        // musicUrl 交回字符串（纯直链兼容）或对象：对象走白名单
        // 只透传 {url, qmc2_ekey, expires_in} 三字段，脚本塞的
        // cookie/headers 等一律砍掉，宿主单点归一（缺席等价
        // ekey 明文、坏 ekey 标加密保留 url、expires 无效丢字段，
        // 永不整份拒绝）。lyric/pic 维持旧口径：{url} 取 url
        // 字符串（pic），其余对象整体序列化给宿主拆（lyric）。
        var text;
        if (typeof value === 'string') {
          text = value;
        } else if (value && typeof value === 'object' &&
            envelope.action === 'musicUrl') {
          var picked = {};
          if (typeof value.url === 'string') picked.url = value.url;
          if (value.qmc2_ekey !== undefined) picked.qmc2_ekey = value.qmc2_ekey;
          if (value.expires_in !== undefined) picked.expires_in = value.expires_in;
          text = jsonStringify(picked);
        } else if (value && typeof value.url === 'string') {
          text = value.url;
        } else if (value && typeof value === 'object') {
          text = jsonStringify(value);
        } else {
          text = null;
        }
        if (text) sendResult({ ok: true, value: text });
        else sendResult({ ok: false, error: '脚本没有返回结果' });
      }, function (e) {
        sendResult({ ok: false, error: safeText(e) });
      });
    }
    // 宿主入口不可写：脚本改掉它们只会让自己的回调/结果投递失效，
    // 锁住能把这类误伤变成明确的赋值失败而不是静默挂死
    objectDefineProperty(globalThis, '__lx_dispatch', { value: lxDispatch });
    objectDefineProperty(globalThis, '__lx_deliver', { value: lxDeliver });
    objectDefineProperty(globalThis, '__lx_timer', { value: lxTimer });
  })();
""".trimIndent()
}

/*
 * AndCode DevTools page agent.
 *
 * Runs in every frame of a page shown in AndCode's browser, before the page's own scripts when the
 * WebView supports document-start scripts. It records console output, uncaught errors, fetch/XHR
 * traffic and resource timings, and posts them to the app through the `__andcodeDevtoolsBridge`
 * message port the app registers. The app reads the DOM, storage and timings, and evaluates code,
 * through the functions on `window.__andcodeDT`.
 *
 * It must never break the page: every hook is wrapped so a failure here is swallowed, originals are
 * always called, and nothing is posted when the bridge is missing.
 */
(function () {
  'use strict';
  if (window.__andcodeDT) return;

  var bridge = window.__andcodeDevtoolsBridge;
  var MAX_STRING = 4000;
  var MAX_BODY = 64 * 1024;
  var MAX_KEYS = 80;
  var MAX_DEPTH = 3;
  var isTop = window === window.top;
  var frame = isTop ? '' : String(location.href);

  function now() {
    return Date.now();
  }

  // Messages go out in batches: a page logging in a tight loop would otherwise wake the app's UI
  // thread once per line. Each batch is capped, and what does not fit waits for the next flush.
  var queue = [];
  var flushing = false;
  var MAX_BATCH = 200;
  var MAX_QUEUE = 2000;

  function flush() {
    flushing = false;
    if (!queue.length) return;
    var batch = queue.splice(0, MAX_BATCH);
    try {
      bridge.postMessage(JSON.stringify({ t: 'batch', items: batch }));
    } catch (e) {
      // A batch that cannot be serialized is dropped rather than breaking the page.
    }
    if (queue.length) schedule();
  }

  // Leaving the page would drop what is still queued; send all of it now, as Preserve log keeps it.
  function flushAll() {
    while (queue.length) flush();
  }

  function schedule() {
    if (flushing) return;
    flushing = true;
    setTimeout(flush, 50);
  }

  /*
   * A short log of what an agent needs to debug the page, kept in the page itself: console lines,
   * uncaught errors, failed loads and failed or 4xx/5xx requests. The browser tools read it through
   * `agentLog`; the app's own DevTools panel keeps getting everything through the bridge.
   */
  var agentLog = [];
  var agentSeq = 0;
  // Names this document's log: the agent starts again at 0 after a navigation, so a cursor from the
  // page before must not be read as one for this page.
  var agentDoc = Math.random().toString(36).slice(2, 10);
  var MAX_AGENT_LOG = 300;
  var MAX_AGENT_TEXT = 1000;

  /*
   * The requests the page made, for browser_network: fetch, XHR, WebSocket and beacon traffic with
   * their headers and bodies, and everything else the page loaded (scripts, styles, images, fonts)
   * from the browser's resource timings. Kept in the page like the log above, newest last, and
   * bounded twice: by count, and by a byte budget for bodies, so a page that polls a big JSON
   * endpoint does not grow the phone's memory. A body over the budget keeps its size, not its text.
   */
  var agentNet = [];
  var agentNetById = {};
  var agentNetSeq = 0;
  var agentBodyChars = 0;
  var MAX_AGENT_NET = 250;
  var MAX_AGENT_BODY = 16 * 1024;
  var MAX_AGENT_BODY_TOTAL = 1024 * 1024;
  var MAX_AGENT_FRAMES = 30;

  function agentNetAdd(entry) {
    agentNetSeq += 1;
    entry.seq = agentNetSeq;
    agentNet.push(entry);
    if (entry.rid) agentNetById[entry.rid] = entry;
    while (agentNet.length > MAX_AGENT_NET) agentNetDrop(agentNet.shift());
    return entry;
  }

  function agentNetDrop(entry) {
    if (entry.rid && agentNetById[entry.rid] === entry) delete agentNetById[entry.rid];
    agentBodyChars -= (entry.reqBody ? entry.reqBody.length : 0) + (entry.resBody ? entry.resBody.length : 0);
  }

  // Keeps [text] for the agent if the budget allows, dropping the oldest bodies first to make room.
  function agentKeepBody(text) {
    if (text === null || text === undefined) return null;
    text = clip(String(text), MAX_AGENT_BODY);
    for (var i = 0; agentBodyChars + text.length > MAX_AGENT_BODY_TOTAL && i < agentNet.length; i++) {
      var old = agentNet[i];
      if (old.reqBody) { agentBodyChars -= old.reqBody.length; old.reqBody = null; old.bodyDropped = true; }
      if (old.resBody) { agentBodyChars -= old.resBody.length; old.resBody = null; old.bodyDropped = true; }
    }
    agentBodyChars += text.length;
    return text;
  }

  function agentText(args) {
    return clip((args || []).map(function (a) {
      if (typeof a === 'string') return a;
      if (a && a.__t) return a.v !== undefined ? String(a.v) : a.__t;
      try { return JSON.stringify(a); } catch (e) { return String(a); }
    }).join(' '), MAX_AGENT_TEXT);
  }

  // Sign-in details, query values and fragments (tokens, signatures, an OAuth redirect's
  // #access_token) are the model's business no more than they are the log's.
  function agentUrl(url) {
    var text = String(url || '')
      .replace(/([a-z][a-z0-9+.-]*:\/\/)[^\/@\s]*@/gi, '$1')
      .replace(/#[^\s]*/g, '#…')
      .replace(/([?&][^=&#\s]*)=[^&#\s]*/g, '$1=…');
    return clip(text, MAX_AGENT_TEXT);
  }

  function agentRecord(entry) {
    agentSeq += 1;
    entry.seq = agentSeq;
    agentLog.push(entry);
    if (agentLog.length > MAX_AGENT_LOG) agentLog.shift();
  }

  function agentNote(message) {
    try {
      if (message.t === 'console') {
        if (message.level === 'group' || message.level === 'groupEnd' || message.level === 'clear') return;
        agentRecord({ kind: message.level, text: agentText(message.args), source: message.source || '', ts: message.ts });
      } else if (message.t === 'error') {
        agentRecord({
          kind: message.kind === 'resource' ? 'failed load' : 'exception',
          text: message.kind === 'resource' ? agentUrl(message.message || '') : clip(message.message || '', MAX_AGENT_TEXT),
          source: message.kind === 'resource' ? '' : message.source || '',
          stack: clip(message.stack || '', MAX_AGENT_TEXT),
          ts: message.ts,
        });
      } else if (message.t === 'net' && message.phase === 'start') {
        agentNetAdd({
          rid: message.id, kind: message.kind || 'fetch', method: message.method, url: message.url, state: 'pending',
          reqHeaders: message.reqHeaders || [], reqBody: agentKeepBody(message.reqBody), ts: message.ts || now(),
        });
      } else if (message.t === 'net' && (message.phase === 'end' || message.phase === 'error')) {
        var request = agentNetById[message.id];
        if (!request) return;
        request.duration = message.duration;
        if (message.phase === 'error') {
          request.state = message.aborted ? 'aborted' : 'failed';
          request.error = clip(message.error || '', 300);
        } else {
          request.state = 'done';
          request.status = message.status;
          request.statusText = message.statusText || '';
          request.resHeaders = message.resHeaders || [];
          request.mime = message.mime || '';
          request.size = message.size;
          request.redirected = !!message.redirected;
          request.finalUrl = message.finalUrl || '';
          if (message.resBody !== undefined) request.resBody = agentKeepBody(message.resBody);
        }
        // A request the page cancelled itself (a route change) is not a failure worth chasing.
        if (request.method === 'WS' || message.aborted) return;
        if (message.phase === 'error') {
          agentRecord({ kind: 'network', text: request.method + ' ' + agentUrl(request.url) + ' failed: ' + clip(message.error || '', 200), ts: now() });
        } else if (message.status >= 400) {
          agentRecord({ kind: 'network', text: request.method + ' ' + agentUrl(request.url) + ' -> ' + message.status + ' ' + (message.statusText || ''), ts: now() });
        }
      } else if (message.t === 'ws') {
        var socket = agentNetById[message.id];
        if (!socket) return;
        socket.frames = socket.frames || [];
        socket.frames.push({ dir: message.dir, data: clip(message.data || '', 500), ts: message.ts });
        if (socket.frames.length > MAX_AGENT_FRAMES) socket.frames.shift();
        socket.frameCount = (socket.frameCount || 0) + 1;
        if (message.dir === 'close') socket.state = 'closed';
      } else if (message.t === 'resources') {
        (message.entries || []).forEach(function (entry) {
          agentNetAdd({
            kind: 'resource', initiator: entry.initiator, method: 'GET', url: entry.url, state: 'done',
            status: entry.status || 0, duration: entry.duration, size: entry.transfer || entry.decoded || null,
            cached: entry.transfer === 0 && entry.decoded > 0, ts: entry.start,
          });
        });
      }
    } catch (e) {}
  }

  function post(message) {
    agentNote(message);
    if (!bridge) return;
    // The first message of a document goes at once, so the app resets its log before anything else.
    if (message.t === 'ready') {
      try {
        bridge.postMessage(JSON.stringify(message));
      } catch (e) {}
      return;
    }
    if (queue.length >= MAX_QUEUE) return;
    queue.push(message);
    schedule();
  }

  function clip(text, max) {
    text = String(text);
    return text.length > max ? text.slice(0, max) + '… (' + text.length + ' chars)' : text;
  }

  function describeNode(node) {
    if (!node || !node.nodeType) return String(node);
    if (node.nodeType === 3) return '#text ' + JSON.stringify(clip(node.textContent || '', 80));
    if (node.nodeType === 9) return '#document';
    if (node.nodeType !== 1) return node.nodeName;
    var label = node.tagName.toLowerCase();
    if (node.id) label += '#' + node.id;
    if (typeof node.className === 'string' && node.className.trim()) {
      label += '.' + node.className.trim().split(/\s+/).slice(0, 3).join('.');
    }
    return label;
  }

  /*
   * A value turned into JSON the app can show as a tree. Plain JSON values pass through; anything
   * JSON cannot hold becomes `{"__t": kind, ...}` so the app can label it.
   */
  function serialize(value, depth, seen) {
    depth = depth || 0;
    seen = seen || [];
    try {
      if (value === null) return null;
      var type = typeof value;
      if (type === 'undefined') return { __t: 'undefined' };
      if (type === 'string') return clip(value, MAX_STRING);
      if (type === 'number') {
        if (!isFinite(value)) return { __t: 'number', v: String(value) };
        return value;
      }
      if (type === 'boolean') return value;
      if (type === 'bigint') return { __t: 'bigint', v: value.toString() + 'n' };
      if (type === 'symbol') return { __t: 'symbol', v: value.toString() };
      if (type === 'function') {
        return { __t: 'function', v: 'ƒ ' + (value.name || 'anonymous') + '()' };
      }
      if (value instanceof Error) {
        return { __t: 'error', v: String(value.name) + ': ' + String(value.message), stack: clip(value.stack || '', MAX_STRING) };
      }
      if (typeof Node !== 'undefined' && value instanceof Node) return { __t: 'node', v: describeNode(value) };
      if (value instanceof Date) return { __t: 'date', v: isNaN(value) ? 'Invalid Date' : value.toISOString() };
      if (value instanceof RegExp) return { __t: 'regexp', v: String(value) };
      if (typeof Promise !== 'undefined' && value instanceof Promise) return { __t: 'promise', v: 'Promise' };
      if (seen.indexOf(value) >= 0) return { __t: 'circular', v: '[Circular]' };
      if (depth >= MAX_DEPTH) {
        return { __t: 'more', v: Array.isArray(value) ? 'Array(' + value.length + ')' : (value.constructor && value.constructor.name) || 'Object' };
      }
      seen = seen.concat([value]);
      if (typeof Map !== 'undefined' && value instanceof Map) {
        var map = {};
        var i = 0;
        value.forEach(function (v, k) {
          if (i++ < MAX_KEYS) map[String(k)] = serialize(v, depth + 1, seen);
        });
        return { __t: 'map', size: value.size, entries: map };
      }
      if (typeof Set !== 'undefined' && value instanceof Set) {
        var items = [];
        value.forEach(function (v) {
          if (items.length < MAX_KEYS) items.push(serialize(v, depth + 1, seen));
        });
        return { __t: 'set', size: value.size, items: items };
      }
      if (Array.isArray(value) || (typeof ArrayBuffer !== 'undefined' && ArrayBuffer.isView && ArrayBuffer.isView(value))) {
        var out = [];
        for (var j = 0; j < Math.min(value.length, MAX_KEYS); j++) out.push(serialize(value[j], depth + 1, seen));
        if (value.length > MAX_KEYS) out.push({ __t: 'more', v: '… ' + (value.length - MAX_KEYS) + ' more' });
        return out;
      }
      var obj = {};
      var keys = Object.keys(value);
      for (var k = 0; k < Math.min(keys.length, MAX_KEYS); k++) {
        var key = keys[k];
        // Accessors are not run, as a console does not run them until asked: a getter can have side
        // effects (a framework's dependency tracking, a lazy fetch).
        var descriptor = Object.getOwnPropertyDescriptor(value, key);
        if (descriptor && descriptor.get) {
          obj[key] = { __t: 'getter', v: '(...)' };
          continue;
        }
        obj[key] = serialize(descriptor ? descriptor.value : undefined, depth + 1, seen);
      }
      if (keys.length > MAX_KEYS) obj['…'] = { __t: 'more', v: (keys.length - MAX_KEYS) + ' more keys' };
      var ctor = value.constructor && value.constructor.name;
      if (ctor && ctor !== 'Object') obj.__class = ctor;
      return obj;
    } catch (e) {
      return { __t: 'error', v: 'unserializable' };
    }
  }

  function callerLocation() {
    try {
      var lines = String(new Error().stack || '').split('\n');
      for (var i = 0; i < lines.length; i++) {
        var line = lines[i];
        if (line.indexOf('andcode-devtools') >= 0 || line.indexOf('__andcodeDT') >= 0) continue;
        var match = line.match(/(https?:\/\/[^\s)]+|file:[^\s)]+):(\d+):(\d+)/);
        if (match && i > 2) return match[1] + ':' + match[2];
      }
    } catch (e) {}
    return '';
  }

  // ---- Console --------------------------------------------------------------------------------

  var counters = {};
  var timers = {};
  // Logged by the agent's browser tool so the app can show that an agent is acting on the page
  // (AgentActivity.MARKER); it is a signal, not something the user's console should list.
  var AGENT_ACTIVITY_MARKER = 'andcode:agent-control';
  ['log', 'info', 'warn', 'error', 'debug', 'trace', 'table', 'dir', 'assert', 'count', 'time', 'timeEnd', 'group', 'groupCollapsed', 'groupEnd', 'clear'].forEach(function (method) {
    var original = console[method];
    if (typeof original !== 'function') return;
    console[method] = function () {
      var args = Array.prototype.slice.call(arguments);
      // Without the bridge the panel gets nothing, but the agent's log (see agentLog) still does.
      if (method === 'debug' && args.length === 1 && args[0] === AGENT_ACTIVITY_MARKER) return original.apply(console, args);
      try {
        var level = method;
        var payload = args;
        if (method === 'assert') {
          if (args[0]) return original.apply(console, args);
          level = 'error';
          payload = ['Assertion failed:'].concat(args.slice(1));
        } else if (method === 'count') {
          var label = args.length ? String(args[0]) : 'default';
          counters[label] = (counters[label] || 0) + 1;
          level = 'info';
          payload = [label + ': ' + counters[label]];
        } else if (method === 'time') {
          timers[args.length ? String(args[0]) : 'default'] = performance.now();
          return original.apply(console, args);
        } else if (method === 'timeEnd') {
          var name = args.length ? String(args[0]) : 'default';
          var started = timers[name];
          delete timers[name];
          level = 'info';
          payload = [name + ': ' + (started === undefined ? 'no such timer' : (performance.now() - started).toFixed(2) + ' ms')];
        } else if (method === 'trace') {
          level = 'debug';
          payload = args.concat([{ __t: 'stack', v: clip(String(new Error().stack || ''), MAX_STRING) }]);
        } else if (method === 'dir' || method === 'table') {
          level = 'log';
        } else if (method === 'group' || method === 'groupCollapsed') {
          level = 'group';
        } else if (method === 'groupEnd') {
          level = 'groupEnd';
          payload = [];
        } else if (method === 'clear') {
          level = 'clear';
          payload = [];
        }
        post({ t: 'console', level: level, args: payload.map(function (a) { return serialize(a); }), source: callerLocation(), ts: now() });
      } catch (e) {}
      return original.apply(console, args);
    };
  });

  window.addEventListener('pagehide', flushAll);

  window.addEventListener('error', function (event) {
    try {
      var target = event.target;
      if (target && target !== window && (target.src || target.href)) {
        // A script, image or stylesheet that failed to load.
        post({ t: 'error', kind: 'resource', message: 'Failed to load ' + (target.tagName || '').toLowerCase() + ': ' + (target.src || target.href), source: target.src || target.href, ts: now() });
        return;
      }
      post({
        t: 'error',
        kind: 'uncaught',
        message: String(event.message || (event.error && event.error.message) || 'Error'),
        source: event.filename ? event.filename + ':' + event.lineno + ':' + event.colno : '',
        stack: event.error && event.error.stack ? clip(event.error.stack, MAX_STRING) : '',
        ts: now(),
      });
    } catch (e) {}
  }, true);

  window.addEventListener('unhandledrejection', function (event) {
    try {
      var reason = event.reason;
      post({
        t: 'error',
        kind: 'promise',
        message: 'Uncaught (in promise) ' + (reason instanceof Error ? reason.name + ': ' + reason.message : JSON.stringify(serialize(reason))),
        stack: reason && reason.stack ? clip(reason.stack, MAX_STRING) : '',
        ts: now(),
      });
    } catch (e) {}
  });

  // ---- Network --------------------------------------------------------------------------------

  var requestSeq = 0;

  function nextRequestId() {
    requestSeq += 1;
    return (isTop ? 't' : 'f') + requestSeq + '-' + now();
  }

  function headersToList(headers) {
    var list = [];
    try {
      if (!headers) return list;
      if (typeof headers.forEach === 'function' && !Array.isArray(headers)) {
        headers.forEach(function (value, key) { list.push([key, value]); });
      } else if (Array.isArray(headers)) {
        headers.forEach(function (pair) { list.push([String(pair[0]), String(pair[1])]); });
      } else {
        Object.keys(headers).forEach(function (key) { list.push([key, String(headers[key])]); });
      }
    } catch (e) {}
    return list;
  }

  function bodyPreview(body) {
    try {
      if (body === undefined || body === null) return null;
      if (typeof body === 'string') return clip(body, MAX_BODY);
      if (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams) return clip(body.toString(), MAX_BODY);
      if (typeof FormData !== 'undefined' && body instanceof FormData) {
        var parts = [];
        body.forEach(function (value, key) { parts.push(key + '=' + (typeof value === 'string' ? value : '[file]')); });
        return clip(parts.join('&'), MAX_BODY);
      }
      if (typeof Blob !== 'undefined' && body instanceof Blob) return '[Blob ' + body.size + ' bytes]';
      if (typeof ArrayBuffer !== 'undefined' && (body instanceof ArrayBuffer || ArrayBuffer.isView(body))) return '[binary ' + body.byteLength + ' bytes]';
      return clip(String(body), MAX_BODY);
    } catch (e) {
      return null;
    }
  }

  // Server-sent events and line-delimited streams never end; reading them would never finish.
  function isStream(mime) {
    return /event-stream|ndjson|x-ndjson|stream\+json/i.test(mime || '');
  }

  /*
   * Reads at most MAX_BODY bytes of a cloned response, then cancels the clone, so DevTools never
   * makes the page download more than a preview for it, and a body the page abandons is abandoned.
   */
  function readPreview(clone, done) {
    var reader;
    try {
      reader = clone.body.getReader();
    } catch (e) {
      done('', null, false);
      return;
    }
    var decoder = new TextDecoder();
    var text = '';
    var bytes = 0;
    function step() {
      reader.read().then(function (chunk) {
        if (chunk.done) {
          text += decoder.decode();
          done(text, bytes, true);
          return;
        }
        bytes += chunk.value.byteLength;
        text += decoder.decode(chunk.value, { stream: true });
        if (bytes >= MAX_BODY) {
          try { reader.cancel(); } catch (e) {}
          done(clip(text, MAX_BODY), bytes, false);
          return;
        }
        step();
      }, function () {
        done(text, bytes, false);
      });
    }
    step();
  }

  function isTextual(mime) {
    return !mime || /json|text|xml|javascript|html|css|svg|x-www-form-urlencoded|graphql/i.test(mime);
  }

  if (typeof window.fetch === 'function') {
    var originalFetch = window.fetch;
    window.fetch = function (input, init) {
      var id = nextRequestId();
      var started = performance.now();
      try {
        var request = input instanceof Request ? input : null;
        var url = request ? request.url : String(input);
        try { url = new URL(url, location.href).href; } catch (e) {}
        post({
          t: 'net', phase: 'start', id: id, kind: 'fetch',
          method: String((init && init.method) || (request && request.method) || 'GET').toUpperCase(),
          url: url,
          reqHeaders: headersToList((init && init.headers) || (request && request.headers)),
          reqBody: bodyPreview(init && init.body),
          ts: now(),
        });
      } catch (e) {}
      return originalFetch.apply(this, arguments).then(function (response) {
        try {
          var mime = response.headers.get('content-type') || '';
          var base = {
            t: 'net', phase: 'end', id: id, status: response.status, statusText: response.statusText,
            resHeaders: headersToList(response.headers), mime: mime, type: response.type,
            redirected: response.redirected, finalUrl: response.url,
          };
          if (isTextual(mime) && !isStream(mime) && response.type !== 'opaque' && response.body && response.body.getReader) {
            readPreview(response.clone(), function (text, size, complete) {
              base.size = size;
              base.resBody = complete ? text : text + '\u2026 (body truncated)';
              base.duration = performance.now() - started;
              post(base);
            });
          } else {
            base.duration = performance.now() - started;
            base.size = Number(response.headers.get('content-length')) || null;
            post(base);
          }
        } catch (e) {}
        return response;
      }, function (error) {
        try {
          post({ t: 'net', phase: 'error', id: id, error: String(error && error.message || error), aborted: !!(error && error.name === 'AbortError'), duration: performance.now() - started });
        } catch (e) {}
        throw error;
      });
    };
  }

  if (typeof XMLHttpRequest !== 'undefined') {
    var xhrOpen = XMLHttpRequest.prototype.open;
    var xhrSend = XMLHttpRequest.prototype.send;
    var xhrSetHeader = XMLHttpRequest.prototype.setRequestHeader;
    XMLHttpRequest.prototype.open = function (method, url) {
      try {
        var resolved = String(url);
        try { resolved = new URL(resolved, location.href).href; } catch (e) {}
        this.__andcode = { id: nextRequestId(), method: String(method || 'GET').toUpperCase(), url: resolved, headers: [] };
      } catch (e) {}
      return xhrOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.setRequestHeader = function (name, value) {
      try {
        if (this.__andcode) this.__andcode.headers.push([String(name), String(value)]);
      } catch (e) {}
      return xhrSetHeader.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function (body) {
      var xhr = this;
      var meta = xhr.__andcode;
      if (meta) {
        var started = performance.now();
        try {
          post({ t: 'net', phase: 'start', id: meta.id, kind: 'xhr', method: meta.method, url: meta.url, reqHeaders: meta.headers, reqBody: bodyPreview(body), ts: now() });
          xhr.addEventListener('loadend', function () {
            try {
              var raw = xhr.getAllResponseHeaders() || '';
              var headers = raw.trim().split(/[\r\n]+/).filter(Boolean).map(function (line) {
                var at = line.indexOf(':');
                return [line.slice(0, at).trim(), line.slice(at + 1).trim()];
              });
              var mime = xhr.getResponseHeader('content-type') || '';
              var text = null;
              if (xhr.responseType === '' || xhr.responseType === 'text') text = xhr.responseText;
              else if (xhr.responseType === 'json') text = JSON.stringify(xhr.response);
              if (xhr.status === 0) {
                post({ t: 'net', phase: 'error', id: meta.id, error: 'Request failed (network error, CORS or aborted)', duration: performance.now() - started });
                return;
              }
              post({
                t: 'net', phase: 'end', id: meta.id, status: xhr.status, statusText: xhr.statusText, resHeaders: headers,
                mime: mime, resBody: text === null ? null : clip(text, MAX_BODY), size: text === null ? null : text.length,
                duration: performance.now() - started, finalUrl: xhr.responseURL,
              });
            } catch (e) {}
          });
        } catch (e) {}
      }
      return xhrSend.apply(this, arguments);
    };
  }

  if (typeof WebSocket !== 'undefined' && typeof Proxy !== 'undefined' && typeof Reflect !== 'undefined') {
    // A Proxy, not a replacement function: `new`, subclasses (`class X extends WebSocket`),
    // `instanceof`, `constructor` and the static constants all behave exactly as before.
    var socketIds = typeof WeakMap !== 'undefined' ? new WeakMap() : null;
    window.WebSocket = new Proxy(WebSocket, {
      construct: function (target, args, newTarget) {
        var socket = Reflect.construct(target, args, newTarget);
        try {
          var id = nextRequestId();
          if (socketIds) socketIds.set(socket, id);
          var resolved = String(args[0]);
          try { resolved = new URL(resolved, location.href).href; } catch (e) {}
          post({ t: 'net', phase: 'start', id: id, kind: 'websocket', method: 'WS', url: resolved, reqHeaders: [], ts: now() });
          var opened = performance.now();
          socket.addEventListener('open', function () { post({ t: 'net', phase: 'end', id: id, status: 101, statusText: 'Switching Protocols', duration: performance.now() - opened, mime: 'websocket' }); });
          socket.addEventListener('message', function (event) { post({ t: 'ws', id: id, dir: 'in', data: typeof event.data === 'string' ? clip(event.data, MAX_STRING) : '[binary]', ts: now() }); });
          socket.addEventListener('close', function (event) { post({ t: 'ws', id: id, dir: 'close', data: 'closed ' + event.code + (event.reason ? ' ' + event.reason : ''), ts: now() }); });
        } catch (e) {}
        return socket;
      },
    });
    // Outgoing frames are seen on the prototype, so a page that patches send later still works.
    var nativeSend = WebSocket.prototype.send;
    WebSocket.prototype.send = function (data) {
      try {
        var id = socketIds && socketIds.get(this);
        if (id) post({ t: 'ws', id: id, dir: 'out', data: typeof data === 'string' ? clip(data, MAX_STRING) : '[binary]', ts: now() });
      } catch (e) {}
      return nativeSend.apply(this, arguments);
    };
  }

  // navigator.sendBeacon (analytics, "save on leave") is neither fetch nor XHR: hooked here so it is
  // listed with them rather than as an anonymous resource timing. The browser only says whether it
  // queued the beacon, never what the server answered.
  if (typeof navigator !== 'undefined' && navigator && typeof navigator.sendBeacon === 'function') {
    var nativeBeacon = navigator.sendBeacon;
    try {
      navigator.sendBeacon = function (url, data) {
        var queued = nativeBeacon.apply(navigator, arguments);
        try {
          var id = nextRequestId();
          var resolved = String(url);
          try { resolved = new URL(resolved, location.href).href; } catch (e) {}
          post({ t: 'net', phase: 'start', id: id, kind: 'beacon', method: 'POST', url: resolved, reqHeaders: [], reqBody: bodyPreview(data), ts: now() });
          if (queued) post({ t: 'net', phase: 'end', id: id, status: 0, statusText: 'queued', resHeaders: [], mime: '', duration: 0 });
          else post({ t: 'net', phase: 'error', id: id, error: 'the browser did not queue the beacon (too large, or not allowed)', duration: 0 });
        } catch (e) {}
        return queued;
      };
    } catch (e) {}
  }

  // Everything else the page loads (scripts, styles, images, fonts, the document itself) is reported
  // from the browser's own resource timings, which see what fetch/XHR hooks cannot.
  function resourceEntry(entry) {
    return {
      url: entry.name,
      initiator: entry.initiatorType || 'other',
      duration: entry.duration,
      start: (performance.timeOrigin || 0) + entry.startTime,
      transfer: entry.transferSize || 0,
      decoded: entry.decodedBodySize || 0,
      // 0 means unknown (no Timing-Allow-Origin, or a browser too old to say), not "failed".
      status: entry.responseStatus || 0,
    };
  }
  try {
    if (typeof PerformanceObserver !== 'undefined') {
      new PerformanceObserver(function (list) {
        var entries = list.getEntries().filter(function (e) {
          return e.initiatorType !== 'fetch' && e.initiatorType !== 'xmlhttprequest' && e.initiatorType !== 'beacon';
        }).map(resourceEntry);
        if (entries.length) post({ t: 'resources', entries: entries });
      }).observe({ type: 'resource', buffered: true });
    }
  } catch (e) {}

  // ---- Inspection -----------------------------------------------------------------------------

  var nodeIds = typeof WeakMap !== 'undefined' ? new WeakMap() : null;
  var nodesById = {};
  var nodeSeq = 0;

  function idOf(node) {
    if (!nodeIds) return 0;
    var id = nodeIds.get(node);
    if (!id) {
      nodeSeq += 1;
      id = nodeSeq;
      nodeIds.set(node, id);
    }
    nodesById[id] = node;
    return id;
  }

  function nodeById(id) {
    var node = nodesById[id];
    return node && node.isConnected !== false ? node : null;
  }

  function meaningfulChildren(node) {
    var out = [];
    var children = node.childNodes || [];
    for (var i = 0; i < children.length; i++) {
      var child = children[i];
      if (child.nodeType === 1) out.push(child);
      else if (child.nodeType === 3 && child.textContent.trim()) out.push(child);
      else if (child.nodeType === 8) out.push(child);
    }
    return out;
  }

  function summarize(node) {
    var base = { id: idOf(node), type: node.nodeType };
    if (node.nodeType === 1) {
      base.tag = node.tagName.toLowerCase();
      base.attrs = [];
      for (var i = 0; i < node.attributes.length && i < 30; i++) {
        base.attrs.push([node.attributes[i].name, clip(node.attributes[i].value, 300)]);
      }
      var kids = meaningfulChildren(node);
      base.childCount = kids.length;
      if (kids.length === 1 && kids[0].nodeType === 3) base.text = clip(kids[0].textContent.trim(), 200);
    } else if (node.nodeType === 3) {
      base.text = clip(node.textContent.trim(), 500);
    } else if (node.nodeType === 8) {
      base.text = clip(node.textContent, 300);
    }
    return base;
  }

  var overlay = null;

  function showOverlay(node) {
    try {
      if (!isTop && !document.body) return;
      if (!overlay) {
        overlay = document.createElement('div');
        overlay.setAttribute('data-andcode-devtools', 'overlay');
        overlay.style.cssText = 'position:fixed;pointer-events:none;z-index:2147483647;background:rgba(111,168,220,.35);outline:1px solid rgba(66,133,244,.9);transition:all 60ms ease-out;';
        var label = document.createElement('div');
        label.style.cssText = 'position:absolute;left:0;top:-20px;font:11px/18px monospace;background:#1e1e1e;color:#fff;padding:0 6px;border-radius:3px;white-space:nowrap;';
        overlay.appendChild(label);
      }
      if (!node || node.nodeType !== 1) {
        if (overlay.parentNode) overlay.parentNode.removeChild(overlay);
        return;
      }
      var rect = node.getBoundingClientRect();
      overlay.style.left = rect.left + 'px';
      overlay.style.top = rect.top + 'px';
      overlay.style.width = rect.width + 'px';
      overlay.style.height = rect.height + 'px';
      overlay.firstChild.textContent = describeNode(node) + '  ' + Math.round(rect.width) + '×' + Math.round(rect.height);
      overlay.firstChild.style.top = rect.top < 22 ? (rect.height + 2) + 'px' : '-20px';
      (document.body || document.documentElement).appendChild(overlay);
    } catch (e) {}
  }

  var inspecting = false;

  function onInspectMove(event) {
    if (!inspecting) return;
    var point = event.touches ? event.touches[0] : event;
    var target = document.elementFromPoint(point.clientX, point.clientY);
    if (target && target !== overlay) showOverlay(target);
  }

  function onInspectPick(event) {
    if (!inspecting) return;
    event.preventDefault();
    event.stopPropagation();
    var point = event.changedTouches ? event.changedTouches[0] : event;
    var target = document.elementFromPoint(point.clientX, point.clientY);
    if (!target) return;
    inspecting = false;
    showOverlay(target);
    var path = [];
    var walk = target;
    while (walk && walk.nodeType === 1) {
      path.unshift(idOf(walk));
      walk = walk.parentNode;
    }
    post({ t: 'inspect', id: idOf(target), path: path });
  }

  document.addEventListener('touchstart', onInspectMove, true);
  document.addEventListener('touchmove', onInspectMove, true);
  document.addEventListener('click', onInspectPick, true);

  function boxOf(style, prefix, suffix) {
    suffix = suffix || '';
    return ['top', 'right', 'bottom', 'left'].map(function (side) {
      return parseFloat(style.getPropertyValue(prefix + '-' + side + suffix)) || 0;
    });
  }

  function storageList(kind) {
    var list = [];
    try {
      var store = kind === 'session' ? window.sessionStorage : window.localStorage;
      for (var i = 0; i < store.length; i++) {
        var key = store.key(i);
        list.push([key, clip(store.getItem(key), MAX_BODY)]);
      }
    } catch (e) {}
    return list;
  }

  // ---- What the agent's browser tools read: requests and elements -------------------------------

  function agentNetFailed(entry) {
    return entry.state === 'failed' || entry.state === 'aborted' || (entry.status >= 400);
  }

  function agentNetSummary(entry) {
    return {
      id: entry.seq,
      kind: entry.kind === 'resource' ? (entry.initiator || 'other') : entry.kind,
      resource: entry.kind === 'resource',
      method: entry.method || 'GET',
      url: agentUrl(entry.url),
      state: entry.state,
      status: entry.status === undefined ? null : entry.status,
      statusText: entry.statusText || '',
      mime: entry.mime || '',
      duration: typeof entry.duration === 'number' ? Math.round(entry.duration) : null,
      size: typeof entry.size === 'number' ? entry.size : null,
      cached: !!entry.cached,
      frames: entry.frameCount || 0,
      error: entry.error ? clip(entry.error, 160) : '',
    };
  }

  // Sign-in and session headers name nothing the agent needs to debug a page, and give a lot away.
  var SECRET_HEADER = /^(authorization|proxy-authorization|cookie|set-cookie|set-cookie2)$|token|secret|session|passw|api[-_]?key|auth|csrf|xsrf|signature/i;

  function agentHeaders(list) {
    return (list || []).slice(0, 60).map(function (pair) {
      var name = String(pair[0]);
      return [name, SECRET_HEADER.test(name) ? '[hidden]' : clip(String(pair[1]), 300)];
    });
  }

  // A JSON web token anywhere, then the values of password, token and secret fields in JSON and in
  // form bodies. Everything else in a body is passed on as the page sent or received it.
  var JWT = /\beyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}/g;
  var SECRET_NAME = '[A-Za-z0-9_.-]*(?:passw|secret|token|api[_-]?key|authorization|session[_-]?id|private[_-]?key|credential)[A-Za-z0-9_.-]*';
  var SECRET_JSON = new RegExp('("' + SECRET_NAME + '"\\s*:\\s*)"(?:[^"\\\\]|\\\\.)*"', 'gi');
  var SECRET_FORM = new RegExp('((?:^|[&?])' + SECRET_NAME + '=)[^&\\s]*', 'gi');

  // A request's URL in full for agentRequest: the query values the list hides are shown, except
  // those whose name says they are a key, token, signature or sign-in code.
  var SECRET_QUERY = /(passw|secret|token|key|sig|auth|code|session|credential|jwt)/i;

  function agentFullUrl(url) {
    var text = String(url || '');
    try { text = new URL(text, location.href).href; } catch (e) {}
    text = text.replace(/([a-z][a-z0-9+.-]*:\/\/)[^\/@\s]*@/gi, '$1').replace(/#[^\s]*/g, '#…');
    text = text.replace(/([?&])([^=&#\s]*)=([^&#\s]*)/g, function (all, mark, name, value) {
      return mark + name + '=' + (SECRET_QUERY.test(decodeURIComponentSafe(name)) ? '…' : value);
    });
    return clip(text.replace(JWT, '[token hidden]'), 2000);
  }

  function decodeURIComponentSafe(text) {
    try { return decodeURIComponent(text); } catch (e) { return text; }
  }

  function agentBody(text) {
    if (text === null || text === undefined) return null;
    return String(text).replace(JWT, '[token hidden]').replace(SECRET_JSON, '$1"[hidden]"').replace(SECRET_FORM, '$1[hidden]');
  }

  // The layout styles browser_inspect shows by default, and the values that say "nothing special"
  // for them; a style at one of those is left out unless asked for, to keep the answer short.
  var INSPECT_STYLES = [
    'display', 'position', 'top', 'right', 'bottom', 'left', 'z-index', 'float', 'box-sizing',
    'width', 'height', 'min-width', 'min-height', 'max-width', 'max-height',
    'margin', 'padding', 'border', 'border-radius', 'outline',
    'flex-direction', 'flex-wrap', 'flex', 'align-items', 'align-self', 'align-content', 'justify-content',
    'justify-items', 'justify-self', 'order', 'gap', 'grid-template-columns', 'grid-template-rows',
    'grid-column', 'grid-row', 'grid-area',
    'overflow', 'overflow-x', 'overflow-y', 'visibility', 'opacity', 'transform', 'clip-path',
    'pointer-events', 'cursor', 'color', 'background-color', 'background-image',
    'font-family', 'font-size', 'font-weight', 'line-height', 'text-align', 'white-space', 'text-overflow',
    'content', 'transition', 'animation-name',
  ];
  var ALWAYS_SHOWN = { display: 1, position: 1, width: 1, height: 1, color: 1, 'font-size': 1 };
  var USUAL_VALUES = {
    auto: 1, none: 1, normal: 1, '0px': 1, '0': 1, '0px 0px': 1, '0px 0px 0px 0px': 1, visible: 1, static: 1,
    'rgba(0, 0, 0, 0)': 1, '0s': 1, 'all 0s ease 0s': 1, 'nowrap': 0, 'content-box': 1, 'start': 1,
    '0 1 auto': 1, 'row': 1, 'stretch': 1, 'baseline': 0, 'clip': 0, 'medium none rgb(0, 0, 0)': 1,
    '0px none rgb(0, 0, 0)': 1, '1': 1, 'auto / auto': 1, 'auto / auto / auto / auto': 1, 'left': 0,
  };

  function cssPath(node) {
    var parts = [];
    for (var walk = node; walk && walk.nodeType === 1 && parts.length < 8; walk = walk.parentElement) {
      parts.unshift(describeNode(walk));
      if (walk.id) break;
    }
    return parts.join(' > ');
  }

  // The visible part of the page in CSS px. Not innerWidth/innerHeight: Chrome and Android WebView
  // size those to the page zoomed all the way out, so on a page wider than the screen they come out
  // up to 4 times too big (1536 for a 384 px screen). The layout viewport (the root's clientWidth and
  // clientHeight; the body's in quirks mode) holds the screen's size whatever the content, and
  // visualViewport shrinks it while the user has zoomed in. The same rule as the tools' own reads.
  function screenSize() {
    var root = document.compatMode === 'BackCompat' && document.body ? document.body : document.documentElement;
    var w = (root && root.clientWidth) || window.innerWidth || 0;
    var h = (root && root.clientHeight) || window.innerHeight || 0;
    var vv = window.visualViewport;
    if (vv && vv.width > 0 && vv.height > 0) {
      w = Math.min(w, vv.width);
      h = Math.min(h, vv.height);
    }
    return { width: Math.round(w), height: Math.round(h) };
  }

  // Why [node] does not show, or '' when it does: its own box, its style, or an ancestor's.
  function hiddenReason(node, style, rect) {
    if (!node.isConnected) return 'it is no longer in the page';
    for (var walk = node; walk && walk.nodeType === 1; walk = walk.parentElement) {
      var s = walk === node ? style : getComputedStyle(walk);
      var who = walk === node ? 'it has' : describeNode(walk) + ' (an ancestor) has';
      if (s.display === 'none') return who + ' display: none';
      if (walk === node && s.visibility === 'hidden') return who + ' visibility: hidden';
      if (parseFloat(s.opacity) === 0) return who + ' opacity: 0';
      if (walk.hidden) return who + ' the hidden attribute';
    }
    if (rect.width === 0 && rect.height === 0) return 'its box is 0x0';
    // innerWidth on purpose: fixed elements are placed in Chrome's fixed viewport, which is sized to
    // the page zoomed all the way out, so one beyond the screen can still be shown by zooming out.
    var vw = window.innerWidth || 0;
    var vh = window.innerHeight || 0;
    if (style.position === 'fixed') {
      if (rect.right < 0 || rect.bottom < 0 || (vw && rect.left > vw) || (vh && rect.top > vh)) {
        return 'it is placed outside the page (left ' + Math.round(rect.left) + ', top ' + Math.round(rect.top) + ')';
      }
      return '';
    }
    var sx = window.scrollX || 0;
    var sy = window.scrollY || 0;
    var docLeft = rect.left + sx;
    var docTop = rect.top + sy;
    var docRight = rect.right + sx;
    var docBottom = rect.bottom + sy;
    var pageWidth = Math.max(vw, document.documentElement.scrollWidth || 0);
    if (docRight < 0 || docBottom < 0 || (pageWidth && docLeft > pageWidth)) {
      return 'it is placed outside the page (left ' + Math.round(docLeft) + ', top ' + Math.round(docTop) + ')';
    }
    return '';
  }

  function matchedRules(node, pseudo, limit) {
    var found = [];
    var unreadable = 0;
    var total = 0;
    function conditionHolds(rule) {
      try {
        if (rule.media && rule.media.mediaText !== undefined && typeof window.matchMedia === 'function') {
          return !rule.media.mediaText || window.matchMedia(rule.media.mediaText).matches;
        }
        if (rule.conditionText !== undefined && typeof CSS !== 'undefined' && CSS.supports && rule.constructor && /Supports/.test(rule.constructor.name)) {
          return CSS.supports(rule.conditionText);
        }
      } catch (e) {}
      // @layer, @container (cannot be checked from here) and anything else: look inside.
      return true;
    }
    function selectorMatches(selector) {
      if (!pseudo) return node.matches(selector);
      // "a::before" matches the element "a" for its ::before.
      return selector.split(',').some(function (part) {
        var at = part.toLowerCase().indexOf(pseudo.toLowerCase());
        if (at < 0) return false;
        try { return node.matches(part.slice(0, at).trim() || '*'); } catch (e) { return false; }
      });
    }
    function walk(rules, source, condition, depth) {
      for (var r = 0; r < rules.length && depth < 6; r++) {
        var rule = rules[r];
        if (rule.selectorText !== undefined && rule.style) {
          var hit = false;
          try { hit = selectorMatches(rule.selectorText); } catch (e) {}
          if (!hit) continue;
          total++;
          if (found.length < limit) {
            found.push({ selector: clip(rule.selectorText, 200), css: clip(rule.style.cssText, 500), source: source, condition: condition });
          }
          if (rule.cssRules && rule.cssRules.length) walk(rule.cssRules, source, condition, depth + 1);
        } else if (rule.cssRules) {
          if (!conditionHolds(rule)) continue;
          var head = String(rule.cssText || '').split('{')[0].trim();
          walk(rule.cssRules, source, condition ? condition + ' ' + head : head, depth + 1);
        }
      }
    }
    var sheets = [];
    try {
      for (var i = 0; i < document.styleSheets.length; i++) sheets.push(document.styleSheets[i]);
      if (document.adoptedStyleSheets) sheets = sheets.concat(Array.prototype.slice.call(document.adoptedStyleSheets));
    } catch (e) {}
    var adopted = [];
    try { if (document.adoptedStyleSheets) adopted = Array.prototype.slice.call(document.adoptedStyleSheets); } catch (e) {}
    sheets.forEach(function (sheet) {
      var rules;
      try { rules = sheet.cssRules; } catch (e) { unreadable++; return; }
      if (!rules || (sheet.media && sheet.media.mediaText && typeof window.matchMedia === 'function' && !window.matchMedia(sheet.media.mediaText).matches)) return;
      var source = sheet.href ? agentUrl(sheet.href) : (adopted.indexOf(sheet) >= 0 ? 'adopted stylesheet' : 'inline <style>');
      walk(rules, source, '', 0);
    });
    return { rules: found, total: total, unreadable: unreadable };
  }

  function outline(node, depth, budget) {
    var lines = [];
    function visit(el, level) {
      if (lines.length >= budget) return;
      var kids = el.children || [];
      var text = '';
      if (!kids.length) text = clip(String(el.textContent || '').replace(/\s+/g, ' ').trim(), 60);
      var ref = el.getAttribute && el.getAttribute('data-andcode-ref');
      lines.push(new Array(level + 1).join('  ') + describeNode(el) + (ref ? ' [' + ref + ']' : '') +
        (text ? ' "' + text + '"' : '') + (kids.length && level >= depth ? ' (' + kids.length + ' children)' : ''));
      if (level >= depth) return;
      for (var i = 0; i < kids.length; i++) {
        if (lines.length >= budget) { lines.push(new Array(level + 2).join('  ') + '… ' + (kids.length - i) + ' more'); return; }
        visit(kids[i], level + 1);
      }
    }
    visit(node, 0);
    return lines;
  }

  // outerHTML without what a password box was filled with in the markup.
  function safeHtml(node) {
    var copy = node.cloneNode(true);
    var boxes = copy.querySelectorAll ? Array.prototype.slice.call(copy.querySelectorAll('input[type=password]')) : [];
    if (copy.matches && copy.matches('input[type=password]')) boxes.push(copy);
    boxes.forEach(function (box) { if (box.hasAttribute('value')) box.setAttribute('value', '[hidden]'); });
    return copy.outerHTML;
  }

  function agentInspect(options) {
    var candidates;
    try {
      if (options.ref !== undefined && options.ref !== null) {
        candidates = document.querySelectorAll('[data-andcode-ref="' + Number(options.ref) + '"]');
      } else {
        candidates = document.querySelectorAll(String(options.selector || 'body'));
      }
    } catch (e) {
      return { error: 'selector', message: String(e && e.message || e) };
    }
    var count = candidates.length;
    var index = Number(options.index) || 0;
    if (!count) return { error: 'none', count: 0 };
    if (index < 0 || index >= count) return { error: 'index', count: count };
    var node = candidates[index];
    var pseudo = options.pseudo ? String(options.pseudo) : null;
    var style = getComputedStyle(node, pseudo);
    var rect = node.getBoundingClientRect();
    var names = options.properties && options.properties.length ? options.properties : INSPECT_STYLES;
    var all = names.length === 1 && names[0] === 'all';
    if (all) {
      names = [];
      for (var k = 0; k < style.length; k++) names.push(style[k]);
    }
    var styles = [];
    var usual = 0;
    names.forEach(function (name) {
      var value = style.getPropertyValue(String(name));
      if (value === '' && !all && options.properties) { styles.push([name, '(not set)']); return; }
      if (!options.properties && !ALWAYS_SHOWN[name] && USUAL_VALUES[value]) { usual++; return; }
      if (value !== '') styles.push([name, clip(value, 200)]);
    });
    var attrs = [];
    for (var a = 0; a < node.attributes.length && a < 30; a++) {
      var attr = node.attributes[a];
      attrs.push([attr.name, clip(/^(value)$/i.test(attr.name) && node.type === 'password' ? '' : attr.value, 200)]);
    }
    var kids = node.children || [];
    var children = [];
    for (var c = 0; c < kids.length && c < 12; c++) children.push(describeNode(kids[c]) + (kids[c].children.length ? ' (' + kids[c].children.length + ')' : ''));
    var result = {
      url: agentUrl(location.href),
      count: count,
      index: index,
      path: cssPath(node),
      tag: node.tagName.toLowerCase(),
      ref: node.getAttribute('data-andcode-ref') || null,
      attrs: attrs,
      text: node.type === 'password' ? '' : clip(String(node.innerText || node.textContent || '').replace(/\s+/g, ' ').trim(), 300),
      box: {
        x: Math.round(rect.left), y: Math.round(rect.top), width: Math.round(rect.width), height: Math.round(rect.height),
        margin: boxOf(style, 'margin'), padding: boxOf(style, 'padding'), border: boxOf(style, 'border', '-width'),
      },
      viewport: Object.assign(screenSize(), { scrollY: Math.round(window.scrollY || 0) }),
      hidden: pseudo ? '' : hiddenReason(node, style, rect),
      inline: clip(node.getAttribute('style') || '', 500),
      styles: styles,
      usual: usual,
      children: { count: kids.length, first: children },
    };
    if (options.rules !== false) result.matched = matchedRules(node, pseudo, 20);
    var depth = Math.max(0, Math.min(6, Number(options.depth) || 0));
    if (depth) result.outline = outline(node, depth, 80);
    if (options.html) result.html = clip(safeHtml(node), Math.max(200, Math.min(20000, Number(options.html) || 3000)));
    return result;
  }

  // What browser_check reports about the page's layout on this screen: whether the page is wider
  // than the screen and which elements start the overflow (their parent still fits, and no ancestor
  // clips or scrolls them), broken images, a missing viewport tag, and tap targets under 24 px.
  var CHECK_MAX_NODES = 4000;
  var MIN_TAP = 24;

  function clipsSideways(node) {
    for (var walk = node.parentElement; walk && walk !== document.body && walk !== document.documentElement; walk = walk.parentElement) {
      var x = getComputedStyle(walk).overflowX;
      if (x && x !== 'visible') return true;
    }
    return false;
  }

  function agentLayout() {
    var screen = screenSize();
    var width = screen.width;
    var page = Math.max(document.documentElement.scrollWidth || 0, document.body ? document.body.scrollWidth : 0);
    var nodes = document.body ? document.body.getElementsByTagName('*') : [];
    var total = Math.min(nodes.length, CHECK_MAX_NODES);
    var wide = [];
    var images = [];
    var taps = [];
    var tapCount = 0;
    for (var i = 0; i < total; i++) {
      var node = nodes[i];
      var rect = node.getBoundingClientRect();
      if (!rect.width && !rect.height) continue;
      var tag = node.tagName.toLowerCase();
      if (tag === 'img' && node.complete && node.getAttribute('src') && !node.naturalWidth && images.length < 5) {
        images.push({ path: cssPath(node), src: agentUrl(node.currentSrc || node.src) });
      }
      if (page > width + 1 && wide.length < 5 && (rect.right > width + 1 || rect.left < -1)) {
        var parent = node.parentElement;
        var parentRect = parent ? parent.getBoundingClientRect() : null;
        var parentFits = !parentRect || (parentRect.right <= width + 1 && parentRect.left >= -1);
        var fixed = getComputedStyle(node).position === 'fixed';
        if (parentFits && !fixed && !clipsSideways(node)) {
          wide.push({ path: cssPath(node), left: Math.round(rect.left), right: Math.round(rect.right), width: Math.round(rect.width) });
        }
      }
      var tappable = tag === 'a' && node.hasAttribute('href') || tag === 'button' || tag === 'select' ||
        (tag === 'input' && node.type !== 'hidden') || node.getAttribute('role') === 'button';
      if (tappable && (rect.width < MIN_TAP || rect.height < MIN_TAP) && getComputedStyle(node).visibility !== 'hidden') {
        tapCount++;
        if (taps.length < 3) taps.push({ path: cssPath(node), width: Math.round(rect.width), height: Math.round(rect.height) });
      }
    }
    var body = document.body;
    var empty = !body || (!String(body.innerText || '').trim() && !body.querySelector('img,svg,canvas,video,iframe,input,button'));
    return {
      viewport: { width: width, height: screen.height },
      pageWidth: page,
      wide: wide,
      images: images,
      viewportTag: !!document.querySelector('meta[name="viewport"]'),
      taps: taps,
      tapCount: tapCount,
      empty: empty,
      scanned: total,
      elements: nodes.length,
    };
  }

  // ---- API for the app --------------------------------------------------------------------------

  var evalSeq = 0;

  window.__andcodeDT = {
    /**
     * The agent log as JSON: entries after sequence number [after] of document [doc] (all of them
     * when [doc] is another document, as after a navigation, or missing), this document's id and the
     * number to pass next time, whether the cursor belonged to another document, and how many older
     * entries were dropped to keep the log short.
     */
    agentLog: function (after, doc) {
      var reset = !!doc && doc !== agentDoc;
      var since = reset ? 0 : Number(after) || 0;
      var entries = agentLog.filter(function (entry) { return entry.seq > since; });
      var oldest = agentLog.length ? agentLog[0].seq : agentSeq + 1;
      return JSON.stringify({
        url: agentUrl(location.href),
        doc: agentDoc,
        reset: reset,
        entries: entries,
        next: agentSeq,
        dropped: Math.max(0, oldest - since - 1),
      });
    },

    /**
     * The requests the page made, for browser_network, as JSON: those after sequence number [after]
     * of document [doc] (all, when [doc] is another document) that match [options] (filter: text in
     * the URL or method; failed: only failed, aborted or 4xx/5xx; kinds: fetch, xhr, websocket,
     * beacon, resource), with URLs as agentUrl shows them. No headers or bodies: agentRequest has those.
     */
    agentNetwork: function (after, doc, options) {
      options = options || {};
      var reset = !!doc && doc !== agentDoc;
      var since = reset ? 0 : Number(after) || 0;
      var filter = String(options.filter || '').toLowerCase();
      var kinds = options.kinds && options.kinds.length ? options.kinds : null;
      var oldest = agentNet.length ? agentNet[0].seq : agentNetSeq + 1;
      var matched = agentNet.filter(function (entry) {
        if (entry.seq <= since) return false;
        if (kinds && kinds.indexOf(entry.kind) < 0) return false;
        if (options.failed && !agentNetFailed(entry)) return false;
        return !filter || (entry.method + ' ' + agentUrl(entry.url)).toLowerCase().indexOf(filter) >= 0;
      });
      return JSON.stringify({
        url: agentUrl(location.href),
        doc: agentDoc,
        reset: reset,
        next: agentNetSeq,
        dropped: Math.max(0, oldest - since - 1),
        entries: matched.map(agentNetSummary),
      });
    },

    /**
     * One request in full, as JSON, by its sequence number in document [doc]: headers (sign-in and
     * session headers hidden), bodies (passwords, tokens and secrets in them hidden), timing, and a
     * WebSocket's last frames. Null when it is gone: dropped from the log, or [doc] is another page.
     */
    agentRequest: function (seq, doc) {
      if (doc && doc !== agentDoc) return JSON.stringify({ gone: 'page' });
      var number = Number(seq);
      var entry = null;
      for (var i = agentNet.length - 1; i >= 0; i--) {
        if (agentNet[i].seq === number) { entry = agentNet[i]; break; }
      }
      if (!entry) return JSON.stringify({ gone: 'dropped', oldest: agentNet.length ? agentNet[0].seq : null, doc: agentDoc });
      var out = agentNetSummary(entry);
      out.doc = agentDoc;
      out.reqHeaders = agentHeaders(entry.reqHeaders);
      out.resHeaders = agentHeaders(entry.resHeaders);
      out.reqBody = agentBody(entry.reqBody);
      out.resBody = agentBody(entry.resBody);
      out.bodyDropped = !!entry.bodyDropped;
      out.redirected = !!entry.redirected;
      out.url = agentFullUrl(entry.url);
      var finalUrl = entry.finalUrl ? agentFullUrl(entry.finalUrl) : '';
      out.finalUrl = finalUrl && finalUrl !== out.url ? finalUrl : '';
      out.error = entry.error || '';
      if (entry.frames) {
        out.frames = entry.frames.map(function (f) { return { dir: f.dir, data: agentBody(f.data) }; });
        out.frameCount = entry.frameCount || entry.frames.length;
      }
      return JSON.stringify(out);
    },

    /**
     * One element, for browser_inspect, as JSON: where it is and whether it shows (and if not, which
     * ancestor or style hides it), its box, the computed styles asked for (by default the layout ones
     * that are not at their usual value), the CSS rules that match it, including those inside
     * @media / @supports / @layer / @container blocks that apply now, its children, and optionally a
     * short outline of its subtree and its outer HTML. [options]: selector or ref (a browser_read
     * handle), index, properties (names, or ["all"]), pseudo ("::before"), depth, html, rules.
     */
    agentInspect: function (options) {
      try {
        return JSON.stringify(agentInspect(options || {}));
      } catch (e) {
        return JSON.stringify({ error: 'failed', message: String(e && e.message || e) });
      }
    },

    /**
     * Everything browser_check reports, as JSON: the whole agent log and request list of this page
     * (as agentLog and agentNetwork give them) and agentLayout's findings.
     */
    agentCheck: function () {
      var layout;
      try {
        layout = agentLayout();
      } catch (e) {
        layout = { error: String(e && e.message || e) };
      }
      return JSON.stringify({
        log: JSON.parse(this.agentLog(0, null)),
        net: JSON.parse(this.agentNetwork(0, null, {})),
        layout: layout,
      });
    },

    /** Evaluates [code] in the page's global scope, as the console prompt does. */
    evaluate: function (code) {
      evalSeq += 1;
      var token = evalSeq;
      try {
        var result = (0, eval)(String(code));
        if (result && typeof result.then === 'function') {
          result.then(function (value) {
            post({ t: 'evalAsync', token: token, ok: true, value: serialize(value) });
          }, function (error) {
            post({ t: 'evalAsync', token: token, ok: false, value: serialize(error) });
          });
          return JSON.stringify({ ok: true, pending: true, token: token, value: { __t: 'promise', v: 'Promise {<pending>}' } });
        }
        return JSON.stringify({ ok: true, value: serialize(result) });
      } catch (error) {
        return JSON.stringify({ ok: false, value: serialize(error) });
      }
    },

    /** The document's root, its <head> and <body> with their direct children. */
    root: function () {
      var html = document.documentElement;
      if (!html) return JSON.stringify(null);
      var root = summarize(html);
      root.children = meaningfulChildren(html).map(summarize);
      return JSON.stringify({ doctype: document.doctype ? '<!DOCTYPE ' + document.doctype.name + '>' : null, root: root });
    },

    children: function (id) {
      var node = nodeById(id);
      return JSON.stringify(node ? meaningfulChildren(node).map(summarize) : []);
    },

    /** Everything the Elements detail pane shows for one element. */
    details: function (id) {
      var node = nodeById(id);
      if (!node || node.nodeType !== 1) return JSON.stringify(null);
      var style = getComputedStyle(node);
      var computed = [];
      for (var i = 0; i < style.length; i++) {
        var name = style[i];
        computed.push([name, style.getPropertyValue(name)]);
      }
      var rect = node.getBoundingClientRect();
      var rules = [];
      try {
        for (var s = 0; s < document.styleSheets.length; s++) {
          var sheet = document.styleSheets[s];
          var cssRules;
          try { cssRules = sheet.cssRules; } catch (e) { continue; }
          for (var r = 0; r < cssRules.length && rules.length < 40; r++) {
            var rule = cssRules[r];
            if (rule.selectorText && node.matches && node.matches(rule.selectorText)) {
              rules.push({ selector: rule.selectorText, css: clip(rule.style.cssText, 2000), source: sheet.href || 'inline <style>' });
            }
          }
        }
      } catch (e) {}
      return JSON.stringify({
        id: id,
        tag: node.tagName.toLowerCase(),
        attrs: summarize(node).attrs,
        inline: node.getAttribute('style') || '',
        rules: rules,
        computed: computed,
        box: {
          x: rect.left, y: rect.top, width: rect.width, height: rect.height,
          margin: boxOf(style, 'margin'), padding: boxOf(style, 'padding'), border: boxOf(style, 'border', '-width'),
        },
        outerHTML: clip(node.outerHTML, MAX_BODY),
        text: clip(node.innerText || node.textContent || '', MAX_STRING),
      });
    },

    highlight: function (id) {
      showOverlay(id ? nodeById(id) : null);
      return 'true';
    },

    scrollIntoView: function (id) {
      var node = nodeById(id);
      if (node && node.scrollIntoView) node.scrollIntoView({ block: 'center', behavior: 'smooth' });
      showOverlay(node);
      return 'true';
    },

    setInspecting: function (on) {
      inspecting = !!on;
      if (!inspecting) showOverlay(null);
      return 'true';
    },

    setAttribute: function (id, name, value) {
      var node = nodeById(id);
      if (!node || node.nodeType !== 1) return 'false';
      if (value === null) node.removeAttribute(name);
      else node.setAttribute(name, value);
      return 'true';
    },

    setText: function (id, text) {
      var node = nodeById(id);
      if (!node) return 'false';
      node.textContent = text;
      return 'true';
    },

    remove: function (id) {
      var node = nodeById(id);
      if (!node || !node.parentNode) return 'false';
      node.parentNode.removeChild(node);
      showOverlay(null);
      return 'true';
    },

    storage: function () {
      var cookies = [];
      try {
        String(document.cookie || '').split(/;\s*/).filter(Boolean).forEach(function (pair) {
          var at = pair.indexOf('=');
          cookies.push(at < 0 ? [pair, ''] : [pair.slice(0, at), pair.slice(at + 1)]);
        });
      } catch (e) {}
      return JSON.stringify({ origin: location.origin, local: storageList('local'), session: storageList('session'), cookies: cookies });
    },

    storageSet: function (kind, key, value) {
      try {
        if (kind === 'cookie') document.cookie = key + '=' + value + '; path=/';
        else (kind === 'session' ? sessionStorage : localStorage).setItem(key, value);
        return 'true';
      } catch (e) {
        return 'false';
      }
    },

    storageRemove: function (kind, key) {
      try {
        if (kind === 'cookie') document.cookie = key + '=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
        else (kind === 'session' ? sessionStorage : localStorage).removeItem(key);
        return 'true';
      } catch (e) {
        return 'false';
      }
    },

    storageClear: function (kind) {
      try {
        if (kind === 'cookie') {
          String(document.cookie || '').split(/;\s*/).filter(Boolean).forEach(function (pair) {
            document.cookie = pair.split('=')[0] + '=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
          });
        } else {
          (kind === 'session' ? sessionStorage : localStorage).clear();
        }
        return 'true';
      } catch (e) {
        return 'false';
      }
    },

    /** Load timings, memory and the page's environment, for the Performance tab. */
    performance: function () {
      var nav = null;
      try {
        var entry = performance.getEntriesByType('navigation')[0];
        if (entry) {
          nav = {
            type: entry.type,
            redirect: entry.redirectEnd - entry.redirectStart,
            dns: entry.domainLookupEnd - entry.domainLookupStart,
            connect: entry.connectEnd - entry.connectStart,
            ttfb: entry.responseStart - entry.requestStart,
            download: entry.responseEnd - entry.responseStart,
            domInteractive: entry.domInteractive,
            domContentLoaded: entry.domContentLoadedEventEnd,
            load: entry.loadEventEnd,
            transfer: entry.transferSize || 0,
            decoded: entry.decodedBodySize || 0,
          };
        }
      } catch (e) {}
      var paints = {};
      try {
        performance.getEntriesByType('paint').forEach(function (p) { paints[p.name] = p.startTime; });
      } catch (e) {}
      var memory = null;
      try {
        if (performance.memory) memory = { used: performance.memory.usedJSHeapSize, total: performance.memory.totalJSHeapSize, limit: performance.memory.jsHeapSizeLimit };
      } catch (e) {}
      var resources = [];
      try {
        resources = performance.getEntriesByType('resource').map(resourceEntry);
      } catch (e) {}
      return JSON.stringify({
        url: location.href,
        title: document.title,
        nav: nav,
        paints: paints,
        memory: memory,
        nodes: document.getElementsByTagName('*').length,
        resources: resources,
        viewport: Object.assign(screenSize(), { dpr: window.devicePixelRatio }),
        userAgent: navigator.userAgent,
        readyState: document.readyState,
      });
    },

    /**
     * Reads [url] as the page would (its cookies, credentials and CORS rules) and posts the text back
     * under [token]. Uses the unhooked fetch, so DevTools' own reads stay out of the Network log.
     */
    fetchText: function (url, token) {
      var get = typeof originalFetch === 'function' ? originalFetch : window.fetch;
      try {
        get.call(window, url).then(function (response) {
          return response.text();
        }).then(function (text) {
          post({ t: 'text', token: token, ok: true, text: clip(text, 2 * 1024 * 1024) });
        }, function (error) {
          post({ t: 'text', token: token, ok: false, text: String((error && error.message) || error) });
        });
      } catch (error) {
        post({ t: 'text', token: token, ok: false, text: String(error) });
      }
      return 'true';
    },

    /** Every script and stylesheet the page has, external or inline. */
    sources: function () {
      var list = [];
      try {
        var scripts = document.scripts;
        for (var i = 0; i < scripts.length; i++) {
          var s = scripts[i];
          list.push(s.src ? { kind: 'script', url: s.src } : { kind: 'script', url: '', inline: clip(s.textContent, MAX_BODY) });
        }
        var styles = document.querySelectorAll('link[rel~="stylesheet"], style');
        for (var j = 0; j < styles.length; j++) {
          var st = styles[j];
          list.push(st.href ? { kind: 'style', url: st.href } : { kind: 'style', url: '', inline: clip(st.textContent, MAX_BODY) });
        }
      } catch (e) {}
      return JSON.stringify(list);
    },
  };

  // First message from every new document, before anything it logs: the app starts a fresh log here
  // (unless the user preserves it), so nothing the page says early is cleared after the fact.
  post({ t: 'ready', url: String(location.href), title: document.title || '', ts: now() });
})();

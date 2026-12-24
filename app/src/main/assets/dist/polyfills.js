(function () {
  if (typeof Array.prototype.at !== "function") {
    Object.defineProperty(Array.prototype, "at", {
      configurable: true,
      writable: true,
      value: function at(n) {
        n = Math.trunc(n) || 0;
        if (n < 0) n += this.length;
        return n < 0 || n >= this.length ? undefined : this[n];
      },
    });
    Object.defineProperty(String.prototype, "at", {
      configurable: true,
      writable: true,
      value: function at(n) {
        n = Math.trunc(n) || 0;
        if (n < 0) n += this.length;
        return n < 0 || n >= this.length ? undefined : this.charAt(n);
      },
    });
  }
  if (typeof Array.prototype.findLast !== "function") {
    Array.prototype.findLast = function (fn, thisArg) {
      for (var i = this.length - 1; i >= 0; i--) {
        if (fn.call(thisArg, this[i], i, this)) return this[i];
      }
      return undefined;
    };
  }
  if (typeof Array.prototype.findLastIndex !== "function") {
    Array.prototype.findLastIndex = function (fn, thisArg) {
      for (var i = this.length - 1; i >= 0; i--) {
        if (fn.call(thisArg, this[i], i, this)) return i;
      }
      return -1;
    };
  }
  if (typeof Array.prototype.flat !== "function") {
    Array.prototype.flat = function (depth) {
      var out = [];
      (function walk(arr, d) {
        for (var i = 0; i < arr.length; i++) {
          if (Array.isArray(arr[i]) && d > 0) walk(arr[i], d - 1);
          else out.push(arr[i]);
        }
      })(this, depth === undefined ? 1 : Math.trunc(depth));
      return out;
    };
  }
  if (typeof Array.prototype.flatMap !== "function") {
    Array.prototype.flatMap = function (fn, thisArg) {
      var out = [];
      for (var i = 0; i < this.length; i++) {
        var r = fn.call(thisArg, this[i], i, this);
        if (Array.isArray(r)) out.push.apply(out, r);
        else out.push(r);
      }
      return out;
    };
  }
  if (typeof String.prototype.replaceAll !== "function") {
    String.prototype.replaceAll = function (search, rep) {
      if (search instanceof RegExp) {
        if (!search.global) throw new TypeError("replaceAll requires a global RegExp");
        return this.replace(search, rep);
      }
      return this.split(String(search)).join(
        typeof rep === "function" ? rep(String(search), 0, this) : String(rep)
      );
    };
  }
  if (typeof String.prototype.matchAll !== "function") {
    String.prototype.matchAll = function (re) {
      var g = re.global ? re : new RegExp(re.source, re.flags + "g");
      var out = [];
      var m;
      while ((m = g.exec(this)) !== null) {
        out.push(m);
        if (m[0] === "") g.lastIndex++;
      }
      return out[Symbol.iterator] ? out[Symbol.iterator]() : out;
    };
  }
  if (typeof String.prototype.padStart !== "function") {
    String.prototype.padStart = function (len, fill) {
      var s = String(this);
      fill = fill === undefined ? " " : String(fill);
      if (s.length >= len || !fill) return s;
      return fill.repeat(Math.ceil((len - s.length) / fill.length)).slice(0, len - s.length) + s;
    };
  }
  if (typeof String.prototype.padEnd !== "function") {
    String.prototype.padEnd = function (len, fill) {
      var s = String(this);
      fill = fill === undefined ? " " : String(fill);
      if (s.length >= len || !fill) return s;
      return s + fill.repeat(Math.ceil((len - s.length) / fill.length)).slice(0, len - s.length);
    };
  }
  if (typeof Object.fromEntries !== "function") {
    Object.fromEntries = function (entries) {
      var o = {};
      if (entries && typeof entries[Symbol.iterator] === "function") {
        var it = entries[Symbol.iterator]();
        var step;
        while (!(step = it.next()).done) {
          var e = step.value;
          o[e[0]] = e[1];
        }
      } else {
        for (var i = 0; i < entries.length; i++) o[entries[i][0]] = entries[i][1];
      }
      return o;
    };
  }
  if (typeof Promise.allSettled !== "function") {
    Promise.allSettled = function (list) {
      return Promise.all(
        Array.prototype.map.call(list, function (p) {
          return Promise.resolve(p).then(
            function (value) {
              return { status: "fulfilled", value: value };
            },
            function (reason) {
              return { status: "rejected", reason: reason };
            }
          );
        })
      );
    };
  }
  if (typeof window.queueMicrotask !== "function") {
    window.queueMicrotask = function (fn) {
      Promise.resolve().then(fn);
    };
  }
  if (typeof window.ResizeObserver !== "function") {
    window.ResizeObserver = function (cb) {
      this._cb = cb;
      this.observe = function () {};
      this.unobserve = function () {};
      this.disconnect = function () {};
    };
  }
  if (window.crypto && typeof window.crypto.randomUUID !== "function") {
    var uuid = function () {
      var b = new Uint8Array(16);
      if (window.crypto.getRandomValues) window.crypto.getRandomValues(b);
      else for (var i = 0; i < 16; i++) b[i] = Math.floor(Math.random() * 256);
      b[6] = (b[6] & 0x0f) | 0x40;
      b[8] = (b[8] & 0x3f) | 0x80;
      var h = [];
      for (var j = 0; j < 16; j++) h.push((b[j] + 0x100).toString(16).slice(1));
      return (
        h.slice(0, 4).join("") + "-" + h.slice(4, 6).join("") + "-" + h.slice(6, 8).join("") +
        "-" + h.slice(8, 10).join("") + "-" + h.slice(10).join("")
      );
    };
    try {
      Object.defineProperty(window.crypto, "randomUUID", { configurable: true, value: uuid });
    } catch (e) {
      window.crypto.randomUUID = uuid;
    }
  }
  if (typeof Promise.prototype.finally !== "function") {
    Promise.prototype.finally = function (onFinally) {
      var run = typeof onFinally === "function" ? onFinally : function () {};
      return this.then(
        function (v) {
          return Promise.resolve(run()).then(function () {
            return v;
          });
        },
        function (e) {
          return Promise.resolve(run()).then(function () {
            throw e;
          });
        }
      );
    };
  }
  if (typeof window.AbortController !== "function") {
    var AbortSignal = function () {
      this.aborted = false;
      this._listeners = [];
    };
    AbortSignal.prototype.addEventListener = function (type, fn) {
      if (type === "abort" && typeof fn === "function") this._listeners.push(fn);
    };
    AbortSignal.prototype.removeEventListener = function (type, fn) {
      var i = this._listeners.indexOf(fn);
      if (i >= 0) this._listeners.splice(i, 1);
    };
    var AbortController = function () {
      this.signal = new AbortSignal();
    };
    AbortController.prototype.abort = function () {
      var s = this.signal;
      if (s.aborted) return;
      s.aborted = true;
      var event = { type: "abort", target: s };
      if (typeof s.onabort === "function") s.onabort(event);
      s._listeners.slice().forEach(function (fn) {
        fn(event);
      });
    };
    window.AbortController = AbortController;
    window.AbortSignal = AbortSignal;
  }
  if (typeof window.Blob === "function" && typeof window.Blob.prototype.text !== "function") {
    window.Blob.prototype.text = function () {
      var blob = this;
      return new Promise(function (resolve, reject) {
        var reader = new FileReader();
        reader.onload = function () {
          resolve(String(reader.result));
        };
        reader.onerror = function () {
          reject(reader.error || new Error("Read failed"));
        };
        reader.readAsText(blob);
      });
    };
  }
  if (typeof String.prototype.trimStart !== "function") {
    String.prototype.trimStart = function () {
      return this.replace(/^\s+/, "");
    };
  }
  if (typeof String.prototype.trimEnd !== "function") {
    String.prototype.trimEnd = function () {
      return this.replace(/\s+$/, "");
    };
  }
})();

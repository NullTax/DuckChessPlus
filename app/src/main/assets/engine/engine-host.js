(function() {
  "use strict";

  var bridgeToken = typeof window.__DUCK_BRIDGE_TOKEN__ === "string" ? window.__DUCK_BRIDGE_TOKEN__ : "";
  var lastBridgeIssue = null;
  try {
    delete window.__DUCK_BRIDGE_TOKEN__;
  } catch (e) {
    window.__DUCK_BRIDGE_TOKEN__ = undefined;
    lastBridgeIssue = e;
  }

  var MAX_MSG_CHARS = 4096;
  var worker = null;
  var primaryEngineScript = typeof window.__DUCK_ENGINE_SCRIPT__ === "string"
    ? window.__DUCK_ENGINE_SCRIPT__ : "/stockfish-19-lite-single.js";
  var fallbackEngineScript = primaryEngineScript === "/stockfish-19-single.js"
    ? "/stockfish-19-lite-single.js" : "/stockfish-19-asm.js";
  var usingJsFallback = false;
  var gotAnyUci = false;
  var terminated = false;
  var pendingCmds = [];
  var wasmFallbackTimer = null;

  function clampText(val) {
    var s = typeof val === "string" ? val : String(val == null ? "" : val);
    return s.length <= MAX_MSG_CHARS ? s : s.slice(0, MAX_MSG_CHARS);
  }

  function emitBooted() {
    if (terminated) return;
    try {
      if (window.DuckEngineBridge && typeof window.DuckEngineBridge.onBooted === "function") {
        window.DuckEngineBridge.onBooted(bridgeToken);
      }
    } catch (err) {
      lastBridgeIssue = err;
    }
  }

  function emitLine(line) {
    if (terminated) return;
    try {
      if (window.DuckEngineBridge && typeof window.DuckEngineBridge.onUciLine === "function") {
        window.DuckEngineBridge.onUciLine(bridgeToken, clampText(line));
      }
    } catch (err) {
      lastBridgeIssue = err;
    }
  }

  function emitError(msg) {
    if (terminated) return;
    try {
      if (window.DuckEngineBridge && typeof window.DuckEngineBridge.onEngineError === "function") {
        window.DuckEngineBridge.onEngineError(bridgeToken, clampText(msg));
      }
    } catch (err) {
      lastBridgeIssue = err;
    }
  }

  function clearWasmFallbackTimer() {
    if (wasmFallbackTimer !== null) {
      clearTimeout(wasmFallbackTimer);
      wasmFallbackTimer = null;
    }
  }

  function flushPendingOnFirstUci() {
    if (gotAnyUci || terminated) return;
    gotAnyUci = true;
    clearWasmFallbackTimer();
    if (worker && pendingCmds.length > 0) {
      for (var i = 0; i < pendingCmds.length; i++) {
        if (!pendingCmds[i].sent) {
          worker.postMessage(pendingCmds[i].cmd);
          pendingCmds[i].sent = true;
        }
      }
    }
    pendingCmds.length = 0;
  }

  function switchToJsFallback(reason) {
    if (terminated || usingJsFallback || gotAnyUci) return false;
    usingJsFallback = true;
    clearWasmFallbackTimer();
    if (worker) {
      try {
        worker.terminate();
      } catch (err) {
        lastBridgeIssue = err;
      }
      worker = null;
    }
    worker = spawnWorker(fallbackEngineScript);
    if (worker) {
      for (var i = 0; i < pendingCmds.length; i++) {
        worker.postMessage(pendingCmds[i].cmd);
        pendingCmds[i].sent = true;
      }
      return true;
    }
    if (reason) emitError(reason);
    return false;
  }

  function spawnWorker(scriptUrl) {
    if (terminated) return null;
    try {
      var w = new Worker(scriptUrl);
      w.onmessage = function(ev) {
        if (terminated) return;
        var line = typeof ev.data === "string" ? ev.data : String(ev.data || "");
        flushPendingOnFirstUci();
        emitLine(line);
      };
      w.onerror = function(err) {
        if (terminated) return;
        if (switchToJsFallback(err && err.message ? err.message : "wasm worker error")) {
          if (err && typeof err.preventDefault === "function") err.preventDefault();
          return;
        }
        emitError(err && err.message ? err.message : "worker error");
      };
      w.onmessageerror = function() {
        if (terminated) return;
        if (!switchToJsFallback("worker message error")) {
          emitError("worker message error");
        }
      };
      return w;
    } catch (e) {
      if (!terminated && !usingJsFallback && !gotAnyUci) {
        usingJsFallback = true;
        clearWasmFallbackTimer();
        return spawnWorker(fallbackEngineScript);
      }
      emitError(e && e.message ? e.message : String(e));
      return null;
    }
  }

  window.addEventListener("unhandledrejection", function(ev) {
    if (terminated) return;
    var msg = ev && ev.reason ? (ev.reason.message || String(ev.reason)) : "unhandledrejection";
    if (!gotAnyUci && switchToJsFallback(msg)) {
      if (ev && typeof ev.preventDefault === "function") ev.preventDefault();
      return;
    }
    if (!gotAnyUci) {
      emitError(msg);
    }
  });

  window.__terminateEngine = function() {
    terminated = true;
    clearWasmFallbackTimer();
    pendingCmds.length = 0;
    if (worker) {
      try {
        worker.terminate();
      } catch (err) {
        lastBridgeIssue = err;
      }
      worker = null;
    }
    return lastBridgeIssue === null;
  };

  var hasWasm = typeof WebAssembly === "object" && typeof WebAssembly.instantiate === "function";
  if (!hasWasm) usingJsFallback = true;
  worker = spawnWorker(hasWasm ? primaryEngineScript : "/stockfish-19-asm.js");

  window.sendUci = function(cmd) {
    if (terminated || typeof cmd !== "string" || cmd.length === 0 || cmd.length > 256) return;
    var sentNow = false;
    if (worker) {
      worker.postMessage(cmd);
      sentNow = true;
    }
    if (!gotAnyUci) {
      if (pendingCmds.length < 32) {
        pendingCmds.push({ cmd: cmd, sent: sentNow });
      }
      if (!usingJsFallback && wasmFallbackTimer === null) {
        wasmFallbackTimer = setTimeout(function() {
          wasmFallbackTimer = null;
          if (!terminated && !gotAnyUci && !usingJsFallback) {
            switchToJsFallback("wasm uci startup timeout");
          }
        }, 2200);
      }
    }
  };

  emitBooted();
})();

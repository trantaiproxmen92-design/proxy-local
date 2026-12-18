try { importScripts("runtime-config.js"); } catch (_) {}

const DEFAULT_SERVER_URL = (globalThis.__PROXY_LOCAL_CONFIG__ && globalThis.__PROXY_LOCAL_CONFIG__.controlUrl) || "http://127.0.0.1:8090";
const EXT_VERSION = "1.0.0";
const DNR_ACCEPT_LANG_RULE_ID = 1001;
const CONTENT_SCRIPT_MAIN_ID = "proxy-local-spoof-main";
const CONTENT_SCRIPT_BRIDGE_ID = "proxy-local-spoof-bridge";

let lastAppliedRevision = -1;
let lastAppliedEnabled = null;
let sseAbortController = null;

async function getServerUrl() {
  const res = await chrome.storage.local.get("serverUrl");
  return (res && res.serverUrl) ? res.serverUrl.replace(/\/+$/, "") : DEFAULT_SERVER_URL;
}

function buildSpoofPayloadFromState(state) {
  const settings = state.settings || {};
  const geo = state.geo || {};
  const enabled = Boolean(state.enabled);
  return {
    revision: state.revision || 0,
    enabled,
    webrtcMode: settings.webrtcMode || "native_engine",
    spoofTimezone: settings.spoofTimezone !== false,
    spoofLanguage: settings.spoofLanguage !== false,
    spoofGeolocation: settings.spoofGeolocation !== false,
    autoReloadTab: settings.autoReloadTab !== false,
    bridgeHost: state.bridgeHost || "127.0.0.1",
    bridgePort: state.bridgePort || 8888,
    timezone: enabled ? (geo.timezone || "") : "",
    utcOffsetSeconds: enabled ? (geo.utcOffsetSeconds || 0) : 0,
    locale: enabled ? (geo.locale || "") : "",
    languages: enabled ? (geo.languages || []) : [],
    acceptLanguage: enabled ? (geo.acceptLanguage || "") : "",
    latitude: enabled ? Number(geo.latitude || 0) : 0,
    longitude: enabled ? Number(geo.longitude || 0) : 0,
    accuracyMeters: enabled ? Number(geo.accuracyMeters || 35) : 35,
    ip: enabled ? (geo.ip || "") : "",
    city: enabled ? (geo.city || "") : "",
    countryCode: enabled ? (geo.countryCode || "") : ""
  };
}

async function applyProxyState(state, allowReload = false) {
  if (!state) return;
  const rev = Number(state.revision || 0);
  const enabled = Boolean(state.enabled);
  const changedEnable = lastAppliedEnabled !== null && lastAppliedEnabled !== enabled;
  if (rev === lastAppliedRevision && lastAppliedEnabled === enabled) {
    return;
  }

  const spoofPayload = buildSpoofPayloadFromState(state);
  await chrome.storage.local.set({
    proxyBridgeState: state,
    proxySpoofConfig: spoofPayload
  });

  if (enabled) {
    // 1. Route browser traffic to Local Forward Proxy Bridge (silent auth — ZERO password popup!)
    const bridgeHost = state.bridgeHost || "127.0.0.1";
    const bridgePort = Number(state.bridgePort || 8888);
    const currentProxyInfo = await chrome.proxy.settings.get({ incognito: false });
    const conflict = currentProxyInfo && currentProxyInfo.levelOfControl === "controlled_by_other_extensions";
    await chrome.storage.local.set({ proxyControlConflict: conflict });
    if (!conflict) {
      await chrome.proxy.settings.set({
        value: {
          mode: "fixed_servers",
          rules: {
            singleProxy: {
              scheme: "http",
              host: bridgeHost,
              port: bridgePort
            },
            bypassList: ["localhost", "127.0.0.1", "::1", "<local>"]
          }
        },
        scope: "regular"
      });
    }

    // 2. WebRTC Layer 1 Protection: disable non-proxied UDP (blocks real WAN IP + LAN IP leaks!)
    try {
      await chrome.privacy.network.webRTCIPHandlingPolicy.set({
        value: "disable_non_proxied_udp",
        scope: "regular"
      });
    } catch (e) {
      console.warn("[ProxyLocal] Unable to set WebRTC policy:", e);
    }

    // 3. Accept-Language HTTP/HTTPS Header via declarativeNetRequest
    const removeIds = [DNR_ACCEPT_LANG_RULE_ID];
    const addRules = [];
    if (spoofPayload.spoofLanguage && spoofPayload.acceptLanguage) {
      addRules.push({
        id: DNR_ACCEPT_LANG_RULE_ID,
        priority: 1,
        action: {
          type: "modifyHeaders",
          requestHeaders: [
            {
              header: "Accept-Language",
              operation: "set",
              value: spoofPayload.acceptLanguage
            }
          ]
        },
        condition: {
          urlFilter: "*",
          resourceTypes: [
            "main_frame",
            "sub_frame",
            "xmlhttprequest",
            "script",
            "stylesheet",
            "image",
            "font",
            "media",
            "websocket",
            "other"
          ]
        }
      });
    }
    await chrome.declarativeNetRequest.updateDynamicRules({
      removeRuleIds: removeIds,
      addRules
    });

    // 4. Register MAIN + ISOLATED content scripts ONLY for non-native legacy modes (Zero-JS in native_engine!)
    await unregisterSpoofScripts();
    if (spoofPayload.webrtcMode !== "native_engine") {
      await chrome.scripting.registerContentScripts([
        {
          id: CONTENT_SCRIPT_MAIN_ID,
          js: ["runtime-config.js", "spoof-main.js"],
          matches: ["http://*/*", "https://*/*"],
          excludeMatches: [
            "http://localhost:8080/__proxy/",
            "http://127.0.0.1:8080/__proxy/",
            "http://localhost:8080/__proxy/index.html",
            "http://127.0.0.1:8080/__proxy/index.html",
            "http://localhost:8090/__proxy/",
            "http://127.0.0.1:8090/__proxy/",
            "http://localhost:8090/__proxy/index.html",
            "http://127.0.0.1:8090/__proxy/index.html"
          ],
          runAt: "document_start",
          allFrames: true,
          world: "MAIN",
          persistAcrossSessions: false
        },
        {
          id: CONTENT_SCRIPT_BRIDGE_ID,
          js: ["spoof-bridge.js"],
          matches: ["http://*/*", "https://*/*"],
          excludeMatches: [
            "http://localhost:8080/__proxy/",
            "http://127.0.0.1:8080/__proxy/",
            "http://localhost:8080/__proxy/index.html",
            "http://127.0.0.1:8080/__proxy/index.html",
            "http://localhost:8090/__proxy/",
            "http://127.0.0.1:8090/__proxy/",
            "http://localhost:8090/__proxy/index.html",
            "http://127.0.0.1:8090/__proxy/index.html"
          ],
          runAt: "document_start",
          allFrames: true,
          world: "ISOLATED",
          persistAcrossSessions: false
        }
      ]);
    }

    const badgeText = (spoofPayload.countryCode || "ON").slice(0, 4).toUpperCase();
    await chrome.action.setBadgeText({ text: badgeText });
    await chrome.action.setBadgeBackgroundColor({ color: "#16a34a" });
  } else {
    // RESTORE 100% TO ORIGINAL NETWORK, WEBRTC, TIMEZONE, LANGUAGE & GPS!
    await chrome.proxy.settings.clear({ scope: "regular" });
    try {
      await chrome.privacy.network.webRTCIPHandlingPolicy.clear({ scope: "regular" });
    } catch (_) {}
    await chrome.declarativeNetRequest.updateDynamicRules({
      removeRuleIds: [DNR_ACCEPT_LANG_RULE_ID],
      addRules: []
    });
    await unregisterSpoofScripts();

    await chrome.action.setBadgeText({ text: "" });
  }

  lastAppliedRevision = rev;
  lastAppliedEnabled = enabled;

  if (allowReload && changedEnable && spoofPayload.autoReloadTab) {
    await reloadActiveContentTab();
  }
}

async function unregisterSpoofScripts() {
  try {
    const existing = await chrome.scripting.getRegisteredContentScripts();
    const ids = existing.map((s) => s.id);
    if (ids.length > 0) {
      await chrome.scripting.unregisterContentScripts({ ids });
    }
  } catch (_) {}
}

async function reloadActiveContentTab() {
  try {
    const tabs = await chrome.tabs.query({ active: true, currentWindow: true });
    const tab = tabs && tabs[0];
    if (!tab || !tab.id || !tab.url) return;
    if (!tab.url.startsWith("http://") && !tab.url.startsWith("https://")) return;
    // Do not reload the dashboard admin tab itself, but DO reload /__proxy/check and external sites
    if (/^https?:\/\/(localhost|127\.0\.0\.1)(:\d+)?\/__proxy\/(index\.html)?$/.test(tab.url)) {
      return;
    }
    await chrome.tabs.reload(tab.id);
  } catch (_) {}
}

async function syncFromServer(allowReload = false) {
  const serverUrl = await getServerUrl();
  try {
    const res = await fetch(`${serverUrl}/__proxy/api/bridge/state?extVersion=${encodeURIComponent(EXT_VERSION)}`, {
      cache: "no-store"
    });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const state = await res.json();
    await chrome.storage.local.set({ serverConnected: true });
    await applyProxyState(state, allowReload);
    return { ok: true, state };
  } catch (err) {
    await chrome.storage.local.set({ serverConnected: false });
    return { ok: false, error: err.message };
  }
}

async function startSseListener() {
  if (sseAbortController) {
    sseAbortController.abort();
  }
  const serverUrl = await getServerUrl();
  const controller = new AbortController();
  sseAbortController = controller;

  try {
    const res = await fetch(`${serverUrl}/__proxy/api/events`, {
      signal: controller.signal,
      headers: { Accept: "text/event-stream" }
    });
    if (!res.ok || !res.body) return;
    await chrome.storage.local.set({ serverConnected: true });

    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    let currentEvent = "";

    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const lines = buffer.split("\n");
      buffer = lines.pop() || "";

      for (const rawLine of lines) {
        const line = rawLine.trimEnd();
        if (line.startsWith("event:")) {
          currentEvent = line.slice(6).trim();
        } else if (line.startsWith("data:") && currentEvent === "proxy_state") {
          const dataStr = line.slice(5).trim();
          try {
            const state = JSON.parse(dataStr);
            await applyProxyState(state, true);
          } catch (_) {}
        } else if (line === "") {
          currentEvent = "";
        }
      }
    }
  } catch (_) {
    // Reconnect handled by alarm heartbeat
  }
}

// Messages from Popup UI
chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  (async () => {
    const serverUrl = await getServerUrl();
    try {
      if (msg.type === "GET_STATE") {
        const result = await syncFromServer(false);
        sendResponse(result);
        return;
      }

      if (msg.type === "ACTIVATE") {
        const res = await fetch(`${serverUrl}/__proxy/api/bridge/activate`, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "X-Extension-Version": EXT_VERSION
          },
          body: JSON.stringify(msg.payload || {})
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
        await applyProxyState(data, true);
        sendResponse({ ok: true, state: data });
        return;
      }

      if (msg.type === "DEACTIVATE") {
        const res = await fetch(`${serverUrl}/__proxy/api/bridge/deactivate`, {
          method: "POST",
          headers: { "X-Extension-Version": EXT_VERSION }
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
        await applyProxyState(data, true);
        sendResponse({ ok: true, state: data });
        return;
      }

      if (msg.type === "REFRESH_GEO") {
        const res = await fetch(`${serverUrl}/__proxy/api/bridge/refresh-geo`, {
          method: "POST",
          headers: { "X-Extension-Version": EXT_VERSION }
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
        await applyProxyState(data, true);
        sendResponse({ ok: true, state: data });
        return;
      }

      if (msg.type === "UPDATE_SETTINGS") {
        const res = await fetch(`${serverUrl}/__proxy/api/bridge/settings`, {
          method: "PUT",
          headers: {
            "Content-Type": "application/json",
            "X-Extension-Version": EXT_VERSION
          },
          body: JSON.stringify(msg.payload || {})
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
        await applyProxyState(data, false);
        sendResponse({ ok: true, state: data });
        return;
      }

      if (msg.type === "FORCE_RESTORE_LOCAL") {
        await applyProxyState({ revision: Date.now(), enabled: false, settings: { autoReloadTab: true } }, true);
        sendResponse({ ok: true });
        return;
      }
    } catch (err) {
      sendResponse({ ok: false, error: err.message });
    }
  })();
  return true; // keep async channel open
});

chrome.alarms.create("proxy-local-sync", { periodInMinutes: 0.25 });
chrome.alarms.onAlarm.addListener((alarm) => {
  if (alarm.name === "proxy-local-sync") {
    syncFromServer(true);
    startSseListener();
  }
});

chrome.runtime.onInstalled.addListener(() => {
  syncFromServer(false);
  startSseListener();
});

chrome.runtime.onStartup.addListener(() => {
  syncFromServer(false);
  startSseListener();
});

// Initial sync on service worker wake
syncFromServer(false);
startSseListener();

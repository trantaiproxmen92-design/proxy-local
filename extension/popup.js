(() => {
  const SERVER_URL = (globalThis.__PROXY_LOCAL_CONFIG__ && globalThis.__PROXY_LOCAL_CONFIG__.controlUrl) || "http://127.0.0.1:8090";
  const $ = (id) => document.getElementById(id);
  let currentState = null;

  function showError(msg) {
    const box = $("errorBox");
    if (!msg) {
      box.classList.add("hidden");
      box.textContent = "";
    } else {
      box.classList.remove("hidden");
      box.textContent = msg;
    }
  }

  function setBusy(busy, text) {
    const btn = $("btnPower");
    btn.disabled = busy;
    if (busy) {
      btn.className = "power-btn busy";
      $("powerLabel").textContent = text || "ĐANG KẾT NỐI...";
    }
  }

  function render(state) {
    currentState = state;
    const badge = $("serverBadge");
    badge.className = "sub-badge online";
    badge.textContent = `Java Bridge :${state.bridgePort || 8888}`;

    const btn = $("btnPower");
    btn.disabled = false;
    if (state.enabled) {
      btn.className = "power-btn on";
      $("powerLabel").textContent = "TẮT PROXY";
    } else {
      btn.className = "power-btn off";
      $("powerLabel").textContent = "BẬT PROXY";
    }

    const select = $("profileSelect");
    const profiles = state.profiles || [];
    const activeId = (state.activeProfile && state.activeProfile.id) || state.lastSelectedProfileId || "";
    select.innerHTML = profiles.length
      ? profiles.map((p) => `<option value="${p.id}">${p.name} (${p.host}:${p.port})</option>`).join("")
      : `<option value="">(Chưa có profile)</option>`;
    if (activeId) select.value = activeId;

    const settings = state.settings || {};
    $("chkHardBlock").checked = settings.webrtcMode !== "relay_filter";
    $("chkAutoReload").checked = settings.autoReloadTab !== false;

    const geoCard = $("geoCard");
    if (state.enabled && state.geo) {
      const g = state.geo;
      geoCard.classList.remove("hidden");
      $("geoIp").textContent = g.ip || "—";
      $("geoProto").textContent = `${state.detectedProtocol || "HTTP"} · ${state.latencyMs || 0}ms`;
      $("geoLocation").textContent = [g.city, g.region, g.country].filter(Boolean).join(", ");
      $("geoTz").textContent = g.timezone || "—";
      $("geoLang").textContent = g.locale || "—";
      $("geoGps").textContent = `${Number(g.latitude || 0).toFixed(4)}, ${Number(g.longitude || 0).toFixed(4)}`;
      $("geoWebrtc").textContent = settings.webrtcMode === "relay_filter" ? "2-Layer Filter" : "2-Layer Block";
    } else {
      geoCard.classList.add("hidden");
    }

    showError(state.lastError || "");
    chrome.storage.local.get("proxyControlConflict", (res) => {
      if (res && res.proxyControlConflict) {
        showError("Xung đột Extension: Có extension Proxy/VPN khác trong trình duyệt đang chiếm quyền Proxy. Hãy tạm tắt extension đó để Proxy Local hoạt động!");
      }
    });
  }

  async function sendMsg(type, payload) {
    return new Promise((resolve) => {
      chrome.runtime.sendMessage({ type, payload }, (res) => {
        resolve(res || { ok: false, error: "Extension worker không phản hồi" });
      });
    });
  }

  async function refresh() {
    const res = await sendMsg("GET_STATE");
    if (res.ok && res.state) {
      render(res.state);
    } else {
      const badge = $("serverBadge");
      badge.className = "sub-badge offline";
      badge.textContent = "Server Java chưa chạy";
      $("btnPower").disabled = false;
      $("btnPower").className = "power-btn off";
      $("powerLabel").textContent = "KHÔI PHỤC GỐC";
      showError(`Không kết nối được Java Proxy Local tại ${SERVER_URL}. Hãy chạy run.ps1 hoặc run.bat.`);
    }
  }

  $("btnPower").addEventListener("click", async () => {
    showError("");
    if (!currentState) {
      await sendMsg("FORCE_RESTORE_LOCAL");
      showError("Đã khôi phục trình duyệt về mạng & múi giờ gốc.");
      return;
    }
    if (currentState.enabled) {
      setBusy(true, "ĐANG TẮT...");
      const res = await sendMsg("DEACTIVATE");
      if (res.ok && res.state) render(res.state);
      else showError(res.error);
    } else {
      const profileId = $("profileSelect").value;
      setBusy(true, "ĐANG KẾT NỐI...");
      const res = await sendMsg("ACTIVATE", { profileId });
      if (res.ok && res.state) render(res.state);
      else {
        showError(res.error);
        await refresh();
      }
    }
  });

  $("btnQuickConnect").addEventListener("click", async () => {
    const raw = $("quickInput").value.trim();
    if (!raw) return;
    showError("");
    setBusy(true, "ĐANG KẾT NỐI...");
    const res = await sendMsg("ACTIVATE", { raw, protocol: "AUTO", save: true });
    if (res.ok && res.state) {
      $("quickInput").value = "";
      render(res.state);
    } else {
      showError(res.error);
      await refresh();
    }
  });

  $("btnRefreshGeo").addEventListener("click", async () => {
    $("btnRefreshGeo").disabled = true;
    $("btnRefreshGeo").textContent = "Đang quét GeoIP...";
    const res = await sendMsg("REFRESH_GEO");
    $("btnRefreshGeo").disabled = false;
    $("btnRefreshGeo").textContent = "Quét lại GeoIP";
    if (res.ok && res.state) render(res.state);
    else showError(res.error);
  });

  async function saveQuickToggles() {
    const res = await sendMsg("UPDATE_SETTINGS", {
      webrtcMode: $("chkHardBlock").checked ? "hard_block" : "relay_filter",
      autoReloadTab: $("chkAutoReload").checked
    });
    if (res.ok && res.state) render(res.state);
  }

  $("chkHardBlock").addEventListener("change", saveQuickToggles);
  $("chkAutoReload").addEventListener("change", saveQuickToggles);

  $("btnOpenCheck").addEventListener("click", () => {
    chrome.tabs.create({ url: `${SERVER_URL}/__proxy/check` });
  });

  $("btnOpenDash").addEventListener("click", () => {
    chrome.tabs.create({ url: `${SERVER_URL}/__proxy/` });
  });

  refresh();
})();

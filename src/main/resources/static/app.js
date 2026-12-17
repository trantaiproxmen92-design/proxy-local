(() => {
  const API = "/__proxy/api";
  const MAX_UI_LOGS = 500;

  const ICONS = {
    play: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"><polygon points="6 4 20 12 6 20 6 4"/></svg>',
    stop: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"><rect x="6" y="6" width="12" height="12" rx="2"/></svg>',
    browser: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="2" y="4" width="20" height="16" rx="2"/><line x1="2" y1="9" x2="22" y2="9"/></svg>',
    shield: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/><path d="m9 12 2 2 4-4"/></svg>',
    dots: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"><circle cx="12" cy="5" r="1.3"/><circle cx="12" cy="12" r="1.3"/><circle cx="12" cy="19" r="1.3"/></svg>',
    refresh: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polyline points="23 4 23 10 17 10"/><path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10"/></svg>',
    sliders: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="4" y1="21" x2="4" y2="14"/><line x1="4" y1="10" x2="4" y2="3"/><line x1="12" y1="21" x2="12" y2="12"/><line x1="12" y1="8" x2="12" y2="3"/><line x1="20" y1="21" x2="20" y2="16"/><line x1="20" y1="12" x2="20" y2="3"/><line x1="1" y1="14" x2="7" y2="14"/><line x1="9" y1="8" x2="15" y2="8"/><line x1="17" y1="16" x2="23" y2="16"/></svg>',
    edit: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M11 4H4a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-7"/><path d="M18.5 2.5a2.121 2.121 0 0 1 3 3L12 15l-4 1 1-4 9.5-9.5z"/></svg>',
    trash: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6m4-6v6"/></svg>',
    copy: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="9" y="9" width="13" height="13" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></svg>',
    bolt: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/></svg>',
    sun: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="5"/><line x1="12" y1="1" x2="12" y2="3"/><line x1="12" y1="21" x2="12" y2="23"/><line x1="4.22" y1="4.22" x2="5.64" y2="5.64"/><line x1="18.36" y1="18.36" x2="19.78" y2="19.78"/><line x1="1" y1="12" x2="3" y2="12"/><line x1="21" y1="12" x2="23" y2="12"/><line x1="4.22" y1="19.78" x2="5.64" y2="18.36"/><line x1="18.36" y1="5.64" x2="19.78" y2="4.22"/></svg>',
    moon: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/></svg>'
  };

  const state = {
    status: null,
    config: null,
    bridge: null,
    logs: [],
    selectedLogId: null,
    paused: false,
    pendingLogs: [],
    eventSource: null,
    portDrafts: {},
    viewMode: localStorage.getItem("proxy_local_view") === "table" ? "table" : "cards",
    profileFilter: "all",
    profileSearch: "",
    openMenuId: null,
    filters: {
      search: "",
      method: "",
      status: "",
      routeId: ""
    }
  };

  const $ = (id) => document.getElementById(id);

  // =========================================================================
  // THEME & CUSTOM CONFIRM MODAL
  // =========================================================================
  function applyTheme(theme) {
    const t = theme === "light" ? "light" : "dark";
    document.documentElement.setAttribute("data-theme", t);
    localStorage.setItem("proxy_local_theme", t);
    $("themeIcon").innerHTML = t === "dark" ? ICONS.sun : ICONS.moon;
    $("themeLabel").textContent = t === "dark" ? "Chế độ Sáng" : "Chế độ Tối";
  }

  let confirmResolver = null;
  function showConfirm(title, message, confirmLabel = "Xác nhận", danger = true) {
    return new Promise((resolve) => {
      confirmResolver = resolve;
      $("confirmTitle").textContent = title;
      $("confirmMessage").textContent = message;
      const okBtn = $("btnConfirmOk");
      okBtn.textContent = confirmLabel;
      okBtn.className = danger ? "btn btn-danger" : "btn btn-primary";
      $("confirmModal").classList.remove("hidden");
      okBtn.focus();
    });
  }

  function resolveConfirm(answer) {
    $("confirmModal").classList.add("hidden");
    if (confirmResolver) {
      const fn = confirmResolver;
      confirmResolver = null;
      fn(answer);
    }
  }

  // =========================================================================
  // UTILITIES
  // =========================================================================
  function showToast(message, type = "info") {
    const el = document.createElement("div");
    el.className = "toast" + (type === "ok" ? " toast-ok" : type === "err" ? " toast-err" : "");
    el.textContent = message;
    $("toastContainer").appendChild(el);
    setTimeout(() => el.remove(), 3600);
  }

  function copyText(text, label = "Đã copy") {
    if (!text) return;
    navigator.clipboard.writeText(String(text)).then(
      () => showToast(`${label}: ${text}`, "ok"),
      () => showToast("Không copy được vào clipboard", "err")
    );
  }

  function countryCodeToFlag(cc) {
    if (!cc || typeof cc !== "string" || cc.length !== 2) return "🌐";
    const up = cc.toUpperCase();
    return String.fromCodePoint(...[...up].map((c) => 0x1F1E6 + c.charCodeAt(0) - 65));
  }

  function escapeHtml(text) {
    return String(text ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function formatTime(iso) {
    if (!iso) return "";
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleTimeString("vi-VN", { hour12: false });
  }

  function formatBytes(bytes) {
    const n = Number(bytes || 0);
    if (n < 1024) return n + " B";
    if (n < 1024 * 1024) return (n / 1024).toFixed(1) + " KB";
    return (n / (1024 * 1024)).toFixed(2) + " MB";
  }

  function formatUtcOffset(seconds) {
    const totalMin = Math.round(Number(seconds || 0) / 60);
    const sign = totalMin >= 0 ? "+" : "-";
    const abs = Math.abs(totalMin);
    const hh = String(Math.floor(abs / 60)).padStart(2, "0");
    const mm = String(abs % 60).padStart(2, "0");
    return `UTC${sign}${hh}:${mm}`;
  }

  function formatBodyPretty(text) {
    if (!text) return "(empty)";
    const trimmed = text.trim();
    if ((trimmed.startsWith("{") && trimmed.endsWith("}")) ||
        (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
      try { return JSON.stringify(JSON.parse(trimmed), null, 2); } catch (_) { return text; }
    }
    return text;
  }

  function statusClass(code) {
    const n = Number(code);
    if (n >= 200 && n < 300) return "s-2xx";
    if (n >= 300 && n < 400) return "s-3xx";
    if (n >= 400 && n < 500) return "s-4xx";
    return "s-5xx";
  }

  function methodClass(method) {
    const m = String(method || "GET").toUpperCase();
    return "m-" + (["GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD", "CONNECT"].includes(m) ? m : "GET");
  }

  function renderKvMap(obj) {
    const entries = Object.entries(obj || {});
    if (entries.length === 0) return '<span class="muted">(không có)</span>';
    return entries
      .map(([k, v]) => `<div class="kv-line"><span class="kv-key">${escapeHtml(k)}</span><span class="kv-val">${escapeHtml(v)}</span></div>`)
      .join("");
  }

  function parseHeaderLines(text) {
    const out = {};
    for (const rawLine of String(text || "").split(/\r?\n/)) {
      const line = rawLine.trim();
      if (!line) continue;
      const idx = line.indexOf(":");
      if (idx > 0) {
        const key = line.slice(0, idx).trim();
        const val = line.slice(idx + 1).trim();
        if (key) out[key] = val;
      }
    }
    return out;
  }

  function headersMapToLines(map) {
    return Object.entries(map || {}).map(([k, v]) => `${k}: ${v}`).join("\n");
  }

  async function apiJson(path, options = {}) {
    const res = await fetch(API + path, {
      headers: { "Content-Type": "application/json", ...(options.headers || {}) },
      ...options
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
    return data;
  }

  // =========================================================================
  // MULTI-PORT PROFILES RENDERING (CARD VIEW + ADSPOWER TABLE VIEW)
  // =========================================================================
  function renderBridgeState(b) {
    if (!b) return;
    state.bridge = b;

    const activeCount = Number(b.activeCount || 0);
    const profiles = b.profiles || [];
    const sessions = b.sessions || {};

    $("cntAll").textContent = profiles.length;
    $("cntOn").textContent = activeCount;
    $("cntOff").textContent = Math.max(0, profiles.length - activeCount);

    const topBadge = $("topProxyBadge");
    const topDot = $("topProxyDot");
    const tabBadge = $("badgeProxyState");
    const stopAllBtn = $("btnStopAllProxies");

    if (activeCount > 0) {
      topBadge.className = "sse-pill sse-connected";
      topDot.className = "status-dot dot-green";
      $("topProxyBadgeText").textContent = `${activeCount} cổng đang chạy`;
      tabBadge.textContent = `${activeCount} ON`;
      tabBadge.className = "badge badge-green";
      stopAllBtn.classList.remove("hidden");
      $("stopAllText").textContent = `Tắt tất cả (${activeCount})`;
    } else {
      topBadge.className = "sse-pill sse-off";
      topDot.className = "status-dot dot-gray";
      $("topProxyBadgeText").textContent = "0 đang chạy";
      tabBadge.textContent = "0 ON";
      tabBadge.className = "badge";
      stopAllBtn.classList.add("hidden");
    }

    if (document.activeElement !== $("quickLocalPort") && !$("quickLocalPort").value) {
      $("quickLocalPort").placeholder = `Port: ${b.suggestedNextPort || 9090}`;
    }

    const s = b.settings || {};
    $("selWebrtcMode").value = s.webrtcMode === "relay_filter" ? "relay_filter" : "hard_block";
    $("optAutoLaunchBrowser").checked = s.autoLaunchBrowser !== false;
    $("optKillSwitch").checked = s.killSwitch !== false;
    $("optSpoofTz").checked = s.spoofTimezone !== false;
    $("optSpoofLang").checked = s.spoofLanguage !== false;
    $("optSpoofGps").checked = s.spoofGeolocation !== false;
    $("optAutoReload").checked = s.autoReloadTab !== false;
    $("optSyncSysProxy").checked = Boolean(s.syncSystemProxy);
    if (document.activeElement !== $("inputSysBypass")) {
      $("inputSysBypass").value = s.systemProxyBypass || "localhost;127.0.0.1;::1;<local>";
    }

    const errors = [];
    for (const sess of Object.values(sessions)) {
      if (sess.lastError) errors.push(`${sess.activeProfile?.name || sess.profileId}: ${sess.lastError}`);
      if (sess.managedBrowser?.lastError) errors.push(`${sess.activeProfile?.name || sess.profileId} (Browser): ${sess.managedBrowser.lastError}`);
    }
    const errBanner = $("bridgeErrorBanner");
    if (errors.length) {
      errBanner.textContent = errors.join(" | ");
      errBanner.classList.remove("hidden");
    } else {
      errBanner.classList.add("hidden");
    }

    renderProfilesList();
  }

  function getFilteredProfiles() {
    const profiles = state.bridge?.profiles || [];
    const sessions = state.bridge?.sessions || {};
    const q = state.profileSearch.toLowerCase();

    return profiles
      .filter((p) => {
        const sess = sessions[p.id];
        const isOn = Boolean(sess && sess.enabled);
        if (state.profileFilter === "on" && !isOn) return false;
        if (state.profileFilter === "off" && isOn) return false;
        if (q) {
          const geo = sess?.geo || {};
          const hay = `${p.name} ${p.host} ${p.port} ${p.localPort} ${p.username || ""} ${geo.ip || ""} ${geo.city || ""} ${geo.country || ""} ${geo.timezone || ""}`.toLowerCase();
          if (!hay.includes(q)) return false;
        }
        return true;
      })
      .sort((a, b) => {
        const sa = sessions[a.id];
        const sb = sessions[b.id];
        const scoreA = sa?.enabled ? 2 : (sa?.connecting ? 1 : 0);
        const scoreB = sb?.enabled ? 2 : (sb?.connecting ? 1 : 0);
        return scoreB - scoreA;
      });
  }

  function renderOverflowMenu(p, isOn, activePort) {
    const isOpen = state.openMenuId === p.id;
    const menuHtml = isOpen
      ? `<div class="dropdown-menu" data-menu-panel="${escapeHtml(p.id)}">
          ${isOn ? `
            <button class="dropdown-item" data-prof-action="refresh-geo" data-id="${escapeHtml(p.id)}">${ICONS.refresh}<span>Quét lại GeoIP</span></button>
            <button class="dropdown-item" data-prof-action="manual-geo" data-id="${escapeHtml(p.id)}">${ICONS.sliders}<span>Chỉnh tay GeoIP</span></button>
            <button class="dropdown-item" data-prof-action="copy-bridge" data-id="${escapeHtml(p.id)}">${ICONS.copy}<span>Copy 127.0.0.1:${escapeHtml(activePort)}</span></button>
            <div class="dropdown-sep"></div>
          ` : `
            <button class="dropdown-item" data-prof-action="test" data-id="${escapeHtml(p.id)}">${ICONS.bolt}<span>Test GeoIP</span></button>
          `}
          <button class="dropdown-item" data-prof-action="edit" data-id="${escapeHtml(p.id)}">${ICONS.edit}<span>Sửa Profile</span></button>
          <button class="dropdown-item" data-prof-action="reset-cache" data-id="${escapeHtml(p.id)}">${ICONS.refresh}<span>Xóa Cache port :${escapeHtml(activePort)}</span></button>
          <div class="dropdown-sep"></div>
          <button class="dropdown-item danger" data-prof-action="delete" data-id="${escapeHtml(p.id)}">${ICONS.trash}<span>Xóa Profile</span></button>
        </div>`
      : "";

    return `
      <div class="menu-anchor">
        <button type="button" class="btn-icon-sq" data-toggle-menu="${escapeHtml(p.id)}" title="Thao tác khác" aria-label="Thao tác khác">${ICONS.dots}</button>
        ${menuHtml}
      </div>
    `;
  }

  function renderProfilesList() {
    const container = $("profilesContainer");
    const sessions = state.bridge?.sessions || {};
    const settings = state.bridge?.settings || {};
    const systemProxy = state.bridge?.systemProxy;
    const filtered = getFilteredProfiles();

    const activeEl = document.activeElement;
    const focusedPortProfileId = activeEl && activeEl.dataset ? activeEl.dataset.portInput : null;
    if (focusedPortProfileId) {
      state.portDrafts[focusedPortProfileId] = activeEl.value;
    }

    if (!filtered.length) {
      const total = (state.bridge?.profiles || []).length;
      container.innerHTML = `
        <div class="card empty-state">
          ${ICONS.shield}
          <h3>${total === 0 ? "Chưa có Proxy Profile nào" : "Không tìm thấy Profile phù hợp"}</h3>
          <p>${total === 0
            ? "Thêm từng proxy hoặc bấm Nhập hàng loạt để dán nhiều dòng host:port:user:pass và mở nhiều trình duyệt độc lập cùng lúc."
            : "Thử thay đổi từ khóa tìm kiếm hoặc chọn bộ lọc Tất cả."}</p>
        </div>
      `;
      return;
    }

    if (state.viewMode === "table") {
      renderProfilesTableView(container, filtered, sessions);
    } else {
      renderProfilesCardView(container, filtered, sessions, settings, systemProxy);
    }

    if (focusedPortProfileId) {
      const restored = container.querySelector(`input[data-port-input="${CSS.escape(focusedPortProfileId)}"]`);
      if (restored) restored.focus();
    }
  }

  function renderProfilesCardView(container, profiles, sessions, settings, systemProxy) {
    const cardsHtml = profiles
      .map((p) => {
        const sess = sessions[p.id] || null;
        const isOn = Boolean(sess && sess.enabled);
        const isBusy = Boolean(sess && sess.connecting);
        const displayPort = state.portDrafts[p.id] ?? (sess?.bridgePort || p.localPort || 9088);
        const maskedPass = p.password ? "•".repeat(Math.min(8, p.password.length)) : "(none)";

        if (isOn && sess) {
          const geo = sess.geo || {};
          const mb = sess.managedBrowser || {};
          const metrics = sess.metrics || {};
          const activePort = sess.bridgePort || p.localPort;
          const totalBytes = (metrics.bytesIn || 0) + (metrics.bytesOut || 0);
          const flag = countryCodeToFlag(geo.countryCode);
          const browserText = mb.cdpConnected
            ? `${mb.browserName || "Browser"} · Port :${activePort} (${mb.attachedTabs || 0} tab)`
            : `Port :${activePort} (Chưa mở trình duyệt)`;
          const scopeText = systemProxy?.active
            ? `Toàn máy (${systemProxy.server})`
            : `Chỉ đổi IP trình duyệt :${activePort}`;

          return `
            <div class="card route-card profile-card-active">
              <div class="active-session-head">
                <div>
                  <div class="active-session-title">
                    <span class="status-dot dot-green"></span>
                    <span class="flag-badge">${flag}</span>
                    <span>ĐANG BẢO VỆ —</span>
                    <span class="mono copyable" data-copy="${escapeHtml(geo.ip || p.host)}" data-copy-label="Đã copy Exit IP" title="Bấm để copy Exit IP">${escapeHtml(geo.ip || p.host)}</span>
                    <span class="chip chip-on">${escapeHtml(sess.detectedProtocol || "HTTP")} · ${sess.latencyMs || 0}ms</span>
                    <span class="chip">${escapeHtml(p.name)}</span>
                  </div>
                  <div class="active-session-sub mono">
                    Bridge <span class="copyable" data-copy="127.0.0.1:${escapeHtml(activePort)}" data-copy-label="Đã copy Bridge">127.0.0.1:${escapeHtml(activePort)}</span> &rarr; ${escapeHtml(p.host)}:${escapeHtml(p.port)} · Hồ sơ riêng: out/browser-profiles/port-${escapeHtml(activePort)}
                  </div>
                </div>

                <!-- 3 Primary Actions + Clean ⋯ Overflow Menu -->
                <div class="power-actions">
                  <button class="btn btn-sm btn-primary" data-prof-action="launch" data-id="${escapeHtml(p.id)}">
                    ${ICONS.browser}<span>Mở Browser</span>
                  </button>
                  <a href="/__proxy/check?profileId=${encodeURIComponent(p.id)}" target="_blank" class="btn btn-sm btn-secondary">
                    ${ICONS.shield}<span>Leak Check ↗</span>
                  </a>
                  <button class="btn btn-sm btn-danger-outline" data-prof-action="deactivate" data-id="${escapeHtml(p.id)}">
                    ${ICONS.stop}<span>Tắt Proxy</span>
                  </button>
                  ${renderOverflowMenu(p, true, activePort)}
                </div>
              </div>

              <div class="power-badges">
                <span class="chip ${mb.cdpConnected ? "chip-on" : "chip-warn"}">${ICONS.browser}${escapeHtml(browserText)}</span>
                <span class="chip chip-info">${escapeHtml(scopeText)}</span>
                <span class="chip ${mb.cdpConnected ? "chip-on" : "chip-warn"}">${ICONS.shield}WebRTC 2 lớp · TZ · Lang · GPS</span>
                <span class="chip mono">${metrics.totalTunnels || 0} tunnels · ${formatBytes(totalBytes)}</span>
                <span class="chip ${settings.killSwitch ? "chip-on" : ""}">Kill-Switch ${settings.killSwitch ? `ON (${metrics.blockedByKillSwitch || 0})` : "OFF"}</span>
                <span class="chip mono">CDP :${escapeHtml(sess.cdpPort)}</span>
              </div>

              <div class="active-geo-strip mono">
                <div class="id-item">
                  <span class="id-label">Vị trí / ISP</span>
                  <strong>${flag} ${escapeHtml([geo.city, geo.region, geo.countryCode].filter(Boolean).join(", ") || "—")} ${geo.isp ? `· ${escapeHtml(geo.isp)}` : ""}</strong>
                </div>
                <div class="id-item highlight">
                  <span class="id-label">Múi giờ (Timezone)</span>
                  <strong>${escapeHtml(geo.timezone || "—")} (${formatUtcOffset(geo.utcOffsetSeconds)})</strong>
                </div>
                <div class="id-item highlight">
                  <span class="id-label">Ngôn ngữ / Header</span>
                  <strong>${escapeHtml(geo.locale || "—")} · ${escapeHtml(geo.acceptLanguage || "—")}</strong>
                </div>
                <div class="id-item highlight">
                  <span class="id-label">Tọa độ GPS (±${Number(geo.accuracyMeters || 35).toFixed(0)}m)</span>
                  <strong>${Number(geo.latitude || 0).toFixed(5)}, ${Number(geo.longitude || 0).toFixed(5)}</strong>
                </div>
              </div>
            </div>
          `;
        }

        return `
          <div class="card route-card ${isBusy ? "profile-card-busy" : ""}">
            <div class="route-card-top">
              <div>
                <div class="route-name">
                  <span class="status-dot ${isBusy ? "dot-amber" : "dot-gray"}"></span>
                  <span>${escapeHtml(p.name)}</span>
                </div>
                <div class="muted mono" style="font-size:11px; margin-left:16px;">ID: ${escapeHtml(p.id)}</div>
              </div>
              <span class="chip ${isBusy ? "chip-warn" : ""}">${isBusy ? "ĐANG KẾT NỐI..." : escapeHtml(p.protocol)}</span>
            </div>

            <div class="route-mapping mono">
              <span class="route-prefix">${escapeHtml(p.protocol)}</span>
              <span class="route-arrow">&rarr;</span>
              <span class="route-target">${escapeHtml(p.host)}:${escapeHtml(p.port)}</span>
            </div>

            <div class="card-port-bar">
              <label>Port Browser:</label>
              <input type="number" class="input mono port-input" min="1024" max="65535" value="${escapeHtml(displayPort)}" data-port-input="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""} title="Port riêng tách biệt cookie & dữ liệu trình duyệt">
              <span class="muted mono" style="font-size:11.5px;">${escapeHtml(p.username || "(no auth)")} · ${escapeHtml(maskedPass)}</span>
            </div>

            <div class="route-actions">
              <button class="btn btn-sm btn-secondary" data-prof-action="test" data-id="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""}>${ICONS.bolt}<span>Test</span></button>
              <button class="btn btn-sm btn-primary" data-prof-action="activate" data-id="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""}>
                ${isBusy ? '<span class="spinner"></span><span>Đang bật...</span>' : `${ICONS.play}<span>Bật 1-Click</span>`}
              </button>
              ${renderOverflowMenu(p, false, displayPort)}
            </div>
          </div>
        `;
      })
      .join("");

    container.innerHTML = `<div class="routes-grid">${cardsHtml}</div>`;
  }

  function renderProfilesTableView(container, profiles, sessions) {
    const rowsHtml = profiles
      .map((p) => {
        const sess = sessions[p.id] || null;
        const isOn = Boolean(sess && sess.enabled);
        const isBusy = Boolean(sess && sess.connecting);
        const displayPort = state.portDrafts[p.id] ?? (sess?.bridgePort || p.localPort || 9088);
        const geo = sess?.geo || {};
        const metrics = sess?.metrics || {};
        const totalBytes = (metrics.bytesIn || 0) + (metrics.bytesOut || 0);
        const flag = isOn ? countryCodeToFlag(geo.countryCode) : "";

        return `
          <tr class="${isOn ? "row-active" : ""}">
            <td>
              <span class="sse-pill ${isOn ? "sse-connected" : (isBusy ? "sse-connecting" : "sse-off")}">
                <span class="status-dot ${isOn ? "dot-green" : (isBusy ? "dot-amber" : "dot-gray")}"></span>
                <span>${isOn ? "BẬT" : (isBusy ? "..." : "TẮT")}</span>
              </span>
            </td>
            <td>
              <div style="font-weight:650;">${escapeHtml(p.name)}</div>
              <div class="muted mono" style="font-size:11.5px;">${escapeHtml(p.protocol)} · ${escapeHtml(p.host)}:${escapeHtml(p.port)}</div>
            </td>
            <td>
              ${
                isOn
                  ? `<span class="chip chip-on mono copyable" data-copy="127.0.0.1:${escapeHtml(displayPort)}" data-copy-label="Đã copy Bridge">:${escapeHtml(displayPort)}</span>`
                  : `<input type="number" class="input mono port-input" min="1024" max="65535" value="${escapeHtml(displayPort)}" data-port-input="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""}>`
              }
            </td>
            <td class="mono">
              ${
                isOn
                  ? `<div><span>${flag}</span> <strong class="copyable" data-copy="${escapeHtml(geo.ip || "")}" data-copy-label="Đã copy Exit IP">${escapeHtml(geo.ip || "—")}</strong></div>
                     <div class="muted" style="font-size:11.5px;">${escapeHtml([geo.city, geo.countryCode].filter(Boolean).join(", "))}</div>`
                  : `<span class="muted">—</span>`
              }
            </td>
            <td class="mono">
              ${
                isOn
                  ? `<div>${escapeHtml(geo.timezone || "—")}</div><div class="muted" style="font-size:11.5px;">${escapeHtml(geo.locale || "—")}</div>`
                  : `<span class="muted">—</span>`
              }
            </td>
            <td class="mono num">
              ${isOn ? `<div>${metrics.totalTunnels || 0} tunnels</div><div class="muted" style="font-size:11.5px;">${formatBytes(totalBytes)}</div>` : `<span class="muted">—</span>`}
            </td>
            <td>
              <div class="btn-row" style="justify-content:flex-end; flex-wrap:nowrap;">
                ${
                  isOn
                    ? `<button class="btn btn-xs btn-primary" data-prof-action="launch" data-id="${escapeHtml(p.id)}" title="Mở/Hiện trình duyệt">${ICONS.browser}<span>Browser</span></button>
                       <a href="/__proxy/check?profileId=${encodeURIComponent(p.id)}" target="_blank" class="btn btn-xs btn-secondary" title="Kiểm tra rò rỉ">${ICONS.shield}</a>
                       <button class="btn btn-xs btn-danger-outline" data-prof-action="deactivate" data-id="${escapeHtml(p.id)}">${ICONS.stop}<span>Tắt</span></button>`
                    : `<button class="btn btn-xs btn-primary" data-prof-action="activate" data-id="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""}>${isBusy ? '<span class="spinner"></span>' : ICONS.play}<span>Bật</span></button>`
                }
                ${renderOverflowMenu(p, isOn, displayPort)}
              </div>
            </td>
          </tr>
        `;
      })
      .join("");

    container.innerHTML = `
      <div class="card profiles-table-wrap">
        <table class="profiles-table">
          <thead>
            <tr>
              <th style="width:92px;">Trạng thái</th>
              <th>Profile &amp; Upstream</th>
              <th style="width:110px;">Port Browser</th>
              <th>Exit IP &amp; Vị trí</th>
              <th>Timezone / Lang</th>
              <th style="width:115px;">Traffic</th>
              <th style="text-align:right; width:210px;">Thao tác</th>
            </tr>
          </thead>
          <tbody>${rowsHtml}</tbody>
        </table>
      </div>
    `;
  }

  // =========================================================================
  // STATS, ROUTES, TRAFFIC, TESTER, SETTINGS
  // =========================================================================
  function updateStats(stats) {
    if (!stats) return;
    $("statTotal").textContent = stats.totalRequests ?? 0;
    $("statSuccess").textContent = stats.successCount ?? 0;
    $("statError").textContent = (stats.clientErrorCount ?? 0) + (stats.serverErrorCount ?? 0);
    $("statLatency").textContent = `${stats.avgDurationMs ?? 0} ms`;
    $("badgeLogs").textContent = state.logs.length;
  }

  function applyConfig(config) {
    state.config = config;
    const routes = config?.routes || [];
    const activeCount = routes.filter((r) => r.enabled).length;
    $("badgeRoutes").textContent = `${activeCount}/${routes.length}`;
    renderRoutesList(routes);
    renderRouteFilterOptions(routes);
    renderQuickRouteChips(routes);
    renderSettingsPanel();
  }

  function renderRoutesList(routes) {
    const container = $("routesList");
    if (!routes.length) {
      container.innerHTML = `<div class="card panel-pad muted">Chưa có route nào. Bấm <strong>+ Thêm Route mới</strong> để bắt đầu.</div>`;
      return;
    }

    container.innerHTML = routes
      .map((r) => `
        <div class="card route-card ${r.enabled ? "" : "disabled"}">
          <div class="route-card-top">
            <div>
              <div class="route-name">${escapeHtml(r.name)}</div>
              <div class="muted mono" style="font-size:11px;">ID: ${escapeHtml(r.id)}</div>
            </div>
            <label class="switch">
              <input type="checkbox" ${r.enabled ? "checked" : ""} data-action="toggle" data-id="${escapeHtml(r.id)}">
              <span class="slider"></span>
            </label>
          </div>
          <div class="route-mapping mono">
            <span class="route-prefix">${escapeHtml(r.pathPrefix)}</span>
            <span class="route-arrow">&rarr;</span>
            <span class="route-target">${escapeHtml(r.targetUrl)}</span>
          </div>
          <div class="power-badges">
            <span class="chip ${r.stripPrefix ? "chip-on" : ""}">Strip Prefix: ${r.stripPrefix ? "ON" : "OFF"}</span>
            <span class="chip ${r.enableCors ? "chip-on" : ""}">CORS: ${r.enableCors ? "AUTO" : "OFF"}</span>
            ${r.insecureSsl ? `<span class="chip chip-warn">Self-Signed SSL</span>` : ""}
            <span class="chip">Timeout: ${r.timeoutMs}ms</span>
          </div>
          <div class="route-actions">
            <button class="btn btn-sm btn-secondary" data-action="test" data-id="${escapeHtml(r.id)}">Thử gọi</button>
            <button class="btn btn-sm btn-secondary" data-action="edit" data-id="${escapeHtml(r.id)}">Sửa</button>
            <button class="btn btn-sm btn-danger-outline" data-action="delete" data-id="${escapeHtml(r.id)}">Xóa</button>
          </div>
        </div>
      `)
      .join("");
  }

  function renderRouteFilterOptions(routes) {
    const select = $("filterRoute");
    const prev = select.value;
    select.innerHTML = `<option value="">Tất cả Routes / Bridge</option>` +
      `<option value="__bridge__">Local Proxy Bridges</option>` +
      routes.map((r) => `<option value="${escapeHtml(r.id)}">${escapeHtml(r.name)} (${escapeHtml(r.pathPrefix)})</option>`).join("") +
      `<option value="__unmatched">(unmatched)</option>`;
    select.value = prev;
  }

  function renderQuickRouteChips(routes) {
    $("quickRouteChips").innerHTML = routes
      .filter((r) => r.enabled)
      .map((r) => {
        const samplePath = r.pathPrefix === "/" ? "/" : `${r.pathPrefix}/`;
        return `<button type="button" class="quick-chip mono" data-sample="${escapeHtml(samplePath)}">${escapeHtml(r.name)}: ${escapeHtml(r.pathPrefix)}</button>`;
      })
      .join("");
  }

  function renderSettingsPanel() {
    if (!state.config) return;
    $("setTimeoutMs").value = state.config.defaultTimeoutMs;
    $("setMaxLogs").value = state.config.maxLogEntries;
    $("setMaxPreview").value = state.config.maxBodyPreviewBytes;
    $("routesJsonEditor").value = JSON.stringify({ routes: state.config.routes }, null, 2);

    if (state.status) {
      $("configPathInline").textContent = state.status.configFile || "config/routes.json";
      $("serverInfoBox").innerHTML = renderKvMap({
        "Service": state.status.service,
        "Dashboard Port": `${state.status.host}:${state.status.port}`,
        "Active Proxy Sessions": String(state.bridge?.activeCount || 0),
        "Java Version": state.status.javaVersion,
        "Config File": state.status.configFile
      });
    }
  }

  function matchesFilters(entry) {
    const { search, method, status, routeId } = state.filters;
    if (method && entry.method !== method) return false;
    if (routeId) {
      if (routeId === "__unmatched" && entry.routeId !== "") return false;
      if (routeId !== "__unmatched" && entry.routeId !== routeId) return false;
    }
    if (status) {
      const code = Number(entry.status);
      if (status === "2xx" && !(code >= 200 && code < 300)) return false;
      if (status === "3xx" && !(code >= 300 && code < 400)) return false;
      if (status === "4xx" && !(code >= 400 && code < 500)) return false;
      if (status === "5xx" && !(code >= 500 || code === 0)) return false;
    }
    if (search) {
      const q = search.toLowerCase();
      const hay = `${entry.method} ${entry.requestPath} ${entry.query || ""} ${entry.targetUrl || ""} ${entry.routeName || ""} ${entry.status} ${entry.error || ""}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  }

  function renderTrafficTable() {
    const tbody = $("trafficBody");
    const filtered = state.logs.filter(matchesFilters);
    $("badgeLogs").textContent = state.logs.length;

    if (!filtered.length) {
      tbody.innerHTML = `<tr class="empty-row"><td colspan="7">${
        state.logs.length === 0
          ? 'Chưa có request nào đi qua Proxy. Hãy bật 1 Proxy hoặc thử gọi Reverse Proxy để xem log realtime!'
          : 'Không có log nào khớp bộ lọc hiện tại.'
      }</td></tr>`;
      return;
    }

    tbody.innerHTML = filtered
      .map((entry) => {
        const fullPath = entry.requestPath + (entry.query ? "?" + entry.query : "");
        const selected = entry.id === state.selectedLogId ? "selected" : "";
        const preflightTag = entry.preflight ? ' <span class="chip">CORS</span>' : "";
        return `
          <tr class="${selected}" data-log-id="${entry.id}">
            <td class="mono muted">${escapeHtml(formatTime(entry.timestamp))}</td>
            <td><span class="method-badge ${methodClass(entry.method)}">${escapeHtml(entry.method)}</span></td>
            <td><span class="status-badge ${statusClass(entry.status)}">${escapeHtml(entry.status)}</span></td>
            <td class="path-cell" title="${escapeHtml(entry.routeName)}">${escapeHtml(entry.routeName)}${preflightTag}</td>
            <td class="mono path-cell" title="${escapeHtml(fullPath)}">${escapeHtml(fullPath)}</td>
            <td class="mono num" style="text-align:right;">${entry.durationMs} ms</td>
            <td class="mono muted num" style="text-align:right;">${formatBytes(entry.responseBytes)}</td>
          </tr>
        `;
      })
      .join("");
  }

  function selectLog(id) {
    state.selectedLogId = id;
    const entry = state.logs.find((l) => l.id === id);
    if (!entry) {
      $("inspectorEmpty").classList.remove("hidden");
      $("inspectorContent").classList.add("hidden");
      return;
    }

    $("inspectorEmpty").classList.add("hidden");
    $("inspectorContent").classList.remove("hidden");
    $("inspMethod").textContent = entry.method;
    $("inspMethod").className = "method-badge " + methodClass(entry.method);
    $("inspStatus").textContent = entry.status;
    $("inspStatus").className = "status-badge " + statusClass(entry.status);
    $("inspDuration").textContent = `${entry.durationMs} ms · ${formatTime(entry.timestamp)}`;
    $("inspLocalPath").textContent = entry.requestPath + (entry.query ? "?" + entry.query : "");
    $("inspTargetUrl").textContent = entry.targetUrl || "(không khớp route)";
    $("inspRouteClient").textContent = `${entry.routeName} · Client ${entry.clientIp || "local"}`;

    const errBox = $("inspErrorBox");
    if (entry.error) { errBox.textContent = entry.error; errBox.classList.remove("hidden"); }
    else errBox.classList.add("hidden");

    $("inspResHeaders").innerHTML = renderKvMap(entry.responseHeaders);
    $("inspResSize").textContent = `(${formatBytes(entry.responseBytes)})`;
    $("inspResBody").textContent = formatBodyPretty(entry.responseBodyPreview);
    $("inspReqHeaders").innerHTML = renderKvMap(entry.requestHeaders);
    $("inspReqSize").textContent = `(${formatBytes(entry.requestBytes)})`;
    $("inspReqBody").textContent = formatBodyPretty(entry.requestBodyPreview);
    renderTrafficTable();
  }

  function buildCurl(entry) {
    const url = window.location.origin + entry.requestPath + (entry.query ? "?" + entry.query : "");
    const parts = [`curl -X ${entry.method} "${url}"`];
    const skip = new Set(["host", "content-length", "connection", "accept-encoding"]);
    for (const [k, v] of Object.entries(entry.requestHeaders || {})) {
      if (skip.has(k.toLowerCase())) continue;
      parts.push(`  -H "${k}: ${String(v).replace(/"/g, '\\"')}"`);
    }
    if (entry.requestBodyPreview && !entry.requestBodyPreview.startsWith("[Binary")) {
      parts.push(`  --data '${entry.requestBodyPreview.replace(/'/g, "'\\''")}'`);
    }
    return parts.join(" \\\n");
  }

  // =========================================================================
  // MODALS
  // =========================================================================
  function openBulkModal() {
    $("bulkFormError").classList.add("hidden");
    $("bulkStartPort").value = state.bridge?.suggestedNextPort || 9090;
    $("bulkTextarea").value = "";
    $("bulkLineCount").textContent = "0 dòng hợp lệ";
    $("bulkModal").classList.remove("hidden");
    $("bulkTextarea").focus();
  }

  function openRouteModal(route = null) {
    $("routeFormError").classList.add("hidden");
    $("routeModalTitle").textContent = route ? `Chỉnh sửa Route: ${route.name}` : "Thêm Route mới";
    $("routeId").value = route ? route.id : "";
    $("routeName").value = route ? route.name : "";
    $("routePrefix").value = route ? route.pathPrefix : "/api";
    $("routeTarget").value = route ? route.targetUrl : "http://localhost:3000";
    $("routeTimeout").value = route ? route.timeoutMs : (state.config?.defaultTimeoutMs || 30000);
    $("routeEnabled").checked = route ? Boolean(route.enabled) : true;
    $("routeStripPrefix").checked = route ? Boolean(route.stripPrefix) : true;
    $("routeCors").checked = route ? Boolean(route.enableCors) : true;
    $("routeInsecureSsl").checked = route ? Boolean(route.insecureSsl) : false;
    $("routeFollowRedirects").checked = route ? Boolean(route.followRedirects) : false;
    $("routeReqHeaders").value = route ? headersMapToLines(route.requestHeaders) : "";
    $("routeResHeaders").value = route ? headersMapToLines(route.responseHeaders) : "";
    $("routeModal").classList.remove("hidden");
  }

  function openProfileModal(prof = null) {
    $("profileFormError").classList.add("hidden");
    $("profileModalTitle").textContent = prof ? `Sửa Profile: ${prof.name}` : "Thêm Proxy Profile";
    $("profId").value = prof ? prof.id : "";
    $("profRaw").value = "";
    $("profName").value = prof ? prof.name : "";
    $("profLocalPort").value = prof ? (prof.localPort || 9088) : (state.bridge?.suggestedNextPort || 9090);
    $("profProto").value = prof ? prof.protocol : "AUTO";
    $("profHost").value = prof ? prof.host : "";
    $("profPort").value = prof ? prof.port : "";
    $("profUser").value = prof ? prof.username : "";
    $("profPass").value = prof ? prof.password : "";
    $("profileModal").classList.remove("hidden");
  }

  function openGeoModal(profileId) {
    const sess = state.bridge?.sessions?.[profileId];
    const geo = sess?.geo;
    if (!geo) return;
    $("geoFormError").classList.add("hidden");
    $("geoEditProfileId").value = profileId;
    $("geoModalTitle").textContent = `Chỉnh tay GeoIP — ${sess.activeProfile?.name || profileId} (Port :${sess.bridgePort})`;
    $("geoEditTz").value = geo.timezone || "UTC";
    $("geoEditLocale").value = geo.locale || "en-US";
    $("geoEditAcceptLang").value = geo.acceptLanguage || "en-US,en;q=0.9";
    $("geoEditLat").value = geo.latitude ?? 0;
    $("geoEditLon").value = geo.longitude ?? 0;
    $("geoModal").classList.remove("hidden");
  }

  function closeAllModals() {
    ["bulkModal", "profileModal", "geoModal", "routeModal"].forEach((id) => $(id).classList.add("hidden"));
    if (!$("confirmModal").classList.contains("hidden")) resolveConfirm(false);
  }

  // =========================================================================
  // SSE & NAVIGATION
  // =========================================================================
  function connectSse() {
    if (state.eventSource) state.eventSource.close();
    const badge = $("sseStatus");
    const dot = $("sseDot");
    const label = $("sseStatusText");

    const es = new EventSource(API + "/events");
    state.eventSource = es;

    es.addEventListener("connected", (ev) => {
      badge.className = "sse-pill sse-connected";
      dot.className = "status-dot dot-green";
      label.textContent = "Realtime";
      try {
        const data = JSON.parse(ev.data);
        if (data.stats) updateStats(data.stats);
      } catch (_) {}
    });

    es.addEventListener("proxy_state", (ev) => {
      try { renderBridgeState(JSON.parse(ev.data)); } catch (_) {}
    });

    es.addEventListener("traffic", (ev) => {
      try {
        const data = JSON.parse(ev.data);
        if (data.entry) {
          if (state.paused) {
            state.pendingLogs.unshift(data.entry);
            $("btnPauseLogs").textContent = `Tiếp tục (+${state.pendingLogs.length})`;
          } else {
            state.logs.unshift(data.entry);
            if (state.logs.length > MAX_UI_LOGS) state.logs.length = MAX_UI_LOGS;
            renderTrafficTable();
          }
        }
        if (data.stats) updateStats(data.stats);
      } catch (_) {}
    });

    es.addEventListener("config", (ev) => {
      try { applyConfig(JSON.parse(ev.data)); } catch (_) {}
    });

    es.addEventListener("clear", (ev) => {
      state.logs = [];
      state.pendingLogs = [];
      state.selectedLogId = null;
      selectLog(null);
      renderTrafficTable();
      try {
        const data = JSON.parse(ev.data);
        if (data.stats) updateStats(data.stats);
      } catch (_) {}
    });

    es.onerror = () => {
      badge.className = "sse-pill sse-connecting";
      dot.className = "status-dot dot-amber";
      label.textContent = "Kết nối lại...";
    };
  }

  function switchTab(name) {
    document.querySelectorAll(".nav-item[data-tab]").forEach((btn) => {
      const active = btn.dataset.tab === name;
      btn.classList.toggle("active", active);
      btn.setAttribute("aria-selected", String(active));
      if (active && btn.dataset.title) {
        $("workspaceTitle").textContent = btn.dataset.title;
      }
    });
    document.querySelectorAll(".tab-panel").forEach((panel) => {
      panel.classList.toggle("active", panel.id === "tab-" + name);
    });
    $("sidebar").classList.remove("open");
    $("sidebarBackdrop").classList.remove("open");
  }

  // =========================================================================
  // BRIDGE ACTIONS
  // =========================================================================
  async function activateBridge(payload) {
    try {
      const next = await apiJson("/bridge/activate", {
        method: "POST",
        body: JSON.stringify(payload || {})
      });
      if (payload?.profileId) delete state.portDrafts[payload.profileId];
      renderBridgeState(next);
      showToast(`Đã bật Proxy cổng :${next.bridgePort}! Exit IP: ${next.geo?.ip || ""} (${next.geo?.city || ""}, ${next.geo?.countryCode || ""})`, "ok");
    } catch (err) {
      showToast(err.message, "err");
      const fresh = await apiJson("/bridge/state").catch(() => null);
      if (fresh) renderBridgeState(fresh);
    }
  }

  async function deactivateBridge(profileId = "") {
    try {
      const next = await apiJson("/bridge/deactivate", {
        method: "POST",
        body: JSON.stringify(profileId ? { profileId } : {})
      });
      renderBridgeState(next);
      showToast(profileId ? "Đã tắt Proxy & khôi phục gốc cho port này!" : "Đã tắt toàn bộ Proxy!", "ok");
    } catch (err) {
      showToast("Lỗi tắt Proxy: " + err.message, "err");
    }
  }

  async function saveBridgeSettings() {
    try {
      const next = await apiJson("/bridge/settings", {
        method: "PUT",
        body: JSON.stringify({
          webrtcMode: $("selWebrtcMode").value,
          syncSystemProxy: $("optSyncSysProxy").checked,
          autoLaunchBrowser: $("optAutoLaunchBrowser").checked,
          killSwitch: $("optKillSwitch").checked,
          spoofTimezone: $("optSpoofTz").checked,
          spoofLanguage: $("optSpoofLang").checked,
          spoofGeolocation: $("optSpoofGps").checked,
          autoReloadTab: $("optAutoReload").checked,
          systemProxyBypass: $("inputSysBypass").value.trim()
        })
      });
      renderBridgeState(next);
      showToast("Đã cập nhật cấu hình chống rò rỉ", "ok");
    } catch (err) {
      showToast("Lỗi lưu cấu hình: " + err.message, "err");
    }
  }

  async function executeQuickTest() {
    const method = $("testMethod").value;
    let path = $("testPath").value.trim();
    if (!path) return showToast("Vui lòng nhập đường dẫn local path", "err");
    if (!path.startsWith("/")) path = "/" + path;

    const headers = parseHeaderLines($("testHeaders").value);
    const bodyText = $("testBody").value;
    const opts = { method, headers };
    if (!["GET", "HEAD", "OPTIONS"].includes(method) && bodyText.trim().length > 0) {
      opts.body = bodyText;
      if (!Object.keys(headers).some((k) => k.toLowerCase() === "content-type")) {
        opts.headers["Content-Type"] = "application/json";
      }
    }

    const btn = $("btnSendTest");
    btn.disabled = true;
    btn.textContent = "Đang gửi...";
    const t0 = performance.now();
    try {
      const res = await fetch(path, opts);
      const elapsed = Math.round(performance.now() - t0);
      const text = await res.text();
      const resHeaders = {};
      res.headers.forEach((v, k) => { resHeaders[k] = v; });
      $("testResultMeta").innerHTML = `<span class="status-badge ${statusClass(res.status)}">${res.status}</span><span class="mono muted">${elapsed} ms · ${formatBytes(new Blob([text]).size)}</span>`;
      $("testResHeaders").innerHTML = renderKvMap(resHeaders);
      $("testResBody").textContent = formatBodyPretty(text);
    } catch (err) {
      $("testResultMeta").innerHTML = `<span class="status-badge s-5xx">ERR</span>`;
      $("testResHeaders").innerHTML = `<span class="muted">—</span>`;
      $("testResBody").textContent = "Lỗi kết nối: " + err.message;
    } finally {
      btn.disabled = false;
      btn.textContent = "Gửi Request";
    }
  }

  // =========================================================================
  // EVENT WIRING
  // =========================================================================
  function bindEvents() {
    // Sidebar navigation & mobile drawer
    document.querySelectorAll(".nav-item[data-tab]").forEach((btn) => {
      btn.addEventListener("click", () => switchTab(btn.dataset.tab));
    });

    $("btnMobileMenu").addEventListener("click", () => {
      $("sidebar").classList.toggle("open");
      $("sidebarBackdrop").classList.toggle("open");
    });
    $("sidebarBackdrop").addEventListener("click", () => {
      $("sidebar").classList.remove("open");
      $("sidebarBackdrop").classList.remove("open");
    });

    // Dark / Light mode toggle
    $("btnThemeToggle").addEventListener("click", () => {
      const cur = document.documentElement.getAttribute("data-theme") || "dark";
      applyTheme(cur === "dark" ? "light" : "dark");
    });

    // Custom Confirm Modal events
    $("btnConfirmOk").addEventListener("click", () => resolveConfirm(true));
    $("btnConfirmCancel").addEventListener("click", () => resolveConfirm(false));
    $("btnCloseConfirm").addEventListener("click", () => resolveConfirm(false));

    // Global keyboard shortcuts ('/' search, 'Escape' close modals/menus)
    document.addEventListener("keydown", (e) => {
      if (e.key === "Escape") {
        closeAllModals();
        if (state.openMenuId) {
          state.openMenuId = null;
          renderProfilesList();
        }
      } else if (e.key === "/" && !["INPUT", "TEXTAREA", "SELECT"].includes(document.activeElement?.tagName)) {
        e.preventDefault();
        $("profileSearch").focus();
      }
    });

    // Close ⋯ dropdown menu on outside click + global click-to-copy
    document.addEventListener("click", (e) => {
      const copyEl = e.target.closest("[data-copy]");
      if (copyEl) {
        copyText(copyEl.dataset.copy, copyEl.dataset.copyLabel || "Đã copy");
        return;
      }
      if (state.openMenuId && !e.target.closest(".menu-anchor")) {
        state.openMenuId = null;
        renderProfilesList();
      }
    });

    // Profile Search, Filter & View Switcher
    $("profileSearch").addEventListener("input", (e) => {
      state.profileSearch = e.target.value.trim();
      renderProfilesList();
    });

    $("profileStatusFilter").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-pfilter]");
      if (!btn) return;
      state.profileFilter = btn.dataset.pfilter;
      $("profileStatusFilter").querySelectorAll(".seg-btn").forEach((b) => b.classList.toggle("active", b === btn));
      renderProfilesList();
    });

    $("viewModeToggle").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-view]");
      if (!btn) return;
      state.viewMode = btn.dataset.view;
      localStorage.setItem("proxy_local_view", state.viewMode);
      $("viewModeToggle").querySelectorAll(".seg-btn").forEach((b) => b.classList.toggle("active", b === btn));
      renderProfilesList();
    });

    // Sync initial view toggle highlight
    $("viewModeToggle").querySelectorAll(".seg-btn").forEach((b) => {
      b.classList.toggle("active", b.dataset.view === state.viewMode);
    });

    $("btnCopyOrigin").addEventListener("click", () => copyText(window.location.origin, "Đã copy địa chỉ Dashboard"));
    $("btnStopAllProxies").addEventListener("click", () => deactivateBridge(""));

    // Bulk Import Modal
    $("btnBulkImport").addEventListener("click", openBulkModal);
    $("btnCloseBulkModal").addEventListener("click", () => $("bulkModal").classList.add("hidden"));
    $("btnCancelBulkModal").addEventListener("click", () => $("bulkModal").classList.add("hidden"));
    $("bulkTextarea").addEventListener("input", () => {
      const lines = $("bulkTextarea").value.split(/\r?\n/).map((l) => l.trim()).filter((l) => l && !l.startsWith("#") && !l.startsWith("//"));
      $("bulkLineCount").textContent = `${lines.length} dòng`;
    });
    $("bulkForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const errEl = $("bulkFormError");
      errEl.classList.add("hidden");
      const text = $("bulkTextarea").value;
      const startPort = Number($("bulkStartPort").value) || 0;
      const protocol = $("bulkProto").value;
      const btn = $("btnSubmitBulk");
      btn.disabled = true;
      btn.innerHTML = '<span class="spinner"></span><span>Đang import...</span>';
      try {
        const res = await apiJson("/bridge/profiles/bulk", {
          method: "POST",
          body: JSON.stringify({ text, protocol, startPort })
        });
        if (res.state) renderBridgeState(res.state);
        $("bulkModal").classList.add("hidden");
        const msg = `Đã thêm ${res.addedCount} proxy` + (res.errorCount ? ` (${res.errorCount} dòng lỗi định dạng)` : "");
        showToast(msg, res.addedCount > 0 ? "ok" : "err");
      } catch (err) {
        errEl.textContent = err.message;
        errEl.classList.remove("hidden");
      } finally {
        btn.disabled = false;
        btn.textContent = "Import tất cả";
      }
    });

    // Quick-paste 1-line connect & test
    $("btnQuickActivate").addEventListener("click", async () => {
      const raw = $("quickProxyStr").value.trim();
      if (!raw) return showToast("Hãy dán chuỗi proxy dạng host:port:user:pass", "err");
      const enteredPort = Number($("quickLocalPort").value);
      await activateBridge({
        raw,
        protocol: $("quickProxyProto").value,
        name: $("quickProxyName").value.trim(),
        bridgePort: (enteredPort >= 1024 && enteredPort <= 65535) ? enteredPort : undefined,
        save: true
      });
      $("quickProxyStr").value = "";
      $("quickLocalPort").value = "";
      $("quickProxyName").value = "";
    });

    $("btnQuickTest").addEventListener("click", async () => {
      const raw = $("quickProxyStr").value.trim();
      if (!raw) return showToast("Hãy dán chuỗi proxy để test", "err");
      const box = $("quickTestResult");
      box.classList.remove("hidden");
      box.textContent = "Đang kết nối qua proxy & tra GeoIP...";
      try {
        const res = await apiJson("/bridge/test", {
          method: "POST",
          body: JSON.stringify({ raw, protocol: $("quickProxyProto").value })
        });
        const g = res.geo;
        box.innerHTML = `<strong style="color:var(--green);">OK (${res.detectedProtocol}, ${res.latencyMs}ms)</strong> · ${countryCodeToFlag(g.countryCode)} <strong>${escapeHtml(g.ip)}</strong> · ${escapeHtml(g.city)}, ${escapeHtml(g.countryCode)} · TZ: ${escapeHtml(g.timezone)} · Lang: ${escapeHtml(g.locale)}`;
      } catch (err) {
        box.innerHTML = `<strong style="color:var(--red);">LỖI:</strong> ${escapeHtml(err.message)}`;
      }
    });

    // Shared anti-leak settings
    ["selWebrtcMode", "optSyncSysProxy", "optAutoLaunchBrowser", "optKillSwitch", "optSpoofTz", "optSpoofLang", "optSpoofGps", "optAutoReload"].forEach((id) => {
      $(id).addEventListener("change", saveBridgeSettings);
    });
    $("btnSaveBypass").addEventListener("click", saveBridgeSettings);

    // Profile Modal
    $("btnAddProfile").addEventListener("click", () => openProfileModal(null));
    $("btnCloseProfileModal").addEventListener("click", () => $("profileModal").classList.add("hidden"));
    $("btnCancelProfileModal").addEventListener("click", () => $("profileModal").classList.add("hidden"));
    $("profRaw").addEventListener("input", (e) => {
      const raw = e.target.value.trim();
      if (!raw) return;
      const parts = raw.split(":");
      if (!raw.includes("://") && (parts.length === 2 || parts.length >= 4)) {
        $("profHost").value = parts[0];
        $("profPort").value = parts[1];
        if (parts.length >= 4) {
          $("profUser").value = parts[2];
          $("profPass").value = parts.slice(3).join(":");
        }
        if (!$("profName").value.trim()) $("profName").value = `Proxy ${parts[0]}`;
      }
    });
    $("profileForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const errEl = $("profileFormError");
      errEl.classList.add("hidden");
      const id = $("profId").value.trim();
      const payload = {
        name: $("profName").value.trim(),
        localPort: Number($("profLocalPort").value) || 0,
        protocol: $("profProto").value,
        host: $("profHost").value.trim(),
        port: Number($("profPort").value),
        username: $("profUser").value,
        password: $("profPass").value
      };
      try {
        const res = id
          ? await apiJson("/bridge/profiles/" + encodeURIComponent(id), { method: "PUT", body: JSON.stringify(payload) })
          : await apiJson("/bridge/profiles", { method: "POST", body: JSON.stringify(payload) });
        if (id) delete state.portDrafts[id];
        if (res.state) renderBridgeState(res.state);
        $("profileModal").classList.add("hidden");
        showToast("Đã lưu Proxy Profile", "ok");
      } catch (err) {
        errEl.textContent = err.message;
        errEl.classList.remove("hidden");
      }
    });

    // Profiles container event delegation (both Card View and Table View!)
    $("profilesContainer").addEventListener("input", (e) => {
      const inp = e.target.closest("input[data-port-input]");
      if (inp) state.portDrafts[inp.dataset.portInput] = inp.value;
    });

    $("profilesContainer").addEventListener("click", async (e) => {
      const menuBtn = e.target.closest("[data-toggle-menu]");
      if (menuBtn) {
        e.stopPropagation();
        const mid = menuBtn.dataset.toggleMenu;
        state.openMenuId = state.openMenuId === mid ? null : mid;
        renderProfilesList();
        return;
      }

      const btn = e.target.closest("[data-prof-action]");
      if (!btn) return;
      const action = btn.dataset.profAction;
      const id = btn.dataset.id;
      const prof = (state.bridge?.profiles || []).find((p) => p.id === id);
      if (!prof) return;

      // Close overflow menu right after picking an action
      if (state.openMenuId) {
        state.openMenuId = null;
        renderProfilesList();
      }

      const cardPortInput = $("profilesContainer").querySelector(`input[data-port-input="${CSS.escape(id)}"]`);
      const enteredPort = cardPortInput ? Number(cardPortInput.value) : (state.bridge?.sessions?.[id]?.bridgePort || prof.localPort);

      if (action === "activate") {
        await activateBridge({
          profileId: id,
          bridgePort: (enteredPort >= 1024 && enteredPort <= 65535) ? enteredPort : undefined
        });
      } else if (action === "deactivate") {
        await deactivateBridge(id);
      } else if (action === "launch") {
        try {
          const next = await apiJson("/bridge/launch-browser", {
            method: "POST",
            body: JSON.stringify({ profileId: id, bridgePort: enteredPort || undefined })
          });
          renderBridgeState(next);
          showToast(`Đã mở/hiện cửa sổ trình duyệt cổng :${enteredPort}`, "ok");
        } catch (err) {
          showToast("Lỗi mở trình duyệt: " + err.message, "err");
        }
      } else if (action === "copy-bridge") {
        copyText(`127.0.0.1:${enteredPort}`, "Đã copy Local Bridge");
      } else if (action === "refresh-geo") {
        showToast("Đang quét lại GeoIP qua proxy...", "info");
        try {
          const next = await apiJson("/bridge/refresh-geo", {
            method: "POST",
            body: JSON.stringify({ profileId: id })
          });
          renderBridgeState(next);
          showToast(`Đã cập nhật GeoIP: ${next.geo?.ip || ""}`, "ok");
        } catch (err) {
          showToast("Lỗi quét GeoIP: " + err.message, "err");
        }
      } else if (action === "manual-geo") {
        openGeoModal(id);
      } else if (action === "reset-cache") {
        const ok = await showConfirm(
          `Xóa Cache riêng của Port :${enteredPort}?`,
          `Trình duyệt cổng :${enteredPort} sẽ đóng lại và xóa toàn bộ cookie/cache trong out/browser-profiles/port-${enteredPort}. Các port khác không bị ảnh hưởng.`,
          "Xóa Cache",
          true
        );
        if (!ok) return;
        try {
          const next = await apiJson("/bridge/reset-profile", {
            method: "POST",
            body: JSON.stringify({ profileId: id, bridgePort: enteredPort || undefined })
          });
          renderBridgeState(next);
          showToast(`Đã xóa sạch cache riêng của port :${enteredPort}!`, "ok");
        } catch (err) {
          showToast("Lỗi xóa cache: " + err.message, "err");
        }
      } else if (action === "edit") {
        openProfileModal(prof);
      } else if (action === "delete") {
        const ok = await showConfirm(
          `Xóa Profile "${prof.name}"?`,
          `Profile (${prof.host}:${prof.port}) sẽ bị xóa khỏi danh sách. Nếu đang chạy, phiên proxy này sẽ tự tắt.`,
          "Xóa Profile",
          true
        );
        if (!ok) return;
        try {
          const res = await apiJson("/bridge/profiles/" + encodeURIComponent(id), { method: "DELETE" });
          if (res.state) renderBridgeState(res.state);
          showToast(`Đã xóa profile "${prof.name}"`, "ok");
        } catch (err) {
          showToast("Lỗi xóa profile: " + err.message, "err");
        }
      } else if (action === "test") {
        showToast(`Đang test kết nối tới ${prof.host}:${prof.port}...`, "info");
        try {
          const res = await apiJson("/bridge/test", {
            method: "POST",
            body: JSON.stringify({ profileId: id })
          });
          const g = res.geo;
          showToast(`OK (${res.detectedProtocol}, ${res.latencyMs}ms): ${countryCodeToFlag(g.countryCode)} ${g.ip} — ${g.city}, ${g.countryCode} (${g.timezone})`, "ok");
        } catch (err) {
          showToast("Test thất bại: " + err.message, "err");
        }
      }
    });

    // GeoIP override modal
    $("btnCloseGeoModal").addEventListener("click", () => $("geoModal").classList.add("hidden"));
    $("btnCancelGeoModal").addEventListener("click", () => $("geoModal").classList.add("hidden"));
    $("geoForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      try {
        const next = await apiJson("/bridge/geo-override", {
          method: "PUT",
          body: JSON.stringify({
            profileId: $("geoEditProfileId").value,
            timezone: $("geoEditTz").value.trim(),
            locale: $("geoEditLocale").value.trim(),
            acceptLanguage: $("geoEditAcceptLang").value.trim(),
            latitude: Number($("geoEditLat").value),
            longitude: Number($("geoEditLon").value)
          })
        });
        renderBridgeState(next);
        $("geoModal").classList.add("hidden");
        showToast("Đã áp dụng chỉnh tay Timezone / Language / GPS", "ok");
      } catch (err) {
        $("geoFormError").textContent = err.message;
        $("geoFormError").classList.remove("hidden");
      }
    });

    // Subtabs & Traffic inspector
    document.querySelectorAll(".subtab").forEach((btn) => {
      btn.addEventListener("click", () => {
        const target = btn.dataset.subtab;
        document.querySelectorAll(".subtab").forEach((b) => b.classList.toggle("active", b === btn));
        document.querySelectorAll(".subtab-pane").forEach((p) => p.classList.toggle("active", p.id === "subtab-" + target));
      });
    });
    $("filterSearch").addEventListener("input", (e) => { state.filters.search = e.target.value.trim(); renderTrafficTable(); });
    $("filterMethod").addEventListener("change", (e) => { state.filters.method = e.target.value; renderTrafficTable(); });
    $("filterStatus").addEventListener("change", (e) => { state.filters.status = e.target.value; renderTrafficTable(); });
    $("filterRoute").addEventListener("change", (e) => { state.filters.routeId = e.target.value; renderTrafficTable(); });

    $("btnPauseLogs").addEventListener("click", () => {
      state.paused = !state.paused;
      if (!state.paused) {
        if (state.pendingLogs.length) {
          state.logs = [...state.pendingLogs, ...state.logs].slice(0, MAX_UI_LOGS);
          state.pendingLogs = [];
          renderTrafficTable();
        }
        $("btnPauseLogs").textContent = "Tạm dừng";
      } else {
        $("btnPauseLogs").textContent = "Tiếp tục";
      }
    });

    $("btnClearLogs").addEventListener("click", async () => {
      try {
        await apiJson("/logs", { method: "DELETE" });
        showToast("Đã xóa toàn bộ traffic logs", "ok");
      } catch (e) {
        showToast("Lỗi xóa log: " + e.message, "err");
      }
    });

    $("trafficBody").addEventListener("click", (e) => {
      const tr = e.target.closest("tr[data-log-id]");
      if (tr) selectLog(Number(tr.dataset.logId));
    });

    $("btnCopyCurl").addEventListener("click", () => {
      const entry = state.logs.find((l) => l.id === state.selectedLogId);
      if (entry) copyText(buildCurl(entry), "Đã copy cURL");
    });
    $("btnCopyResBody").addEventListener("click", () => {
      const entry = state.logs.find((l) => l.id === state.selectedLogId);
      if (entry) copyText(entry.responseBodyPreview || "", "Đã copy Response Body");
    });
    $("btnCopyReqBody").addEventListener("click", () => {
      const entry = state.logs.find((l) => l.id === state.selectedLogId);
      if (entry) copyText(entry.requestBodyPreview || "", "Đã copy Request Body");
    });
    $("btnReplay").addEventListener("click", () => {
      const entry = state.logs.find((l) => l.id === state.selectedLogId);
      if (!entry || entry.method === "CONNECT") return;
      $("testMethod").value = entry.method;
      $("testPath").value = entry.requestPath + (entry.query ? "?" + entry.query : "");
      $("testBody").value = entry.requestBodyPreview && !entry.requestBodyPreview.startsWith("[Binary") ? entry.requestBodyPreview : "";
      switchTab("tester");
      executeQuickTest();
    });

    // Reverse Proxy Routes CRUD
    $("btnAddRoute").addEventListener("click", () => openRouteModal(null));
    $("btnCloseModal").addEventListener("click", () => $("routeModal").classList.add("hidden"));
    $("btnCancelModal").addEventListener("click", () => $("routeModal").classList.add("hidden"));

    $("routesList").addEventListener("click", async (e) => {
      const btn = e.target.closest("[data-action]");
      if (!btn) return;
      const action = btn.dataset.action;
      const id = btn.dataset.id;
      const route = (state.config?.routes || []).find((r) => r.id === id);
      if (!route) return;
      if (action === "edit") openRouteModal(route);
      else if (action === "test") {
        $("testMethod").value = "GET";
        $("testPath").value = route.pathPrefix === "/" ? "/" : route.pathPrefix + "/";
        switchTab("tester");
      } else if (action === "delete") {
        const ok = await showConfirm(`Xóa Reverse Proxy Route "${route.name}"?`, `Route ${route.pathPrefix} → ${route.targetUrl} sẽ bị xóa khỏi config/routes.json.`, "Xóa Route", true);
        if (!ok) return;
        try {
          await apiJson("/routes/" + encodeURIComponent(id), { method: "DELETE" });
          showToast(`Đã xóa route "${route.name}"`, "ok");
        } catch (err) {
          showToast("Lỗi xóa route: " + err.message, "err");
        }
      }
    });

    $("routesList").addEventListener("change", async (e) => {
      const input = e.target.closest('input[data-action="toggle"]');
      if (!input) return;
      try {
        await apiJson(`/routes/${encodeURIComponent(input.dataset.id)}/toggle`, {
          method: "PATCH",
          body: JSON.stringify({ enabled: input.checked })
        });
        showToast(input.checked ? "Đã bật route" : "Đã tắt route", "ok");
      } catch (err) {
        input.checked = !input.checked;
        showToast("Lỗi đổi trạng thái: " + err.message, "err");
      }
    });

    $("routeForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const errEl = $("routeFormError");
      errEl.classList.add("hidden");
      const id = $("routeId").value.trim();
      const payload = {
        name: $("routeName").value.trim(),
        pathPrefix: $("routePrefix").value.trim(),
        targetUrl: $("routeTarget").value.trim(),
        timeoutMs: Number($("routeTimeout").value) || 30000,
        enabled: $("routeEnabled").checked,
        stripPrefix: $("routeStripPrefix").checked,
        enableCors: $("routeCors").checked,
        insecureSsl: $("routeInsecureSsl").checked,
        followRedirects: $("routeFollowRedirects").checked,
        requestHeaders: parseHeaderLines($("routeReqHeaders").value),
        responseHeaders: parseHeaderLines($("routeResHeaders").value)
      };
      try {
        if (id) await apiJson("/routes/" + encodeURIComponent(id), { method: "PUT", body: JSON.stringify(payload) });
        else await apiJson("/routes", { method: "POST", body: JSON.stringify(payload) });
        $("routeModal").classList.add("hidden");
        showToast("Đã lưu route thành công", "ok");
      } catch (err) {
        errEl.textContent = err.message;
        errEl.classList.remove("hidden");
      }
    });

    // Quick Tester
    $("quickRouteChips").addEventListener("click", (e) => {
      const chip = e.target.closest(".quick-chip");
      if (chip) { $("testPath").value = chip.dataset.sample; $("testPath").focus(); }
    });
    $("btnSendTest").addEventListener("click", executeQuickTest);
    $("testPath").addEventListener("keydown", (e) => { if (e.key === "Enter") executeQuickTest(); });
    $("btnFormatTestBody").addEventListener("click", () => {
      const raw = $("testBody").value.trim();
      if (!raw) return;
      try { $("testBody").value = JSON.stringify(JSON.parse(raw), null, 2); }
      catch (e) { showToast("JSON không hợp lệ: " + e.message, "err"); }
    });

    // Settings & JSON
    $("settingsForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      try {
        await apiJson("/settings", {
          method: "PUT",
          body: JSON.stringify({
            defaultTimeoutMs: Number($("setTimeoutMs").value),
            maxLogEntries: Number($("setMaxLogs").value),
            maxBodyPreviewBytes: Number($("setMaxPreview").value)
          })
        });
        showToast("Đã lưu cài đặt thành công", "ok");
      } catch (err) {
        showToast("Lỗi lưu cài đặt: " + err.message, "err");
      }
    });
    $("btnCopyJson").addEventListener("click", () => copyText($("routesJsonEditor").value, "Đã copy JSON"));
    $("btnExportJson").addEventListener("click", () => {
      const blob = new Blob([$("routesJsonEditor").value], { type: "application/json" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url; a.download = "routes-export.json"; a.click();
      URL.revokeObjectURL(url);
    });
    $("btnImportJson").addEventListener("click", async () => {
      try {
        const parsed = JSON.parse($("routesJsonEditor").value);
        await apiJson("/routes/import", { method: "PUT", body: JSON.stringify(Array.isArray(parsed) ? { routes: parsed } : parsed) });
        showToast("Đã import danh sách routes thành công", "ok");
      } catch (err) {
        showToast("Lỗi import JSON: " + err.message, "err");
      }
    });
  }

  async function init() {
    applyTheme(localStorage.getItem("proxy_local_theme") || "dark");
    $("proxyOriginText").textContent = window.location.origin;
    bindEvents();
    try {
      const [statusData, logsData] = await Promise.all([
        apiJson("/status"),
        apiJson("/logs?limit=300")
      ]);
      state.status = statusData;
      if (statusData.bridge) renderBridgeState(statusData.bridge);
      applyConfig(statusData.config);
      state.logs = logsData.logs || [];
      updateStats(logsData.stats || statusData.stats);
      renderTrafficTable();
    } catch (err) {
      showToast("Không thể tải trạng thái server: " + err.message, "err");
    }
    connectSse();
  }

  init();
})();

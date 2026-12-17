(() => {
  const API = "/__proxy/api";
  const MAX_UI_LOGS = 500;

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
    filters: {
      search: "",
      method: "",
      status: "",
      routeId: ""
    }
  };

  const $ = (id) => document.getElementById(id);

  function showToast(message, type = "info") {
    const el = document.createElement("div");
    el.className = "toast" + (type === "ok" ? " toast-ok" : type === "err" ? " toast-err" : "");
    el.textContent = message;
    $("toastContainer").appendChild(el);
    setTimeout(() => el.remove(), 3800);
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
      try {
        return JSON.stringify(JSON.parse(trimmed), null, 2);
      } catch (_) {
        return text;
      }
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
    if (!res.ok) {
      throw new Error(data.error || `HTTP ${res.status}`);
    }
    return data;
  }

  // =========================================================================
  // MULTI-PORT PROXY PROFILES & INLINE ACTIVE CARDS (IMAGE 2 INSIDE CARD!)
  // =========================================================================
  function renderBridgeState(b) {
    if (!b) return;
    state.bridge = b;

    const activeCount = Number(b.activeCount || 0);
    const topBadge = $("topProxyBadge");
    const topBadgeText = $("topProxyBadgeText");
    const tabBadge = $("badgeProxyState");
    const stopAllBtn = $("btnStopAllProxies");

    if (activeCount > 0) {
      topBadge.className = "sse-badge sse-connected";
      topBadgeText.textContent = `Proxy: BẬT (${activeCount} cổng)`;
      tabBadge.textContent = `${activeCount} ON`;
      stopAllBtn.classList.remove("hidden");
      stopAllBtn.textContent = `Tắt tất cả (${activeCount})`;
    } else {
      topBadge.className = "sse-badge sse-off";
      topBadgeText.textContent = "Proxy: TẮT";
      tabBadge.textContent = "0 ON";
      stopAllBtn.classList.add("hidden");
    }

    if (document.activeElement !== $("quickLocalPort") && !$("quickLocalPort").value) {
      $("quickLocalPort").placeholder = `Port: ${b.suggestedNextPort || 9090}`;
    }

    // Global settings controls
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

    const sessions = b.sessions || {};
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

    renderProfilesGrid(b.profiles || [], sessions, s, b.systemProxy);
  }

  function renderProfilesGrid(profiles, sessions, settings, systemProxy) {
    const grid = $("profilesGrid");
    if (!profiles.length) {
      grid.innerHTML = `<div class="card panel-pad muted">Chưa có proxy profile nào. Bấm <strong>+ Thêm Proxy Profile</strong> hoặc dán chuỗi vào ô kết nối nhanh bên dưới.</div>`;
      return;
    }

    // Preserve currently focused port input value so SSE updates never interrupt typing
    const activeEl = document.activeElement;
    const focusedPortProfileId = activeEl && activeEl.dataset ? activeEl.dataset.portInput : null;
    if (focusedPortProfileId) {
      state.portDrafts[focusedPortProfileId] = activeEl.value;
    }

    // Put active/connecting cards first so expanded active cards sit cleanly at the top
    const sorted = [...profiles].sort((a, b) => {
      const sa = sessions[a.id];
      const sb = sessions[b.id];
      const scoreA = sa?.enabled ? 2 : (sa?.connecting ? 1 : 0);
      const scoreB = sb?.enabled ? 2 : (sb?.connecting ? 1 : 0);
      return scoreB - scoreA;
    });

    grid.innerHTML = sorted
      .map((p) => {
        const sess = sessions[p.id] || null;
        const isOn = Boolean(sess && sess.enabled);
        const isBusy = Boolean(sess && sess.connecting);
        const displayPort = state.portDrafts[p.id] ?? (sess?.bridgePort || p.localPort || 9088);
        const maskedPass = p.password ? "•".repeat(Math.min(10, p.password.length)) : "(none)";

        if (isOn && sess) {
          const geo = sess.geo || {};
          const mb = sess.managedBrowser || {};
          const metrics = sess.metrics || {};
          const activePort = sess.bridgePort || p.localPort;
          const totalBytes = (metrics.bytesIn || 0) + (metrics.bytesOut || 0);
          const browserText = mb.cdpConnected
            ? `Trình duyệt Proxy: ${mb.browserName || "Browser"} (Port :${activePort} · ${mb.attachedTabs || 0} tab)`
            : `Trình duyệt Proxy (Port :${activePort}): Chưa mở`;
          const scopeText = systemProxy?.active
            ? `Phạm vi: Toàn máy (System Proxy ${systemProxy.server})`
            : `Phạm vi: Chỉ đổi IP trên trình duyệt Proxy :${activePort} (Mạng máy giữ nguyên)`;
          const protectText = mb.cdpConnected
            ? "Bảo vệ: ĐANG BẬT (WebRTC 2 lớp · Timezone · Lang · GPS)"
            : "Bảo vệ: Bridge đang chạy — bấm 'Mở Trình Duyệt Chống Rò Rỉ'";

          return `
            <div class="card route-card profile-card-active">
              <div class="active-session-head">
                <div>
                  <div class="active-session-title">
                    ĐANG BẢO VỆ — ${escapeHtml(geo.ip || p.host)} (${escapeHtml(sess.detectedProtocol || "HTTP")})
                    <span class="chip chip-on" style="margin-left:8px;">${escapeHtml(p.name)}</span>
                  </div>
                  <div class="active-session-sub mono">
                    Đang điền auth ngầm qua 127.0.0.1:${escapeHtml(activePort)} &rarr; ${escapeHtml(p.host)}:${escapeHtml(p.port)} · Hồ sơ riêng: out/browser-profiles/port-${escapeHtml(activePort)}
                  </div>
                </div>
                <div class="power-actions">
                  <a href="/__proxy/check?profileId=${encodeURIComponent(p.id)}" target="_blank" class="btn btn-sm btn-primary">Kiểm tra rò rỉ ngay ↗</a>
                  <button class="btn btn-sm btn-secondary" data-prof-action="launch" data-id="${escapeHtml(p.id)}">Mở Trình Duyệt Chống Rò Rỉ</button>
                  <button class="btn btn-sm btn-secondary" data-prof-action="refresh-geo" data-id="${escapeHtml(p.id)}">Quét lại GeoIP</button>
                  <button class="btn btn-sm btn-secondary" data-prof-action="manual-geo" data-id="${escapeHtml(p.id)}">Chỉnh tay GeoIP</button>
                  <button class="btn btn-sm btn-danger-outline" data-prof-action="reset-cache" data-id="${escapeHtml(p.id)}">Xóa Cache Profile</button>
                  <button class="btn btn-sm btn-danger-outline" data-prof-action="deactivate" data-id="${escapeHtml(p.id)}">Tắt Proxy</button>
                </div>
              </div>

              <div class="power-badges">
                <span class="chip ${mb.cdpConnected ? "chip-on" : "chip-warn"}">${escapeHtml(browserText)}</span>
                <span class="chip chip-on">${escapeHtml(scopeText)}</span>
                <span class="chip ${mb.cdpConnected ? "chip-on" : "chip-warn"}">${escapeHtml(protectText)}</span>
                <span class="chip mono">Bridge 127.0.0.1:${escapeHtml(activePort)} · ${metrics.totalTunnels || 0} tunnels · ${formatBytes(totalBytes)}</span>
                <span class="chip ${settings.killSwitch ? "chip-on" : ""}">Kill-Switch: ${settings.killSwitch ? `Fail-Closed (${metrics.blockedByKillSwitch || 0} blocked)` : "OFF"}</span>
                <span class="chip mono">CDP :${escapeHtml(sess.cdpPort)}</span>
              </div>

              <div class="active-geo-strip mono">
                <div class="id-item">
                  <span class="id-label">Vị trí / ISP</span>
                  <strong>${escapeHtml([geo.city, geo.region, geo.countryCode].filter(Boolean).join(", ") || "—")} ${geo.isp ? `· ${escapeHtml(geo.isp)}` : ""}</strong>
                </div>
                <div class="id-item highlight">
                  <span class="id-label">Timezone</span>
                  <strong>${escapeHtml(geo.timezone || "—")} (${formatUtcOffset(geo.utcOffsetSeconds)})</strong>
                </div>
                <div class="id-item highlight">
                  <span class="id-label">Language / Accept-Language</span>
                  <strong>${escapeHtml(geo.locale || "—")} · ${escapeHtml(geo.acceptLanguage || "—")}</strong>
                </div>
                <div class="id-item highlight">
                  <span class="id-label">GPS (±${Number(geo.accuracyMeters || 35).toFixed(0)}m)</span>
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
                <div class="route-name">${escapeHtml(p.name)}</div>
                <div class="muted mono" style="font-size:11.5px;">ID: ${escapeHtml(p.id)}</div>
              </div>
              <span class="chip ${isBusy ? "chip-warn" : ""}">${isBusy ? "ĐANG KẾT NỐI..." : escapeHtml(p.protocol)}</span>
            </div>

            <div class="route-mapping mono">
              <span class="route-prefix">${escapeHtml(p.protocol)}</span>
              <span class="route-arrow">&rarr;</span>
              <span class="route-target">${escapeHtml(p.host)}:${escapeHtml(p.port)}</span>
            </div>

            <div class="card-port-bar">
              <label>Port Browser riêng:</label>
              <input type="number" class="input mono port-input" min="1024" max="65535" value="${escapeHtml(displayPort)}" data-port-input="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""} title="Mỗi port mở 1 cửa sổ trình duyệt và thư mục dữ liệu riêng biệt">
              <span class="muted mono" style="font-size:11.5px;">User: ${escapeHtml(p.username || "(none)")} · Pass: ${escapeHtml(maskedPass)}</span>
            </div>

            <div class="route-actions">
              <button class="btn btn-sm btn-secondary" data-prof-action="test" data-id="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""}>Test GeoIP</button>
              <button class="btn btn-sm btn-secondary" data-prof-action="edit" data-id="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""}>Sửa</button>
              <button class="btn btn-sm btn-secondary" data-prof-action="reset-cache" data-id="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""} title="Xóa cookie/cache riêng của port này">Xóa Cache</button>
              <button class="btn btn-sm btn-danger-outline" data-prof-action="delete" data-id="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""}>Xóa</button>
              <button class="btn btn-sm btn-primary" data-prof-action="activate" data-id="${escapeHtml(p.id)}" ${isBusy ? "disabled" : ""}>${isBusy ? "Đang bật..." : "Bật 1-Click"}</button>
            </div>
          </div>
        `;
      })
      .join("");

    if (focusedPortProfileId) {
      const restored = grid.querySelector(`input[data-port-input="${CSS.escape(focusedPortProfileId)}"]`);
      if (restored) {
        restored.focus();
      }
    }
  }

  // =========================================================================
  // EXISTING STATS, ROUTES, TRAFFIC, TESTER, SETTINGS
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
      .map((r) => {
        const reqHeaderCount = Object.keys(r.requestHeaders || {}).length;
        const resHeaderCount = Object.keys(r.responseHeaders || {}).length;
        return `
          <div class="card route-card ${r.enabled ? "" : "disabled"}">
            <div class="route-card-top">
              <div>
                <div class="route-name">${escapeHtml(r.name)}</div>
                <div class="muted mono" style="font-size:11.5px;">ID: ${escapeHtml(r.id)}</div>
              </div>
              <label class="switch" title="${r.enabled ? "Đang bật" : "Đang tắt"}">
                <input type="checkbox" ${r.enabled ? "checked" : ""} data-action="toggle" data-id="${escapeHtml(r.id)}">
                <span class="slider"></span>
              </label>
            </div>
            <div class="route-mapping mono">
              <span class="route-prefix">${escapeHtml(r.pathPrefix)}</span>
              <span class="route-arrow">&rarr;</span>
              <span class="route-target">${escapeHtml(r.targetUrl)}</span>
            </div>
            <div class="route-chips">
              <span class="chip ${r.stripPrefix ? "chip-on" : ""}">Strip Prefix: ${r.stripPrefix ? "ON" : "OFF"}</span>
              <span class="chip ${r.enableCors ? "chip-on" : ""}">CORS: ${r.enableCors ? "AUTO" : "OFF"}</span>
              ${r.insecureSsl ? `<span class="chip chip-warn">Self-Signed SSL</span>` : ""}
              ${r.followRedirects ? `<span class="chip chip-on">Follow 3xx</span>` : ""}
              <span class="chip">Timeout: ${r.timeoutMs}ms</span>
              ${reqHeaderCount ? `<span class="chip">+${reqHeaderCount} Req Header</span>` : ""}
              ${resHeaderCount ? `<span class="chip">+${resHeaderCount} Res Header</span>` : ""}
            </div>
            <div class="route-actions">
              <button class="btn btn-sm btn-secondary" data-action="test" data-id="${escapeHtml(r.id)}">Thử gọi</button>
              <button class="btn btn-sm btn-secondary" data-action="edit" data-id="${escapeHtml(r.id)}">Sửa</button>
              <button class="btn btn-sm btn-danger-outline" data-action="delete" data-id="${escapeHtml(r.id)}">Xóa</button>
            </div>
          </div>
        `;
      })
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
    const box = $("quickRouteChips");
    box.innerHTML = routes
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
          ? 'Chưa có request nào đi qua Proxy. Hãy bật One-Click Proxy hoặc thử gọi Reverse Proxy để xem log realtime!'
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
            <td class="mono" style="text-align:right;">${entry.durationMs} ms</td>
            <td class="mono muted" style="text-align:right;">${formatBytes(entry.responseBytes)}</td>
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
    if (entry.error) {
      errBox.textContent = entry.error;
      errBox.classList.remove("hidden");
    } else {
      errBox.classList.add("hidden");
    }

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

  // Modals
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

  // SSE Connection
  function connectSse() {
    if (state.eventSource) state.eventSource.close();
    const badge = $("sseStatus");
    const label = $("sseStatusText");

    const es = new EventSource(API + "/events");
    state.eventSource = es;

    es.addEventListener("connected", (ev) => {
      badge.className = "sse-badge sse-connected";
      label.textContent = "Realtime";
      try {
        const data = JSON.parse(ev.data);
        if (data.stats) updateStats(data.stats);
      } catch (_) {}
    });

    es.addEventListener("proxy_state", (ev) => {
      try {
        renderBridgeState(JSON.parse(ev.data));
      } catch (_) {}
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
      badge.className = "sse-badge sse-connecting";
      label.textContent = "Đang kết nối lại...";
    };
  }

  function switchTab(name) {
    document.querySelectorAll(".tab").forEach((btn) => {
      const active = btn.dataset.tab === name;
      btn.classList.toggle("active", active);
      btn.setAttribute("aria-selected", String(active));
    });
    document.querySelectorAll(".tab-panel").forEach((panel) => {
      panel.classList.toggle("active", panel.id === "tab-" + name);
    });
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
      $("testResultMeta").innerHTML = `
        <span class="status-badge ${statusClass(res.status)}">${res.status}</span>
        <span class="mono muted">${elapsed} ms · ${formatBytes(new Blob([text]).size)}</span>
      `;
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

  // Bridge actions (per profileId + localPort!)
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

  function bindEvents() {
    document.querySelectorAll(".tab").forEach((btn) => {
      btn.addEventListener("click", () => switchTab(btn.dataset.tab));
    });

    document.querySelectorAll(".subtab").forEach((btn) => {
      btn.addEventListener("click", () => {
        const target = btn.dataset.subtab;
        document.querySelectorAll(".subtab").forEach((b) => b.classList.toggle("active", b === btn));
        document.querySelectorAll(".subtab-pane").forEach((p) => p.classList.toggle("active", p.id === "subtab-" + target));
      });
    });

    $("btnCopyOrigin").addEventListener("click", () => {
      navigator.clipboard.writeText(window.location.origin);
      showToast("Đã copy địa chỉ Dashboard: " + window.location.origin, "ok");
    });

    $("btnStopAllProxies").addEventListener("click", () => deactivateBridge(""));

    // Quick-paste 1-click connect & test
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
        box.innerHTML = `<strong style="color:#22c55e;">OK (${res.detectedProtocol}, ${res.latencyMs}ms)</strong> · IP: <strong>${escapeHtml(g.ip)}</strong> · ${escapeHtml(g.city)}, ${escapeHtml(g.country)} (${escapeHtml(g.countryCode)}) · TZ: ${escapeHtml(g.timezone)} · Lang: ${escapeHtml(g.locale)} · GPS: ${Number(g.latitude).toFixed(4)}, ${Number(g.longitude).toFixed(4)}`;
      } catch (err) {
        box.innerHTML = `<strong style="color:#ef4444;">LỖI:</strong> ${escapeHtml(err.message)}`;
      }
    });

    // Global anti-leak settings
    ["selWebrtcMode", "optSyncSysProxy", "optAutoLaunchBrowser", "optKillSwitch", "optSpoofTz", "optSpoofLang", "optSpoofGps", "optAutoReload"].forEach((id) => {
      $(id).addEventListener("change", saveBridgeSettings);
    });
    $("btnSaveBypass").addEventListener("click", saveBridgeSettings);

    // Profiles CRUD & Per-Card Inline Actions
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

    $("profilesGrid").addEventListener("input", (e) => {
      const inp = e.target.closest("input[data-port-input]");
      if (inp) {
        state.portDrafts[inp.dataset.portInput] = inp.value;
      }
    });

    $("profilesGrid").addEventListener("click", async (e) => {
      const btn = e.target.closest("[data-prof-action]");
      if (!btn) return;
      const action = btn.dataset.profAction;
      const id = btn.dataset.id;
      const prof = (state.bridge?.profiles || []).find((p) => p.id === id);
      if (!prof) return;

      const cardPortInput = $("profilesGrid").querySelector(`input[data-port-input="${CSS.escape(id)}"]`);
      const enteredPort = cardPortInput ? Number(cardPortInput.value) : (state.bridge?.sessions?.[id]?.bridgePort || prof.localPort);

      if (action === "activate") {
        await activateBridge({
          profileId: id,
          bridgePort: (enteredPort >= 1024 && enteredPort <= 65535) ? enteredPort : undefined
        });
      } else if (action === "deactivate") {
        await deactivateBridge(id);
      } else if (action === "launch") {
        btn.disabled = true;
        try {
          const next = await apiJson("/bridge/launch-browser", {
            method: "POST",
            body: JSON.stringify({ profileId: id, bridgePort: enteredPort || undefined })
          });
          renderBridgeState(next);
          showToast(`Đã mở/hiện cửa sổ trình duyệt cổng :${enteredPort}`, "ok");
        } catch (err) {
          showToast("Lỗi mở trình duyệt: " + err.message, "err");
        } finally {
          btn.disabled = false;
        }
      } else if (action === "refresh-geo") {
        btn.disabled = true;
        const orig = btn.textContent;
        btn.textContent = "Đang quét...";
        try {
          const next = await apiJson("/bridge/refresh-geo", {
            method: "POST",
            body: JSON.stringify({ profileId: id })
          });
          renderBridgeState(next);
          showToast("Đã cập nhật lại GeoIP cho port này!", "ok");
        } catch (err) {
          showToast("Lỗi quét GeoIP: " + err.message, "err");
        } finally {
          btn.disabled = false;
          btn.textContent = orig;
        }
      } else if (action === "manual-geo") {
        openGeoModal(id);
      } else if (action === "reset-cache") {
        if (!confirm(`Đóng trình duyệt cổng :${enteredPort} và xóa sạch cookie/cache riêng tại out/browser-profiles/port-${enteredPort}?`)) return;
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
        if (!confirm(`Xóa profile "${prof.name}"?`)) return;
        try {
          const res = await apiJson("/bridge/profiles/" + encodeURIComponent(id), { method: "DELETE" });
          if (res.state) renderBridgeState(res.state);
          showToast("Đã xóa profile", "ok");
        } catch (err) {
          showToast("Lỗi xóa profile: " + err.message, "err");
        }
      } else if (action === "test") {
        btn.disabled = true;
        btn.textContent = "Đang test...";
        try {
          const res = await apiJson("/bridge/test", {
            method: "POST",
            body: JSON.stringify({ profileId: id })
          });
          const g = res.geo;
          showToast(`OK (${res.detectedProtocol}, ${res.latencyMs}ms): ${g.ip} — ${g.city}, ${g.countryCode} (${g.timezone})`, "ok");
        } catch (err) {
          showToast("Test thất bại: " + err.message, "err");
        } finally {
          btn.disabled = false;
          btn.textContent = "Test GeoIP";
        }
      }
    });

    // Manual GeoIP override modal (per profileId)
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

    // Traffic filters & inspector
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
      if (entry) { navigator.clipboard.writeText(buildCurl(entry)); showToast("Đã copy lệnh cURL", "ok"); }
    });
    $("btnCopyResBody").addEventListener("click", () => {
      const entry = state.logs.find((l) => l.id === state.selectedLogId);
      if (entry) { navigator.clipboard.writeText(entry.responseBodyPreview || ""); showToast("Đã copy Response Body", "ok"); }
    });
    $("btnCopyReqBody").addEventListener("click", () => {
      const entry = state.logs.find((l) => l.id === state.selectedLogId);
      if (entry) { navigator.clipboard.writeText(entry.requestBodyPreview || ""); showToast("Đã copy Request Body", "ok"); }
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
        if (!confirm(`Xóa route "${route.name}"?`)) return;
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

    // Settings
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
    $("btnCopyJson").addEventListener("click", () => { navigator.clipboard.writeText($("routesJsonEditor").value); showToast("Đã copy JSON", "ok"); });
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

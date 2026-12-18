(() => {
  let activeCfg = globalThis.__PROXY_LOCAL_CONFIG__ || { enabled: false };
  const loc = globalThis.location;
  const isLocalProxyCheck = Boolean(
    loc && (loc.hostname === "localhost" || loc.hostname === "127.0.0.1") && String(loc.pathname || "").startsWith("/__proxy/")
  );
  if (isLocalProxyCheck) {
    if (globalThis.__PROXY_LOCAL_SPOOF_INSTALLED__) return;
    Object.defineProperty(globalThis, "__PROXY_LOCAL_SPOOF_INSTALLED__", { value: true, configurable: true, enumerable: false });
  }
  if (!activeCfg.webrtcMode || activeCfg.webrtcMode === "native_engine") {
    return;
  }

  // Save native references BEFORE patching anything
  const OrigDate = Date;
  const OrigDateProto = Date.prototype;
  const OrigGetTimezoneOffset = OrigDateProto.getTimezoneOffset;
  const OrigToString = OrigDateProto.toString;
  const OrigToDateString = OrigDateProto.toDateString;
  const OrigToTimeString = OrigDateProto.toTimeString;
  const OrigToLocaleString = OrigDateProto.toLocaleString;
  const OrigToLocaleDateString = OrigDateProto.toLocaleDateString;
  const OrigToLocaleTimeString = OrigDateProto.toLocaleTimeString;
  const OrigGetFullYear = OrigDateProto.getFullYear;
  const OrigGetMonth = OrigDateProto.getMonth;
  const OrigGetDate = OrigDateProto.getDate;
  const OrigGetDay = OrigDateProto.getDay;
  const OrigGetHours = OrigDateProto.getHours;
  const OrigGetMinutes = OrigDateProto.getMinutes;
  const OrigGetSeconds = OrigDateProto.getSeconds;
  const OrigIntlDateTimeFormat = Intl.DateTimeFormat;
  const OrigResolvedOptions = Intl.DateTimeFormat.prototype.resolvedOptions;
  const OrigRTCPeerConnection = globalThis.RTCPeerConnection;
  const OrigWebkitRTCPeerConnection = globalThis.webkitRTCPeerConnection;
  const OrigMozRTCPeerConnection = globalThis.mozRTCPeerConnection;
  const OrigRTCDataChannel = globalThis.RTCDataChannel;
  const OrigEnumerateDevices = navigator.mediaDevices && navigator.mediaDevices.enumerateDevices
    ? navigator.mediaDevices.enumerateDevices.bind(navigator.mediaDevices)
    : null;
  const OrigLangDesc = Object.getOwnPropertyDescriptor(Navigator.prototype, "language");
  const OrigLangsDesc = Object.getOwnPropertyDescriptor(Navigator.prototype, "languages");
  const OrigGeo = navigator.geolocation;
  const OrigGetCurrentPos = OrigGeo ? OrigGeo.getCurrentPosition.bind(OrigGeo) : null;
  const OrigWatchPos = OrigGeo ? OrigGeo.watchPosition.bind(OrigGeo) : null;
  const OrigClearWatch = OrigGeo ? OrigGeo.clearWatch.bind(OrigGeo) : null;
  const OrigPermQuery = navigator.permissions && navigator.permissions.query
    ? navigator.permissions.query.bind(navigator.permissions)
    : null;

  function markNative(fn, name) {
    try {
      Object.defineProperty(fn, "name", { value: name, configurable: true });
      Object.defineProperty(fn, "toString", {
        value: () => `function ${name}() { [native code] }`,
        configurable: true
      });
    } catch (_) {}
    return fn;
  }

  // =========================================================================
  // 1. WEBRTC LAYER 2 PROTECTION (Hard Block OR Relay-Only ICE Filter)
  // =========================================================================
  function stripNonRelaySdp(sdp) {
    if (typeof sdp !== "string") return sdp;
    return sdp
      .split(/\r?\n/)
      .filter((line) => {
        if (!line.startsWith("a=candidate:")) return true;
        return /\btyp relay\b/i.test(line);
      })
      .join("\r\n");
  }

  function buildRelayFilterPeerConnection(BasePC) {
    if (!BasePC) return undefined;
    const Wrapped = function RTCPeerConnection(configuration, constraints) {
      const safeConfig = configuration ? { ...configuration, iceTransportPolicy: "relay" } : { iceTransportPolicy: "relay" };
      const pc = new BasePC(safeConfig, constraints);

      const origAddEventListener = pc.addEventListener.bind(pc);
      pc.addEventListener = function (type, listener, options) {
        if (type === "icecandidate" && typeof listener === "function") {
          return origAddEventListener(type, (ev) => {
            if (ev && ev.candidate && ev.candidate.candidate && !/\btyp relay\b/i.test(ev.candidate.candidate)) {
              return;
            }
            listener.call(this, ev);
          }, options);
        }
        return origAddEventListener(type, listener, options);
      };

      let userOnIce = null;
      Object.defineProperty(pc, "onicecandidate", {
        configurable: true,
        get() { return userOnIce; },
        set(fn) {
          userOnIce = fn;
          origAddEventListener("icecandidate", (ev) => {
            if (!userOnIce) return;
            if (ev && ev.candidate && ev.candidate.candidate && !/\btyp relay\b/i.test(ev.candidate.candidate)) {
              return;
            }
            userOnIce.call(pc, ev);
          });
        }
      });

      const origCreateOffer = pc.createOffer.bind(pc);
      pc.createOffer = async function (...args) {
        const offer = await origCreateOffer(...args);
        if (offer && offer.sdp) {
          return new RTCSessionDescription({ type: offer.type, sdp: stripNonRelaySdp(offer.sdp) });
        }
        return offer;
      };

      const origCreateAnswer = pc.createAnswer.bind(pc);
      pc.createAnswer = async function (...args) {
        const answer = await origCreateAnswer(...args);
        if (answer && answer.sdp) {
          return new RTCSessionDescription({ type: answer.type, sdp: stripNonRelaySdp(answer.sdp) });
        }
        return answer;
      };

      for (const prop of ["localDescription", "currentLocalDescription", "pendingLocalDescription"]) {
        const desc = Object.getOwnPropertyDescriptor(BasePC.prototype, prop);
        if (desc && desc.get) {
          Object.defineProperty(pc, prop, {
            configurable: true,
            get() {
              const val = desc.get.call(pc);
              if (val && val.sdp) {
                return { type: val.type, sdp: stripNonRelaySdp(val.sdp), toJSON: () => ({ type: val.type, sdp: stripNonRelaySdp(val.sdp) }) };
              }
              return val;
            }
          });
        }
      }
      return pc;
    };
    Wrapped.prototype = BasePC.prototype;
    return markNative(Wrapped, "RTCPeerConnection");
  }

  function applyWebRtcLayer2() {
    const enabled = Boolean(activeCfg && activeCfg.enabled);
    const mode = activeCfg && activeCfg.webrtcMode === "relay_filter" ? "relay_filter" : "hard_block";

    const defineGlobal = (name, val) => {
      try {
        Object.defineProperty(globalThis, name, {
          value: val,
          configurable: true,
          writable: true
        });
      } catch (_) {}
    };

    if (!enabled) {
      defineGlobal("RTCPeerConnection", OrigRTCPeerConnection);
      defineGlobal("webkitRTCPeerConnection", OrigWebkitRTCPeerConnection);
      defineGlobal("mozRTCPeerConnection", OrigMozRTCPeerConnection);
      defineGlobal("RTCDataChannel", OrigRTCDataChannel);
      if (navigator.mediaDevices && OrigEnumerateDevices) {
        try {
          Object.defineProperty(navigator.mediaDevices, "enumerateDevices", {
            value: OrigEnumerateDevices,
            configurable: true,
            writable: true
          });
        } catch (_) {}
      }
      return;
    }

    if (mode === "hard_block") {
      defineGlobal("RTCPeerConnection", undefined);
      defineGlobal("webkitRTCPeerConnection", undefined);
      defineGlobal("mozRTCPeerConnection", undefined);
      defineGlobal("RTCDataChannel", undefined);
      if (navigator.mediaDevices && OrigEnumerateDevices) {
        try {
          Object.defineProperty(navigator.mediaDevices, "enumerateDevices", {
            value: markNative(() => Promise.resolve([]), "enumerateDevices"),
            configurable: true,
            writable: true
          });
        } catch (_) {}
      }
    } else {
      defineGlobal("RTCPeerConnection", buildRelayFilterPeerConnection(OrigRTCPeerConnection));
      if (OrigWebkitRTCPeerConnection) {
        defineGlobal("webkitRTCPeerConnection", buildRelayFilterPeerConnection(OrigWebkitRTCPeerConnection));
      }
      if (OrigMozRTCPeerConnection) {
        defineGlobal("mozRTCPeerConnection", buildRelayFilterPeerConnection(OrigMozRTCPeerConnection));
      }
    }
  }

  // =========================================================================
  // 2. TIMEZONE SPOOFING (IANA + exact DST using saved OrigIntlDateTimeFormat)
  // =========================================================================
  const WEEKDAYS = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];
  const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

  function isTimezoneSpoofActive() {
    return Boolean(activeCfg && activeCfg.enabled && activeCfg.spoofTimezone && activeCfg.timezone);
  }

  function isLanguageSpoofActive() {
    return Boolean(activeCfg && activeCfg.enabled && activeCfg.spoofLanguage && activeCfg.locale);
  }

  function getTargetParts(dateObj, tz) {
    const fmt = new OrigIntlDateTimeFormat("en-US", {
      timeZone: tz,
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
      weekday: "short",
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit",
      hour12: false
    });
    const parts = fmt.formatToParts(dateObj);
    const map = {};
    for (const p of parts) {
      map[p.type] = p.value;
    }
    let hour = Number(map.hour);
    if (hour === 24) hour = 0;
    const year = Number(map.year);
    const month = Number(map.month) - 1;
    const day = Number(map.day);
    const minute = Number(map.minute);
    const second = Number(map.second);
    const weekdayIdx = Math.max(0, WEEKDAYS.indexOf(map.weekday));
    return { year, month, day, weekdayIdx, hour, minute, second };
  }

  function getTargetUtcOffsetMinutes(dateObj, tz) {
    // Returns minutes east of UTC (e.g., UTC+7 => +420, UTC-5 => -300)
    const p = getTargetParts(dateObj, tz);
    const asUtcMs = OrigDate.UTC(p.year, p.month, p.day, p.hour, p.minute, p.second);
    const actualSecMs = Math.floor(dateObj.getTime() / 1000) * 1000;
    return Math.round((asUtcMs - actualSecMs) / 60000);
  }

  function getLongTimeZoneName(dateObj, tz, locale) {
    try {
      const fmt = new OrigIntlDateTimeFormat(locale || "en-US", { timeZone: tz, timeZoneName: "long" });
      const part = fmt.formatToParts(dateObj).find((p) => p.type === "timeZoneName");
      return part ? part.value : tz;
    } catch (_) {
      return tz;
    }
  }

  function pad2(n) {
    return String(n).padStart(2, "0");
  }

  function formatGmtOffset(offsetEastMinutes) {
    const sign = offsetEastMinutes >= 0 ? "+" : "-";
    const abs = Math.abs(offsetEastMinutes);
    const hh = pad2(Math.floor(abs / 60));
    const mm = pad2(abs % 60);
    return `GMT${sign}${hh}${mm}`;
  }

  // Patch Intl.DateTimeFormat
  const PatchedDateTimeFormat = function DateTimeFormat(locales, options) {
    let effLocales = locales;
    if (effLocales === undefined && isLanguageSpoofActive()) {
      effLocales = activeCfg.locale;
    }
    let effOptions = options;
    if (isTimezoneSpoofActive()) {
      if (!effOptions || effOptions.timeZone === undefined) {
        effOptions = Object.assign({}, effOptions, { timeZone: activeCfg.timezone });
      }
    }
    return new OrigIntlDateTimeFormat(effLocales, effOptions);
  };
  PatchedDateTimeFormat.prototype = OrigIntlDateTimeFormat.prototype;
  PatchedDateTimeFormat.supportedLocalesOf = OrigIntlDateTimeFormat.supportedLocalesOf.bind(OrigIntlDateTimeFormat);
  markNative(PatchedDateTimeFormat, "DateTimeFormat");
  try {
    Object.defineProperty(Intl, "DateTimeFormat", {
      value: PatchedDateTimeFormat,
      configurable: true,
      writable: true
    });
  } catch (_) {}

  // Patch Date.prototype methods
  OrigDateProto.getTimezoneOffset = markNative(function getTimezoneOffset() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) {
      return OrigGetTimezoneOffset.call(this);
    }
    return -getTargetUtcOffsetMinutes(this, activeCfg.timezone);
  }, "getTimezoneOffset");

  OrigDateProto.getFullYear = markNative(function getFullYear() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) return OrigGetFullYear.call(this);
    return getTargetParts(this, activeCfg.timezone).year;
  }, "getFullYear");

  OrigDateProto.getMonth = markNative(function getMonth() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) return OrigGetMonth.call(this);
    return getTargetParts(this, activeCfg.timezone).month;
  }, "getMonth");

  OrigDateProto.getDate = markNative(function getDate() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) return OrigGetDate.call(this);
    return getTargetParts(this, activeCfg.timezone).day;
  }, "getDate");

  OrigDateProto.getDay = markNative(function getDay() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) return OrigGetDay.call(this);
    return getTargetParts(this, activeCfg.timezone).weekdayIdx;
  }, "getDay");

  OrigDateProto.getHours = markNative(function getHours() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) return OrigGetHours.call(this);
    return getTargetParts(this, activeCfg.timezone).hour;
  }, "getHours");

  OrigDateProto.getMinutes = markNative(function getMinutes() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) return OrigGetMinutes.call(this);
    return getTargetParts(this, activeCfg.timezone).minute;
  }, "getMinutes");

  OrigDateProto.getSeconds = markNative(function getSeconds() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) return OrigGetSeconds.call(this);
    return getTargetParts(this, activeCfg.timezone).second;
  }, "getSeconds");

  OrigDateProto.toDateString = markNative(function toDateString() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) return OrigToDateString.call(this);
    const p = getTargetParts(this, activeCfg.timezone);
    return `${WEEKDAYS[p.weekdayIdx]} ${MONTHS[p.month]} ${pad2(p.day)} ${p.year}`;
  }, "toDateString");

  OrigDateProto.toTimeString = markNative(function toTimeString() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) return OrigToTimeString.call(this);
    const p = getTargetParts(this, activeCfg.timezone);
    const off = getTargetUtcOffsetMinutes(this, activeCfg.timezone);
    const tzName = getLongTimeZoneName(this, activeCfg.timezone, "en-US");
    return `${pad2(p.hour)}:${pad2(p.minute)}:${pad2(p.second)} ${formatGmtOffset(off)} (${tzName})`;
  }, "toTimeString");

  OrigDateProto.toString = markNative(function toString() {
    if (!isTimezoneSpoofActive() || Number.isNaN(this.getTime())) return OrigToString.call(this);
    return `${this.toDateString()} ${this.toTimeString()}`;
  }, "toString");

  OrigDateProto.toLocaleString = markNative(function toLocaleString(locales, options) {
    if (!isTimezoneSpoofActive() && !isLanguageSpoofActive()) {
      return OrigToLocaleString.call(this, locales, options);
    }
    const loc = locales === undefined && isLanguageSpoofActive() ? activeCfg.locale : locales;
    const opt = isTimezoneSpoofActive() && (!options || options.timeZone === undefined)
      ? Object.assign({}, options, { timeZone: activeCfg.timezone })
      : options;
    return OrigToLocaleString.call(this, loc, opt);
  }, "toLocaleString");

  OrigDateProto.toLocaleDateString = markNative(function toLocaleDateString(locales, options) {
    if (!isTimezoneSpoofActive() && !isLanguageSpoofActive()) {
      return OrigToLocaleDateString.call(this, locales, options);
    }
    const loc = locales === undefined && isLanguageSpoofActive() ? activeCfg.locale : locales;
    const opt = isTimezoneSpoofActive() && (!options || options.timeZone === undefined)
      ? Object.assign({}, options, { timeZone: activeCfg.timezone })
      : options;
    return OrigToLocaleDateString.call(this, loc, opt);
  }, "toLocaleDateString");

  OrigDateProto.toLocaleTimeString = markNative(function toLocaleTimeString(locales, options) {
    if (!isTimezoneSpoofActive() && !isLanguageSpoofActive()) {
      return OrigToLocaleTimeString.call(this, locales, options);
    }
    const loc = locales === undefined && isLanguageSpoofActive() ? activeCfg.locale : locales;
    const opt = isTimezoneSpoofActive() && (!options || options.timeZone === undefined)
      ? Object.assign({}, options, { timeZone: activeCfg.timezone })
      : options;
    return OrigToLocaleTimeString.call(this, loc, opt);
  }, "toLocaleTimeString");

  // =========================================================================
  // 3. LANGUAGE SPOOFING (navigator.language & navigator.languages)
  // =========================================================================
  try {
    Object.defineProperty(Navigator.prototype, "language", {
      configurable: true,
      get: markNative(function language() {
        if (isLanguageSpoofActive()) {
          return activeCfg.locale;
        }
        return OrigLangDesc && OrigLangDesc.get ? OrigLangDesc.get.call(this) : "en-US";
      }, "get language")
    });

    Object.defineProperty(Navigator.prototype, "languages", {
      configurable: true,
      get: markNative(function languages() {
        if (isLanguageSpoofActive()) {
          const list = Array.isArray(activeCfg.languages) && activeCfg.languages.length
            ? activeCfg.languages
            : [activeCfg.locale];
          return Object.freeze([...list]);
        }
        return OrigLangsDesc && OrigLangsDesc.get ? OrigLangsDesc.get.call(this) : Object.freeze(["en-US"]);
      }, "get languages")
    });
  } catch (_) {}

  // =========================================================================
  // 4. GPS GEOLOCATION SPOOFING (+ Permissions granted)
  // =========================================================================
  function isGeoSpoofActive() {
    return Boolean(
      activeCfg &&
      activeCfg.enabled &&
      activeCfg.spoofGeolocation &&
      typeof activeCfg.latitude === "number" &&
      typeof activeCfg.longitude === "number" &&
      !(activeCfg.latitude === 0 && activeCfg.longitude === 0)
    );
  }

  function buildMockPosition() {
    const coords = {
      latitude: activeCfg.latitude,
      longitude: activeCfg.longitude,
      accuracy: activeCfg.accuracyMeters || 32,
      altitude: null,
      altitudeAccuracy: null,
      heading: null,
      speed: null,
      toJSON() {
        return {
          latitude: this.latitude,
          longitude: this.longitude,
          accuracy: this.accuracy,
          altitude: null,
          altitudeAccuracy: null,
          heading: null,
          speed: null
        };
      }
    };
    return {
      coords,
      timestamp: OrigDate.now(),
      toJSON() {
        return { coords: coords.toJSON(), timestamp: this.timestamp };
      }
    };
  }

  if (OrigGeo && OrigGetCurrentPos && OrigWatchPos) {
    const fakeTimers = new Map();
    let nextWatchId = 900001;

    try {
      OrigGeo.getCurrentPosition = markNative(function getCurrentPosition(success, error, options) {
        if (!isGeoSpoofActive()) {
          return OrigGetCurrentPos(success, error, options);
        }
        if (typeof success === "function") {
          setTimeout(() => success(buildMockPosition()), 25);
        }
      }, "getCurrentPosition");

      OrigGeo.watchPosition = markNative(function watchPosition(success, error, options) {
        if (!isGeoSpoofActive()) {
          return OrigWatchPos(success, error, options);
        }
        const id = nextWatchId++;
        if (typeof success === "function") {
          const timer = setTimeout(() => success(buildMockPosition()), 25);
          fakeTimers.set(id, timer);
        }
        return id;
      }, "watchPosition");

      OrigGeo.clearWatch = markNative(function clearWatch(id) {
        if (fakeTimers.has(id)) {
          clearTimeout(fakeTimers.get(id));
          fakeTimers.delete(id);
          return;
        }
        if (OrigClearWatch) OrigClearWatch(id);
      }, "clearWatch");
    } catch (_) {}
  }

  if (isLocalProxyCheck && navigator.permissions && OrigPermQuery) {
    try {
      navigator.permissions.query = markNative(function query(descriptor) {
        if (isGeoSpoofActive() && descriptor && descriptor.name === "geolocation") {
          const mockStatus = {
            name: "geolocation",
            state: "granted",
            onchange: null,
            addEventListener() {},
            removeEventListener() {},
            dispatchEvent() { return true; }
          };
          return Promise.resolve(mockStatus);
        }
        return OrigPermQuery(descriptor);
      }, "query");
    } catch (_) {}
  }

  // Apply WebRTC Layer 2 immediately at document_start
  applyWebRtcLayer2();

  // Live config updates from ISOLATED bridge
  window.addEventListener("__proxy_local_update__", (ev) => {
    if (ev && ev.detail) {
      activeCfg = ev.detail;
      globalThis.__PROXY_LOCAL_CONFIG__ = activeCfg;
      applyWebRtcLayer2();
    }
  });
})();

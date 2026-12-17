(() => {
  // Runs in ISOLATED world at document_start to keep MAIN world synced with chrome.storage.local
  function pushToMain(cfg) {
    if (!cfg) return;
    try {
      window.dispatchEvent(new CustomEvent("__proxy_local_update__", { detail: cfg }));
    } catch (_) {}
  }

  try {
    chrome.storage.local.get("proxySpoofConfig", (res) => {
      if (res && res.proxySpoofConfig) {
        pushToMain(res.proxySpoofConfig);
      }
    });

    chrome.storage.onChanged.addListener((changes, area) => {
      if (area === "local" && changes.proxySpoofConfig && changes.proxySpoofConfig.newValue) {
        pushToMain(changes.proxySpoofConfig.newValue);
      }
    });
  } catch (_) {}
})();

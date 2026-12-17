package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Thread-safe JSON store for saved upstream proxy profiles and anti-leak preferences.
 */
public final class ProxyProfileStore {

    public static final class Settings {
        public final int bridgePort;
        public final String webrtcMode; // "hard_block" or "relay_filter"
        public final boolean killSwitch;
        public final boolean autoReloadTab;
        public final boolean spoofTimezone;
        public final boolean spoofLanguage;
        public final boolean spoofGeolocation;
        public final boolean syncSystemProxy;
        public final boolean autoLaunchBrowser;
        public final int cdpPort;
        public final String systemProxyBypass;

        public Settings(
                int bridgePort,
                String webrtcMode,
                boolean killSwitch,
                boolean autoReloadTab,
                boolean spoofTimezone,
                boolean spoofLanguage,
                boolean spoofGeolocation,
                boolean syncSystemProxy,
                boolean autoLaunchBrowser,
                int cdpPort,
                String systemProxyBypass
        ) {
            this.bridgePort = (bridgePort > 0 && bridgePort <= 65535) ? bridgePort : 8888;
            this.webrtcMode = "relay_filter".equalsIgnoreCase(webrtcMode) ? "relay_filter" : "hard_block";
            this.killSwitch = killSwitch;
            this.autoReloadTab = autoReloadTab;
            this.spoofTimezone = spoofTimezone;
            this.spoofLanguage = spoofLanguage;
            this.spoofGeolocation = spoofGeolocation;
            this.syncSystemProxy = syncSystemProxy;
            this.autoLaunchBrowser = autoLaunchBrowser;
            this.cdpPort = (cdpPort > 0 && cdpPort <= 65535) ? cdpPort : 9222;
            this.systemProxyBypass = SystemProxyManager.normalizeBypass(systemProxyBypass);
        }

        public static Settings defaults() {
            return new Settings(
                    8888, "hard_block", true, true, true, true, true,
                    false, true, 9222, "localhost;127.0.0.1;::1;<local>"
            );
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("bridgePort", bridgePort);
            map.put("webrtcMode", webrtcMode);
            map.put("killSwitch", killSwitch);
            map.put("autoReloadTab", autoReloadTab);
            map.put("spoofTimezone", spoofTimezone);
            map.put("spoofLanguage", spoofLanguage);
            map.put("spoofGeolocation", spoofGeolocation);
            map.put("syncSystemProxy", syncSystemProxy);
            map.put("autoLaunchBrowser", autoLaunchBrowser);
            map.put("cdpPort", cdpPort);
            map.put("systemProxyBypass", systemProxyBypass);
            return map;
        }

        public static Settings fromMap(Map<String, Object> map) {
            if (map == null) return defaults();
            return new Settings(
                    JsonCodec.asInt(map, "bridgePort", 8888),
                    JsonCodec.asString(map, "webrtcMode", "hard_block"),
                    JsonCodec.asBoolean(map, "killSwitch", true),
                    JsonCodec.asBoolean(map, "autoReloadTab", true),
                    JsonCodec.asBoolean(map, "spoofTimezone", true),
                    JsonCodec.asBoolean(map, "spoofLanguage", true),
                    JsonCodec.asBoolean(map, "spoofGeolocation", true),
                    JsonCodec.asBoolean(map, "syncSystemProxy", false),
                    JsonCodec.asBoolean(map, "autoLaunchBrowser", true),
                    JsonCodec.asInt(map, "cdpPort", 9222),
                    JsonCodec.asString(map, "systemProxyBypass", "localhost;127.0.0.1;::1;<local>")
            );
        }
    }

    private final Path storeFile;
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private volatile Settings settings;
    private volatile List<ProxyProfile> profiles;
    private volatile String lastSelectedProfileId;

    public ProxyProfileStore(Path storeFile) throws IOException {
        this.storeFile = storeFile;
        loadOrCreateDefault();
    }

    public Settings getSettings() {
        return settings;
    }

    public List<ProxyProfile> getProfiles() {
        return profiles;
    }

    public String getLastSelectedProfileId() {
        return lastSelectedProfileId;
    }

    public Optional<ProxyProfile> findById(String id) {
        if (id == null || id.isBlank()) return Optional.empty();
        return profiles.stream().filter(p -> p.getId().equals(id)).findFirst();
    }

    public int suggestNextLocalPort() {
        int candidate = Math.max(8888, settings != null ? settings.bridgePort : 8888);
        java.util.Set<Integer> used = new java.util.HashSet<>();
        for (ProxyProfile p : profiles) {
            if (p.getLocalPort() > 0) {
                used.add(p.getLocalPort());
            }
        }
        while (used.contains(candidate) && candidate < 65000) {
            candidate++;
        }
        return candidate;
    }

    public Map<String, Object> bulkAddFromLines(List<String> lines, String defaultProtocol, int startPort) throws IOException {
        lock.writeLock().lock();
        try {
            List<ProxyProfile> next = new ArrayList<>(profiles);
            List<Map<String, Object>> added = new ArrayList<>();
            List<Map<String, Object>> errors = new ArrayList<>();

            java.util.Set<Integer> usedPorts = new java.util.HashSet<>();
            for (ProxyProfile p : next) {
                if (p.getLocalPort() >= 1024) usedPorts.add(p.getLocalPort());
            }
            int candidatePort = (startPort >= 1024 && startPort <= 65535)
                    ? startPort
                    : suggestNextLocalPortUnlocked(next);

            int lineNum = 0;
            for (String raw : lines) {
                lineNum++;
                if (raw == null) continue;
                String trimmed = raw.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//")) {
                    continue;
                }
                try {
                    while (usedPorts.contains(candidatePort) && candidatePort < 65535) {
                        candidatePort++;
                    }
                    ProxyProfile parsed = ProxyProfile.parseQuickString(trimmed, null, defaultProtocol)
                            .withLocalPort(candidatePort);
                    usedPorts.add(candidatePort);
                    candidatePort++;
                    next.add(parsed);
                    added.add(parsed.toMap());
                } catch (IllegalArgumentException e) {
                    errors.add(Map.of("line", lineNum, "raw", trimmed, "error", e.getMessage()));
                }
            }

            if (!added.isEmpty()) {
                profiles = Collections.unmodifiableList(next);
                saveUnlocked();
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("addedCount", added.size());
            result.put("errorCount", errors.size());
            result.put("added", added);
            result.put("errors", errors);
            return result;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public ProxyProfile addOrUpdateProfile(ProxyProfile profile) throws IOException {
        lock.writeLock().lock();
        try {
            List<ProxyProfile> next = new ArrayList<>(profiles);
            int idx = -1;
            for (int i = 0; i < next.size(); i++) {
                if (next.get(i).getId().equals(profile.getId())) {
                    idx = i;
                    break;
                }
            }
            ProxyProfile toSave = profile;
            if (toSave.getLocalPort() == 0) {
                int assigned = idx >= 0 && next.get(idx).getLocalPort() > 0
                        ? next.get(idx).getLocalPort()
                        : suggestNextLocalPortUnlocked(next);
                toSave = toSave.withLocalPort(assigned);
            }
            if (idx >= 0) {
                next.set(idx, toSave);
            } else {
                next.add(toSave);
            }
            profiles = Collections.unmodifiableList(next);
            saveUnlocked();
            return toSave;
        } finally {
            lock.writeLock().unlock();
        }
    }

    private int suggestNextLocalPortUnlocked(List<ProxyProfile> list) {
        int candidate = Math.max(8888, settings != null ? settings.bridgePort : 8888);
        java.util.Set<Integer> used = new java.util.HashSet<>();
        for (ProxyProfile p : list) {
            if (p.getLocalPort() > 0) {
                used.add(p.getLocalPort());
            }
        }
        while (used.contains(candidate) && candidate < 65000) {
            candidate++;
        }
        return candidate;
    }

    public boolean deleteProfile(String id) throws IOException {
        lock.writeLock().lock();
        try {
            List<ProxyProfile> next = new ArrayList<>(profiles);
            boolean removed = next.removeIf(p -> p.getId().equals(id));
            if (removed) {
                profiles = Collections.unmodifiableList(next);
                if (id.equals(lastSelectedProfileId)) {
                    lastSelectedProfileId = next.isEmpty() ? "" : next.get(0).getId();
                }
                saveUnlocked();
            }
            return removed;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public Settings updateSettings(Settings newSettings) throws IOException {
        lock.writeLock().lock();
        try {
            this.settings = newSettings;
            saveUnlocked();
            return this.settings;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void setLastSelectedProfileId(String id) throws IOException {
        lock.writeLock().lock();
        try {
            this.lastSelectedProfileId = id == null ? "" : id;
            saveUnlocked();
        } finally {
            lock.writeLock().unlock();
        }
    }

    @SuppressWarnings("unchecked")
    private void loadOrCreateDefault() throws IOException {
        if (Files.exists(storeFile)) {
            String raw = Files.readString(storeFile, StandardCharsets.UTF_8);
            Map<String, Object> root = JsonCodec.parseObject(raw);
            Object rawSettings = root.get("settings");
            this.settings = rawSettings instanceof Map<?, ?> m
                    ? Settings.fromMap((Map<String, Object>) m)
                    : Settings.defaults();
            this.lastSelectedProfileId = JsonCodec.asString(root, "lastSelectedProfileId", "");
            List<ProxyProfile> loaded = new ArrayList<>();
            boolean needsSave = false;
            if (root.get("profiles") instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        ProxyProfile p = ProxyProfile.fromMap((Map<String, Object>) m);
                        if (p.getLocalPort() == 0) {
                            p = p.withLocalPort(suggestNextLocalPortUnlocked(loaded));
                            needsSave = true;
                        }
                        loaded.add(p);
                    }
                }
            }
            this.profiles = Collections.unmodifiableList(loaded);
            if (needsSave) {
                saveUnlocked();
            }
            return;
        }

        this.settings = Settings.defaults();
        this.profiles = List.of();
        this.lastSelectedProfileId = "";
        saveUnlocked();
    }

    private void saveUnlocked() throws IOException {
        Path parent = storeFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("lastSelectedProfileId", lastSelectedProfileId == null ? "" : lastSelectedProfileId);
        root.put("settings", settings.toMap());
        List<Map<String, Object>> list = new ArrayList<>();
        for (ProxyProfile p : profiles) {
            list.add(p.toMap());
        }
        root.put("profiles", list);

        String json = JsonCodec.stringifyPretty(root) + System.lineSeparator();
        Path tmp = storeFile.resolveSibling(storeFile.getFileName() + ".tmp");
        Files.writeString(tmp, json, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, storeFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, storeFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}

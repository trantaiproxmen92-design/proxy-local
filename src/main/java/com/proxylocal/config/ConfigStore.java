package com.proxylocal.config;

import com.proxylocal.json.JsonCodec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

/**
 * Thread-safe configuration manager that persists routes and settings to JSON on disk.
 */
public final class ConfigStore {
    private final Path configFile;
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final List<Consumer<ProxyConfig>> changeListeners = new CopyOnWriteArrayList<>();
    private volatile ProxyConfig current;

    public ConfigStore(Path configFile) throws IOException {
        this.configFile = configFile;
        this.current = loadOrCreateDefault();
    }

    public ProxyConfig getConfig() {
        return current;
    }

    public Path getConfigFile() {
        return configFile;
    }

    public void addChangeListener(Consumer<ProxyConfig> listener) {
        changeListeners.add(listener);
    }

    /**
     * Finds the best matching enabled route using longest pathPrefix precedence.
     */
    public Optional<ProxyRoute> matchRoute(String requestPath) {
        ProxyConfig cfg = current;
        return cfg.getRoutes().stream()
                .filter(r -> r.matches(requestPath))
                .max(Comparator.comparingInt(r -> r.getPathPrefix().length()));
    }

    public ProxyRoute addRoute(ProxyRoute route) throws IOException {
        lock.writeLock().lock();
        try {
            List<ProxyRoute> updated = new ArrayList<>(current.getRoutes());
            ensureUniquePrefixAndId(updated, route, null);
            updated.add(route);
            ProxyConfig next = current.withRoutes(updated);
            saveUnlocked(next);
            current = next;
            notifyListeners(next);
            return route;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public ProxyRoute updateRoute(String id, ProxyRoute updatedRoute) throws IOException {
        lock.writeLock().lock();
        try {
            List<ProxyRoute> routes = new ArrayList<>(current.getRoutes());
            int index = -1;
            for (int i = 0; i < routes.size(); i++) {
                if (routes.get(i).getId().equals(id)) {
                    index = i;
                    break;
                }
            }
            if (index < 0) {
                throw new IllegalArgumentException("Route not found: " + id);
            }
            ProxyRoute normalized = new ProxyRoute(
                    id,
                    updatedRoute.getName(),
                    updatedRoute.getPathPrefix(),
                    updatedRoute.getTargetUrl(),
                    updatedRoute.isStripPrefix(),
                    updatedRoute.isEnableCors(),
                    updatedRoute.isEnabled(),
                    updatedRoute.isInsecureSsl(),
                    updatedRoute.isFollowRedirects(),
                    updatedRoute.getTimeoutMs(),
                    updatedRoute.getRequestHeaders(),
                    updatedRoute.getResponseHeaders()
            );
            ensureUniquePrefixAndId(routes, normalized, id);
            routes.set(index, normalized);
            ProxyConfig next = current.withRoutes(routes);
            saveUnlocked(next);
            current = next;
            notifyListeners(next);
            return normalized;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public ProxyRoute toggleRoute(String id, boolean enabled) throws IOException {
        lock.writeLock().lock();
        try {
            List<ProxyRoute> routes = new ArrayList<>(current.getRoutes());
            for (int i = 0; i < routes.size(); i++) {
                ProxyRoute existing = routes.get(i);
                if (existing.getId().equals(id)) {
                    ProxyRoute toggled = existing.withEnabled(enabled);
                    routes.set(i, toggled);
                    ProxyConfig next = current.withRoutes(routes);
                    saveUnlocked(next);
                    current = next;
                    notifyListeners(next);
                    return toggled;
                }
            }
            throw new IllegalArgumentException("Route not found: " + id);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public boolean deleteRoute(String id) throws IOException {
        lock.writeLock().lock();
        try {
            List<ProxyRoute> routes = new ArrayList<>(current.getRoutes());
            boolean removed = routes.removeIf(r -> r.getId().equals(id));
            if (removed) {
                ProxyConfig next = current.withRoutes(routes);
                saveUnlocked(next);
                current = next;
                notifyListeners(next);
            }
            return removed;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public ProxyConfig updateSettings(int defaultTimeoutMs, int maxLogEntries, int maxBodyPreviewBytes) throws IOException {
        lock.writeLock().lock();
        try {
            ProxyConfig next = current.withSettings(defaultTimeoutMs, maxLogEntries, maxBodyPreviewBytes);
            saveUnlocked(next);
            current = next;
            notifyListeners(next);
            return next;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public ProxyConfig replaceAllRoutes(List<ProxyRoute> newRoutes) throws IOException {
        lock.writeLock().lock();
        try {
            List<ProxyRoute> validated = new ArrayList<>();
            for (ProxyRoute route : newRoutes) {
                ensureUniquePrefixAndId(validated, route, null);
                validated.add(route);
            }
            ProxyConfig next = current.withRoutes(validated);
            saveUnlocked(next);
            current = next;
            notifyListeners(next);
            return next;
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void ensureUniquePrefixAndId(List<ProxyRoute> existing, ProxyRoute candidate, String ignoreId) {
        for (ProxyRoute r : existing) {
            if (ignoreId != null && r.getId().equals(ignoreId)) {
                continue;
            }
            if (r.getId().equals(candidate.getId())) {
                throw new IllegalArgumentException("Duplicate route id: " + candidate.getId());
            }
            if (r.getPathPrefix().equals(candidate.getPathPrefix())) {
                throw new IllegalArgumentException("Duplicate pathPrefix already configured: " + candidate.getPathPrefix());
            }
        }
    }

    private ProxyConfig loadOrCreateDefault() throws IOException {
        if (Files.exists(configFile)) {
            String raw = Files.readString(configFile, StandardCharsets.UTF_8);
            Map<String, Object> parsed = JsonCodec.parseObject(raw);
            return ProxyConfig.fromMap(parsed);
        }
        ProxyConfig defaults = ProxyConfig.createDefault();
        saveUnlocked(defaults);
        return defaults;
    }

    private void saveUnlocked(ProxyConfig config) throws IOException {
        Path parent = configFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String serialized = JsonCodec.stringifyPretty(config.toMap()) + System.lineSeparator();
        Path tmp = configFile.resolveSibling(configFile.getFileName() + ".tmp");
        Files.writeString(tmp, serialized, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void notifyListeners(ProxyConfig config) {
        for (Consumer<ProxyConfig> listener : changeListeners) {
            try {
                listener.accept(config);
            } catch (Exception ignored) {
                // Listeners must not break config updates
            }
        }
    }
}

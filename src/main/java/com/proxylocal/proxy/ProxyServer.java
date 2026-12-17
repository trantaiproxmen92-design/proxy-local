package com.proxylocal.proxy;

import com.proxylocal.bridge.LocalForwardProxyBridge;
import com.proxylocal.bridge.ProxyBridgeController;
import com.proxylocal.bridge.ProxyProfileStore;
import com.proxylocal.bridge.SystemProxyManager;
import com.proxylocal.config.ConfigStore;
import com.proxylocal.config.ProxyConfig;
import com.proxylocal.log.TrafficLogHub;
import com.proxylocal.web.AdminApiHandler;
import com.proxylocal.web.DashboardHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Main embedded server hosting:
 * 1. Reverse Proxy + /__proxy Web Dashboard & Control REST API
 * 2. Local Forward Proxy Bridge with silent upstream auth & Kill-Switch (127.0.0.1:8888)
 * 3. Optional Windows System Proxy + Managed Chrome/Edge CDP controller
 */
public final class ProxyServer {
    private final ConfigStore configStore;
    private final TrafficLogHub logHub;
    private final ProxyBridgeController bridgeController;
    private final LocalForwardProxyBridge forwardBridge;
    private final HttpServer httpServer;
    private final ExecutorService executor;
    private final String bindHost;
    private final int boundPort;

    public ProxyServer(
            ConfigStore configStore,
            ProxyProfileStore profileStore,
            Path extensionRuntimeConfigPath,
            String hostOverride,
            Integer portOverride,
            Integer bridgePortOverride
    ) throws IOException {
        this(configStore, profileStore, extensionRuntimeConfigPath, null, null, null,
                hostOverride, portOverride, bridgePortOverride);
    }

    public ProxyServer(
            ConfigStore configStore,
            ProxyProfileStore profileStore,
            Path extensionRuntimeConfigPath,
            SystemProxyManager systemProxyManager,
            Path browserExtensionDir,
            Path browserProfilesBaseDir,
            String hostOverride,
            Integer portOverride,
            Integer bridgePortOverride
    ) throws IOException {
        this.configStore = configStore;
        ProxyConfig initial = configStore.getConfig();
        this.logHub = new TrafficLogHub(initial.getMaxLogEntries());

        this.configStore.addChangeListener(cfg -> {
            logHub.setMaxEntries(cfg.getMaxLogEntries());
            logHub.broadcastConfigUpdated(cfg);
        });

        int requestedBridgePort = bridgePortOverride != null
                ? bridgePortOverride
                : profileStore.getSettings().bridgePort;
        this.forwardBridge = new LocalForwardProxyBridge(requestedBridgePort, logHub);
        this.bridgeController = new ProxyBridgeController(
                profileStore, forwardBridge, logHub, extensionRuntimeConfigPath,
                systemProxyManager, browserExtensionDir, browserProfilesBaseDir);

        this.bindHost = (hostOverride != null && !hostOverride.isBlank()) ? hostOverride : initial.getHost();
        int requestedPort = portOverride != null ? portOverride : initial.getPort();

        this.httpServer = HttpServer.create(new InetSocketAddress(bindHost, requestedPort), 128);
        this.boundPort = httpServer.getAddress().getPort();
        this.bridgeController.setControlPort(this.boundPort);

        AtomicInteger threadCounter = new AtomicInteger(0);
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "proxy-worker-" + threadCounter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.httpServer.setExecutor(executor);

        DashboardHandler dashboardHandler = new DashboardHandler();
        httpServer.createContext("/__proxy/api", new AdminApiHandler(configStore, logHub, bridgeController, bindHost, boundPort));
        httpServer.createContext("/__proxy", dashboardHandler);
        httpServer.createContext("/favicon.ico", dashboardHandler);
        httpServer.createContext("/", new ReverseProxyHandler(configStore, logHub));
    }

    public void start() {
        forwardBridge.start();
        httpServer.start();
    }

    public void stop() {
        bridgeController.shutdown();
        forwardBridge.stop();
        logHub.shutdown();
        httpServer.stop(1);
        executor.shutdownNow();
    }

    public int getPort() {
        return boundPort;
    }

    public int getBridgePort() {
        return forwardBridge.getPort();
    }

    public String getHost() {
        return bindHost;
    }

    public ConfigStore getConfigStore() {
        return configStore;
    }

    public TrafficLogHub getLogHub() {
        return logHub;
    }

    public ProxyBridgeController getBridgeController() {
        return bridgeController;
    }
}

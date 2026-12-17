package com.proxylocal;

import com.proxylocal.bridge.ProxyProfileStore;
import com.proxylocal.bridge.SystemProxyManager;
import com.proxylocal.config.ConfigStore;
import com.proxylocal.config.ProxyRoute;
import com.proxylocal.proxy.ProxyServer;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Application entrypoint for Java Web Proxy Local.
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        String hostOverride = null;
        Integer portOverride = null;
        Integer bridgePortOverride = null;
        Path configPath = Path.of("config", "routes.json");
        Path profilesPath = Path.of("config", "proxy-profiles.json");
        Path extensionConfigPath = Path.of("extension", "runtime-config.js");

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--help".equals(arg) || "-?".equals(arg)) {
                printUsage();
                return;
            } else if (arg.startsWith("--port=")) {
                portOverride = Integer.parseInt(arg.substring("--port=".length()));
            } else if ("-p".equals(arg) && i + 1 < args.length) {
                portOverride = Integer.parseInt(args[++i]);
            } else if (arg.startsWith("--bridge-port=")) {
                bridgePortOverride = Integer.parseInt(arg.substring("--bridge-port=".length()));
            } else if ("-b".equals(arg) && i + 1 < args.length) {
                bridgePortOverride = Integer.parseInt(args[++i]);
            } else if (arg.startsWith("--host=")) {
                hostOverride = arg.substring("--host=".length());
            } else if ("-h".equals(arg) && i + 1 < args.length) {
                hostOverride = args[++i];
            } else if (arg.startsWith("--config=")) {
                configPath = Path.of(arg.substring("--config=".length()));
            } else if ("-c".equals(arg) && i + 1 < args.length) {
                configPath = Path.of(args[++i]);
            } else {
                System.err.println("Unknown argument: " + arg);
                printUsage();
                System.exit(1);
            }
        }

        ConfigStore configStore = new ConfigStore(configPath);
        ProxyProfileStore profileStore = new ProxyProfileStore(profilesPath);
        SystemProxyManager systemProxyManager = new SystemProxyManager(Path.of("config", "system-proxy-backup.json"));
        ProxyServer server = new ProxyServer(
                configStore, profileStore, extensionConfigPath,
                systemProxyManager,
                Path.of("extension"),
                Path.of("out", "browser-profiles"),
                hostOverride, portOverride, bridgePortOverride);
        server.start();

        String displayHost = "0.0.0.0".equals(server.getHost()) ? "localhost" : server.getHost();
        System.out.println("==================================================================");
        System.out.println("  Java Web Proxy Local + One-Click Anti-Leak Bridge is running!");
        System.out.println("  Web Dashboard       : http://" + displayHost + ":" + server.getPort() + "/__proxy/");
        System.out.println("  Leak Check Page     : http://" + displayHost + ":" + server.getPort() + "/__proxy/check");
        System.out.println("  Local Proxy Bridge  : http://127.0.0.1:" + server.getBridgePort() + " (silent auth)");
        System.out.println("  Chrome Extension    : " + Path.of("extension").toAbsolutePath());
        System.out.println("  Reverse Proxy Routes: " + configStore.getConfig().getRoutes().size() + " loaded");
        System.out.println("  Saved Proxy Profiles: " + profileStore.getProfiles().size() + " loaded");
        System.out.println("==================================================================");

        List<ProxyRoute> routes = configStore.getConfig().getRoutes();
        for (ProxyRoute r : routes) {
            String state = r.isEnabled() ? "ON " : "OFF";
            System.out.printf("   [%s] %-16s -> %s%n", state, r.getPathPrefix(), r.getTargetUrl());
        }
        System.out.println("  Press Ctrl+C to stop.");

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutting down Java Web Proxy Local...");
            server.stop();
            shutdownLatch.countDown();
        }, "proxy-shutdown-hook"));

        shutdownLatch.await();
    }

    private static void printUsage() {
        System.out.println("Usage: java -jar dist/proxy-local.jar [options]");
        System.out.println("  --port=<port>, -p <port>           HTTP Dashboard & Reverse Proxy port (default: 8080)");
        System.out.println("  --bridge-port=<port>, -b <port>    Local Forward Proxy Bridge port (default: 8888)");
        System.out.println("  --host=<host>, -h <host>           Bind host for Dashboard (default: 0.0.0.0)");
        System.out.println("  --config=<path>, -c <path>         Path to routes JSON file (default: config/routes.json)");
        System.out.println("  --help                             Show this help message");
    }
}

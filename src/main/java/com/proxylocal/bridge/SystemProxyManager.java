package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Manages Windows user-level System Proxy (HKCU\...\Internet Settings) with
 * crash-safe backup/restore and WinINet live refresh so ALL open browsers
 * immediately route through 127.0.0.1:<bridgePort>.
 */
public final class SystemProxyManager {

    private static final String REG_PATH = "HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";
    private final Path backupFile;
    private volatile boolean active = false;
    private volatile String activeServer = "";
    private volatile String activeBypass = "";
    private volatile String lastError = "";

    public SystemProxyManager(Path backupFile) {
        this.backupFile = backupFile;
    }

    public boolean isWindows() {
        String os = System.getProperty("os.name", "").toLowerCase();
        return os.contains("win");
    }

    public boolean isActive() {
        return active;
    }

    public Map<String, Object> getStatus() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("supported", isWindows());
        map.put("active", active);
        map.put("server", activeServer);
        map.put("bypass", activeBypass);
        map.put("hasBackup", Files.exists(backupFile));
        map.put("lastError", lastError);
        return map;
    }

    public synchronized void restoreIfStaleBackupExists() {
        if (isWindows() && Files.exists(backupFile)) {
            try {
                restoreOriginal();
            } catch (Exception e) {
                lastError = "Stale backup restore warning: " + e.getMessage();
            }
        }
    }

    public synchronized void applyProxy(String host, int port, String bypassList) throws IOException {
        if (!isWindows()) {
            return;
        }
        String proxyAddr = host + ":" + port;
        String normalizedBypass = normalizeBypass(bypassList);

        if (!Files.exists(backupFile)) {
            Map<String, Object> original = readCurrentSettings();
            saveBackup(original);
        }

        // Write HKCU Internet Settings, refresh WinINet so DefaultConnectionSettings rebuilds,
        // clear AutoDetect bit (0x08) in DefaultConnectionSettings[8], and broadcast refresh again.
        String ps = "$ErrorActionPreference = 'Stop';\n"
                + "$p = '" + REG_PATH + "';\n"
                + "Set-ItemProperty -Path $p -Name ProxyEnable -Value 1 -Type DWord;\n"
                + "Set-ItemProperty -Path $p -Name ProxyServer -Value '" + escapePs(proxyAddr) + "';\n"
                + "Set-ItemProperty -Path $p -Name ProxyOverride -Value '" + escapePs(normalizedBypass) + "';\n"
                + winInetRefreshSnippet() + "\n"
                + "$cp = '" + REG_PATH + "\\Connections';\n"
                + "$c = Get-ItemProperty -Path $cp -ErrorAction SilentlyContinue;\n"
                + "if ($c -and $c.DefaultConnectionSettings -and $c.DefaultConnectionSettings.Length -gt 8) {\n"
                + "  [byte[]]$b = $c.DefaultConnectionSettings;\n"
                + "  $b[8] = [byte](($b[8] -bor 3) -band (-bnot 8));\n"
                + "  Set-ItemProperty -Path $cp -Name DefaultConnectionSettings -Value $b -Type Binary;\n"
                + "  [void]$w::InternetSetOption([IntPtr]::Zero, 39, [IntPtr]::Zero, 0);\n"
                + "  [void]$w::InternetSetOption([IntPtr]::Zero, 37, [IntPtr]::Zero, 0);\n"
                + "}\n";

        runPowerShell(ps);
        this.active = true;
        this.activeServer = proxyAddr;
        this.activeBypass = normalizedBypass;
        this.lastError = "";
    }

    public synchronized void restoreOriginal() throws IOException {
        if (!isWindows()) {
            this.active = false;
            return;
        }

        int origEnable = 0;
        boolean origAutoDetect = true;
        String origServer = "";
        String origOverride = "";
        boolean hadBackup = Files.exists(backupFile);

        if (hadBackup) {
            try {
                String raw = Files.readString(backupFile, StandardCharsets.UTF_8);
                Map<String, Object> map = JsonCodec.parseObject(raw);
                origEnable = JsonCodec.asInt(map, "proxyEnable", 0);
                origAutoDetect = JsonCodec.asBoolean(map, "autoDetect", true);
                origServer = JsonCodec.asString(map, "proxyServer", "");
                origOverride = JsonCodec.asString(map, "proxyOverride", "");
            } catch (Exception ignored) {
                origEnable = 0;
            }
        } else if (!active) {
            return;
        }

        StringBuilder ps = new StringBuilder();
        ps.append("$ErrorActionPreference = 'Stop';\n");
        ps.append("$p = '").append(REG_PATH).append("';\n");
        ps.append("Set-ItemProperty -Path $p -Name ProxyEnable -Value ").append(origEnable).append(" -Type DWord;\n");
        if (origServer != null && !origServer.isEmpty()) {
            ps.append("Set-ItemProperty -Path $p -Name ProxyServer -Value '").append(escapePs(origServer)).append("';\n");
        } else {
            ps.append("Remove-ItemProperty -Path $p -Name ProxyServer -ErrorAction SilentlyContinue;\n");
        }
        if (origOverride != null && !origOverride.isEmpty()) {
            ps.append("Set-ItemProperty -Path $p -Name ProxyOverride -Value '").append(escapePs(origOverride)).append("';\n");
        } else {
            ps.append("Remove-ItemProperty -Path $p -Name ProxyOverride -ErrorAction SilentlyContinue;\n");
        }
        ps.append(winInetRefreshSnippet()).append("\n");
        if (origAutoDetect) {
            ps.append("$cp = '").append(REG_PATH).append("\\Connections';\n");
            ps.append("$c = Get-ItemProperty -Path $cp -ErrorAction SilentlyContinue;\n");
            ps.append("if ($c -and $c.DefaultConnectionSettings -and $c.DefaultConnectionSettings.Length -gt 8) {\n");
            ps.append("  [byte[]]$b = $c.DefaultConnectionSettings;\n");
            ps.append("  $b[8] = [byte]($b[8] -bor 8);\n");
            ps.append("  Set-ItemProperty -Path $cp -Name DefaultConnectionSettings -Value $b -Type Binary;\n");
            ps.append("  [void]$w::InternetSetOption([IntPtr]::Zero, 39, [IntPtr]::Zero, 0);\n");
            ps.append("  [void]$w::InternetSetOption([IntPtr]::Zero, 37, [IntPtr]::Zero, 0);\n");
            ps.append("}\n");
        }

        runPowerShell(ps.toString());
        Files.deleteIfExists(backupFile);
        this.active = false;
        this.activeServer = "";
        this.activeBypass = "";
        this.lastError = "";
    }

    public static String normalizeBypass(String raw) {
        String base = "localhost;127.0.0.1;::1;<local>";
        if (raw == null || raw.isBlank()) {
            return base;
        }
        String cleaned = raw.trim().replace(',', ';').replaceAll("\\s+", "");
        if (!cleaned.toLowerCase().contains("localhost")) {
            cleaned = "localhost;127.0.0.1;" + cleaned;
        }
        if (!cleaned.toLowerCase().contains("<local>")) {
            cleaned = cleaned + ";<local>";
        }
        return cleaned;
    }

    private Map<String, Object> readCurrentSettings() throws IOException {
        String ps = "$i = Get-ItemProperty -Path '" + REG_PATH + "' -ErrorAction SilentlyContinue; "
                + "$e = if ($null -ne $i.ProxyEnable) { [int]$i.ProxyEnable } else { 0 }; "
                + "$s = if ($null -ne $i.ProxyServer) { [string]$i.ProxyServer } else { '' }; "
                + "$o = if ($null -ne $i.ProxyOverride) { [string]$i.ProxyOverride } else { '' }; "
                + "$c = Get-ItemProperty -Path '" + REG_PATH + "\\Connections' -ErrorAction SilentlyContinue; "
                + "$ad = $true; if ($c.DefaultConnectionSettings -and $c.DefaultConnectionSettings.Length -gt 8) { $ad = (($c.DefaultConnectionSettings[8] -band 8) -ne 0) }; "
                + "Write-Output \"ENABLE=$e\"; Write-Output \"AUTODETECT=$ad\"; Write-Output \"SERVER=$s\"; Write-Output \"OVERRIDE=$o\"";
        String out = runPowerShell(ps);
        int enable = 0;
        boolean autoDetect = true;
        String server = "";
        String override = "";
        for (String line : out.split("\\r?\\n")) {
            if (line.startsWith("ENABLE=")) {
                try { enable = Integer.parseInt(line.substring(7).trim()); } catch (NumberFormatException ignored) {}
            } else if (line.startsWith("AUTODETECT=")) {
                autoDetect = Boolean.parseBoolean(line.substring(11).trim());
            } else if (line.startsWith("SERVER=")) {
                server = line.substring(7).trim();
            } else if (line.startsWith("OVERRIDE=")) {
                override = line.substring(9).trim();
            }
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("proxyEnable", enable);
        map.put("autoDetect", autoDetect);
        map.put("proxyServer", server);
        map.put("proxyOverride", override);
        return map;
    }

    private void saveBackup(Map<String, Object> original) throws IOException {
        Path parent = backupFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String json = JsonCodec.stringifyPretty(original) + System.lineSeparator();
        Path tmp = backupFile.resolveSibling(backupFile.getFileName() + ".tmp");
        Files.writeString(tmp, json, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, backupFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, backupFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String winInetRefreshSnippet() {
        return "$sig = '[DllImport(\"wininet.dll\", SetLastError=true)] public static extern bool InternetSetOption(IntPtr hInternet, int dwOption, IntPtr lpBuffer, int dwBufferLength);';\n"
                + "$w = Add-Type -MemberDefinition $sig -Name 'WinInetRefresh' -Namespace 'ProxyLocal' -PassThru -ErrorAction Stop;\n"
                + "[void]$w::InternetSetOption([IntPtr]::Zero, 39, [IntPtr]::Zero, 0);\n"
                + "[void]$w::InternetSetOption([IntPtr]::Zero, 37, [IntPtr]::Zero, 0);";
    }

    private String runPowerShell(String command) throws IOException {
        String encoded = Base64.getEncoder()
                .encodeToString(command.getBytes(StandardCharsets.UTF_16LE));
        ProcessBuilder pb = new ProcessBuilder(
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy", "Bypass",
                "-EncodedCommand", encoded
        );
        pb.redirectErrorStream(true);
        Process process = pb.start();
        try {
            boolean finished = process.waitFor(15, TimeUnit.SECONDS);
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!finished) {
                process.destroyForcibly();
                lastError = "PowerShell timed out updating Windows System Proxy";
                throw new IOException(lastError);
            }
            if (process.exitValue() != 0) {
                lastError = "Windows System Proxy command failed: " + output;
                throw new IOException(lastError);
            }
            return output;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lastError = "Interrupted updating Windows System Proxy";
            throw new IOException(lastError, e);
        }
    }

    private static String escapePs(String s) {
        return s.replace("'", "''");
    }
}

$ErrorActionPreference = "Stop"
$regPath = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Internet Settings"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$backupFile = Join-Path $root "config\system-proxy-backup.json"

$origEnable = 0
$origServer = ""
$origOverride = ""

if (Test-Path $backupFile) {
    try {
        $data = Get-Content $backupFile -Raw | ConvertFrom-Json
        $origEnable = [int]$data.proxyEnable
        $origServer = [string]$data.proxyServer
        $origOverride = [string]$data.proxyOverride
    } catch {}
}

Set-ItemProperty -Path $regPath -Name ProxyEnable -Value $origEnable -Type DWord
if ($origServer) {
    Set-ItemProperty -Path $regPath -Name ProxyServer -Value $origServer
} else {
    Remove-ItemProperty -Path $regPath -Name ProxyServer -ErrorAction SilentlyContinue
}
if ($origOverride) {
    Set-ItemProperty -Path $regPath -Name ProxyOverride -Value $origOverride
} else {
    Remove-ItemProperty -Path $regPath -Name ProxyOverride -ErrorAction SilentlyContinue
}

$sig = '[DllImport("wininet.dll", SetLastError=true)] public static extern bool InternetSetOption(IntPtr hInternet, int dwOption, IntPtr lpBuffer, int dwBufferLength);'
$w = Add-Type -MemberDefinition $sig -Name 'WinInetRestore' -Namespace 'ProxyLocal' -PassThru -ErrorAction SilentlyContinue
if ($w) {
    [void]$w::InternetSetOption([IntPtr]::Zero, 39, [IntPtr]::Zero, 0)
    [void]$w::InternetSetOption([IntPtr]::Zero, 37, [IntPtr]::Zero, 0)
}

if (Test-Path $backupFile) {
    Remove-Item $backupFile -Force -ErrorAction SilentlyContinue
}

Write-Host "[Restore] Da khoi phuc Windows System Proxy ve mang goc thanh cong!" -ForegroundColor Green

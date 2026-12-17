param(
    [int]$DashboardPort = 8090
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$extDir = Join-Path $root "extension"
$profileDir = Join-Path $root "out\chrome-test-profile"

if (-not (Test-Path (Join-Path $extDir "manifest.json"))) {
    throw "Extension directory not found at $extDir"
}

$browserCandidates = @(
    "C:\Program Files\BraveSoftware\Brave-Browser\Application\brave.exe",
    "C:\Program Files (x86)\BraveSoftware\Brave-Browser\Application\brave.exe",
    (Join-Path $env:LOCALAPPDATA "BraveSoftware\Brave-Browser\Application\brave.exe"),
    "C:\Program Files\Google\Chrome\Application\chrome.exe",
    "C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
    (Join-Path $env:LOCALAPPDATA "Google\Chrome\Application\chrome.exe"),
    "C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
    "C:\Program Files\Microsoft\Edge\Application\msedge.exe"
)

$browserExe = $browserCandidates | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
if (-not $browserExe) {
    throw "Chrome or Edge was not found in standard Windows locations."
}

New-Item -ItemType Directory -Path $profileDir -Force | Out-Null

$dashUrl = "http://localhost:$DashboardPort/__proxy/"
$checkUrl = "http://localhost:$DashboardPort/__proxy/check"

Write-Host "[Chrome Test] Launching $browserExe" -ForegroundColor Cyan
Write-Host "[Chrome Test] Extension loaded : $extDir" -ForegroundColor Cyan
Write-Host "[Chrome Test] Profile dir      : $profileDir" -ForegroundColor Cyan

Start-Process -FilePath $browserExe -ArgumentList @(
    "--user-data-dir=$profileDir",
    "--load-extension=$extDir",
    "--no-first-run",
    "--no-default-browser-check",
    $dashUrl,
    $checkUrl
)

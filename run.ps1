param(
    [int]$Port = 0,
    [string]$HostAddress = "",
    [string]$ConfigPath = "",
    [switch]$Rebuild
)

$ErrorActionPreference = "Stop"

function Resolve-JavaExe {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
        return (Join-Path $env:JAVA_HOME "bin\java.exe")
    }
    $candidates = Get-ChildItem "C:\Program Files\Java" -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path (Join-Path $_.FullName "bin\java.exe") } |
        Sort-Object Name -Descending
    if ($candidates) {
        return (Join-Path $candidates[0].FullName "bin\java.exe")
    }
    $cmd = Get-Command java -ErrorAction SilentlyContinue
    if ($cmd) {
        return $cmd.Source
    }
    throw "Java 17+ not found. Please install JDK 17+ or set JAVA_HOME."
}

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$jarPath = Join-Path $root "dist\proxy-local.jar"

if ($Rebuild -or -not (Test-Path $jarPath)) {
    & (Join-Path $root "build.ps1")
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }
}

$javaExe = Resolve-JavaExe
$argsList = @("-Dfile.encoding=UTF-8", "-jar", $jarPath)
if ($Port -gt 0) {
    $argsList += "--port=$Port"
}
if ($HostAddress -ne "") {
    $argsList += "--host=$HostAddress"
}
if ($ConfigPath -ne "") {
    $argsList += "--config=$ConfigPath"
}

Push-Location $root
try {
    & $javaExe @argsList
} finally {
    Pop-Location
}

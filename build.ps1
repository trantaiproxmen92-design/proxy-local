$ErrorActionPreference = "Stop"

function Resolve-JdkBin {
    if ($env:JAVA_HOME -and
        (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe")) -and
        (Test-Path (Join-Path $env:JAVA_HOME "bin\jar.exe"))) {
        return (Join-Path $env:JAVA_HOME "bin")
    }
    $cmd = Get-Command javac -ErrorAction SilentlyContinue
    if ($cmd) {
        $dir = Split-Path $cmd.Source -Parent
        if (Test-Path (Join-Path $dir "jar.exe")) {
            return $dir
        }
    }
    $candidates = Get-ChildItem "C:\Program Files\Java" -Directory -ErrorAction SilentlyContinue |
        Where-Object {
            (Test-Path (Join-Path $_.FullName "bin\javac.exe")) -and
            (Test-Path (Join-Path $_.FullName "bin\jar.exe"))
        } |
        Sort-Object Name -Descending
    if ($candidates) {
        return (Join-Path $candidates[0].FullName "bin")
    }
    throw "JDK 17+ not found. Please install JDK 17+ or set JAVA_HOME."
}

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$jdkBin = Resolve-JdkBin
$javac = Join-Path $jdkBin "javac.exe"
$jar = Join-Path $jdkBin "jar.exe"

$classesDir = Join-Path $root "out\classes"
$distDir = Join-Path $root "dist"
$srcDir = Join-Path $root "src\main\java"
$resDir = Join-Path $root "src\main\resources"

if (Test-Path $classesDir) {
    Remove-Item $classesDir -Recurse -Force
}
New-Item -ItemType Directory -Path $classesDir -Force | Out-Null
New-Item -ItemType Directory -Path $distDir -Force | Out-Null

$sources = Get-ChildItem -Path $srcDir -Filter "*.java" -Recurse | ForEach-Object { $_.FullName }
if (-not $sources) {
    throw "No Java source files found under $srcDir"
}

Write-Host "[Build] Compiling $($sources.Count) Java source files with $javac..." -ForegroundColor Cyan
& $javac --release 17 -encoding UTF-8 -d $classesDir $sources
if ($LASTEXITCODE -ne 0) {
    exit $LASTEXITCODE
}

if (Test-Path $resDir) {
    Copy-Item -Path (Join-Path $resDir "*") -Destination $classesDir -Recurse -Force
}

$jarPath = Join-Path $distDir "proxy-local.jar"
Write-Host "[Build] Packaging executable JAR: $jarPath" -ForegroundColor Cyan
& $jar --create --file $jarPath --main-class com.proxylocal.Main -C $classesDir .
if ($LASTEXITCODE -ne 0) {
    exit $LASTEXITCODE
}

Write-Host "[Build] Success!" -ForegroundColor Green

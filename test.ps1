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
    throw "JDK 17+ not found."
}

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
& (Join-Path $root "build.ps1")
if ($LASTEXITCODE -ne 0) {
    exit $LASTEXITCODE
}

$jdkBin = Resolve-JdkBin
$javac = Join-Path $jdkBin "javac.exe"
$java = Join-Path $jdkBin "java.exe"

$mainClasses = Join-Path $root "out\classes"
$testClasses = Join-Path $root "out\test-classes"
$testSrcDir = Join-Path $root "test\java"

if (Test-Path $testClasses) {
    Remove-Item $testClasses -Recurse -Force
}
New-Item -ItemType Directory -Path $testClasses -Force | Out-Null

$testSources = Get-ChildItem -Path $testSrcDir -Filter "*.java" -Recurse | ForEach-Object { $_.FullName }
Write-Host "[Test] Compiling $($testSources.Count) test file(s)..." -ForegroundColor Cyan
& $javac --release 17 -encoding UTF-8 -cp $mainClasses -d $testClasses $testSources
if ($LASTEXITCODE -ne 0) {
    exit $LASTEXITCODE
}

Write-Host "[Test] Running ProxyEndToEndTest..." -ForegroundColor Cyan
& $java "-Dfile.encoding=UTF-8" -cp "$testClasses;$mainClasses" com.proxylocal.ProxyEndToEndTest
exit $LASTEXITCODE

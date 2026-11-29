# 构建插件 dex：javac -> jar -> d8 -> out/plugin.dex
param(
    [string]$AndroidJar = "$env:ANDROID_HOME\platforms\android-34\android.jar",
    [string]$D8 = "$env:ANDROID_HOME\build-tools\37.0.0\d8.bat"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$src = Join-Path $root "src"
$cls = Join-Path $root "classes"
$dex = Join-Path $root "out"
$jar = Join-Path $root "plugin.jar"

Remove-Item $cls, $dex, $jar -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $cls, $dex | Out-Null

$files = Get-ChildItem $src -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& javac --release 8 -nowarn -cp $AndroidJar -d $cls $files
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

Push-Location $cls
& jar cf $jar .
Pop-Location

& $D8 --min-api 30 --lib $AndroidJar --output $dex $jar
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }

$out = Join-Path $dex "classes.dex"
Move-Item $out (Join-Path $dex "plugin.dex") -Force
Write-Host "OK -> $(Join-Path $dex 'plugin.dex')  $((Get-Item (Join-Path $dex 'plugin.dex')).Length) bytes"

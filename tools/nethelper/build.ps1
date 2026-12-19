param(
  [string]$Sdk = $env:ANDROID_HOME,
  [string]$PlatformPk8 = "$PSScriptRoot\keys\platform.pk8",
  [string]$PlatformPem = "$PSScriptRoot\keys\platform.x509.pem",
  [string]$Out = "$PSScriptRoot\nethelper.apk"
)
# Build the tiny helper app with AOSP public platform testkey.
# Requires AOSP build/target/product/security/platform.pk8 + platform.x509.pem
# placed in tools/nethelper/keys/ (download from aosp-mirror/platform_build).
$ErrorActionPreference = "Stop"
if (!(Test-Path $PlatformPk8) -or !(Test-Path $PlatformPem)) {
  throw "Missing AOSP platform key files: $PlatformPk8 / $PlatformPem"
}
$root = $PSScriptRoot
$work = Join-Path $root "build"
if (Test-Path $work) { Remove-Item -Recurse -Force $work }
New-Item -ItemType Directory -Force -Path "$work\classes","$work\out" | Out-Null
$androidJar = Get-ChildItem "$Sdk\platforms" -Directory | Sort-Object Name -Descending |
  ForEach-Object { Join-Path $_.FullName "android.jar" } | Where-Object { Test-Path $_ } | Select-Object -First 1
if (!$androidJar) { throw "android.jar not found under $Sdk\platforms" }
$bt = Get-ChildItem "$Sdk\build-tools" -Directory | Sort-Object Name -Descending | Select-Object -First 1
$src = Join-Path $root "src\de\dsa\ford\otaflash\CmdReceiver.java"
& javac -encoding UTF-8 -source 8 -target 8 -classpath $androidJar -d "$work\classes" $src 2>$null
& "$($bt.FullName)\d8.bat" --release --lib $androidJar --output "$work\out" (Get-ChildItem "$work\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName })
& "$($bt.FullName)\aapt2.exe" link -o "$work\out\base.apk" --manifest "$root\AndroidManifest.xml" -I $androidJar
Copy-Item "$work\out\base.apk" "$work\out\unsigned.apk" -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$work\out\unsigned.apk", "Update")
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$work\out\classes.dex", "classes.dex") | Out-Null
$zip.Dispose()
& "$($bt.FullName)\zipalign.exe" -f -p 4 "$work\out\unsigned.apk" "$work\out\aligned.apk"
& "$($bt.FullName)\apksigner.bat" sign --key $PlatformPk8 --cert $PlatformPem --min-sdk-version 30 --v4-signing-enabled false --out $Out "$work\out\aligned.apk"
Write-Output "built $Out"

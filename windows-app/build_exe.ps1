<#
.SYNOPSIS
    Builds the standalone USB-Tether.exe Windows app with sing-box embedded.
#>
param(
    [string]$SingBoxVersion = "1.14.11"
)

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

$binDir = Join-Path $PSScriptRoot "bin"
$singboxExe = Join-Path $binDir "sing-box.exe"

if (-not (Test-Path $singboxExe)) {
    Write-Host "Downloading sing-box v$SingBoxVersion..." -ForegroundColor Cyan
    New-Item -ItemType Directory -Force -Path $binDir | Out-Null
    $zipUrl = "https://github.com/SagerNet/sing-box/releases/download/v$SingBoxVersion/sing-box-$SingBoxVersion-windows-amd64.zip"
    $zipPath = Join-Path $env:TEMP "sing-box-$SingBoxVersion-windows-amd64.zip"
    $extractDir = Join-Path $env:TEMP "sing-box-extract-$SingBoxVersion"

    Invoke-WebRequest -Uri $zipUrl -OutFile $zipPath
    if (Test-Path $extractDir) { Remove-Item -Recurse -Force $extractDir }
    Expand-Archive -Path $zipPath -DestinationPath $extractDir -Force
    $found = Get-ChildItem -Path $extractDir -Recurse -Filter "sing-box.exe" | Select-Object -First 1
    if (-not $found) { throw "sing-box.exe not found in downloaded archive." }
    Copy-Item -Path $found.FullName -Destination $singboxExe -Force
    Remove-Item -Force $zipPath
    Remove-Item -Recurse -Force $extractDir
}

Write-Host "Installing build dependencies..." -ForegroundColor Cyan
py -m pip install -r requirements-build.txt

if (-not (Test-Path (Join-Path $PSScriptRoot "usb_tether.ico"))) {
    throw "usb_tether.ico is missing from $PSScriptRoot"
}

Write-Host "Running unit tests..." -ForegroundColor Cyan
py -m unittest -v test_phase2.py

Write-Host "Building USB-Tether.exe..." -ForegroundColor Cyan
$distDir = Split-Path -Parent $PSScriptRoot
py -m PyInstaller `
    --noconfirm `
    --clean `
    --onefile `
    --noconsole `
    --uac-admin `
    --name "USB-Tether" `
    --icon "usb_tether.ico" `
    --add-data "usb_tether.ico;." `
    --add-data "bin\sing-box.exe;bin" `
    --distpath $distDir `
    app.py

Write-Host "Done! Output: $(Join-Path $distDir 'USB-Tether.exe')" -ForegroundColor Green

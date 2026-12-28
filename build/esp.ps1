param([Parameter(Mandatory=$true)][string]$Destination)
$ErrorActionPreference='Stop'
$ProgressPreference='SilentlyContinue'
[Net.ServicePointManager]::SecurityProtocol=[Net.SecurityProtocolType]::Tls12
$url='https://github.com/espressif/esptool/releases/download/v5.7.0/esptool-v5.7.0-windows-amd64.zip'
$sha='c97911246149141eab535b3a6dd5367cd3c16ba17098bce27ac6af780708c9e9'
$zip=Join-Path $PSScriptRoot 'esp32.zip'
Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $zip -TimeoutSec 1800
if ((Get-FileHash -Algorithm SHA256 -LiteralPath $zip).Hash -ne $sha) { throw 'esptool checksum mismatch' }
$extract=Join-Path $PSScriptRoot 'verified'
Expand-Archive -LiteralPath $zip -DestinationPath $extract -Force
$tool=Get-ChildItem -LiteralPath $extract -Recurse -File -Filter 'esptool.exe' | Select-Object -First 1
if (!$tool) { throw 'Missing esptool.exe' }
New-Item -ItemType Directory -Path $Destination -Force | Out-Null
Get-ChildItem -LiteralPath $tool.DirectoryName | Copy-Item -Destination $Destination -Recurse -Force

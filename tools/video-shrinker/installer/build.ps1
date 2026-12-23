# Builds the PC app and its setup into dist\SMBSyncShrinkerSetup.exe. Needs Rust and Inno Setup 6.7
# (winget install JRSoftware.InnoSetup).
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$version = (Select-String -Path "$root\Cargo.toml" -Pattern '^version = "(.+)"').Matches[0].Groups[1].Value
Push-Location $root
try { cargo build --release; if ($LASTEXITCODE) { throw 'cargo build failed' } } finally { Pop-Location }
$iscc = @("$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe", "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe") | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $iscc) { throw 'Inno Setup 6 not found' }
& $iscc /Q "/DAppVersion=$version" "$PSScriptRoot\setup.iss"
if ($LASTEXITCODE) { throw 'Inno Setup failed' }
Get-Item "$root\..\..\dist\SMBSyncShrinkerSetup.exe" | Select-Object Name, Length, LastWriteTime

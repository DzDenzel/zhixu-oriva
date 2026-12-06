param(
    [string]$Package = (Join-Path $PSScriptRoot '..\dist\plugin-focus-advice-0.1.0.unsigned.pljs'),
    [string]$Destination = (Join-Path $PSScriptRoot '..\dist\plugin-focus-advice-0.1.0.pljs'),
    [string]$Keystore,
    [string]$Alias = 'oriva-plugin-dev',
    [string]$JavaRoot = 'C:\Program Files\Java\jdk-21',
    [switch]$LoadHelpersOnly
)
$ErrorActionPreference = 'Stop'

function Move-SignedPackageArtifact {
    param(
        [Parameter(Mandatory = $true)][string]$StagedPath,
        [Parameter(Mandatory = $true)][string]$DestinationPath,
        [scriptblock]$ReplaceOperation = {
            param([string]$src, [string]$dst, [string]$bak)
            [System.IO.File]::Replace($src, $dst, $bak, $true)
        }
    )
    $resolvedDest = [System.IO.Path]::GetFullPath($DestinationPath)
    $resolvedStaged = [System.IO.Path]::GetFullPath($StagedPath)
    $destDir = Split-Path -Parent $resolvedDest
    if ([System.IO.File]::Exists($resolvedDest)) {
        $backup = Join-Path $destDir ('.bak-' + [guid]::NewGuid().ToString('N') + '.pljs')
        $replaced = $false
        try {
            & $ReplaceOperation $resolvedStaged $resolvedDest $backup
            $replaced = $true
        } finally {
            if ($replaced) {
                if ([System.IO.File]::Exists($backup)) {
                    [System.IO.File]::Delete($backup)
                }
            } elseif ([System.IO.File]::Exists($backup)) {
                if (-not [System.IO.File]::Exists($resolvedDest)) {
                    try {
                        [System.IO.File]::Move($backup, $resolvedDest)
                    } catch {
                        [Console]::Error.WriteLine("Replacement failed; backup preserved at: $backup")
                    }
                } else {
                    [Console]::Error.WriteLine("Replacement failed; backup preserved at: $backup")
                }
            }
        }
    } else {
        [System.IO.File]::Move($resolvedStaged, $resolvedDest)
    }
}

if ($LoadHelpersOnly) { return }

$officialCertSha256 = 'C5:9E:81:65:8F:31:08:29:B4:23:BE:24:2D:C3:28:B3:76:CB:CE:1B:C6:1C:1F:F2:31:31:61:12:41:2B:8C:44'
$thirdPartyCertSha256 = '71:DC:CF:31:C4:2D:EE:68:04:AA:18:20:0C:5B:E1:E3:7B:07:7C:59:9E:54:92:5F:DE:C9:21:F1:6E:4B:EF:67'
if ([string]::IsNullOrEmpty($env:ORIVA_PLUGIN_STOREPASS)) { throw 'Set ORIVA_PLUGIN_STOREPASS to the authorized signing password; it is never printed.' }
$usingDefaultKeystore = -not $PSBoundParameters.ContainsKey('Keystore')
$usingDefaultOfficial = $usingDefaultKeystore -and ($Alias -notin @('oriva-thirdparty-dev', 'planlock-thirdparty-dev'))
if ($usingDefaultKeystore) {
    $signingDirectory = Join-Path $PSScriptRoot '..\..\..\.plugin-signing'
    if ($Alias -in @('oriva-thirdparty-dev', 'planlock-thirdparty-dev')) {
        $Keystore = Join-Path $signingDirectory 'oriva-thirdparty-dev.p12'
        $legacyThirdparty = Join-Path $signingDirectory 'planlock-thirdparty-dev.p12'
        if ((-not (Test-Path -LiteralPath $Keystore -PathType Leaf)) -and
            (Test-Path -LiteralPath $legacyThirdparty -PathType Leaf)) {
            $Keystore = $legacyThirdparty
            if ($Alias -eq 'oriva-thirdparty-dev') {
                $Alias = 'planlock-thirdparty-dev'
            }
        }
    } else {
        $Keystore = Join-Path $signingDirectory 'oriva-plugin-dev.p12'
        $planlockKeystore = Join-Path $signingDirectory 'planlock-plugin-dev.p12'
        if ((-not (Test-Path -LiteralPath $Keystore -PathType Leaf)) -and
            (Test-Path -LiteralPath $planlockKeystore -PathType Leaf)) {
            $Keystore = $planlockKeystore
            if (-not $PSBoundParameters.ContainsKey('Alias')) {
                $Alias = 'planlock-plugin-dev'
            }
        }
    }
}
foreach ($path in @($Package, $Keystore)) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Required input is missing: $path" }
}
if ([System.IO.Path]::GetFullPath($Package) -eq [System.IO.Path]::GetFullPath($Destination)) { throw 'Output must differ from unsigned input.' }

$destDir = Split-Path -Parent $Destination
New-Item -ItemType Directory -Force -Path $destDir | Out-Null
$staged = Join-Path $destDir ('.tmp-' + [guid]::NewGuid().ToString('N') + '.pljs')
try {
    Copy-Item -LiteralPath $Package -Destination $staged -Force
    & (Join-Path $JavaRoot 'bin\jarsigner.exe') '-J-Duser.language=en' '-J-Duser.country=US' `
        -keystore $Keystore -storetype PKCS12 -storepass:env ORIVA_PLUGIN_STOREPASS -keypass:env ORIVA_PLUGIN_STOREPASS `
        -sigalg SHA256withRSA -digestalg SHA-256 $staged $Alias
    if ($LASTEXITCODE -ne 0) { throw "jarsigner failed: $LASTEXITCODE" }
    & (Join-Path $JavaRoot 'bin\jarsigner.exe') '-J-Duser.language=en' '-J-Duser.country=US' -verify -verbose -certs $staged
    if ($LASTEXITCODE -ne 0) { throw "jarsigner verification failed: $LASTEXITCODE" }
    if ($usingDefaultKeystore) {
        $expectedCertSha256 = if ($usingDefaultOfficial) { $officialCertSha256 } else { $thirdPartyCertSha256 }
        $kindLabel = if ($usingDefaultOfficial) { 'official' } else { 'third-party' }
        $certOutput = & (Join-Path $JavaRoot 'bin\keytool.exe') '-J-Duser.language=en' '-J-Duser.country=US' -printcert -jarfile $staged
        if ($LASTEXITCODE -ne 0) { throw "keytool printcert failed: $LASTEXITCODE" }
        $fingerprints = @($certOutput | ForEach-Object {
            if ($_ -match '^\s*SHA256:\s*([0-9A-Fa-f:]+)\s*$') { $Matches[1].ToUpperInvariant() }
        })
        if ($fingerprints.Count -eq 0 -or ($fingerprints | Where-Object { $_ -ne $expectedCertSha256 }).Count -gt 0) {
            throw "Default $kindLabel signing certificate fingerprint mismatch; expected $expectedCertSha256"
        }
    }
    Move-SignedPackageArtifact -StagedPath $staged -DestinationPath $Destination
} finally {
    if (Test-Path -LiteralPath $staged) {
        Remove-Item -LiteralPath $staged -Force -ErrorAction SilentlyContinue
    }
}
$file = Get-Item -LiteralPath $Destination
[ordered]@{ path = $file.FullName; bytes = $file.Length; sha256 = (Get-FileHash -LiteralPath $Destination -Algorithm SHA256).Hash;
    keystore = [System.IO.Path]::GetFullPath($Keystore); alias = $Alias } | ConvertTo-Json

#Requires -Version 7.0
# Repackage a signed Shijia debug APK with the two pinned MiniCPM-V 1B files.
[CmdletBinding()]
param(
    [string]$Apk = 'app/build/outputs/apk/debug/app-debug.apk',
    [string]$ModelDir = 'models/default',
    [string]$Output = 'dist/Shijia-Builtin.apk'
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
Set-StrictMode -Version Latest

function Invoke-PreviewTool([string]$Operation, [string]$Tool, [string[]]$Arguments) {
    $report = & $Tool @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw "$Operation failed (exit code $LASTEXITCODE)." }
    return $report
}

function Assert-PreviewSignature([string]$File, [string]$Expected) {
    $report = @(Invoke-PreviewTool 'APK signature verification' $java @(
        '-jar', $signer, 'verify', '--verbose', '--print-certs', $File
    ))
    if (!($report -match '^Number of signers: 1$') -or
        !($report -match "^Signer #1 certificate SHA-256 digest: $Expected$")) {
        throw 'The APK must be signed only by the current Android debug keystore.'
    }
}

function Add-PreviewEntry($Archive, [string]$Name, [IO.Stream]$Source, [IO.Compression.CompressionLevel]$Level) {
    try {
        $entry = $Archive.CreateEntry($Name, $Level)
        $stream = $entry.Open()
        try { $Source.CopyTo($stream, 1048576) } finally { $stream.Dispose() }
    } finally { $Source.Dispose() }
}

$sourceApk = [IO.Path]::GetFullPath($Apk, $PSScriptRoot)
$models = [IO.Path]::GetFullPath($ModelDir, $PSScriptRoot)
$destination = [IO.Path]::GetFullPath($Output, $PSScriptRoot)
if ($sourceApk -eq $destination -or (Test-Path -LiteralPath $destination)) {
    throw 'Choose a new output path. The input APK and existing files are never replaced.'
}
if (!(Test-Path -LiteralPath $sourceApk -PathType Leaf)) { throw 'Build the debug APK first.' }
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { $env:ANDROID_SDK_ROOT }
if (!$sdk -or !$env:JAVA_HOME) { throw 'Set ANDROID_HOME and JAVA_HOME before packaging.' }
$tools = Join-Path $sdk 'build-tools/35.0.0'
$java = Join-Path $env:JAVA_HOME 'bin/java.exe'
$keytool = Join-Path $env:JAVA_HOME 'bin/keytool.exe'
$aligner = Join-Path $tools 'zipalign.exe'
$aapt = Join-Path $tools 'aapt2.exe'
$signer = Join-Path $tools 'lib/apksigner.jar'
$androidHome = if ($env:ANDROID_USER_HOME) { $env:ANDROID_USER_HOME } else { Join-Path $HOME '.android' }
$keystore = Join-Path $androidHome 'debug.keystore'
foreach ($path in $java, $keytool, $aligner, $aapt, $signer, $keystore) {
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) { throw "Missing $([IO.Path]::GetFileName($path))." }
}
$manifest = @(Invoke-PreviewTool 'Manifest inspection' $aapt @('dump', 'badging', $sourceApk))
if (!($manifest -match "^package: name='cn\.bijia\.app(?:\.preview)?' ") -or !($manifest -match '^application-debuggable')) {
    throw 'Only a debuggable cn.bijia.app APK can be bundled.'
}

# Use the Android catalog as the single source of both file lengths and SHA-256 digests.
$catalog = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'app/src/main/java/cn/bijia/app/offline/ModelCatalog.kt') -Raw -Encoding utf8
$pattern = 'gguf\(\s*MINICPM_1B\s*,\s*"([A-Za-z0-9][A-Za-z0-9._+-]*\.gguf)"\s*,\s*([0-9_]+)L\s*,\s*"([0-9a-fA-F]{64})"\s*\)'
$files = @(
    foreach ($match in [regex]::Matches($catalog, $pattern)) {
        $name = $match.Groups[1].Value
        [pscustomobject]@{
            Name = $name
            Path = Join-Path $models $name
            Size = [long]($match.Groups[2].Value.Replace('_', ''))
            Hash = $match.Groups[3].Value
        }
    }
)
if ($files.Count -ne 2 -or $files[0].Name -eq $files[1].Name) { throw 'Expected two distinct MiniCPM-V 1B catalog files.' }

$parent = [IO.Path]::GetDirectoryName($destination)
$stage = Join-Path $parent ('.bundle-' + [guid]::NewGuid().ToString('N'))
$cert = Join-Path $stage 'debug.cer'
$raw = Join-Path $stage 'unsigned.apk'
$aligned = Join-Path $stage 'aligned.apk'
$signed = Join-Path $stage 'signed.apk'
[IO.Directory]::CreateDirectory($stage) | Out-Null
$previous = $env:SHIJIA_PREVIEW_DEBUG_PASS
try {
    # This is the standard Android debug key only. No release credential is read.
    $env:SHIJIA_PREVIEW_DEBUG_PASS = 'android'
    Invoke-PreviewTool 'Debug certificate export' $keytool @(
        '-exportcert', '-keystore', $keystore, '-alias', 'androiddebugkey',
        '-storepass:env', 'SHIJIA_PREVIEW_DEBUG_PASS', '-file', $cert
    ) | Out-Null
    $expected = (Get-FileHash -LiteralPath $cert -Algorithm SHA256).Hash
    Assert-PreviewSignature $sourceApk $expected
    foreach ($file in $files) {
        if (!(Test-Path -LiteralPath $file.Path -PathType Leaf) -or
            (Get-Item -LiteralPath $file.Path).Length -ne $file.Size -or
            (Get-FileHash -LiteralPath $file.Path -Algorithm SHA256).Hash -ne $file.Hash) {
            throw "Missing or incorrect MiniCPM-V 1B file: $($file.Name)."
        }
    }

    # Create mode streams large entries. Update mode can buffer an entire GGUF in memory.
    # Rebuilding also drops the old APK signing block outside the ZIP entries.
    $original = [IO.Compression.ZipFile]::OpenRead($sourceApk)
    try {
        $archive = [IO.Compression.ZipFile]::Open($raw, [IO.Compression.ZipArchiveMode]::Create)
        try {
            foreach ($entry in $original.Entries) {
                $name = $entry.FullName
                if ($name -match '^META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC)|SIG-[^/]+)$') { continue }
                if ($name -match '^assets/bundled/') { throw 'The source APK already contains a model bundle.' }
                $level = if ($entry.Length -eq $entry.CompressedLength -or $name -match '^(resources\.arsc|lib/[^/]+/[^/]+\.so)$') {
                    [IO.Compression.CompressionLevel]::NoCompression
                } else { [IO.Compression.CompressionLevel]::Optimal }
                Add-PreviewEntry $archive $name ($entry.Open()) $level
            }
            foreach ($file in $files) {
                Add-PreviewEntry $archive "assets/bundled/$($file.Name)" ([IO.File]::OpenRead($file.Path)) NoCompression
            }
        } finally { $archive.Dispose() }
    } finally { $original.Dispose() }

    Invoke-PreviewTool 'APK alignment' $aligner @('-P', '16', '4', $raw, $aligned) | Out-Null
    [IO.File]::Delete($raw)
    Invoke-PreviewTool 'Debug signing' $java @(
        '-jar', $signer, 'sign', '--ks', $keystore, '--ks-key-alias', 'androiddebugkey',
        '--ks-pass', 'env:SHIJIA_PREVIEW_DEBUG_PASS', '--key-pass', 'env:SHIJIA_PREVIEW_DEBUG_PASS',
        '--v4-signing-enabled', 'false', '--out', $signed, $aligned
    ) | Out-Null
    [IO.File]::Delete($aligned)
    Invoke-PreviewTool 'Signed APK alignment verification' $aligner @('-c', '-P', '16', '4', $signed) | Out-Null
    Assert-PreviewSignature $signed $expected
    $final = [IO.Compression.ZipFile]::OpenRead($signed)
    try {
        if (!$final.GetEntry('lib/arm64-v8a/libbijia_vision.so') -or !$final.GetEntry('assets/licenses/offline/NOTICE.txt')) {
            throw 'Missing native vision engine or third-party license notice.'
        }
        foreach ($file in $files) {
            $entry = $final.GetEntry("assets/bundled/$($file.Name)")
            if (!$entry -or $entry.Length -ne $file.Size -or $entry.CompressedLength -ne $file.Size -or
                ($entry.PSObject.Properties['CompressionMethod'] -and $entry.CompressionMethod.ToString() -ne 'Stored')) {
                throw "Missing, compressed or truncated model in APK: $($file.Name)."
            }
            $stream = $entry.Open()
            try { $hash = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash }
            finally { $stream.Dispose() }
            if ($hash -ne $file.Hash) { throw "SHA-256 mismatch in APK: $($file.Name)." }
        }
    } finally { $final.Dispose() }
    [IO.File]::Move($signed, $destination)
    Write-Output "Verified debug APK $([IO.Path]::GetFileName($destination))"
    Write-Output "SHA256 $((Get-FileHash -LiteralPath $destination -Algorithm SHA256).Hash.ToLowerInvariant())"
} finally {
    $env:SHIJIA_PREVIEW_DEBUG_PASS = $previous
    foreach ($temp in $cert, $raw, $aligned, $signed) { [IO.File]::Delete($temp) }
    [IO.Directory]::Delete($stage, $false)
}

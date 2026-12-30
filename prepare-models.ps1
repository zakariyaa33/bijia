#Requires -Version 7.0
# Download once for the desktop build, or verify the assets in the finished APK.
[CmdletBinding()]
param([string]$VerifyApk)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$catalog = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'app/src/main/java/cn/bijia/app/offline/ModelCatalog.kt') -Raw -Encoding utf8
$base = [regex]::Match($catalog, 'MINICPM_1B\s*=\s*"(https://huggingface\.co/openbmb/MiniCPM-V-4\.7-1B-gguf/resolve/[a-f0-9]{40})"').Groups[1].Value
$pattern = 'gguf\(\s*MINICPM_1B\s*,\s*"([A-Za-z0-9][A-Za-z0-9._+-]*\.gguf)"\s*,\s*([0-9_]+)L\s*,\s*"([0-9a-f]{64})"\s*\)'
$files = @(foreach ($item in [regex]::Matches($catalog, $pattern)) {
    [pscustomobject]@{
        Name = $item.Groups[1].Value
        Size = [long]$item.Groups[2].Value.Replace('_', '')
        Hash = $item.Groups[3].Value
    }
})
if (!$base -or $files.Count -ne 2 -or $files[0].Name -eq $files[1].Name) {
    throw 'Unexpected MiniCPM-V 1B catalog.'
}

if ($VerifyApk) {
    $apk = [IO.Compression.ZipFile]::OpenRead([IO.Path]::GetFullPath($VerifyApk, $PSScriptRoot))
    try {
        if (!$apk.GetEntry('lib/arm64-v8a/libbijia_vision.so') -or !$apk.GetEntry('assets/licenses/offline/NOTICE.txt')) {
            throw 'Missing ARM64 vision engine or model license notice.'
        }
        if (@($apk.Entries | Where-Object FullName -like 'assets/bundled/*.gguf').Count -ne 2) {
            throw 'Expected exactly two bundled model files.'
        }
        foreach ($file in $files) {
            $entry = $apk.GetEntry("assets/bundled/$($file.Name)")
            if (!$entry -or $entry.Length -ne $file.Size -or $entry.CompressedLength -ne $file.Size -or
                ($entry.PSObject.Properties['CompressionMethod'] -and $entry.CompressionMethod.ToString() -ne 'Stored')) {
                throw "Missing, compressed or incomplete model in APK ($($file.Name))."
            }
            $stream = $entry.Open()
            try { $hash = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash }
            finally { $stream.Dispose() }
            if ($hash -ne $file.Hash) { throw "Incorrect SHA-256 in APK ($($file.Name))." }
            Write-Output "Verified bundled $($file.Name) $hash"
        }
    } finally { $apk.Dispose() }
    return
}

$dir = Join-Path $PSScriptRoot 'models/default'
$cache = Join-Path $PSScriptRoot '.local'
[IO.Directory]::CreateDirectory($dir) | Out-Null
[IO.Directory]::CreateDirectory($cache) | Out-Null
foreach ($file in $files) {
    $path = Join-Path $dir $file.Name
    $partial = Join-Path $cache "$($file.Name).part"
    $pointer = $false
    if (Test-Path -LiteralPath $path) {
        $length = (Get-Item -LiteralPath $path).Length
        if ($length -eq $file.Size -and (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash -eq $file.Hash) {
            Write-Output "Verified local $($file.Name)"
            continue
        }
        # Only replace a matching LFS placeholder. Preserve other local files.
        $pointer = $length -lt 1024 -and (Get-Content -LiteralPath $path -Raw) -match
            "\Aversion https://git-lfs\.github\.com/spec/v1\r?\noid sha256:$($file.Hash)\r?\nsize $($file.Size)\s*\z"
        if (!$pointer) { throw "Unexpected local file. Check $path before retrying." }
    }
    if (!(Test-Path -LiteralPath $partial) -or (Get-Item -LiteralPath $partial).Length -lt $file.Size) {
        Write-Output "Downloading $($file.Name) ($($file.Size) bytes)"
        & curl.exe --fail --show-error --location --proto '=https' --proto-redir '=https' --retry 4 --continue-at - --connect-timeout 20 --speed-limit 2048 --speed-time 45 --output $partial "$base/$($file.Name)"
        if ($LASTEXITCODE -ne 0) { throw 'Download interrupted. Run prepare-models.ps1 again to resume.' }
    }
    if ((Get-Item -LiteralPath $partial).Length -ne $file.Size -or (Get-FileHash -LiteralPath $partial -Algorithm SHA256).Hash -ne $file.Hash) {
        throw "Invalid model. Check $partial before retrying."
    }
    [IO.File]::Move($partial, $path, $pointer)
    Write-Output "Verified and installed $($file.Name)"
}

#Requires -Version 7.0
# Windows personal release build. Keep .local/signing private.
# The password is encrypted with DPAPI for this Windows account.
[CmdletBinding()]
param([switch]$CheckOnly)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

function Assert-ToolResult([string]$operation) {
    if ($LASTEXITCODE -ne 0) { throw "$operation failed ($LASTEXITCODE)." }
}

function Assert-ShijiaSignature([string]$Apk) {
    # Public certificate shared by the original 0.1.0 and 0.1.1 releases.
    $expected = 'd8e7d406a6d8b3c22125ab6ecafb66ede09efc55649fa21592dcae3ef00f05af'
    $report = & "$jdk/bin/java.exe" -jar $signer verify --verbose --print-certs $Apk
    Assert-ToolResult 'Signature verification'
    if (!($report -match '^Number of signers: 1$') -or
        !($report -match "^Signer #1 certificate SHA-256 digest: ${expected}$")) {
        throw "Unexpected signing certificate for $Apk. Restore the original Shijia signing identity."
    }
    Write-Output "Original Shijia signing certificate verified: $expected"
}

Push-Location -LiteralPath $PSScriptRoot
try {
    $store = '.local/signing/shijia.p12'
    $wrapped = Join-Path $PSScriptRoot '.local/signing/password.dpapi'
    if (!(Test-Path -LiteralPath $store -PathType Leaf) -or !(Test-Path -LiteralPath $wrapped -PathType Leaf)) {
        throw 'Original signing identity missing. Restore shijia.p12 and password.dpapi. No new key will be generated.'
    }
    $jdk = if (Test-Path .local/jdk-17/bin/keytool.exe) { '.local/jdk-17' } else { $env:JAVA_HOME }
    $sdk = if (Test-Path .local/android-sdk/build-tools/35.0.0) { '.local/android-sdk' } else { $env:ANDROID_HOME }
    $tools = "$sdk/build-tools/35.0.0"
    $signer = "$tools/lib/apksigner.jar"
    foreach ($file in "$jdk/bin/keytool.exe", "$jdk/bin/java.exe", "$tools/aapt2.exe", "$tools/zipalign.exe", $signer) {
        if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing release tool $file" }
    }
    & .\prepare-models.ps1
    & .\build-local.ps1 --offline assembleRelease testDebugUnitTest
    Assert-ToolResult 'Release build or tests'
    & .\tools\tests\tls-client\run.ps1 -JdkHome $jdk

    $unsigned = 'app/build/outputs/apk/release/app-release-unsigned.apk'
    $manifest = & "$tools/aapt2.exe" dump badging $unsigned
    Assert-ToolResult 'Manifest inspection'
    if ($manifest -match '^application-debuggable' -or
        !($manifest -match "^package: name='cn\.bijia\.app' ") -or
        !($manifest -match "^launchable-activity: name='cn\.bijia\.app\.MainActivity'")) {
        throw 'Invalid release package or debuggable manifest.'
    }
    $line = $manifest | Where-Object { $_ -match '^package: ' } | Select-Object -First 1
    if ($line -notmatch "versionCode='([0-9]+)'") { throw 'Missing versionCode.' }
    $versionCode = [long]$Matches[1]
    if ($line -notmatch "versionName='([0-9]+\.[0-9]+\.[0-9]+)'") { throw 'Missing release version.' }
    $filename = "Shijia-$($Matches[1]).apk"
    $area = '.local/release'
    New-Item -ItemType Directory -Force -Path $area,'dist' | Out-Null
    # The last release before this guard was introduced. Allow rebuilding the
    # same version, but require an increasing code for a different release.
    $latestCode = 2L
    $latestName = 'Shijia-0.1.1.apk'
    foreach ($existing in Get-ChildItem -LiteralPath 'dist' -Filter 'Shijia-*.apk' -File) {
        $previousManifest = & "$tools/aapt2.exe" dump badging "dist/$($existing.Name)"
        Assert-ToolResult 'Previous release inspection'
        $previousLine = $previousManifest | Where-Object { $_ -match '^package: ' } | Select-Object -First 1
        if ($previousLine -notmatch "^package: name='cn\.bijia\.app' versionCode='([0-9]+)'") { continue }
        if ([long]$Matches[1] -gt $latestCode) {
            $latestCode = [long]$Matches[1]
            $latestName = $existing.Name
        }
    }
    if ($versionCode -lt $latestCode -or ($versionCode -eq $latestCode -and $filename -ne $latestName)) {
        throw "Increase versionCode above $latestCode for a new release."
    }
    $aligned = "$area/aligned.apk"
    $signed = "$area/signed.apk"
    & "$tools/zipalign.exe" -P 16 -f 4 $unsigned $aligned
    Assert-ToolResult 'APK alignment'

    $scope = [Security.Cryptography.DataProtectionScope]::CurrentUser
    $clear = [Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($wrapped), $null, $scope)
    $previous = $env:SHIJIA_LOCAL_SIGN_PASS
    try {
        $env:SHIJIA_LOCAL_SIGN_PASS = [Convert]::ToBase64String($clear)
        & "$jdk/bin/java.exe" -jar $signer sign --ks $store --ks-type PKCS12 --ks-key-alias shijia `
            --ks-pass env:SHIJIA_LOCAL_SIGN_PASS --key-pass env:SHIJIA_LOCAL_SIGN_PASS `
            --v4-signing-enabled false --out $signed $aligned
        Assert-ToolResult 'APK signing'
    } finally {
        $env:SHIJIA_LOCAL_SIGN_PASS = $previous
        [Array]::Clear($clear, 0, $clear.Length)
    }
    & "$tools/zipalign.exe" -c -P 16 4 $signed
    Assert-ToolResult 'Signed APK alignment check'
    Assert-ShijiaSignature $signed
    & .\tools\tests\check-display-dex.ps1 -Apk $signed
    & .\prepare-models.ps1 -VerifyApk $signed
    if ($CheckOnly) {
        Write-Output "Verified $filename (versionCode $versionCode). No release files changed."
        return
    }
    $output = "dist/$filename"
    Copy-Item -LiteralPath $signed -Destination $output -Force
    $hash = (Get-FileHash -LiteralPath $output -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($hash -ne (Get-FileHash -LiteralPath $signed -Algorithm SHA256).Hash) {
        throw 'APK copy verification failed.'
    }
    "$hash  $filename" | Set-Content -LiteralPath "$output.sha256" -Encoding ascii
    Write-Output "Verified $output"
    Write-Output "SHA256 $hash"
} finally {
    Pop-Location
}

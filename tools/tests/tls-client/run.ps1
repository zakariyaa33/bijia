# Standalone Windows test. Never resolves dependencies over the network.
param([string]$JdkHome, [string]$ConscryptJar)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$root = (Resolve-Path -LiteralPath "$PSScriptRoot/../../..").Path
if (!$JdkHome) {
    $JdkHome = if (Test-Path -LiteralPath "$root/.local/jdk-17/bin/java.exe") {
        "$root/.local/jdk-17"
    } else { $env:JAVA_HOME }
}
if (!$JdkHome) { throw 'Set JAVA_HOME or pass -JdkHome (JDK 17).' }
$jdk = (Resolve-Path -LiteralPath $JdkHome).Path

if (!$ConscryptJar) {
    foreach ($homePath in "$root/.local/gradle-home", $env:GRADLE_USER_HOME, "$HOME/.gradle") {
        if (!$homePath) { continue }
        $cache = "$homePath/caches/modules-2/files-2.1/org.conscrypt/conscrypt-openjdk-uber/2.5.2"
        if (!(Test-Path -LiteralPath $cache)) { continue }
        $ConscryptJar = Get-ChildItem -LiteralPath $cache -Recurse -File -Filter 'conscrypt-openjdk-uber-2.5.2.jar' |
            Select-Object -First 1 -ExpandProperty FullName
        if ($ConscryptJar) { break }
    }
}
if (!$ConscryptJar) { throw 'Pass -ConscryptJar pointing to conscrypt-openjdk-uber-2.5.2.jar.' }
$jar = (Resolve-Path -LiteralPath $ConscryptJar).Path
if ((Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash -ne 'EAF537D98E033D0F0451CD1B8CC74E02D7B55EC882DA63C88060D806BA89C348') {
    throw 'Unexpected Conscrypt artifact. The test is pinned to conscrypt-openjdk-uber 2.5.2.'
}

$run = [Guid]::NewGuid().ToString('N')
$scratch = [IO.Directory]::CreateDirectory("$root/.local/tls-client-test/$run").FullName
Push-Location -LiteralPath $scratch
try {
    & "$jdk/bin/javac.exe" -encoding UTF-8 --release 17 -proc:none -cp $jar -d . "$PSScriptRoot/OpaqueTestKey.java" "$PSScriptRoot/TlsClientProbe.java"
    if ($LASTEXITCODE -ne 0) { throw 'TLS test compilation failed.' }

    # Conscrypt 2.5.2 uses reflection for host verification on JDK 17.
    & "$jdk/bin/java.exe" '--add-opens=java.base/java.net=ALL-UNNAMED' '-Djava.io.tmpdir=.' -cp ".;$jar" TlsClientProbe
    if ($LASTEXITCODE -ne 0) { throw 'TLS client interoperability test failed.' }
} finally {
    Pop-Location
    # Windows keeps Conscrypt's extracted DLL locked until java.exe exits.
    foreach ($file in Get-ChildItem -LiteralPath $scratch -File) {
        if ($file.Name -match '^(OpaqueTestKey|TlsClientProbe)(\$\w+)?\.class$|^conscrypt_openjdk_jni-.*\.dll$') {
            Remove-Item -LiteralPath $file.FullName
        }
    }
    if (!(Get-ChildItem -LiteralPath $scratch -Force)) { Remove-Item -LiteralPath $scratch }
}

# Use the workspace toolchain if present, otherwise the standard Gradle wrapper.
$ErrorActionPreference = 'Stop'
$previous = @{}
foreach ($name in 'JAVA_HOME','ANDROID_HOME','GRADLE_USER_HOME','ANDROID_USER_HOME','ANDROID_SDK_ROOT','JAVA_TOOL_OPTIONS') {
    $previous[$name] = [Environment]::GetEnvironmentVariable($name,'Process')
}
Push-Location -LiteralPath $PSScriptRoot
try {
    $local = Join-Path $PSScriptRoot '.local'
    if (Test-Path -LiteralPath "$local/jdk-17/bin/java.exe") {
        $env:JAVA_HOME = "$local/jdk-17"
        # Keep JDK 17 selector sockets away from Windows 8.3 TEMP paths.
        $env:JAVA_TOOL_OPTIONS = ($env:JAVA_TOOL_OPTIONS + ' "-Djdk.net.unixdomain.tmpdir=' + $local + '"').Trim()
    }
    if (Test-Path -LiteralPath "$local/android-sdk/platforms/android-35/android.jar") {
        $env:ANDROID_HOME = "$local/android-sdk"
        $env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
        $env:ANDROID_USER_HOME = "$local/android-home"
    }
    if (Test-Path -LiteralPath "$local/gradle-home") {
        $env:GRADLE_USER_HOME = "$local/gradle-home"
    }
    if (!$args.Count) { $args = @('assembleDebug', 'testDebugUnitTest') }
    if (Test-Path -LiteralPath "$local/gradle-8.9/bin/gradle.bat") {
        & "$local/gradle-8.9/bin/gradle.bat" @args
    } else {
        & "$PSScriptRoot/gradlew.bat" @args
    }
    $result = $LASTEXITCODE
} finally {
    Pop-Location
    foreach ($name in $previous.Keys) {
        [Environment]::SetEnvironmentVariable($name,$previous[$name],'Process')
    }
}
exit $result

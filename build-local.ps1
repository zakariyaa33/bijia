# Use the workspace toolchain if present, otherwise the standard Gradle wrapper.
$ErrorActionPreference = 'Stop'
$previous = @{}
foreach ($name in 'JAVA_HOME','ANDROID_HOME','GRADLE_USER_HOME','ANDROID_USER_HOME','ANDROID_SDK_ROOT','JAVA_TOOL_OPTIONS') {
    $previous[$name] = [Environment]::GetEnvironmentVariable($name,'Process')
}
$buildRoot = $PSScriptRoot
$drive = $null
Push-Location -LiteralPath $PSScriptRoot
try {
    # CMake writes paths using the Windows code page, while AGP and Clang
    # expect UTF-8. Give just this build a short ASCII path to the project.
    if ($PSScriptRoot -match '[^\x00-\x7f]') {
        foreach ($letter in 'B','S','T','U','V','W','X','Y','Z') {
            if ([IO.Directory]::Exists("${letter}:\")) { continue }
            & subst.exe "${letter}:" $PSScriptRoot | Out-Null
            if ($LASTEXITCODE -eq 0) {
                $drive = "${letter}:"
                $buildRoot = "$drive\"
                Set-Location -LiteralPath $buildRoot
                break
            }
        }
        if (!$drive) { throw 'No free drive letter for the native Android build.' }
    }
    $local = Join-Path $buildRoot '.local'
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
    if ($drive -and $args -notcontains '--stop') { $args = @('--no-daemon') + $args }
    if (Test-Path -LiteralPath "$local/gradle-8.9/bin/gradle.bat") {
        & "$local/gradle-8.9/bin/gradle.bat" @args
    } else {
        & (Join-Path $buildRoot 'gradlew.bat') @args
    }
    $result = $LASTEXITCODE
} finally {
    Pop-Location
    if ($drive) { & subst.exe $drive /D | Out-Null }
    foreach ($name in $previous.Keys) {
        [Environment]::SetEnvironmentVariable($name,$previous[$name],'Process')
    }
}
exit $result

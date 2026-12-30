# Re-run the actual Android entry activity and Compose interactions in a Windows JVM.
# The test server is bound to loopback. No real shopping or API accounts are used.
[CmdletBinding()]
param([switch]$OnlineDependencies)

$ErrorActionPreference = "Stop"
Push-Location -LiteralPath $PSScriptRoot
try {
    $arguments = @(':app:testDebugUnitTest','--rerun')
    if (!$OnlineDependencies) { $arguments = @('--offline') + $arguments }
    & .\build-local.ps1 @arguments
    if ($LASTEXITCODE -ne 0) { throw "Android checks failed. See app/build/reports/tests/testDebugUnitTest/index.html" }
    $results = Get-ChildItem app/build/test-results/testDebugUnitTest/TEST-*.xml | ForEach-Object {
        ([xml](Get-Content -LiteralPath $_.FullName -Encoding UTF8 -Raw)).testsuite
    }
    $ui = $results | Where-Object { $_.name -eq 'cn.bijia.app.PhoneUiTest' }
    if (!$ui -or [int]$ui.tests -lt 12 -or [int]$ui.skipped -gt 0) { throw "Missing full UI run" }
    $results | Select-Object name,tests,failures,errors,skipped | Format-Table
    $screens = @('home','small-dark','summary','report','savings','direct','settings','models','saved','local-models')
    foreach ($screen in $screens) {
        $file = Get-Item -LiteralPath "app/build/phone-check/$screen.png"
        if ($file.Length -lt 1024) { throw "Screenshot is empty: $screen" }
    }
    Write-Output "Screenshots: $PSScriptRoot\app\build\phone-check"
    Write-Output "Report: $PSScriptRoot\app\build\reports\tests\testDebugUnitTest\index.html"
    if (Get-Command node -ErrorAction SilentlyContinue) {
        & node --test relay/server.test.mjs
        if ($LASTEXITCODE -ne 0) { throw "Relay checks failed." }
    } else { Write-Output 'Optional relay checks were skipped because Node.js is unavailable.' }
} finally {
    Pop-Location
}

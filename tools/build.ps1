$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
if (-not $env:JAVA_HOME) {
    $javaCommand = Get-Command java -ErrorAction SilentlyContinue
    if ($javaCommand) {
        $settings = & $javaCommand.Source -XshowSettings:properties -version 2>&1 | Out-String
        if ($settings -match '(?m)^\s*java\.home\s*=\s*(.+)$') {
            $env:JAVA_HOME = $Matches[1].Trim()
        }
    }
}
if (-not $env:JAVA_HOME -or -not (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/java.exe'))) {
    throw 'Set JAVA_HOME to a JDK 17 or newer installation.'
}
$sdkPath = Join-Path $PSScriptRoot 'android-sdk'
('sdk.dir=' + ($sdkPath -replace '\\', '/')) | Set-Content -LiteralPath (Join-Path $project 'local.properties') -Encoding ascii
$gradlePath = Join-Path $project 'gradlew.bat'
Push-Location $project
try {
    & $gradlePath --no-daemon :app:assembleDebug @args
    if ($LASTEXITCODE -ne 0) { throw 'Android build failed. See the Gradle output.' }
} finally { Pop-Location }

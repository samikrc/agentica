[CmdletBinding()]
param(
    [switch]$SkipBuild,
    [string]$JavaFxPlatform = "win",
    [string]$ReleaseOutput = ""
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$BackendDir = Split-Path -Parent $ScriptDir
$RepoRoot = Split-Path -Parent $BackendDir

if (-not $SkipBuild) {
    Write-Host "== Building fat jar and custom JRE (mvn package -DskipTests -Djavafx.platform=$JavaFxPlatform)..."
    Push-Location $BackendDir
    try {
        & mvn package -DskipTests "-Djavafx.platform=$JavaFxPlatform"
        if ($LASTEXITCODE -ne 0) {
            throw "ERROR: Maven package failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
    }
} else {
    Write-Host "== SkipBuild: reusing existing artifacts"
}

$jar = Get-ChildItem -LiteralPath (Join-Path $BackendDir "target") -Filter "agentica-backend-*.jar" |
    Where-Object { $_.Name -notlike "original-*" } |
    Sort-Object Name |
    Select-Object -First 1
if (-not $jar) {
    throw "ERROR: fat jar not found under $(Join-Path $BackendDir 'target')"
}

$customJre = Join-Path $BackendDir "target\customjre"
if (-not (Test-Path -LiteralPath (Join-Path $customJre "bin\java.exe"))) {
    & (Join-Path $ScriptDir "genCustomJRE.ps1") -Jar $jar.FullName
}

$version = ($jar.Name -replace '^agentica-backend-', '') -replace '\.jar$', ''
$arch = [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString().ToLowerInvariant()
if ($arch -eq "x64") { $arch = "x64" }
if ($arch -eq "arm64") { $arch = "arm64" }
$platform = "windows-$arch"

$distName = "agentica-$version-$platform"
$stageDir = Join-Path $BackendDir "target\release\$distName"
$zipOutput = if ([string]::IsNullOrWhiteSpace($ReleaseOutput)) {
    Join-Path $BackendDir "target\$distName.zip"
} else {
    [System.IO.Path]::GetFullPath($ReleaseOutput)
}

$jreVersion = "unknown"
$releaseFile = Join-Path $customJre "release"
if (Test-Path -LiteralPath $releaseFile) {
    $match = Select-String -LiteralPath $releaseFile -Pattern '^JAVA_VERSION="([^"]+)"' | Select-Object -First 1
    if ($match) { $jreVersion = $match.Matches[0].Groups[1].Value }
}

Write-Host "== Version:       $version"
Write-Host "== Platform:      $platform"
Write-Host "== Bundled JVM:   $jreVersion"

Remove-Item -LiteralPath $stageDir -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path (Join-Path $stageDir "backend\target") | Out-Null

Copy-Item -LiteralPath (Join-Path $RepoRoot "launch.bat") -Destination (Join-Path $stageDir "launch.bat")
Copy-Item -LiteralPath (Join-Path $RepoRoot "ui") -Destination (Join-Path $stageDir "ui") -Recurse
Copy-Item -LiteralPath $jar.FullName -Destination (Join-Path $stageDir "backend\target")
Copy-Item -LiteralPath $customJre -Destination (Join-Path $stageDir "backend\target\customjre") -Recurse

$buildInfo = @"
Agentica $version ($platform)
Built:       $([DateTime]::UtcNow.ToString("yyyy-MM-ddTHH:mm:ssZ"))
Bundled JVM: $jreVersion

The bundled JVM is frozen at build time. If this release is more than a few
months old, check https://openjdk.org/groups/vulnerability/advisories/ for
security fixes published since the build date before deploying it.
"@
Set-Content -LiteralPath (Join-Path $stageDir "BUILD-INFO.txt") -Value $buildInfo -Encoding UTF8

if (Test-Path -LiteralPath $zipOutput) {
    Remove-Item -LiteralPath $zipOutput -Force
}
Compress-Archive -LiteralPath $stageDir -DestinationPath $zipOutput -CompressionLevel Optimal
Remove-Item -LiteralPath $stageDir -Recurse -Force -ErrorAction SilentlyContinue

Write-Host "Release ready: $zipOutput"
Write-Host "Bundled JVM:   $jreVersion — verify it is current before shipping:"
Write-Host "               https://openjdk.org/groups/vulnerability/advisories/"

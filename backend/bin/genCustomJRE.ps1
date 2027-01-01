[CmdletBinding()]
param(
    [string]$Jar = ""
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$BackendDir = Split-Path -Parent $ScriptDir

if ([string]::IsNullOrWhiteSpace($Jar)) {
    $Jar = Join-Path $BackendDir "target\agentica-backend-1.0-SNAPSHOT.jar"
}
$Jar = [System.IO.Path]::GetFullPath($Jar)

$OutputDir = if ($env:CUSTOM_JRE_OUTPUT) {
    [System.IO.Path]::GetFullPath($env:CUSTOM_JRE_OUTPUT)
} else {
    Join-Path $BackendDir "target\customjre"
}
$AppDir = if ($env:CUSTOM_JRE_APP_DIR) {
    [System.IO.Path]::GetFullPath($env:CUSTOM_JRE_APP_DIR)
} else {
    Join-Path $BackendDir "target\app"
}
$ExtraModules = if ($env:CUSTOM_JRE_EXTRA_MODULES) { $env:CUSTOM_JRE_EXTRA_MODULES } else { "jdk.crypto.ec" }

if (-not (Test-Path -LiteralPath $Jar)) {
    throw "ERROR: fat jar not found: $Jar"
}

$JavaHome = $env:JAVA_HOME
if ([string]::IsNullOrWhiteSpace($JavaHome)) {
    $javaCommand = Get-Command java -ErrorAction Stop
    $JavaHome = Split-Path -Parent (Split-Path -Parent $javaCommand.Source)
}

$Java = Join-Path $JavaHome "bin\java.exe"
$Jdeps = Join-Path $JavaHome "bin\jdeps.exe"
$Jlink = Join-Path $JavaHome "bin\jlink.exe"
$JarTool = Join-Path $JavaHome "bin\jar.exe"

foreach ($tool in @($Java, $Jdeps, $Jlink, $JarTool)) {
    if (-not (Test-Path -LiteralPath $tool)) {
        throw "ERROR: required JDK tool not found: $tool"
    }
}

$jdepsVersion = (& $Jdeps --version 2>&1 | Out-String).Trim()
$jdkMajor = ($jdepsVersion -split '\.')[0]
$MultiRelease = if ($env:CUSTOM_JRE_MULTI_RELEASE) { $env:CUSTOM_JRE_MULTI_RELEASE } else { $jdkMajor }

Write-Host "Fat jar:      $Jar"
Write-Host "JDK:          $JavaHome (major $jdkMajor)"
Write-Host "Output JRE:   $OutputDir"
Write-Host "Extract dir:  $AppDir"
Write-Host "Extra modules:$ExtraModules"

Remove-Item -LiteralPath $AppDir -Recurse -Force -ErrorAction SilentlyContinue
Remove-Item -LiteralPath $OutputDir -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $AppDir | Out-Null

Push-Location $AppDir
try {
    & $JarTool xf $Jar
    if ($LASTEXITCODE -ne 0) {
        throw "ERROR: jar extraction failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$previousErrorAction = $ErrorActionPreference
$ErrorActionPreference = "Continue"
try {
    $jdepsOutput = & $Jdeps --print-module-deps --ignore-missing-deps --recursive --multi-release $MultiRelease $Jar 2>&1
} finally {
    $ErrorActionPreference = $previousErrorAction
}
$jdepsLines = @($jdepsOutput | ForEach-Object { "$_" })
$modules = ($jdepsLines | Where-Object { $_ -match '^[A-Za-z0-9_.]+(,[A-Za-z0-9_.]+)*$' } | Select-Object -Last 1)
if (-not $modules) {
    throw "ERROR: jdeps did not produce a module list:`n$($jdepsLines -join "`n")"
}
if (-not [string]::IsNullOrWhiteSpace($ExtraModules)) {
    $modules = "$modules,$ExtraModules"
}
$modules = (($modules -split ',') | Where-Object { $_ } | Select-Object -Unique) -join ','

Write-Host "Modules: $modules"
& $Jlink --add-modules $modules --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output $OutputDir
if ($LASTEXITCODE -ne 0) {
    throw "ERROR: jlink failed with exit code $LASTEXITCODE"
}

Write-Host "Custom JRE ready: $OutputDir"

param([string[]]$GradleArguments = @())

$ErrorActionPreference = 'Stop'

$projectRoot = Split-Path -Parent $PSScriptRoot
$signingRoot = Join-Path $env:LOCALAPPDATA 'NuankeSignV1'
$passwordFile = Join-Path $signingRoot 'pass.clixml'
$keystoreFile = Join-Path $signingRoot 'nuanke-v1.p12'

if (-not (Test-Path -LiteralPath $passwordFile) -or -not (Test-Path -LiteralPath $keystoreFile)) {
    throw 'Local release signing material is missing. See docs/RELEASING.md.'
}

$securePassword = Import-Clixml -LiteralPath $passwordFile
$credential = [pscredential]::new('nuanke', $securePassword)
$plainPassword = $credential.GetNetworkCredential().Password

try {
    $env:ANDROID_KEYSTORE_PATH = $keystoreFile
    $env:ANDROID_KEYSTORE_PASSWORD = $plainPassword
    $env:ANDROID_KEY_ALIAS = 'nuanke-v1'
    $env:ANDROID_KEY_PASSWORD = $plainPassword
    & (Join-Path $projectRoot 'gradlew.bat') testDebugUnitTest lintDebug assembleRelease @GradleArguments
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }
}
finally {
    Remove-Item Env:ANDROID_KEYSTORE_PATH -ErrorAction SilentlyContinue
    Remove-Item Env:ANDROID_KEYSTORE_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:ANDROID_KEY_ALIAS -ErrorAction SilentlyContinue
    Remove-Item Env:ANDROID_KEY_PASSWORD -ErrorAction SilentlyContinue
    $plainPassword = $null
}

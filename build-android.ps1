param(
    [Parameter(ValueFromRemainingArguments)]
    [string[]] $GradleArguments = @(':app:assembleDebug')
)

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\tools\ProjectOutputPath.ps1"
$projectTools = Join-Path $PSScriptRoot '.tools'
$privateJdk = Get-ChildItem -LiteralPath $projectTools -Directory -Filter 'jdk-17*' -ErrorAction SilentlyContinue |
    Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin\javac.exe') } |
    Sort-Object Name -Descending | Select-Object -First 1
$privateSdk = Join-Path $projectTools 'android-sdk'
$buildTemp = Get-ProjectOutputPath -Path '.tools\tmp\gradle' -Label 'Gradle temporary directory'
$gradleHome = $env:GRADLE_USER_HOME
if (!$gradleHome) { $gradleHome = '.tools\gradle-home' }
$gradleHome = Get-ProjectOutputPath -Path $gradleHome -Label 'GRADLE_USER_HOME'

$previousJavaHome = $env:JAVA_HOME
$previousAndroidHome = $env:ANDROID_HOME
$previousAndroidSdkRoot = $env:ANDROID_SDK_ROOT
$previousGradleHome = $env:GRADLE_USER_HOME
$previousTemp = $env:TEMP
$previousTmp = $env:TMP

Push-Location -LiteralPath $PSScriptRoot
try {
    New-Item -ItemType Directory -Path $buildTemp -Force | Out-Null
    $env:TEMP = $buildTemp
    $env:TMP = $buildTemp
    if ($privateJdk) { $env:JAVA_HOME = $privateJdk.FullName }
    if (Test-Path -LiteralPath $privateSdk) {
        $env:ANDROID_HOME = $privateSdk
        $env:ANDROID_SDK_ROOT = $privateSdk
    }
    $env:GRADLE_USER_HOME = $gradleHome

    & (Join-Path $PSScriptRoot 'gradlew.bat') @GradleArguments
    $buildExitCode = $LASTEXITCODE
} finally {
    Pop-Location
    $env:JAVA_HOME = $previousJavaHome
    $env:ANDROID_HOME = $previousAndroidHome
    $env:ANDROID_SDK_ROOT = $previousAndroidSdkRoot
    $env:GRADLE_USER_HOME = $previousGradleHome
    $env:TEMP = $previousTemp
    $env:TMP = $previousTmp
}

exit $buildExitCode

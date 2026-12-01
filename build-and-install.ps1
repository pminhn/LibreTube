<#
Builds the debug APK and installs it on the first connected ADB device.

Run from anywhere:
    powershell -ExecutionPolicy Bypass -File .\build-and-install.ps1

The first device reported as "device" by `adb devices` is used; no device ID is hard coded.
#>

$ErrorActionPreference = 'Stop'

function Set-JavaHome {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
        return
    }

    $java = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($java) {
        $env:JAVA_HOME = (Resolve-Path (Join-Path $java.Source '..\..')).Path
        return
    }

    $jdkRoot = Join-Path $env:USERPROFILE '.jdks'
    $jdk = Get-ChildItem $jdkRoot -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path (Join-Path $_.FullName 'bin\java.exe') } |
        Sort-Object Name -Descending |
        Select-Object -First 1

    if (-not $jdk) {
        throw 'JAVA_HOME is not set and no JDK with bin\java.exe was found.'
    }

    $env:JAVA_HOME = $jdk.FullName
}

function Set-AndroidHome {
    if ($env:ANDROID_HOME -and (Test-Path (Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'))) {
        return
    }

    $sdkRoot = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
    if (Test-Path (Join-Path $sdkRoot 'platform-tools\adb.exe')) {
        $env:ANDROID_HOME = $sdkRoot
        return
    }

    throw 'ANDROID_HOME is not set and no Android SDK was found in %LOCALAPPDATA%\Android\Sdk.'
}

function Get-AdbPath {
    $adb = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($adb) {
        return $adb.Source
    }

    $sdkAdb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
    if (Test-Path $sdkAdb) {
        return $sdkAdb
    }

    throw 'adb.exe was not found on PATH or in the Android SDK platform-tools directory.'
}

Push-Location $PSScriptRoot
try {
    Set-JavaHome
    Set-AndroidHome
    $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
    $env:ANDROID_SDK_ROOT = $env:ANDROID_HOME

    Write-Host "JAVA_HOME=$env:JAVA_HOME"
    Write-Host "ANDROID_HOME=$env:ANDROID_HOME"
    Write-Host 'Building app-debug.apk...'
    & .\gradlew.bat :app:assembleDebug
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle build failed with exit code $LASTEXITCODE"
    }

    $apk = Join-Path $PSScriptRoot 'app\build\outputs\apk\debug\app-debug.apk'
    if (-not (Test-Path $apk)) {
        throw "APK not found after build: $apk"
    }

    $adb = Get-AdbPath
    $deviceLines = & $adb devices | Where-Object { $_ -match '\s+device\s*$' }
    if (-not $deviceLines) {
        throw 'No connected ADB device in state "device" was found.'
    }

    $deviceId = (($deviceLines | Select-Object -First 1) -replace '\s+device\s*$', '').Trim()
    Write-Host "Installing on first connected device: $deviceId"
    & $adb -s $deviceId install -r -d $apk
    if ($LASTEXITCODE -ne 0) {
        throw "adb install failed on $deviceId with exit code $LASTEXITCODE"
    }

    Write-Host 'Build and install completed successfully.'
}
finally {
    Pop-Location
}

param(
    [Parameter(Mandatory = $true)][string]$ScrcpyDirectory,
    [string]$Serial
)
$ErrorActionPreference = 'Stop'
$adb = (Get-Command adb).Source
$sdk = $env:ANDROID_HOME
if (!$sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
if (!$Serial) {
    $devices = @(& $adb devices | Select-String -Pattern '^\S+\s+device$' | ForEach-Object { ($_ -split '\s+')[0] })
    if ($devices.Count -ne 1) { throw 'Connect exactly one authorized ADB device or pass -Serial explicitly.' }
    $Serial = $devices[0]
}
$status = & $adb -s $Serial shell dumpsys activity service com.interviewassistant.android/.PlaybackCaptureService
if (($status -join ' ') -match 'running=true.*source=BRIDGE') {
    & $adb -s $Serial shell am start -n com.interviewassistant.android/.MainActivity
    Write-Output 'Meeting bridge is already connected.'
    return
}
$server = Join-Path $ScrcpyDirectory 'scrcpy-server'
if (!(Test-Path -LiteralPath $server)) { throw 'Select the extracted scrcpy 5.0.1 directory.' }
$build = Join-Path $env:TEMP ('ia-relay-' + [guid]::NewGuid())
New-Item -ItemType Directory $build | Out-Null
& javac --release 8 -cp "$sdk/platforms/android-35/android.jar" -d $build "$PSScriptRoot/AudioBridgeRelay.java"
if ($LASTEXITCODE -ne 0) { throw 'Relay compilation failed.' }
& "$sdk/build-tools/35.0.0/d8.bat" --lib "$sdk/platforms/android-35/android.jar" --output "$build/relay.jar" "$build/AudioBridgeRelay.class"
if ($LASTEXITCODE -ne 0) { throw 'Relay dex conversion failed.' }
& $adb -s $Serial push $server /data/local/tmp/ia-scrcpy-server.jar
if ($LASTEXITCODE -ne 0) { throw 'Capture server push failed.' }
& $adb -s $Serial push "$build/relay.jar" /data/local/tmp/ia-relay.jar
if ($LASTEXITCODE -ne 0) { throw 'Relay push failed.' }
$common = @('-s', $Serial, 'shell')
$serverArgs = $common + @('CLASSPATH=/data/local/tmp/ia-scrcpy-server.jar', 'app_process', '/',
    'com.genymobile.scrcpy.Server', '5.0.1', 'scid=001a2b3c', 'video=false',
    'audio=true', 'control=false', 'audio_source=playback', 'audio_codec=raw',
    'raw_stream=true', 'tunnel_forward=true', 'cleanup=false')
$relayArgs = $common + @('CLASSPATH=/data/local/tmp/ia-relay.jar', 'app_process', '/', 'AudioBridgeRelay')
$serverProcess = Start-Process $adb -ArgumentList $serverArgs -WindowStyle Hidden -PassThru -RedirectStandardOutput "$build/server.log" -RedirectStandardError "$build/server-error.log"
$relayProcess = Start-Process $adb -ArgumentList $relayArgs -WindowStyle Hidden -PassThru -RedirectStandardOutput "$build/relay.log" -RedirectStandardError "$build/relay-error.log"
Start-Sleep -Seconds 2
if ($serverProcess.HasExited -or $relayProcess.HasExited) { throw "Bridge startup failed. See $build" }
& $adb -s $Serial shell am start -S -n com.interviewassistant.android/.MainActivity --ez audio_bridge true
for ($i = 0; $i -lt 15; $i++) {
    $status = & $adb -s $Serial shell dumpsys activity service com.interviewassistant.android/.PlaybackCaptureService
    if (($status -join ' ') -match 'running=true.*frames=[1-9]') { break }
    Start-Sleep -Milliseconds 500
}
if ($i -eq 15) { throw "No audio frames received. See $build" }
Write-Output "Bridge ready. Logs in $build"
Write-Output 'Tap Start Assist on the phone to enable transcription and answers.'

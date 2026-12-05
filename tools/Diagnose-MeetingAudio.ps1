param(
    [string]$Serial
)

$ErrorActionPreference = 'Stop'
$adbCommand = Get-Command adb -ErrorAction Stop
$adb = $adbCommand.Source
$deviceLines = @(& $adb devices -l | Select-Object -Skip 1 | Where-Object { $_ -match '\S+\s+device\b' })

if ([string]::IsNullOrWhiteSpace($Serial)) {
    if ($deviceLines.Count -ne 1) {
        throw 'Pass -Serial when zero or multiple authorized devices are connected.'
    }
    $Serial = ($deviceLines[0] -split '\s+')[0]
}

if (-not ($deviceLines | Where-Object { ($_ -split '\s+')[0] -eq $Serial })) {
    throw 'The requested serial is not an authorized connected device.'
}

function Invoke-DeviceRead([string[]]$Arguments) {
    $output = @(& $adb -s $Serial @Arguments 2>$null)
    if ($LASTEXITCODE -ne 0) {
        throw "Read-only adb command failed: adb $($Arguments -join ' ')"
    }
    return $output
}

$wifiAddresses = @(Invoke-DeviceRead @('shell', 'ip', '-o', '-4', 'addr', 'show', 'dev', 'wlan0', 'scope', 'global'))
$wifiConnected = $wifiAddresses.Count -gt 0
$connectivity = Invoke-DeviceRead @('shell', 'dumpsys', 'connectivity')
$wifiValidated = [bool]($connectivity | Where-Object { $_ -match 'Transports: WIFI' -and $_ -match 'VALIDATED' })
$wifiSwitch = (Invoke-DeviceRead @('shell', 'settings', 'get', 'global', 'wifi_on') | Select-Object -First 1).Trim()
$wirelessAdb = (Invoke-DeviceRead @('shell', 'settings', 'get', 'global', 'adb_wifi_enabled') | Select-Object -First 1).Trim()
$tlsPort = (Invoke-DeviceRead @('shell', 'getprop', 'service.adb.tls.port') | Select-Object -First 1).Trim()
$tlsEnabled = (Invoke-DeviceRead @('shell', 'getprop', 'persist.adb.tls_server.enable') | Select-Object -First 1).Trim()
$listenAddresses = (Invoke-DeviceRead @('shell', 'getprop', 'service.adb.listen_addrs') | Select-Object -First 1).Trim()

$mdnsOutput = @(& $adb mdns services 2>&1)
if ($LASTEXITCODE -ne 0) {
    throw 'Host adb could not query mDNS services.'
}
$mdnsServices = foreach ($line in $mdnsOutput) {
    if ($line -match '(_adb-tls-(?:connect|pairing)\._tcp).*?(\d+)\s*$') {
        [pscustomobject]@{ ServiceType = $Matches[1]; Port = $Matches[2] }
    }
}

$backend = 'default (EMBEDDED_ADB)'
try {
    $backendXml = Invoke-DeviceRead @('shell', 'run-as', 'com.interviewassistant.android', 'cat', 'shared_prefs/capture_backend.xml')
    foreach ($line in $backendXml) {
        if ($line -match '<string name="phone">(BRIDGE|EMBEDDED_ADB)</string>') {
            $backend = $Matches[1]
        }
    }
} catch {
    # No preference file means the app uses its default embedded ADB backend.
}

$packageInfo = Invoke-DeviceRead @('shell', 'dumpsys', 'package', 'com.interviewassistant.android')
$versionLine = $packageInfo | Select-String -Pattern '^\s*versionCode=' | Select-Object -First 1
$serviceInfo = @(& $adb -s $Serial shell dumpsys activity services com.interviewassistant.android 2>&1)
$captureServiceActive = [bool]($serviceInfo | Select-String -SimpleMatch 'com.interviewassistant.android/.PlaybackCaptureService')
$safeLogs = @(& $adb -s $Serial logcat -d -s AdbMdns:D EmbeddedAdbConnect:D 2>&1 | Select-Object -Last 40)

Write-Output 'Meeting audio read-only diagnostic'
Write-Output "Authorized device: $Serial"
Write-Output "Wi-Fi setting: $wifiSwitch; wlan0 IPv4 assigned: $($wifiConnected.ToString().ToLowerInvariant()); Wi-Fi network validated: $($wifiValidated.ToString().ToLowerInvariant())"
Write-Output "Wireless debugging setting: $wirelessAdb"
Write-Output "TLS listener property present: $([bool]$tlsPort)"
Write-Output "TLS server enable property: $(if ($tlsEnabled) { $tlsEnabled } else { '<empty>' })"
Write-Output "ADB listen address property present: $([bool]$listenAddresses)"
Write-Output "Host mDNS ADB service count: $(@($mdnsServices).Count)"
foreach ($service in $mdnsServices) {
    Write-Output "  $($service.ServiceType) port=$($service.Port)"
}
Write-Output "Application backend preference: $backend"
Write-Output "PlaybackCaptureService activity record present: $($captureServiceActive.ToString().ToLowerInvariant())"
Write-Output "Installed package: $($versionLine.Line.Trim())"
Write-Output 'Recent privacy-safe NSD/connection events:'
if ($safeLogs.Count -eq 0) {
    Write-Output '  <none>'
} else {
    $safeLogs | ForEach-Object {
        $safeLine = [regex]::Replace($_, '(?i)(?:\b\d{1,3}\.){3}\d{1,3}\b', '<address>')
        $safeLine = [regex]::Replace($safeLine, '(?i)(?:\b[0-9a-f]{1,4}:){2,}[0-9a-f:]{1,}\b', '<address>')
        $safeLine = [regex]::Replace($safeLine, '(?i)\b(?:port|target)=\d{1,5}', 'endpoint=<redacted>')
        Write-Output "  $safeLine"
    }
}
Write-Output 'No SSID, IP address, pairing identity, transcript, or PCM samples are printed or saved.'

param(
    [int]$Port = 5555,
    [string]$TargetMac = "cc-79-cf-8d-5a-b9"
)

$adb = "C:\platform-tools\adb.exe"
$stateFile = Join-Path $PSScriptRoot "tv_adb_state.json"

$state = @{ ip = "192.168.1.12"; port = $Port; mac = $TargetMac }
if (Test-Path $stateFile) {
    try {
        $loaded = Get-Content $stateFile -Raw | ConvertFrom-Json
        if ($loaded.ip) { $state.ip = $loaded.ip }
    } catch {}
}

function Test-AdbConnect([string]$ip, [int]$p) {
    $target = "${ip}:${p}"
    $out = & $adb connect $target 2>&1 | Out-String
    $devs = & $adb devices 2>&1 | Out-String
    if ($devs -match [regex]::Escape($target) + "\s+device") {
        return @{ Ok = $true; Target = $target; Out = $out.Trim() }
    }
    return @{ Ok = $false; Target = $target; Out = $out.Trim() }
}

function Find-IpByMac([string]$mac) {
    $norm = $mac.ToLower().Replace(":", "-")
    $arp = arp -a 2>&1 | Out-String
    if ($arp -match "(\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})\s+" + [regex]::Escape($norm)) {
        return $matches[1]
    }
    return $null
}

Write-Host "Trying saved TV address $($state.ip):$Port ..."
$res = Test-AdbConnect $state.ip $Port
if ($res.Ok) {
    Write-Host "CONNECTED: $($res.Target) (device)" -ForegroundColor Green
    exit 0
}

Write-Host "Saved IP failed ($($res.Out)). Checking ARP for MAC $TargetMac ..."
$foundIp = Find-IpByMac $TargetMac

if (-not $foundIp) {
    $localIp = (Get-NetIPAddress -AddressFamily IPv4 |
        Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' -and $_.InterfaceAlias -match 'Wi-Fi|Ethernet' } |
        Select-Object -First 1 -ExpandProperty IPAddress)
    if ($localIp) {
        $prefix = ($localIp -split '\.')[0..2] -join '.'
        Write-Host "Scanning ${prefix}.1-254 to refresh ARP..."
        $tasks = 1..254 | ForEach-Object {
            $p = New-Object System.Net.NetworkInformation.Ping
            $t = $p.SendPingAsync("${prefix}.$_", 350)
            [pscustomobject]@{ Ping = $p; Task = $t }
        }
        [void][System.Threading.Tasks.Task]::WhenAll(($tasks | ForEach-Object { $_.Task })).Wait(1500)
        $tasks | ForEach-Object { $_.Ping.Dispose() }
        $foundIp = Find-IpByMac $TargetMac
    }
}

if ($foundIp) {
    Write-Host "Found TV at $foundIp (MAC $TargetMac). Connecting..."
    $res2 = Test-AdbConnect $foundIp $Port
    if ($res2.Ok) {
        $state.ip = $foundIp
        $state | ConvertTo-Json | Set-Content -Path $stateFile -Encoding UTF8
        Write-Host "CONNECTED: $($res2.Target) (device)" -ForegroundColor Green
        exit 0
    } else {
        Write-Host "TV found at $foundIp, but ADB refused/failed: $($res2.Out)" -ForegroundColor Red
        exit 1
    }
}

Write-Host "TV (MAC $TargetMac) not found on the local network." -ForegroundColor Red
exit 1

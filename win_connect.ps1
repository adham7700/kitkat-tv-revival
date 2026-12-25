param(
    [ValidateSet("connect", "disconnect")][string]$Action = "connect",
    [string]$DeviceName = "JAC-55-TV",
    [int]$TimeoutSec = 12
)

$logPath = Join-Path $PSScriptRoot "win_connect.log"
function Log([string]$msg) {
    $line = "[{0}] {1}" -f (Get-Date -Format "HH:mm:ss.fff"), $msg
    Add-Content -Path $logPath -Value $line -Encoding UTF8
    Write-Host $line
}

if ($Action -eq "connect") {
    Set-Content -Path $logPath -Value "" -Encoding UTF8
}
Log "=== win_connect.ps1 Action=$Action DeviceName=$DeviceName Session=$([System.Diagnostics.Process]::GetCurrentProcess().SessionId) ==="

Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes

Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class WinClick {
    [DllImport("user32.dll")] public static extern bool SetCursorPos(int X, int Y);
    [DllImport("user32.dll")] public static extern void mouse_event(uint dwFlags, int dx, int dy, uint dwData, UIntPtr dwExtraInfo);
    public static void ClickAt(int x, int y) {
        SetCursorPos(x, y);
        System.Threading.Thread.Sleep(60);
        mouse_event(0x0002, 0, 0, 0, UIntPtr.Zero); // LEFTDOWN
        System.Threading.Thread.Sleep(40);
        mouse_event(0x0004, 0, 0, 0, UIntPtr.Zero); // LEFTUP
    }
}
'@

function Find-ElementByNameSubstring([System.Windows.Automation.AutomationElement]$root, [string]$pattern, [System.Windows.Automation.ControlType]$reqType = $null) {
    if (-not $root) { return $null }
    try {
        $all = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, [System.Windows.Automation.Condition]::TrueCondition)
        foreach ($el in $all) {
            try {
                if ($reqType -ne $null -and $el.Current.ControlType -ne $reqType) { continue }
                $n = $el.Current.Name
                if ($n -and $n -like $pattern) {
                    return $el
                }
            } catch {}
        }
    } catch {}
    return $null
}

function Invoke-UiaTarget([System.Windows.Automation.AutomationElement]$el) {
    $cur = $el
    $walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker
    for ($depth = 0; $depth -lt 5 -and $cur -ne $null; $depth++) {
        $patObj = $null
        if ($cur.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$patObj)) {
            ([System.Windows.Automation.InvokePattern]$patObj).Invoke()
            return "Invoked via InvokePattern on '$($cur.Current.Name)' ($($cur.Current.ControlType.ProgrammaticName))"
        }
        $selObj = $null
        if ($cur.TryGetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern, [ref]$selObj)) {
            ([System.Windows.Automation.SelectionItemPattern]$selObj).Select()
            return "Selected via SelectionItemPattern on '$($cur.Current.Name)' ($($cur.Current.ControlType.ProgrammaticName))"
        }
        $cur = $walker.GetParent($cur)
    }
    try {
        try { $el.SetFocus() } catch {}
        Start-Sleep -Milliseconds 100
        [System.Windows.Forms.SendKeys]::SendWait("{ENTER}")
        $r = $el.Current.BoundingRectangle
        if ($r.Width -gt 0 -and $r.Height -gt 0) {
            $cx = [int]($r.Left + ($r.Width / 2))
            $cy = [int]($r.Top + ($r.Height / 2))
            [WinClick]::ClickAt($cx, $cy)
            return "SetFocus + ENTER + ClickAt($cx, $cy) on '$($el.Current.Name)'"
        }
        return "SetFocus + ENTER on '$($el.Current.Name)'"
    } catch {}
    return $null
}

Log "Opening ms-settings-connectabledevices:devicediscovery ..."
try {
    Start-Process "ms-settings-connectabledevices:devicediscovery"
} catch {
    Log "Start-Process failed: $($_.Exception.Message)"
    exit 1
}

Start-Sleep -Seconds 3

if ($Action -eq "disconnect") {
    $deadline = (Get-Date).AddSeconds(6)
    $done = $false
    while ((Get-Date) -lt $deadline) {
        $btn = Find-ElementByNameSubstring ([System.Windows.Automation.AutomationElement]::RootElement) "Disconnect*"
        if ($btn) {
            $res = Invoke-UiaTarget $btn
            if ($res) {
                Log "Disconnect result: $res"
                $done = $true
                break
            }
        }
        Start-Sleep -Milliseconds 500
    }
    if (-not $done) { Log "Disconnect button not found in Connect pane." }
    exit 0
}

# Step 1b: Try WinRT ProjectionManager.GetDeviceSelector() + DeviceInformation.FindAllAsync
try {
    Add-Type -AssemblyName System.Runtime.WindowsRuntime
    $asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
        $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
    })[0]
    $null = [Windows.UI.ViewManagement.ProjectionManager, Windows.UI.ViewManagement, ContentType=WindowsRuntime]
    $null = [Windows.Devices.Enumeration.DeviceInformation, Windows.Devices.Enumeration, ContentType=WindowsRuntime]
    $sel = [Windows.UI.ViewManagement.ProjectionManager]::GetDeviceSelector()
    Log "WinRT ProjectionManager selector: $sel"
    $op = [Windows.Devices.Enumeration.DeviceInformation]::FindAllAsync($sel)
    $t = $asTask.MakeGenericMethod([Windows.Devices.Enumeration.DeviceInformationCollection]).Invoke($null, @($op))
    $ok = $t.Wait(6000)
    if ($ok -and $t.IsCompleted) {
        $foundWinRt = $false
        foreach ($d in $t.Result) {
            Log "WinRT device: $($d.Name) | $($d.Id)"
            if ($d.Name -like "*$DeviceName*") {
                $foundWinRt = $true
                Log "WinRT matched $DeviceName ($($d.Id)); StartProjectingAsync requires a UWP CoreWindow viewId, falling back to UIA Connect pane."
            }
        }
        if (-not $foundWinRt) {
            Log "WinRT ProjectionManager scan finished: $DeviceName not in collection yet."
        }
    } else {
        Log "WinRT FindAllAsync timed out."
    }
} catch {
    Log "WinRT check error: $($_.Exception.Message)"
}

# Step 1b fallback: UI Automation in the Connect pane
$deadline = (Get-Date).AddSeconds($TimeoutSec)
$clicked = $false
while ((Get-Date) -lt $deadline) {
    $target = Find-ElementByNameSubstring ([System.Windows.Automation.AutomationElement]::RootElement) "${DeviceName}, Category Display device*" ([System.Windows.Automation.ControlType]::Group)
    if ($target) {
        Log "UIA found element: '$($target.Current.Name)' type=$($target.Current.ControlType.ProgrammaticName)"
        $res = Invoke-UiaTarget $target
        if ($res) {
            Log "UIA action succeeded: $res"
            $clicked = $true
            break
        } else {
            Log "UIA found '$($target.Current.Name)' but could not click/invoke it."
        }
    }
    Start-Sleep -Milliseconds 600
}

if (-not $clicked) {
    Log "UIA could not find/invoke '$DeviceName' within ${TimeoutSec}s."
    exit 2
}
exit 0

@echo off
adb connect 192.168.1.11:5555 >nul 2>&1
powershell -NoProfile -Command "$j = Start-Job { adb -s 192.168.1.11:5555 shell '(/data/local/tmp/jac_wfd_daemon.sh </dev/null >/dev/null 2>&1 &); sleep 1' }; Start-Sleep -Seconds 3; Stop-Job $j -EA SilentlyContinue; Remove-Job $j -Force -EA SilentlyContinue"
echo JAC-55-TV Miracast daemon started (Win+K ready).

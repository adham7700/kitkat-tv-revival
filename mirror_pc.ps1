param(
    [string]$TvIp = "",
    [int]$TvPort = 49152,
    [int]$H264Port = 49153,
    [int]$AudioPort = 49154,
    [int]$MonitorIndex = 0,
    [ValidateSet("auto", "dda", "gdi")][string]$CaptureMode = "auto",
    [int]$Width = 1280,
    [int]$Height = 720,
    [int]$Fps = 30,
    [int]$BitrateKbps = 2500,
    [int]$DurationSec = 0,
    [string]$AudioDevice = "auto",
    [switch]$ListAudioDevices,
    [switch]$NoAudio,
    [switch]$TestPattern
)

Add-Type -AssemblyName System.Windows.Forms

if (($ListAudioDevices -or (-not $NoAudio -and -not $TestPattern)) -and -not ("JacWasapiLoopbackV2" -as [type])) {
    Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;

public sealed class JacWasapiLoopbackV2 : IDisposable {
    [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
    private class MMDeviceEnumerator {}

    [ComImport, Guid("0BD7A1BE-7A1A-44DB-8397-CC5392387B5E"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMDeviceCollection {
        int GetCount(out uint pcDevices);
        int Item(uint nDevice, out IMMDevice ppDevice);
    }

    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMDeviceEnumerator {
        int EnumAudioEndpoints(int dataFlow, int dwStateMask, out IMMDeviceCollection ppDevices);
        int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice ppEndpoint);
    }

    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMDevice {
        int Activate(ref Guid iid, int dwClsCtx, IntPtr pActivationParams, [MarshalAs(UnmanagedType.IUnknown)] out object ppInterface);
        int OpenPropertyStore(int stgmAccess, out IPropertyStore ppProperties);
        int GetId([MarshalAs(UnmanagedType.LPWStr)] out string ppstrId);
    }

    [ComImport, Guid("886d8eeb-8cf2-4446-8d02-cdba1dbdcf99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IPropertyStore {
        int GetCount(out uint cProps);
        int GetAt(uint iProp, out PROPERTYKEY pkey);
        int GetValue(ref PROPERTYKEY key, out PROPVARIANT pv);
    }

    [ComImport, Guid("C02216F6-8C67-4B5B-9D00-D008E73E0064"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioMeterInformation {
        int GetPeakValue(out float pfPeak);
        int GetMeteringChannelCount(out uint pnChannelCount);
        int GetChannelsPeakValues(uint u32ChannelCount, [Out, MarshalAs(UnmanagedType.LPArray)] float[] afPeakValues);
        int QueryHardwareSupport(out uint pdwHardwareSupportMask);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PROPERTYKEY { public Guid fmtid; public uint pid; }

    [StructLayout(LayoutKind.Explicit)]
    private struct PROPVARIANT {
        [FieldOffset(0)] public ushort vt;
        [FieldOffset(8)] public IntPtr pwszVal;
    }

    [ComImport, Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioClient {
        int Initialize(int ShareMode, int StreamFlags, long hnsBufferDuration, long hnsPeriodicity, IntPtr pFormat, ref Guid AudioSessionGuid);
        int GetBufferSize(out uint pNumBufferFrames);
        int GetStreamLatency(out long phnsLatency);
        int GetCurrentPadding(out uint pNumPaddingFrames);
        int IsFormatSupported(int ShareMode, IntPtr pFormat, out IntPtr ppClosestMatch);
        int GetMixFormat(out IntPtr ppDeviceFormat);
        int GetDevicePeriod(out long phnsDefaultDevicePeriod, out long phnsMinimumDevicePeriod);
        int Start(); int Stop(); int Reset(); int SetEventHandle(IntPtr eventHandle);
        int GetService(ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
    }

    [ComImport, Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioCaptureClient {
        int GetBuffer(out IntPtr ppData, out uint pNumFramesToRead, out uint pdwFlags, out ulong pu64DevicePosition, out ulong pu64QPCPosition);
        int ReleaseBuffer(uint NumFramesRead);
        int GetNextPacketSize(out uint pNumFramesInNextPacket);
    }

    public string DeviceName { get; private set; }
    public int SampleRate { get; private set; }
    public int Channels { get; private set; }
    public int BitsPerSample { get; private set; }
    public bool IsFloat { get; private set; }
    public string FfmpegFormat { get; private set; }
    public int FfmpegChannels { get; private set; }
    public string FormatLabel { get; private set; }
    public float PeakAmplitude { get; private set; }
    public long RealFramesCaptured { get; private set; }
    public long SilentFlagFrames { get; private set; }
    public long PaddedSilenceFrames { get; private set; }
    public long TotalFramesWritten { get; private set; }
    public string LastError { get; private set; }

    private IAudioClient _client;
    private IAudioCaptureClient _cap;
    private IntPtr _fmtPtr = IntPtr.Zero;
    private volatile bool _running;
    private Thread _thread;

    private static string GetFriendlyName(IMMDevice dev) {
        try {
            IPropertyStore ps;
            if (dev.OpenPropertyStore(0, out ps) >= 0 && ps != null) {
                var pk = new PROPERTYKEY { fmtid = new Guid("a45c254e-df1c-4efd-8020-67d146a850e0"), pid = 14 };
                PROPVARIANT pv;
                if (ps.GetValue(ref pk, out pv) >= 0 && pv.vt == 31 && pv.pwszVal != IntPtr.Zero)
                    return Marshal.PtrToStringUni(pv.pwszVal);
            }
        } catch {}
        return "Unknown Render Device";
    }

    private static float GetEndpointPeak(IMMDevice dev) {
        float maxPeak = 0f;
        try {
            Guid iidMeter = new Guid("C02216F6-8C67-4B5B-9D00-D008E73E0064");
            object obj;
            if (dev.Activate(ref iidMeter, 23, IntPtr.Zero, out obj) >= 0 && obj != null) {
                var meter = (IAudioMeterInformation)obj;
                for (int k = 0; k < 4; k++) {
                    float p;
                    if (meter.GetPeakValue(out p) >= 0 && p > maxPeak) maxPeak = p;
                    if (k < 3) Thread.Sleep(15);
                }
            }
        } catch {}
        return maxPeak;
    }

    public static string[] ListRenderDevices() {
        var result = new List<string>();
        var en = (IMMDeviceEnumerator)new MMDeviceEnumerator();
        string defId = null;
        try {
            IMMDevice defDev;
            if (en.GetDefaultAudioEndpoint(0, 1, out defDev) >= 0 && defDev != null) defDev.GetId(out defId);
        } catch {}

        IMMDeviceCollection col;
        Marshal.ThrowExceptionForHR(en.EnumAudioEndpoints(0, 1, out col));
        uint count;
        Marshal.ThrowExceptionForHR(col.GetCount(out count));
        for (uint i = 0; i < count; i++) {
            IMMDevice d;
            if (col.Item(i, out d) >= 0 && d != null) {
                string id; d.GetId(out id);
                string name = GetFriendlyName(d);
                float peak = GetEndpointPeak(d);
                string tag = (defId != null && string.Equals(id, defId, StringComparison.OrdinalIgnoreCase)) ? " [DEFAULT]" : "";
                result.Add(string.Format("[{0}] {1}{2}  (live peak={3:F4})", i, name, tag, peak));
            }
        }
        return result.ToArray();
    }

    public static void DrainStderrAsync(StreamReader reader, string logPath) {
        new Thread(() => {
            try {
                using (var sw = new StreamWriter(logPath, false)) {
                    string line;
                    while ((line = reader.ReadLine()) != null) { sw.WriteLine(line); sw.Flush(); }
                }
            } catch {}
        }) { IsBackground = true, Name = "JAC-FF-Stderr" }.Start();
    }

    public void Open(string deviceFilter) {
        var en = (IMMDeviceEnumerator)new MMDeviceEnumerator();
        IMMDevice dev = null;
        IMMDevice defDev = null;
        try {
            if (en.GetDefaultAudioEndpoint(0, 1, out defDev) < 0) en.GetDefaultAudioEndpoint(0, 0, out defDev);
        } catch {}

        bool isAuto = string.IsNullOrEmpty(deviceFilter) || deviceFilter.Equals("auto", StringComparison.OrdinalIgnoreCase);
        bool isDefault = !string.IsNullOrEmpty(deviceFilter) && deviceFilter.Equals("default", StringComparison.OrdinalIgnoreCase);

        if (isDefault) {
            dev = defDev;
        } else {
            IMMDeviceCollection col;
            Marshal.ThrowExceptionForHR(en.EnumAudioEndpoints(0, 1, out col));
            uint count;
            Marshal.ThrowExceptionForHR(col.GetCount(out count));
            if (isAuto) {
                float bestPeak = 0.0005f;
                IMMDevice bestDev = null;
                for (uint i = 0; i < count; i++) {
                    IMMDevice cand;
                    if (col.Item(i, out cand) >= 0 && cand != null) {
                        float p = GetEndpointPeak(cand);
                        if (p > bestPeak) { bestPeak = p; bestDev = cand; }
                    }
                }
                dev = (bestDev != null) ? bestDev : defDev;
            } else {
                var names = new List<string>();
                for (uint i = 0; i < count; i++) {
                    IMMDevice cand;
                    if (col.Item(i, out cand) >= 0 && cand != null) {
                        string nm = GetFriendlyName(cand);
                        names.Add(nm);
                        if (dev == null && nm.IndexOf(deviceFilter, StringComparison.OrdinalIgnoreCase) >= 0) dev = cand;
                    }
                }
                if (dev == null) throw new Exception("No active audio device matched '" + deviceFilter + "'. Available: " + string.Join("; ", names.ToArray()));
            }
        }

        if (dev == null) throw new Exception("No active Windows audio render device found.");
        DeviceName = GetFriendlyName(dev);

        Guid iidClient = new Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2");
        object obj;
        Marshal.ThrowExceptionForHR(dev.Activate(ref iidClient, 23, IntPtr.Zero, out obj));
        _client = (IAudioClient)obj;

        Marshal.ThrowExceptionForHR(_client.GetMixFormat(out _fmtPtr));
        ushort tag = (ushort)Marshal.ReadInt16(_fmtPtr, 0);
        Channels = (ushort)Marshal.ReadInt16(_fmtPtr, 2);
        SampleRate = Marshal.ReadInt32(_fmtPtr, 4);
        BitsPerSample = (ushort)Marshal.ReadInt16(_fmtPtr, 14);
        IsFloat = (tag == 3);
        if (tag == 0xFFFE) {
            byte[] g = new byte[16];
            Marshal.Copy(IntPtr.Add(_fmtPtr, 24), g, 0, 16);
            IsFloat = (new Guid(g) == new Guid("00000003-0000-0010-8000-00aa00389b71"));
        }

        FfmpegFormat = "s16le";
        FfmpegChannels = 2;
        FormatLabel = (IsFloat && BitsPerSample == 32) ? "f32->s16le" : ((!IsFloat && BitsPerSample == 16) ? "s16le" : (BitsPerSample + "bit->s16le"));

        Guid empty = Guid.Empty;
        Marshal.ThrowExceptionForHR(_client.Initialize(0, 0x00020000, 1000000, 0, _fmtPtr, ref empty));
        Guid iidCap = new Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317");
        object capObj;
        Marshal.ThrowExceptionForHR(_client.GetService(ref iidCap, out capObj));
        _cap = (IAudioCaptureClient)capObj;
    }

    public void Start(Stream outputStream) {
        _running = true;
        PeakAmplitude = 0f;
        RealFramesCaptured = 0; SilentFlagFrames = 0; PaddedSilenceFrames = 0; TotalFramesWritten = 0;
        LastError = null;
        Marshal.ThrowExceptionForHR(_client.Start());
        _thread = new Thread(() => Pump(outputStream)) { IsBackground = true, Name = "JAC-WASAPI" };
        _thread.Start();
    }

    private void Pump(Stream outStream) {
        bool nativeS16Stereo = (!IsFloat && BitsPerSample == 16 && Channels == 2);
        int outFrameBytes = 4;
        int srcFrameBytes = Channels * (BitsPerSample / 8);
        byte[] raw = new byte[65536];
        byte[] pcm = new byte[65536];
        byte[] silence = new byte[outFrameBytes * 480];
        long deadbandFrames = Math.Max(480, SampleRate / 50);
        var sw = Stopwatch.StartNew();
        long framesWritten = 0;

        try {
            while (_running) {
                uint pkt = 0;
                int hr = _cap.GetNextPacketSize(out pkt);
                if (hr < 0) { LastError = "GetNextPacketSize HR=0x" + hr.ToString("X8"); break; }

                if (pkt == 0) {
                    long missing = (long)(sw.Elapsed.TotalSeconds * SampleRate) - framesWritten;
                    if (missing > deadbandFrames) {
                        int maxFrames = silence.Length / outFrameBytes;
                        while (missing > 0 && _running) {
                            int chunkFrames = (int)Math.Min(missing, maxFrames);
                            outStream.Write(silence, 0, chunkFrames * outFrameBytes);
                            framesWritten += chunkFrames;
                            PaddedSilenceFrames += chunkFrames;
                            TotalFramesWritten = framesWritten;
                            missing -= chunkFrames;
                        }
                        outStream.Flush();
                    }
                    Thread.Sleep(5);
                    continue;
                }

                while (pkt > 0 && _running) {
                    IntPtr dataPtr; uint numFrames, flags; ulong devPos, qpcPos;
                    hr = _cap.GetBuffer(out dataPtr, out numFrames, out flags, out devPos, out qpcPos);
                    if (hr < 0) { LastError = "GetBuffer HR=0x" + hr.ToString("X8"); break; }
                    try {
                        int nFrames = (int)numFrames;
                        if (nFrames > 0) {
                            int outBytes = nFrames * outFrameBytes;
                            if ((flags & 0x2) != 0) {
                                if (pcm.Length < outBytes) pcm = new byte[outBytes];
                                Array.Clear(pcm, 0, outBytes);
                                SilentFlagFrames += nFrames;
                                outStream.Write(pcm, 0, outBytes);
                            } else if (nativeS16Stereo) {
                                if (raw.Length < outBytes) raw = new byte[outBytes];
                                Marshal.Copy(dataPtr, raw, 0, outBytes);
                                UpdatePeakInt16(raw, nFrames);
                                RealFramesCaptured += nFrames;
                                outStream.Write(raw, 0, outBytes);
                            } else {
                                int srcBytes = nFrames * srcFrameBytes;
                                if (raw.Length < srcBytes) raw = new byte[srcBytes];
                                if (pcm.Length < outBytes) pcm = new byte[outBytes];
                                Marshal.Copy(dataPtr, raw, 0, srcBytes);
                                ConvertToStereo16(raw, nFrames, pcm);
                                RealFramesCaptured += nFrames;
                                outStream.Write(pcm, 0, outBytes);
                            }
                            framesWritten += nFrames;
                            TotalFramesWritten = framesWritten;
                        }
                    } finally { _cap.ReleaseBuffer(numFrames); }
                    if (_cap.GetNextPacketSize(out pkt) < 0) break;
                }
                outStream.Flush();
            }
        } catch (Exception ex) { if (_running) LastError = ex.Message; }
    }

    private void UpdatePeakInt16(byte[] buf, int frames) {
        int samples = frames * Channels;
        float max = PeakAmplitude;
        for (int i = 0; i < samples; i++) {
            float v = Math.Abs((int)BitConverter.ToInt16(buf, i * 2)) / 32768.0f;
            if (v > max) max = v;
        }
        PeakAmplitude = max;
    }

    private void ConvertToStereo16(byte[] src, int frames, byte[] dst) {
        int ch = Channels; int bps = BitsPerSample / 8;
        for (int i = 0; i < frames; i++) {
            int baseOff = i * ch * bps;
            short sL = ReadSample16(src, baseOff);
            short sR = (ch > 1) ? ReadSample16(src, baseOff + bps) : sL;
            int d = i * 4;
            dst[d] = (byte)(sL & 0xFF); dst[d + 1] = (byte)((sL >> 8) & 0xFF);
            dst[d + 2] = (byte)(sR & 0xFF); dst[d + 3] = (byte)((sR >> 8) & 0xFF);
        }
    }

    private short ReadSample16(byte[] src, int off) {
        short s = 0;
        if (IsFloat && BitsPerSample == 32) {
            float f = BitConverter.ToSingle(src, off);
            if (float.IsNaN(f) || float.IsInfinity(f)) return 0;
            if (f > 1.0f) f = 1.0f; else if (f < -1.0f) f = -1.0f;
            float a = Math.Abs(f);
            if (a > PeakAmplitude) PeakAmplitude = a;
            return (short)(f * 32767.0f);
        }
        if (BitsPerSample == 32) s = (short)(BitConverter.ToInt32(src, off) >> 16);
        else if (BitsPerSample == 24) s = (short)((src[off + 2] << 8) | src[off + 1]);
        else if (BitsPerSample == 16) s = BitConverter.ToInt16(src, off);
        float amp = Math.Abs((int)s) / 32768.0f;
        if (amp > PeakAmplitude) PeakAmplitude = amp;
        return s;
    }

    public void Stop() {
        _running = false;
        if (_thread != null) { try { _thread.Join(500); } catch {} _thread = null; }
        if (_client != null) { try { _client.Stop(); } catch {} }
    }

    public void Dispose() {
        Stop();
        if (_fmtPtr != IntPtr.Zero) { Marshal.FreeCoTaskMem(_fmtPtr); _fmtPtr = IntPtr.Zero; }
        _cap = null; _client = null;
    }
}
'@
}

if ($ListAudioDevices) {
    Write-Host "Active Windows audio render endpoints:"
    [JacWasapiLoopbackV2]::ListRenderDevices() | ForEach-Object { Write-Host "  $_" }
    exit 0
}

if (-not $TvIp) {
    $stateFile = Join-Path $PSScriptRoot "tv_adb_state.json"
    if (Test-Path $stateFile) {
        try {
            $loaded = Get-Content $stateFile -Raw | ConvertFrom-Json
            if ($loaded.ip) { $TvIp = $loaded.ip }
        } catch {}
    }
    if (-not $TvIp) { $TvIp = "192.168.1.11" }
}

$ffmpeg = $null
$cmd = Get-Command ffmpeg -ErrorAction SilentlyContinue
if ($cmd) { $ffmpeg = $cmd.Source }
else {
    $link = Join-Path $env:LOCALAPPDATA "Microsoft\WinGet\Links\ffmpeg.exe"
    if (Test-Path $link) { $ffmpeg = $link }
    else {
        $found = Get-ChildItem (Join-Path $env:LOCALAPPDATA "Microsoft\WinGet\Packages") -Filter "ffmpeg.exe" -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($found) { $ffmpeg = $found.FullName }
    }
}
if (-not $ffmpeg) { Write-Error "ffmpeg.exe not found in PATH or WinGet packages."; exit 1 }

$screens = [System.Windows.Forms.Screen]::AllScreens
if ($MonitorIndex -lt 0 -or $MonitorIndex -ge $screens.Length) { $MonitorIndex = 0 }
$mon = $screens[$MonitorIndex].Bounds

$resolvedMode = $CaptureMode
if (-not $TestPattern -and $CaptureMode -eq "auto") {
    & $ffmpeg -hide_banner -loglevel error -init_hw_device "d3d11va:,vendor_id=0x8086" -filter_complex "ddagrab=output_idx=${MonitorIndex}:framerate=${Fps}:draw_mouse=1,hwdownload,format=bgra" -frames:v 1 -f null - 2>$null
    $resolvedMode = if ($LASTEXITCODE -eq 0) { "dda" } else { "gdi" }
}

$tvMirrorUrl = "http://${TvIp}:${TvPort}/mirror_h264"
$tvStopUrl = "http://${TvIp}:${TvPort}/stop"
$tcpTarget = "tcp://${TvIp}:${H264Port}?tcp_nodelay=1&send_buffer_size=131072"
$audioTarget = "tcp://${TvIp}:${AudioPort}?tcp_nodelay=1"

Write-Host "Waking H.264 mirror receiver on $tvMirrorUrl ..."
try {
    $resp = Invoke-WebRequest -Uri $tvMirrorUrl -Method POST -UseBasicParsing -TimeoutSec 5
    Write-Host "TV ready: $($resp.Content.Trim())"
} catch {
    Write-Error "Could not reach TV at $tvMirrorUrl : $($_.Exception.Message)"
    exit 1
}

$ffArgs = @("-hide_banner", "-loglevel", "warning", "-stats")
if ($TestPattern) {
    $ffArgs += @("-f", "lavfi", "-re", "-i", "testsrc2=size=${Width}x${Height}:rate=${Fps}", "-vf", "scale=${Width}:${Height}:flags=fast_bilinear", "-pix_fmt", "yuv420p")
    $modeLabel = "testsrc2"
} elseif ($resolvedMode -eq "dda") {
    $ffArgs += @("-init_hw_device", "d3d11va:,vendor_id=0x8086", "-filter_complex", "ddagrab=output_idx=${MonitorIndex}:framerate=${Fps}:draw_mouse=1,hwdownload,format=bgra,scale=${Width}:${Height}:flags=fast_bilinear,format=yuv420p")
    $modeLabel = "ddagrab"
} else {
    $gdiCrop = if ($screens.Length -gt 1) { @("-offset_x", "$($mon.X)", "-offset_y", "$($mon.Y)", "-video_size", "$($mon.Width)x$($mon.Height)") } else { @() }
    $ffArgs += @("-f", "gdigrab", "-framerate", "$Fps") + $gdiCrop + @("-i", "desktop", "-vf", "scale=${Width}:${Height}:flags=fast_bilinear", "-pix_fmt", "yuv420p")
    $modeLabel = "gdigrab"
}

if ($DurationSec -gt 0) { $ffArgs += @("-t", "$DurationSec") }
$ffArgs += @(
    "-c:v", "libx264", "-profile:v", "main", "-preset", "ultrafast", "-tune", "zerolatency",
    "-bf", "0", "-g", "120", "-b:v", "${BitrateKbps}k", "-maxrate", "${BitrateKbps}k", "-bufsize", "200k",
    "-x264-params", "repeat-headers=1:sliced-threads=0:scenecut=0:vbv-init=0.9",
    "-fps_mode", "cfr", "-r", "$Fps", "-flush_packets", "1", "-f", "h264", $tcpTarget
)

$wasapi = $null
$audioProc = $null
$audioErrLog = Join-Path $env:TEMP "jac_audio_ffmpeg.log"

if (-not $NoAudio) {
    try {
        if ($TestPattern) {
            $aArgs = @("-hide_banner", "-loglevel", "warning", "-f", "lavfi", "-re", "-i", "sine=frequency=440:sample_rate=48000")
            if ($DurationSec -gt 0) { $aArgs += @("-t", "$DurationSec") }
            $aArgs += @("-c:a", "aac", "-b:a", "128k", "-ar", "48000", "-ac", "2", "-flush_packets", "1", "-f", "adts", $audioTarget)
            $audioProc = Start-Process -FilePath $ffmpeg -ArgumentList $aArgs -NoNewWindow -PassThru
            Write-Host "Audio: sine 440Hz (48000Hz 2ch) -> AAC 128k (:$AudioPort)"
        } else {
            $wasapi = New-Object JacWasapiLoopbackV2
            $wasapi.Open($AudioDevice)
            $aArgs = "-hide_banner -loglevel warning -fflags nobuffer -probesize 32 -analyzeduration 0 -f $($wasapi.FfmpegFormat) -ar $($wasapi.SampleRate) -ac $($wasapi.FfmpegChannels) -i pipe:0 -c:a aac -b:a 128k -ar 48000 -ac 2 -flush_packets 1 -f adts `"$audioTarget`""
            $psi = New-Object System.Diagnostics.ProcessStartInfo
            $psi.FileName = $ffmpeg
            $psi.Arguments = $aArgs
            $psi.UseShellExecute = $false
            $psi.CreateNoWindow = $true
            $psi.RedirectStandardInput = $true
            $psi.RedirectStandardError = $true
            $audioProc = [System.Diagnostics.Process]::Start($psi)
            [JacWasapiLoopbackV2]::DrainStderrAsync($audioProc.StandardError, $audioErrLog)
            $wasapi.Start($audioProc.StandardInput.BaseStream)
            Start-Sleep -Milliseconds 150
            if ($audioProc.HasExited) {
                $errTxt = if (Test-Path $audioErrLog) { (Get-Content $audioErrLog -Raw) } else { "" }
                throw "Audio FFmpeg exited immediately (code $($audioProc.ExitCode)) $errTxt"
            }
            Write-Host "Audio: WASAPI Loopback ($($wasapi.DeviceName), $($wasapi.SampleRate)Hz $($wasapi.Channels)ch $($wasapi.FormatLabel)) -> AAC 128k (:$AudioPort)"
        }
    } catch {
        Write-Warning "Audio failed to start ($($_.Exception.Message))"
        if ($wasapi) { try { $wasapi.Dispose() } catch {}; $wasapi = $null }
        if ($audioProc -and -not $audioProc.HasExited) { try { $audioProc.Kill() } catch {} }
        $audioProc = $null
    }
} else {
    Write-Host "Audio: disabled (-NoAudio)"
}

Write-Host "Capture: $modeLabel | Encoder: libx264 (VBV 200k)"
Write-Host "Pushing ${Width}x${Height}@${Fps}fps (${BitrateKbps}k) -> $tcpTarget"
Write-Host "Press Ctrl+C to stop mirroring."

try {
    & $ffmpeg @ffArgs
} finally {
    Write-Host "Stopping mirror on TV..."
    if ($wasapi) {
        Write-Host ("Audio stats: realFrames={0} silentFlagFrames={1} paddedFrames={2} totalFrames={3} peak={4:F4}" -f $wasapi.RealFramesCaptured, $wasapi.SilentFlagFrames, $wasapi.PaddedSilenceFrames, $wasapi.TotalFramesWritten, $wasapi.PeakAmplitude)
        if ($wasapi.LastError) { Write-Warning "WASAPI error: $($wasapi.LastError)" }
        try { $wasapi.Dispose() } catch {}
    }
    if ($audioProc) {
        try { if ($audioProc.StartInfo.RedirectStandardInput) { $audioProc.StandardInput.BaseStream.Close() } } catch {}
        if (-not $audioProc.WaitForExit(1500)) { try { $audioProc.Kill() } catch {} }
    }
    if (-not $NoAudio -and -not $TestPattern -and (Test-Path $audioErrLog)) {
        $aErr = Get-Content $audioErrLog -Raw
        if ($aErr -and $aErr.Trim()) { Write-Host "[Audio FFmpeg log]`n$($aErr.Trim())" -ForegroundColor Yellow }
        Remove-Item $audioErrLog -Force -ErrorAction SilentlyContinue
    }
    try { Invoke-WebRequest -Uri $tvStopUrl -Method POST -UseBasicParsing -TimeoutSec 3 | Out-Null } catch {}
}

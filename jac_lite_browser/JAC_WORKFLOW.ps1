[CmdletBinding()]
param(
    [ValidateSet("Inspect", "Test", "Build", "Help")]
    [string]$Action = "Inspect"
)

$ErrorActionPreference = "Stop"

$ProjectRoot = $PSScriptRoot
$LogPath = Join-Path $env:USERPROFILE "Downloads\JAC_TEST_LOG.txt"
$JavaPath = Join-Path $ProjectRoot "app\src\main\java\com\jac\litebrowser\VideoActivity.java"
$GradlePath = Join-Path $ProjectRoot "gradlew.bat"

$TranscriptStarted = $false
$Failed = $false

function Get-ExactMatches {
    param(
        [string[]]$Lines,
        [string]$Anchor
    )

    $indexes = @()

    for ($i = 0; $i -lt $Lines.Count; $i++) {
        if ($Lines[$i].Trim() -ceq $Anchor) {
            $indexes += $i
        }
    }

    return $indexes
}

function Get-MethodRange {
    param(
        [string[]]$Lines,
        [string]$Signature
    )

    $starts = @(Get-ExactMatches -Lines $Lines -Anchor $Signature)

    if ($starts.Count -ne 1) {
        throw "Method signature expected once: $Signature ; found $($starts.Count)"
    }

    $start = $starts[0]
    $depth = 0
    $opened = $false

    for ($i = $start; $i -lt $Lines.Count; $i++) {
        $opens = ([regex]::Matches($Lines[$i], '\{')).Count
        $closes = ([regex]::Matches($Lines[$i], '\}')).Count

        if ($opens -gt 0) {
            $opened = $true
        }

        $depth += $opens
        $depth -= $closes

        if ($opened -and $depth -eq 0) {
            return [pscustomobject]@{
                Start = $start
                End = $i
            }
        }
    }

    throw "Could not find the closing brace for: $Signature"
}

function Assert-ExactlyOne {
    param(
        [string[]]$Lines,
        [string]$Anchor,
        [string]$Description
    )

    $matches = @(Get-ExactMatches -Lines $Lines -Anchor $Anchor)

    if ($matches.Count -ne 1) {
        throw "CHECK FAILED: $Description ; expected 1 match, found $($matches.Count)"
    }

    Write-Host ("PASS: {0} — line {1}" -f $Description, ($matches[0] + 1))
}

try {
    if (-not (Test-Path -LiteralPath $JavaPath -PathType Leaf)) {
        throw "VideoActivity.java not found: $JavaPath"
    }

    if (-not (Test-Path -LiteralPath $LogPath)) {
        New-Item -ItemType File -Path $LogPath -Force | Out-Null
    }

    try {
        Start-Transcript -LiteralPath $LogPath -Append -IncludeInvocationHeader | Out-Null
        $TranscriptStarted = $true
    }
    catch {
        Add-Content -LiteralPath $LogPath -Value ("TRANSCRIPT START ERROR: " + $_.Exception.Message)
        Write-Warning "Transcript could not start. Check log permissions."
    }

    Write-Host ""
    Write-Host "=================================================="
    Write-Host "JAC PROJECT WORKFLOW"
    Write-Host ("ACTION: " + $Action)
    Write-Host ("DATE: " + (Get-Date -Format "yyyy-MM-dd HH:mm:ss"))
    Write-Host ("PROJECT: " + $ProjectRoot)
    Write-Host "=================================================="

    switch ($Action) {

        "Help" {
            Write-Host ""
            Write-Host "AVAILABLE ACTIONS:"
            Write-Host "Inspect = Read-only project and source inspection"
            Write-Host "Test    = Read-only source anchor validation"
            Write-Host "Build   = Gradle assembleDebug"
            Write-Host ""
            Write-Host "Examples:"
            Write-Host '.\JAC_WORKFLOW.ps1 -Action Inspect'
            Write-Host '.\JAC_WORKFLOW.ps1 -Action Test'
            Write-Host '.\JAC_WORKFLOW.ps1 -Action Build'
        }

        "Inspect" {
            Write-Host ""
            Write-Host "=== FILE STATUS ==="

            foreach ($path in @($JavaPath, $GradlePath)) {
                if (Test-Path -LiteralPath $path -PathType Leaf) {
                    $item = Get-Item -LiteralPath $path
                    Write-Host ("FOUND: " + $item.FullName)
                    Write-Host ("SIZE: " + $item.Length)
                    Write-Host ("LAST MODIFIED: " + $item.LastWriteTime)
                }
                else {
                    Write-Host ("NOT FOUND: " + $path)
                }
            }

            $source = @(Get-Content -LiteralPath $JavaPath)

            Write-Host ""
            Write-Host "=== SOURCE ANCHOR COUNTS ==="

            $anchors = @(
                "prepareStartMs = System.currentTimeMillis();",
                "MediaPlayer mp = null;",
                'Log.d(TAG, "setDataSource uri=" + uriStr);',
                "mp.prepareAsync();",
                "if (rtkMode) {",
                "private void releaseMediaPlayerOnly() {",
                "mediaPlayer = null;",
                "if (mp != null) {",
                "public void run() {",
                "try { mp.release(); } catch (Exception ignored) {}"
            )

            foreach ($anchor in $anchors) {
                $matches = @(Get-ExactMatches -Lines $source -Anchor $anchor)

                Write-Host ""
                Write-Host ("ANCHOR: " + $anchor)
                Write-Host ("MATCH COUNT: " + $matches.Count)

                foreach ($lineIndex in $matches) {
                    Write-Host ("LINE {0}: {1}" -f ($lineIndex + 1), $source[$lineIndex].Trim())
                }
            }

            Write-Host ""
            Write-Host "=== RELEASE METHOD ==="

            $range = Get-MethodRange -Lines $source -Signature "private void releaseMediaPlayerOnly() {"

            for ($i = $range.Start; $i -le $range.End; $i++) {
                Write-Host ("{0}: {1}" -f ($i + 1), $source[$i])
            }

            Write-Host ""
            Write-Host "INSPECTION COMPLETE — NO SOURCE FILES MODIFIED"
        }

        "Test" {
            Write-Host ""
            Write-Host "=== READ-ONLY SOURCE VALIDATION ==="

            $source = @(Get-Content -LiteralPath $JavaPath)

            Assert-ExactlyOne $source "prepareStartMs = System.currentTimeMillis();" "Playback timing anchor"
            Assert-ExactlyOne $source "MediaPlayer mp = null;" "MediaPlayer declaration"
            Assert-ExactlyOne $source 'Log.d(TAG, "setDataSource uri=" + uriStr);' "Data source log anchor"
            Assert-ExactlyOne $source "mp.prepareAsync();" "prepareAsync anchor"
            Assert-ExactlyOne $source "if (rtkMode) {" "RTK mode anchor"

            $range = Get-MethodRange -Lines $source -Signature "private void releaseMediaPlayerOnly() {"
            $methodLines = @($source[$range.Start..$range.End])

            Assert-ExactlyOne $methodLines "if (mp != null) {" "Cleanup null check inside release method"
            Assert-ExactlyOne $methodLines "public void run() {" "Cleanup executor Runnable"
            Assert-ExactlyOne $methodLines "try { mp.release(); } catch (Exception ignored) {}" "Correct release call inside cleanup method"

            Write-Host ""
            Write-Host "ALL SOURCE CHECKS PASSED"
            Write-Host "NO SOURCE FILES MODIFIED"
            Write-Host "NO BUILD OR INSTALL PERFORMED"
        }

        "Build" {
            Write-Host ""
            Write-Host "=== ANDROID DEBUG BUILD ==="

            if (-not (Test-Path -LiteralPath $GradlePath -PathType Leaf)) {
                throw "Gradle wrapper not found: $GradlePath"
            }

            Push-Location $ProjectRoot

            try {
                $buildOutput = & $GradlePath "assembleDebug" "--console=plain" 2>&1
                $buildExitCode = $LASTEXITCODE

                foreach ($entry in $buildOutput) {
                    Write-Host $entry
                }

                Write-Host ("GRADLE EXIT CODE: " + $buildExitCode)

                if ($buildExitCode -ne 0) {
                    throw "Gradle build failed with exit code $buildExitCode"
                }

                Write-Host "BUILD SUCCESS"
            }
            finally {
                Pop-Location
            }
        }
    }

    Write-Host ""
    Write-Host "ACTION FINISHED"
}
catch {
    $Failed = $true

    Write-Host ""
    Write-Host "!!!!!!!!!!!!!!!! WORKFLOW ERROR !!!!!!!!!!!!!!!!"
    Write-Host $_.Exception.Message
    Write-Host $_.ScriptStackTrace
}
finally {
    if ($TranscriptStarted) {
        try {
            Stop-Transcript | Out-Null
        }
        catch {
            Write-Warning ("Could not stop transcript: " + $_.Exception.Message)
        }
    }
}

if ($Failed) {
    exit 1
}
else {
    exit 0
}

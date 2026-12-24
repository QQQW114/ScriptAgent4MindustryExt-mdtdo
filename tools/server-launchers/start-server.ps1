# ============================================================================
# MDT DO Cross-Platform Launcher Template (Windows PowerShell 5.1 / 7+)
# Copy this file and server.properties.example (as server.properties) into
# your isolated test server directory. No credentials or local paths included.
# Keep UTF-8 with BOM and ASCII quotes only (no fullwidth curly quotes).
# ============================================================================
[CmdletBinding()]
param(
    [switch]$DryRun,
    [string[]]$AppendCommand = @(),
    [switch]$Once,
    [switch]$Headless,
    [string]$PidFile = "",
    [string]$Jar = ""
)

$ErrorActionPreference = "Stop"

try {
    [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
    [Console]::InputEncoding = [System.Text.UTF8Encoding]::new($false)
} catch {
    # Ignore old consoles that do not support changing encodings.
}

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location -LiteralPath $Root

$ConfigPath = Join-Path $Root "server.properties"

function Read-ServerProperties {
    param([Parameter(Mandatory = $true)][string]$Path)

    if (!(Test-Path -LiteralPath $Path)) {
        throw "Config file not found: $Path (copy tools/server-launchers/server.properties.example to server.properties)"
    }

    $result = [ordered]@{}
    $lineNumber = 0

    foreach ($rawLine in Get-Content -LiteralPath $Path -Encoding UTF8) {
        $lineNumber++
        $line = $rawLine.Trim()

        if ($line.Length -eq 0 -or $line.StartsWith("#") -or $line.StartsWith(";")) {
            continue
        }

        $equals = $line.IndexOf("=")
        if ($equals -lt 0) {
            throw "Invalid config line $lineNumber, missing '=': $rawLine"
        }

        $key = $line.Substring(0, $equals).Trim()
        $value = $line.Substring($equals + 1).Trim()

        if ($key.Length -eq 0) {
            throw "Invalid config line $lineNumber, empty key: $rawLine"
        }

        if ($key -ieq "mdt.server.role") {
            if ($key -cne "mdt.server.role" -or $result.Contains($key)) {
                throw "Duplicate or noncanonical mdt.server.role in server.properties"
            }
        }
        $result[$key] = $value
    }

    return $result
}

function Get-ConfigValue {
    param(
        [Parameter(Mandatory = $true)][hashtable]$Config,
        [Parameter(Mandatory = $true)][string[]]$Names,
        [string]$Default = ""
    )

    foreach ($name in $Names) {
        if ($Config.Contains($name)) {
            return [string]$Config[$name]
        }
    }

    return $Default
}

function Is-Blank {
    param([AllowNull()][string]$Value)
    return [string]::IsNullOrWhiteSpace($Value)
}

function Test-TrueValue {
    param([AllowNull()][string]$Value)
    return $Value -match "^(?i:true|on|yes|1)$"
}

function Get-NonNegativeIntConfig {
    param(
        [Parameter(Mandatory = $true)][hashtable]$Config,
        [Parameter(Mandatory = $true)][string[]]$Names,
        [Parameter(Mandatory = $true)][int]$Default
    )

    $raw = Get-ConfigValue -Config $Config -Names $Names -Default ([string]$Default)
    $value = 0
    if (![int]::TryParse($raw, [ref]$value) -or $value -lt 0) {
        throw "Invalid non-negative integer for $($Names[0]): $raw"
    }
    return $value
}

function Add-Command {
    param(
        [System.Collections.Generic.List[string]]$List,
        [Parameter(Mandatory = $true)][string]$Command
    )

    $trimmed = $Command.Trim()
    if ($trimmed.Length -eq 0) { return }

    # Mindustry separates startup commands with ASCII commas; commas cannot be escaped safely here.
    if ($trimmed.Contains(",")) {
        throw "Startup command cannot contain ASCII comma ',': $trimmed`nUse a non-ASCII comma or remove it from server.properties."
    }

    $List.Add($trimmed) | Out-Null
}

function Add-MindustryConfig {
    param(
        [System.Collections.Generic.List[string]]$List,
        [Parameter(Mandatory = $true)][string]$ConfigName,
        [AllowNull()][string]$Value
    )

    if (Is-Blank $Value) { return }
    Add-Command -List $List -Command "config $ConfigName $Value"
}

function Split-SimpleArgs {
    param([AllowNull()][string]$Text)

    if (Is-Blank $Text) { return @() }
    return @($Text -split "\s+" | Where-Object { $_ -ne "" })
}

function Get-UniqueFilePath {
    param([Parameter(Mandatory = $true)][string]$Path)

    if (!(Test-Path -LiteralPath $Path)) {
        return $Path
    }

    $dir = Split-Path -Parent $Path
    $fileName = [System.IO.Path]::GetFileNameWithoutExtension($Path)
    $ext = [System.IO.Path]::GetExtension($Path)
    $index = 1
    do {
        $candidate = Join-Path $dir ("{0}-{1}{2}" -f $fileName, $index, $ext)
        $index++
    } while (Test-Path -LiteralPath $candidate)

    return $candidate
}

function Save-MindustryRunLog {
    param(
        [Parameter(Mandatory = $true)][string]$LogsDir,
        [Parameter(Mandatory = $true)][string]$Label,
        [Parameter(Mandatory = $true)][datetime]$Timestamp,
        [switch]$MoveCurrent
    )

    $currentLog = Join-Path $LogsDir "log-0.txt"
    if (!(Test-Path -LiteralPath $currentLog)) {
        return $null
    }

    $item = Get-Item -LiteralPath $currentLog
    if ($item.Length -le 0) {
        if ($MoveCurrent) {
            Remove-Item -LiteralPath $currentLog -Force -ErrorAction SilentlyContinue
        }
        return $null
    }

    $lastLog = Join-Path $LogsDir "last.log"
    Copy-Item -LiteralPath $currentLog -Destination $lastLog -Force

    $historyDir = Join-Path (Join-Path $LogsDir "history") ($Timestamp.ToString("yyyy-MM-dd"))
    New-Item -ItemType Directory -Force -Path $historyDir | Out-Null
    $archivePath = Get-UniqueFilePath (Join-Path $historyDir ("{0}-{1}.log" -f $Label, $Timestamp.ToString("yyyy-MM-dd_HH-mm-ss")))

    if ($MoveCurrent) {
        Move-Item -LiteralPath $currentLog -Destination $archivePath -Force
    } else {
        Copy-Item -LiteralPath $currentLog -Destination $archivePath -Force
    }

    return $archivePath
}

function Test-WarningErrorLogLine {
    param([AllowNull()][string]$Line)

    if ($null -eq $Line) { return $false }

    return $Line -match '(?i)(^\s*(?:ERROR|SEVERE|WARN(?:ING)?)\b|\[(?:E|W)\]|错误|严重|警告|Unresolved reference|Exception\b|加载失败|无法启用|编译失败|\bfailed\b|\bfailure\b)'
}

function Test-StackTraceLine {
    param([AllowNull()][string]$Line)

    if ($null -eq $Line) { return $false }

    return $Line -match '^\s*(?:at\s+|Caused by:|Suppressed:|\.\.\.\s+\d+\s+more)'
}

function Write-WarningErrorLog {
    param(
        [Parameter(Mandatory = $true)][string]$SourcePath,
        [Parameter(Mandatory = $true)][string]$DestinationPath
    )

    $destinationDir = Split-Path -Parent $DestinationPath
    if (!(Is-Blank $destinationDir)) {
        New-Item -ItemType Directory -Force -Path $destinationDir | Out-Null
    }

    if (!(Test-Path -LiteralPath $SourcePath)) {
        [System.IO.File]::WriteAllText($DestinationPath, "", [System.Text.UTF8Encoding]::new($false))
        return 0
    }

    $lines = [System.Collections.Generic.List[string]]::new()
    $includeStackTrace = $false

    foreach ($line in Get-Content -LiteralPath $SourcePath -Encoding UTF8) {
        if (Test-WarningErrorLogLine $line) {
            $lines.Add([string]$line) | Out-Null
            $includeStackTrace = $line -match '(?i)(ERROR|SEVERE|错误|严重|Exception\b|Unresolved reference|加载失败|无法启用|编译失败|\bfailed\b|\bfailure\b)'
            continue
        }

        if ($includeStackTrace -and (Test-StackTraceLine $line)) {
            $lines.Add([string]$line) | Out-Null
            continue
        }

        if ([string]::IsNullOrWhiteSpace([string]$line) -or [string]$line -match '^\S') {
            $includeStackTrace = $false
        }
    }

    if ($lines.Count -gt 0) {
        [System.IO.File]::WriteAllLines($DestinationPath, $lines, [System.Text.UTF8Encoding]::new($false))
    } else {
        [System.IO.File]::WriteAllText($DestinationPath, "", [System.Text.UTF8Encoding]::new($false))
    }

    return $lines.Count
}

function Get-ScriptLoadLogsDir {
    param([Parameter(Mandatory = $true)][string]$LogsDir)
    return (Join-Path $LogsDir "script-load")
}

function New-JavaLoggingConfig {
    param([Parameter(Mandatory = $true)][string]$LogsDir)

    $scriptLogsDir = Get-ScriptLoadLogsDir -LogsDir $LogsDir
    New-Item -ItemType Directory -Force -Path $scriptLogsDir | Out-Null

    # Keep relative ASCII path so java.util.logging works reliably under non-ASCII directories.
    $configPath = Join-Path $scriptLogsDir "java-logging.properties"
    $content = @'
handlers=java.util.logging.ConsoleHandler,java.util.logging.FileHandler
.level=INFO
java.util.logging.ConsoleHandler.level=INFO
java.util.logging.ConsoleHandler.formatter=java.util.logging.SimpleFormatter
java.util.logging.ConsoleHandler.encoding=UTF-8
java.util.logging.FileHandler.level=ALL
java.util.logging.FileHandler.pattern=config/logs/script-load/current.log
java.util.logging.FileHandler.append=false
java.util.logging.FileHandler.formatter=java.util.logging.SimpleFormatter
java.util.logging.FileHandler.encoding=UTF-8
java.util.logging.SimpleFormatter.format=[%1$tF | %1$tT | %4$s] [%3$s] %5$s%6$s%n
'@
    [System.IO.File]::WriteAllText($configPath, $content + [Environment]::NewLine, [System.Text.UTF8Encoding]::new($false))
    return $configPath
}

function Save-ScriptLoadRunLog {
    param(
        [Parameter(Mandatory = $true)][string]$LogsDir,
        [Parameter(Mandatory = $true)][string]$Label,
        [Parameter(Mandatory = $true)][datetime]$Timestamp,
        [switch]$MoveCurrent
    )

    $scriptLogsDir = Get-ScriptLoadLogsDir -LogsDir $LogsDir
    New-Item -ItemType Directory -Force -Path $scriptLogsDir | Out-Null
    Remove-Item -LiteralPath (Join-Path $scriptLogsDir "current.log.lck") -Force -ErrorAction SilentlyContinue

    $currentLog = Join-Path $scriptLogsDir "current.log"
    if (!(Test-Path -LiteralPath $currentLog)) {
        return $null
    }

    $item = Get-Item -LiteralPath $currentLog
    if ($item.Length -le 0) {
        [System.IO.File]::WriteAllText((Join-Path $scriptLogsDir "last.log"), "", [System.Text.UTF8Encoding]::new($false))
        [System.IO.File]::WriteAllText((Join-Path $scriptLogsDir "last-error.log"), "", [System.Text.UTF8Encoding]::new($false))
        if ($MoveCurrent) {
            Remove-Item -LiteralPath $currentLog -Force -ErrorAction SilentlyContinue
        }
        return $null
    }

    $lastScriptLog = Join-Path $scriptLogsDir "last.log"
    Copy-Item -LiteralPath $currentLog -Destination $lastScriptLog -Force

    $historyDir = Join-Path (Join-Path $scriptLogsDir "history") ($Timestamp.ToString("yyyy-MM-dd"))
    New-Item -ItemType Directory -Force -Path $historyDir | Out-Null
    $archivePath = Get-UniqueFilePath (Join-Path $historyDir ("script-load-{0}-{1}.log" -f $Label, $Timestamp.ToString("yyyy-MM-dd_HH-mm-ss")))

    if ($MoveCurrent) {
        Move-Item -LiteralPath $currentLog -Destination $archivePath -Force
    } else {
        Copy-Item -LiteralPath $currentLog -Destination $archivePath -Force
    }

    $lastErrorLog = Join-Path $scriptLogsDir "last-error.log"
    $issueCount = Write-WarningErrorLog -SourcePath $lastScriptLog -DestinationPath $lastErrorLog
    $errorArchivePath = $null
    if ($issueCount -gt 0) {
        $errorArchivePath = Get-UniqueFilePath (Join-Path $historyDir ("script-error-{0}-{1}.log" -f $Label, $Timestamp.ToString("yyyy-MM-dd_HH-mm-ss")))
        Copy-Item -LiteralPath $lastErrorLog -Destination $errorArchivePath -Force
    }

    return [pscustomobject]@{
        ScriptArchive = $archivePath
        ErrorArchive  = $errorArchivePath
        IssueCount    = $issueCount
    }
}

# ===================== Console Output Forwarding =====================
# Read raw UTF-8 byte streams asynchronously to persist clean lines to console-*.log
# without PowerShell 5.1 pipeline CR splitting or JLine prompt spam, and keep stdin
# open in -Headless mode so JLine does not exit on EOF.

function ConvertTo-NativeCommandLineArgument {
    param([AllowEmptyString()][string]$Argument)

    if ($null -eq $Argument -or $Argument.Length -eq 0) { return '""' }
    if ($Argument -notmatch '[\s"]') { return $Argument }

    $builder = New-Object System.Text.StringBuilder
    $null = $builder.Append('"')
    $backslashes = 0
    foreach ($ch in $Argument.ToCharArray()) {
        if ($ch -eq [char]'\') {
            $backslashes++
            continue
        }
        if ($ch -eq [char]'"') {
            if ($backslashes -gt 0) { $null = $builder.Append('\' * ($backslashes * 2 + 1)) } else { $null = $builder.Append('\') }
            $null = $builder.Append('"')
            $backslashes = 0
            continue
        }
        if ($backslashes -gt 0) {
            $null = $builder.Append('\' * $backslashes)
            $backslashes = 0
        }
        $null = $builder.Append($ch)
    }
    if ($backslashes -gt 0) { $null = $builder.Append('\' * ($backslashes * 2)) }
    $null = $builder.Append('"')
    return $builder.ToString()
}

$script:VirtualTerminalHelperReady = $false
function Enable-VirtualTerminalProcessing {
    try {
        if (-not $script:VirtualTerminalHelperReady) {
            Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;

public static class MdtConsoleMode {
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr GetStdHandle(int nStdHandle);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetConsoleMode(IntPtr hConsoleHandle, out uint lpMode);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetConsoleMode(IntPtr hConsoleHandle, uint dwMode);

    public static bool EnableVirtualTerminal() {
        IntPtr handle = GetStdHandle(-11); // STD_OUTPUT_HANDLE
        if (handle == IntPtr.Zero || handle == new IntPtr(-1)) { return false; }
        uint mode;
        if (!GetConsoleMode(handle, out mode)) { return false; }
        const uint ENABLE_VIRTUAL_TERMINAL_PROCESSING = 0x0004;
        if ((mode & ENABLE_VIRTUAL_TERMINAL_PROCESSING) != 0) { return true; }
        return SetConsoleMode(handle, mode | ENABLE_VIRTUAL_TERMINAL_PROCESSING);
    }
}
'@ -ErrorAction Stop
            $script:VirtualTerminalHelperReady = $true
        }
        return [MdtConsoleMode]::EnableVirtualTerminal()
    } catch {
        return $false
    }
}

$script:AnsiEscapeRegex = $null
function ConvertTo-CleanConsoleText {
    param([AllowNull()][string]$Text)

    if ($null -eq $Text) { return "" }
    if ($null -eq $script:AnsiEscapeRegex) {
        $script:AnsiEscapeRegex = New-Object System.Text.RegularExpressions.Regex(
            '(?:\x1B\[[0-?]*[ -/]*[@-~]|\x1B\][^\x07\x1B]*(?:\x07|\x1B\\)|\x1B[@-Z\\-_])',
            [System.Text.RegularExpressions.RegexOptions]::Compiled)
    }
    $clean = $script:AnsiEscapeRegex.Replace($Text, "")
    return [regex]::Replace($clean, '[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]', "")
}

function Write-ConsoleCleanLine {
    param(
        [AllowEmptyString()][string]$Line,
        $LogWriter,
        [bool]$DisplayCleanLines = $false
    )

    $clean = ConvertTo-CleanConsoleText $Line
    if ($clean.Trim() -eq ">") { return }
    if ($null -ne $LogWriter) { $LogWriter.WriteLine($clean) }
    if ($DisplayCleanLines) { [Console]::Out.WriteLine($clean) }
}

function Add-ConsoleRawBytes {
    param(
        [Parameter(Mandatory = $true)]$State,
        [Parameter(Mandatory = $true)][byte[]]$Bytes,
        [Parameter(Mandatory = $true)][int]$ByteCount,
        [Parameter(Mandatory = $true)][char[]]$CharBuffer,
        $LogWriter,
        [bool]$DisplayCleanLines = $false
    )

    $offset = 0
    $remaining = $ByteCount
    while ($remaining -gt 0) {
        $bytesUsed = 0
        $charsUsed = 0
        $completed = $false
        $null = $State.Decoder.Convert($Bytes, $offset, $remaining, $CharBuffer, 0, $CharBuffer.Length, $false, [ref]$bytesUsed, [ref]$charsUsed, [ref]$completed)
        if ($charsUsed -gt 0) {
            $text = New-Object string($CharBuffer, 0, $charsUsed)
            foreach ($ch in $text.ToCharArray()) {
                if ($ch -eq [char]10) {
                    $line = $State.Line.ToString()
                    $null = $State.Line.Clear()
                    $State.PendingCR = $false
                    Write-ConsoleCleanLine -Line $line -LogWriter $LogWriter -DisplayCleanLines $DisplayCleanLines
                } elseif ($ch -eq [char]13) {
                    $State.PendingCR = $true
                } else {
                    if ($State.PendingCR) {
                        $null = $State.Line.Clear()
                        $State.PendingCR = $false
                    }
                    $null = $State.Line.Append($ch)
                }
            }
        }
        if ($bytesUsed -le 0 -and $charsUsed -le 0) { break }
        $offset += $bytesUsed
        $remaining -= $bytesUsed
    }
}

function Complete-ConsoleRawStream {
    param($State, $LogWriter, [bool]$DisplayCleanLines = $false)

    if ($State.Line.Length -gt 0) {
        $pending = $State.Line.ToString()
        if ($pending.Trim() -ne ">") {
            Write-ConsoleCleanLine -Line $pending -LogWriter $LogWriter -DisplayCleanLines $DisplayCleanLines
        }
    }
    $null = $State.Line.Clear()
    $State.PendingCR = $false
}

function Invoke-JavaConsoleSessionLegacy {
    param(
        [Parameter(Mandatory = $true)][string]$JavaExe,
        [Parameter(Mandatory = $true)][string[]]$JavaArgs,
        [Parameter(Mandatory = $true)][string]$ConsoleLogPath
    )

    $consoleWriter = New-Object System.IO.StreamWriter($ConsoleLogPath, $true, (New-Object System.Text.UTF8Encoding($false)))
    $consoleWriter.AutoFlush = $true
    try {
        & $JavaExe @JavaArgs 2>&1 | ForEach-Object {
            $line = [string]$_
            $consoleWriter.WriteLine($line)
            Write-Host $line
        }
        if ($null -eq $LASTEXITCODE) { return 0 }
        return [int]$LASTEXITCODE
    } finally {
        $consoleWriter.Dispose()
    }
}

function Invoke-JavaConsoleSessionRaw {
    param(
        [Parameter(Mandatory = $true)][string]$JavaExe,
        [Parameter(Mandatory = $true)][string[]]$JavaArgs,
        [Parameter(Mandatory = $true)][string]$ConsoleLogPath,
        [Parameter(Mandatory = $true)][string]$WorkingDirectory,
        [bool]$ColorEnabled = $false,
        [bool]$HeadlessMode = $false,
        [string]$PidFilePath = ""
    )

    $vtEnabled = $false
    if ($ColorEnabled -and -not $HeadlessMode) { $vtEnabled = Enable-VirtualTerminalProcessing }
    $displayRaw = $vtEnabled

    $argumentString = (@($JavaArgs) | ForEach-Object { ConvertTo-NativeCommandLineArgument ([string]$_) }) -join " "

    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $JavaExe
    $psi.Arguments = $argumentString
    $psi.WorkingDirectory = $WorkingDirectory
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    if ($HeadlessMode) {
        # Keep stdin open in headless mode so JLine does not exit on EOF.
        $psi.RedirectStandardInput = $true
        $psi.CreateNoWindow = $true
    } else {
        $psi.CreateNoWindow = $false
    }
    if ($ColorEnabled -and -not $HeadlessMode) {
        try {
            if (-not $psi.EnvironmentVariables.ContainsKey("WT_SESSION")) { $psi.EnvironmentVariables["WT_SESSION"] = "1" }
        } catch { }
    }

    $process = New-Object System.Diagnostics.Process
    $process.StartInfo = $psi
    if (-not $process.Start()) { throw "Failed to start Java process: $JavaExe" }
    if (-not [string]::IsNullOrWhiteSpace($PidFilePath)) {
        try {
            $pidDir = Split-Path -Parent $PidFilePath
            if (-not [string]::IsNullOrWhiteSpace($pidDir) -and -not (Test-Path -LiteralPath $pidDir)) {
                New-Item -ItemType Directory -Force -Path $pidDir | Out-Null
            }
            $pidMeta = [ordered]@{
                wrapperPid = $PID
                javaPid    = $process.Id
                serverDir  = $WorkingDirectory
                consoleLog = $ConsoleLogPath
                startedAt  = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss")
            } | ConvertTo-Json -Compress
            [System.IO.File]::WriteAllText($PidFilePath, $pidMeta, [System.Text.UTF8Encoding]::new($false))
        } catch { }
    }

    $logWriter = New-Object System.IO.StreamWriter($ConsoleLogPath, $true, (New-Object System.Text.UTF8Encoding($false)))
    $logWriter.AutoFlush = $true
    $stdout = if ($HeadlessMode) { $null } else { [Console]::OpenStandardOutput() }
    $displayClean = (-not $displayRaw) -and (-not $HeadlessMode)

    $utf8 = New-Object System.Text.UTF8Encoding($false)
    $states = @{
        out = @{ Line = New-Object System.Text.StringBuilder; PendingCR = $false; Decoder = $utf8.GetDecoder() }
        err = @{ Line = New-Object System.Text.StringBuilder; PendingCR = $false; Decoder = $utf8.GetDecoder() }
    }
    $outBuffer = New-Object byte[] 16384
    $errBuffer = New-Object byte[] 16384
    $charBuffer = New-Object char[] 16384
    try {
        $outTask = $process.StandardOutput.BaseStream.ReadAsync($outBuffer, 0, $outBuffer.Length)
        $errTask = $process.StandardError.BaseStream.ReadAsync($errBuffer, 0, $errBuffer.Length)
    } catch {
        try { $logWriter.WriteLine("[MDT-Launcher] Console forwarding init failed: $($_.Exception.Message)") } catch {}
        try { $process.StandardOutput.ReadToEnd() | Out-Null } catch {}
        try { $process.StandardError.ReadToEnd() | Out-Null } catch {}
        try { $process.WaitForExit() } catch {}
        try { $logWriter.Dispose() } catch {}
        try { return [int]$process.ExitCode } catch { return 0 }
    }

    $outDone = $false
    $errDone = $false
    $lastRawByte = -1
    $exitWaitStarted = $null
    $exitCode = 0

    try {
        while (-not ($outDone -and $errDone)) {
            $didWork = $false

            if (-not $outDone -and $outTask.IsCompleted) {
                $bytesRead = 0
                try { $bytesRead = [int]$outTask.Result } catch { $outDone = $true }
                if (-not $outDone) {
                    if ($bytesRead -gt 0) {
                        if ($displayRaw) {
                            $stdout.Write($outBuffer, 0, $bytesRead)
                            $stdout.Flush()
                            $lastRawByte = [int]$outBuffer[$bytesRead - 1]
                        }
                        Add-ConsoleRawBytes -State $states.out -Bytes $outBuffer -ByteCount $bytesRead -CharBuffer $charBuffer -LogWriter $logWriter -DisplayCleanLines $displayClean
                        $outTask = $process.StandardOutput.BaseStream.ReadAsync($outBuffer, 0, $outBuffer.Length)
                    } else {
                        $outDone = $true
                    }
                    $didWork = $true
                }
            }
            if (-not $errDone -and $errTask.IsCompleted) {
                $bytesRead = 0
                try { $bytesRead = [int]$errTask.Result } catch { $errDone = $true }
                if (-not $errDone) {
                    if ($bytesRead -gt 0) {
                        if ($displayRaw) {
                            $stdout.Write($errBuffer, 0, $bytesRead)
                            $stdout.Flush()
                            $lastRawByte = [int]$errBuffer[$bytesRead - 1]
                        }
                        Add-ConsoleRawBytes -State $states.err -Bytes $errBuffer -ByteCount $bytesRead -CharBuffer $charBuffer -LogWriter $logWriter -DisplayCleanLines $displayClean
                        $errTask = $process.StandardError.BaseStream.ReadAsync($errBuffer, 0, $errBuffer.Length)
                    } else {
                        $errDone = $true
                    }
                    $didWork = $true
                }
            }

            if (-not $didWork) {
                if ($process.HasExited) {
                    if ($null -eq $exitWaitStarted) { $exitWaitStarted = Get-Date }
                    elseif (((Get-Date) - $exitWaitStarted).TotalSeconds -gt 10) { break }
                }
                Start-Sleep -Milliseconds 15
            }
        }

        try { $process.WaitForExit() } catch { }
        try { $exitCode = [int]$process.ExitCode } catch { $exitCode = 0 }
    } catch {
        try { $logWriter.WriteLine(("[MDT-Launcher] Console forwarding exception: " + $_.Exception.Message)) } catch {}
        throw
    } finally {
        try {
            Complete-ConsoleRawStream -State $states.out -LogWriter $logWriter -DisplayCleanLines $displayClean
            Complete-ConsoleRawStream -State $states.err -LogWriter $logWriter -DisplayCleanLines $displayClean
        } catch { }
        if ($displayRaw -and $null -ne $stdout -and $lastRawByte -ne 10 -and $lastRawByte -ne 13) {
            try { $stdout.Write([byte[]](13, 10), 0, 2); $stdout.Flush() } catch {}
        }
        try { $logWriter.Dispose() } catch {}
    }

    return $exitCode
}

$cfg = Read-ServerProperties -Path $ConfigPath
$deploymentRole = Get-ConfigValue -Config $cfg -Names @("mdt.server.role") -Default "main"
if ($deploymentRole -cnotmatch "^(main|sub)$") {
    throw "Invalid mdt.server.role in server.properties: expected main or sub"
}
# The role is reserved for this property; reject duplicate JVM options.
$roleOptionSources = @((Get-ConfigValue -Config $cfg -Names @("javaOptions")), (Get-ConfigValue -Config $cfg -Names @("javaOpts")), $env:JAVA_TOOL_OPTIONS, $env:JDK_JAVA_OPTIONS, $env:_JAVA_OPTIONS)
if ($roleOptionSources | Where-Object { $_ -match '(?i)-Dmdt\.server\.role(?:[=\s]|$)' }) {
    throw "mdt.server.role must be set only in server.properties"
}
$commands = [System.Collections.Generic.List[string]]::new()

$jarName = if (-not (Is-Blank $Jar)) { $Jar.Trim() } else { Get-ConfigValue -Config $cfg -Names @("jar", "serverJar") -Default "" }
if (Is-Blank $jarName) {
    $jarItem = Get-ChildItem -LiteralPath $Root -Filter "server-*.jar" -File |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if ($null -eq $jarItem) {
        throw "No server-*.jar found in $Root. Put the server jar there, pass -Jar, or set jar=... in server.properties."
    }
    $jarPath = $jarItem.FullName
} else {
    if ([System.IO.Path]::IsPathRooted($jarName)) {
        $jarPath = $jarName
    } else {
        $jarPath = Join-Path $Root $jarName
    }
    if (!(Test-Path -LiteralPath $jarPath)) {
        throw "Configured server jar does not exist: $jarPath"
    }
}

$javaExe = Get-ConfigValue -Config $cfg -Names @("java", "javaExe") -Default "java"
if ($javaExe -eq "java") {
    if ($null -eq (Get-Command java -ErrorAction SilentlyContinue)) {
        throw "java command not found. Install Java 21+ or set java=full-path-to-java.exe in server.properties."
    }
} elseif (!(Test-Path -LiteralPath $javaExe) -and $null -eq (Get-Command $javaExe -ErrorAction SilentlyContinue)) {
    throw "java set in server.properties was not found: $javaExe"
}

# Ensure required data folders exist. Mindustry headless uses .\config as data directory.
foreach ($dir in @(
    "config",
    "config\maps",
    "config\mods",
    "config\logs",
    "config\assets",
    "config\assets\patches",
    "config\assets\content",
    "config\assets\bundles",
    "config\assets\sprites",
    "config\assets\sounds",
    "config\assets\music"
)) {
    New-Item -ItemType Directory -Force -Path (Join-Path $Root $dir) | Out-Null
}
$LogsDir = Join-Path $Root "config\logs"

# Built-in Mindustry / MindustryX server config values.
Add-MindustryConfig -List $commands -ConfigName "name" -Value (Get-ConfigValue -Config $cfg -Names @("serverName", "name") -Default "MDT Dev Server")
Add-MindustryConfig -List $commands -ConfigName "desc" -Value (Get-ConfigValue -Config $cfg -Names @("description", "desc") -Default "Started by mdtserver launcher")
Add-MindustryConfig -List $commands -ConfigName "port" -Value (Get-ConfigValue -Config $cfg -Names @("port") -Default "6567")
Add-MindustryConfig -List $commands -ConfigName "locale" -Value (Get-ConfigValue -Config $cfg -Names @("locale") -Default "default")
Add-MindustryConfig -List $commands -ConfigName "motd" -Value (Get-ConfigValue -Config $cfg -Names @("motd") -Default "Welcome to MDT Dev Server")
Add-MindustryConfig -List $commands -ConfigName "allowCustomClients" -Value (Get-ConfigValue -Config $cfg -Names @("allowCustomClients") -Default "true")
Add-MindustryConfig -List $commands -ConfigName "showConnectMessages" -Value (Get-ConfigValue -Config $cfg -Names @("showConnectMessages") -Default "true")
Add-MindustryConfig -List $commands -ConfigName "enableVotekick" -Value (Get-ConfigValue -Config $cfg -Names @("enableVotekick") -Default "true")
Add-MindustryConfig -List $commands -ConfigName "whitelist" -Value (Get-ConfigValue -Config $cfg -Names @("whitelist") -Default "false")
Add-MindustryConfig -List $commands -ConfigName "logging" -Value (Get-ConfigValue -Config $cfg -Names @("logging") -Default "true")
Add-MindustryConfig -List $commands -ConfigName "strict" -Value (Get-ConfigValue -Config $cfg -Names @("strict") -Default "true")
Add-MindustryConfig -List $commands -ConfigName "antiSpam" -Value (Get-ConfigValue -Config $cfg -Names @("antiSpam") -Default "true")
Add-MindustryConfig -List $commands -ConfigName "autosave" -Value (Get-ConfigValue -Config $cfg -Names @("autosave") -Default "true")
Add-MindustryConfig -List $commands -ConfigName "autosaveAmount" -Value (Get-ConfigValue -Config $cfg -Names @("autosaveAmount") -Default "10")
Add-MindustryConfig -List $commands -ConfigName "autosaveSpacing" -Value (Get-ConfigValue -Config $cfg -Names @("autosaveSpacing") -Default "300")
Add-MindustryConfig -List $commands -ConfigName "autoPause" -Value (Get-ConfigValue -Config $cfg -Names @("autoPause") -Default "false")
Add-MindustryConfig -List $commands -ConfigName "debug" -Value (Get-ConfigValue -Config $cfg -Names @("debug") -Default "false")
# Disable socketInput before setting port and address to avoid ServerControl BindException race.
$socketInputEnabled = Test-TrueValue (Get-ConfigValue -Config $cfg -Names @("socketInput") -Default "false")
Add-MindustryConfig -List $commands -ConfigName "socketInput" -Value "false"
Add-MindustryConfig -List $commands -ConfigName "socketInputPort" -Value (Get-ConfigValue -Config $cfg -Names @("socketInputPort") -Default "6859")
Add-MindustryConfig -List $commands -ConfigName "socketInputAddress" -Value (Get-ConfigValue -Config $cfg -Names @("socketInputAddress") -Default "localhost")
if ($socketInputEnabled) {
    Add-MindustryConfig -List $commands -ConfigName "socketInput" -Value "true"
}

$playerLimit = Get-ConfigValue -Config $cfg -Names @("playerLimit") -Default "16"
if (!(Is-Blank $playerLimit)) {
    Add-Command -List $commands -Command "playerlimit $playerLimit"
}

$shuffleMode = Get-ConfigValue -Config $cfg -Names @("shuffleMode", "shuffle") -Default "all"
if (!(Is-Blank $shuffleMode)) {
    Add-Command -List $commands -Command "shuffle $shuffleMode"
}

$hostOnStart = Get-ConfigValue -Config $cfg -Names @("hostOnStart") -Default "true"
if ($hostOnStart -match "^(?i:true|on|yes|1)$") {
    $loadSaveSlot = Get-ConfigValue -Config $cfg -Names @("loadSaveSlot") -Default ""
    if (!(Is-Blank $loadSaveSlot)) {
        Add-Command -List $commands -Command "load $loadSaveSlot"
    } else {
        $hostMap = Get-ConfigValue -Config $cfg -Names @("hostMap", "map") -Default ""
        $gameMode = Get-ConfigValue -Config $cfg -Names @("gameMode", "mode") -Default "survival"
        if (Is-Blank $hostMap) {
            if ($gameMode -notmatch "^(?i:survival)$") {
                Write-Warning "hostMap is empty; Mindustry cannot set gameMode without a map. Starting random survival map."
            }
            Add-Command -List $commands -Command "host"
        } else {
            Add-Command -List $commands -Command "host $hostMap $gameMode"
        }
    }
}

$extraCommandsRaw = Get-ConfigValue -Config $cfg -Names @("extraCommands") -Default ""
if (!(Is-Blank $extraCommandsRaw)) {
    foreach ($cmd in ($extraCommandsRaw -split "\|")) {
        Add-Command -List $commands -Command $cmd
    }
}

foreach ($cmd in $AppendCommand) {
    Add-Command -List $commands -Command $cmd
}

$serverStartupArg = $commands -join ","
$javaOptions = Split-SimpleArgs (Get-ConfigValue -Config $cfg -Names @("javaOptions", "javaOpts") -Default "-Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -Xms256m -Xmx1024m")
$javaLoggingConfig = New-JavaLoggingConfig -LogsDir $LogsDir

$consoleColorEnabled = Test-TrueValue (Get-ConfigValue -Config $cfg -Names @("consoleColor") -Default "true")
$consoleForwardMode = (Get-ConfigValue -Config $cfg -Names @("consoleForwardMode") -Default "new").Trim().ToLowerInvariant()
if ($consoleForwardMode -ne "new" -and $consoleForwardMode -ne "legacy") {
    Write-Warning "server.properties: consoleForwardMode must be new or legacy (got '$consoleForwardMode'), using new."
    $consoleForwardMode = "new"
}
$consoleColorActive = $consoleColorEnabled -and $consoleForwardMode -ne "legacy"
$autoRestartOnCrash = Test-TrueValue (Get-ConfigValue -Config $cfg -Names @("autoRestartOnCrash", "autoRestart") -Default "true")
$crashRestartDelaySeconds = Get-NonNegativeIntConfig -Config $cfg -Names @("crashRestartDelaySeconds", "restartDelaySeconds") -Default 5
$crashRestartMaxDelaySeconds = Get-NonNegativeIntConfig -Config $cfg -Names @("crashRestartMaxDelaySeconds", "restartMaxDelaySeconds") -Default 60
$crashRestartStableSeconds = Get-NonNegativeIntConfig -Config $cfg -Names @("crashRestartStableSeconds", "restartStableSeconds") -Default 300
$ignoredRestartExitCodes = [System.Collections.Generic.HashSet[int]]::new()
foreach ($rawCode in ((Get-ConfigValue -Config $cfg -Names @("autoRestartIgnoreExitCodes") -Default "0,130,143,-1073741510") -split ",")) {
    $trimmedCode = $rawCode.Trim()
    if ($trimmedCode.Length -eq 0) { continue }
    $parsedCode = 0
    if (![int]::TryParse($trimmedCode, [ref]$parsedCode)) {
        throw "Invalid exit code in autoRestartIgnoreExitCodes: $trimmedCode"
    }
    $ignoredRestartExitCodes.Add($parsedCode) | Out-Null
}

$javaArgs = @()
$javaArgs += $javaOptions
$javaArgs += "-Dmdt.server.role=$deploymentRole"
if ($consoleColorActive -and -not ($javaOptions | Where-Object { $_ -like "-Dorg.jline.terminal.dumb.color=*" })) {
    $javaArgs += "-Dorg.jline.terminal.dumb.color=true"
}
if (-not ($javaOptions | Where-Object { $_ -like "-Djava.util.logging.config.file=*" -or $_ -like "-Djava.util.logging.config.class=*" })) {
    $javaArgs += "-Djava.util.logging.config.file=$javaLoggingConfig"
}
$javaArgs += "-jar"
$javaArgs += $jarPath
if ($serverStartupArg.Length -gt 0) {
    $javaArgs += $serverStartupArg
}

Write-Host "Server dir:  $Root"
Write-Host "Config file: $ConfigPath"
Write-Host "Jar file:    $jarPath"
Write-Host "Java:        $javaExe"
Write-Host "Data dir:    $(Join-Path $Root 'config')"
Write-Host "Auto restart on crash: $autoRestartOnCrash (delay ${crashRestartDelaySeconds}s, max ${crashRestartMaxDelaySeconds}s)"
Write-Host "Console forward: $consoleForwardMode / color: $consoleColorEnabled (active: $consoleColorActive)"
Write-Host ""
Write-Host "Startup server commands:"
foreach ($cmd in $commands) {
    Write-Host "  - $cmd"
}
Write-Host ""

if ($DryRun) {
    Write-Host "[DryRun] Java was not started."
    Write-Host "Java args:"
    foreach ($arg in $javaArgs) {
        Write-Host "  $arg"
    }
    exit 0
}

$existingLog = Join-Path $LogsDir "log-0.txt"
if (Test-Path -LiteralPath $existingLog) {
    $existingLogItem = Get-Item -LiteralPath $existingLog
    $previousArchive = Save-MindustryRunLog -LogsDir $LogsDir -Label "previous" -Timestamp $existingLogItem.LastWriteTime -MoveCurrent
    if ($previousArchive) {
        Write-Host "Archived previous Mindustry log: $previousArchive"
        Write-Host "Last log snapshot: $(Join-Path $LogsDir 'last.log')"
    }
}

$scriptLoadLogsDir = Get-ScriptLoadLogsDir -LogsDir $LogsDir
$legacyTopLevelDir = Join-Path $scriptLoadLogsDir "legacy-top-level"
foreach ($legacyName in @("console-0.log", "last-console.log", "last-error.log")) {
    $legacyPath = Join-Path $LogsDir $legacyName
    if (Test-Path -LiteralPath $legacyPath) {
        New-Item -ItemType Directory -Force -Path $legacyTopLevelDir | Out-Null
        Move-Item -LiteralPath $legacyPath -Destination (Get-UniqueFilePath (Join-Path $legacyTopLevelDir $legacyName)) -Force
    }
}

$existingScriptLoadLog = Join-Path $scriptLoadLogsDir "current.log"
if (Test-Path -LiteralPath $existingScriptLoadLog) {
    $existingScriptLoadLogItem = Get-Item -LiteralPath $existingScriptLoadLog
    $previousScriptArchive = Save-ScriptLoadRunLog -LogsDir $LogsDir -Label "previous" -Timestamp $existingScriptLoadLogItem.LastWriteTime -MoveCurrent
    if ($previousScriptArchive) {
        Write-Host "Archived previous script-load log: $($previousScriptArchive.ScriptArchive)"
        Write-Host "Last script-load snapshot: $(Join-Path $scriptLoadLogsDir 'last.log')"
        Write-Host "Last script warning/error snapshot: $(Join-Path $scriptLoadLogsDir 'last-error.log')"
        if ($previousScriptArchive.ErrorArchive) {
            Write-Host "Archived previous script warning/error log: $($previousScriptArchive.ErrorArchive)"
        }
    }
}

$runIndex = 0
$consecutiveCrashCount = 0
while ($true) {
    $runIndex++
    $sessionStartedAt = Get-Date
    $currentScriptLoadLog = Join-Path $scriptLoadLogsDir "current.log"
    Write-Host "Current Mindustry log: $(Join-Path $LogsDir 'log-0.txt')"
    Write-Host "Current script-load log: $currentScriptLoadLog"
    $currentConsoleLog = Join-Path $LogsDir ("console-{0:yyyyMMdd-HHmmss}.log" -f $sessionStartedAt)
    Write-Host "Starting server. You can type server commands in this window, e.g. help / status / players / exit"
    Write-Host "Current console log: $currentConsoleLog"
    Write-Host ""

    $prevErrorActionPreference = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $exitCode = 0
    try {
        if ($consoleForwardMode -eq "legacy" -and -not $Headless) {
            $exitCode = Invoke-JavaConsoleSessionLegacy -JavaExe $javaExe -JavaArgs $javaArgs -ConsoleLogPath $currentConsoleLog
        } else {
            $exitCode = Invoke-JavaConsoleSessionRaw -JavaExe $javaExe -JavaArgs $javaArgs -ConsoleLogPath $currentConsoleLog -WorkingDirectory $Root -ColorEnabled ($consoleColorActive -and -not $Headless) -HeadlessMode ([bool]$Headless) -PidFilePath $PidFile
        }
    } finally {
        $ErrorActionPreference = $prevErrorActionPreference
    }
    if ($null -eq $exitCode) { $exitCode = 0 }
    $sessionRuntimeSeconds = [Math]::Max(0, [int]((Get-Date) - $sessionStartedAt).TotalSeconds)
    $archiveLabel = if ($runIndex -eq 1) { "startup" } else { "restart" }
    $currentArchive = Save-MindustryRunLog -LogsDir $LogsDir -Label $archiveLabel -Timestamp $sessionStartedAt -MoveCurrent
    if ($currentArchive) {
        Write-Host "Archived this Mindustry log: $currentArchive"
        Write-Host "Last log snapshot: $(Join-Path $LogsDir 'last.log')"
    }
    $currentScriptArchive = Save-ScriptLoadRunLog -LogsDir $LogsDir -Label $archiveLabel -Timestamp $sessionStartedAt -MoveCurrent
    if ($currentScriptArchive) {
        Write-Host "Archived this script-load log: $($currentScriptArchive.ScriptArchive)"
        Write-Host "Last script-load snapshot: $(Join-Path $scriptLoadLogsDir 'last.log')"
        Write-Host "Last script warning/error snapshot: $(Join-Path $scriptLoadLogsDir 'last-error.log')"
        if ($currentScriptArchive.ErrorArchive) {
            Write-Host "Archived this script warning/error log: $($currentScriptArchive.ErrorArchive)"
        }
    }
    if ($Once) {
        break
    }
    if ($exitCode -eq 2) {
        $consecutiveCrashCount = 0
        Write-Host "Server requested restart with exit code 2. Restarting in 2 seconds..."
        Start-Sleep -Seconds 2
        continue
    }
    if ($autoRestartOnCrash -and !$ignoredRestartExitCodes.Contains([int]$exitCode)) {
        if ($crashRestartStableSeconds -gt 0 -and $sessionRuntimeSeconds -ge $crashRestartStableSeconds) {
            $consecutiveCrashCount = 0
        }
        $consecutiveCrashCount++
        $baseDelay = [Math]::Max(0, $crashRestartDelaySeconds)
        $maxDelay = [Math]::Max($baseDelay, $crashRestartMaxDelaySeconds)
        $power = [Math]::Min(10, [Math]::Max(0, $consecutiveCrashCount - 1))
        $restartDelay = [Math]::Min($maxDelay, [int]($baseDelay * [Math]::Pow(2, $power)))
        $supervisorLine = "{0} crash exit={1} runtime={2}s consecutive={3} restartIn={4}s" -f (Get-Date -Format "yyyy-MM-dd HH:mm:ss"), $exitCode, $sessionRuntimeSeconds, $consecutiveCrashCount, $restartDelay
        Add-Content -LiteralPath (Join-Path $LogsDir "restart-supervisor.log") -Value $supervisorLine -Encoding UTF8
        Write-Warning "Server exited abnormally with code $exitCode after ${sessionRuntimeSeconds}s. Auto-restarting in ${restartDelay}s (crash #$consecutiveCrashCount)..."
        if ($restartDelay -gt 0) { Start-Sleep -Seconds $restartDelay }
        continue
    }
    break
}
exit $exitCode

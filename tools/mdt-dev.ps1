# ============================================================================
# MDT DO 标准化 Agent / 协作者开发调试与验收工具（Windows PowerShell 5.1 / 7+）
# 兼容两种目录布局：
#   1) 主工作区 server/mdtdo/（自动定位 ../mdtserver 与 ../mdtserver/config/scripts）
#   2) 开源插件仓 ScriptAgent4MindustryExt-mdtdo/（脚本在 ../scripts；测试服路径通过
#      -ServerDir / 环境变量 MDT_SERVER_DIR / tools/dev-local.json 指定）
# 本文件必须保持 UTF-8 with BOM，禁止使用全角弯引号。
# ============================================================================
[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet("help", "context", "doctor", "setup", "smoke-biz", "check", "start", "stop", "status", "cmd", "reload", "verify", "logs", "smoke-web", "smoke-email", "menu-preview", "diff-subserver", "sync-subserver")]
    [string]$Action = "help",

    [Parameter(Position = 1)]
    [string]$Target = "",

    [string]$Command = "",
    [string[]]$Scripts = @(),
    [ValidateSet("cold", "hot", "main", "sub", "subserver")]
    [string]$Mode = "cold",
    [string]$ServerDir = "",
    [ValidateSet("", "main", "sub")]
    [string]$ServerRole = "",
    [string]$ServerJar = "",
    [string]$SaJar = "",
    [string]$LibsDir = "",
    [switch]$NonInteractive,
    [switch]$WithMenuPreview,
    [switch]$ClearCache,
    [switch]$SyncToServer,
    [switch]$ForceRestart,
    [switch]$KeepRunning,
    [switch]$Scan,
    [switch]$SkipDocLint,
    [switch]$SkipCheck,
    [switch]$AllowH2Fallback,
    [int]$Timeout = 120,
    [int]$StartupTimeoutSec = 0,
    [int]$WaitLockSec = 0,
    [string]$BaseRef = "",
    [string]$SummaryJson = "",
    [string]$SocketHost = "",
    [int]$SocketPort = 0,
    [int]$GamePort = 0,
    [int]$WaitMs = 2500,
    [int]$IdleMs = 600,
    [ValidateSet("console", "game", "script", "error")]
    [string]$Type = "console",
    [int]$Tail = 80,
    [int]$Port = 0,
    [ValidateSet("guest", "level1", "admin4")]
    [string]$Role = "admin4",
    [switch]$Mobile,
    [string]$Clicks = "",
    [string]$Viewports = "desktop-1080p,desktop-720p,mobile-portrait",
    [string]$InputFile = "",
    [string]$Suite = "",
    [string]$OutDir = "",
    [switch]$DebugOverlay,
    [switch]$NoContactSheet,
    [switch]$AutoStart,
    [string]$Frame = "all",
    [string]$AssetsDir = "",
    [string]$Title = "",
    [switch]$FillScreen,
    [string]$MainRef = "main",
    [string]$SubRef = "mdc-do",
    [string]$MainBase = "",
    [string]$CandidateDir = "",
    [switch]$Json,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$ExtraArgs = @()
)

$ErrorActionPreference = "Stop"

try {
    [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
} catch { }

$ToolDir = $PSScriptRoot
$RepoRoot = (Resolve-Path (Join-Path $ToolDir "..")).Path
$PidFilePath = Join-Path $ToolDir ".dev-server.pid"
$LocalConfigPath = Join-Path $ToolDir "dev-local.json"

# ---------- 布局识别与配置读取 ----------
if (Test-Path -LiteralPath (Join-Path $RepoRoot "mdtserver\config\scripts")) {
    $RepoLayout = "mdtdo-workspace"
    $ScriptsSourceDir = (Resolve-Path (Join-Path $RepoRoot "mdtserver\config\scripts")).Path
    $DefaultServerDir = (Resolve-Path (Join-Path $RepoRoot "mdtserver")).Path
} elseif (Test-Path -LiteralPath (Join-Path $RepoRoot "scripts")) {
    $RepoLayout = "plugin-repo"
    $ScriptsSourceDir = (Resolve-Path (Join-Path $RepoRoot "scripts")).Path
    $DefaultServerDir = ""
} else {
    throw "未识别到脚本目录（期望 ../mdtserver/config/scripts 或 ../scripts），当前根路径: $RepoRoot"
}

$LocalCfg = $null
if (Test-Path -LiteralPath $LocalConfigPath) {
    try {
        $LocalCfg = Get-Content -LiteralPath $LocalConfigPath -Raw -Encoding UTF8 | ConvertFrom-Json
    } catch {
        Write-Warning "读取 tools/dev-local.json 失败：$($_.Exception.Message)"
    }
}

function Get-EffectiveServerDir {
    if (-not [string]::IsNullOrWhiteSpace($ServerDir)) { return (Resolve-Path -LiteralPath $ServerDir).Path }
    if (-not [string]::IsNullOrWhiteSpace($env:MDT_SERVER_DIR)) { return (Resolve-Path -LiteralPath $env:MDT_SERVER_DIR).Path }
    if ($null -ne $LocalCfg -and -not [string]::IsNullOrWhiteSpace([string]$LocalCfg.serverDir)) {
        return (Resolve-Path -LiteralPath ([string]$LocalCfg.serverDir)).Path
    }
    if (-not [string]::IsNullOrWhiteSpace($DefaultServerDir)) { return $DefaultServerDir }
    throw "未指定本机测试服目录。请复制 tools/dev-local.example.json 为 tools/dev-local.json 并设置 serverDir，或传入 -ServerDir <路径>。"
}

if ([string]::IsNullOrWhiteSpace($SocketHost)) {
    $SocketHost = if ($null -ne $LocalCfg -and -not [string]::IsNullOrWhiteSpace([string]$LocalCfg.socketHost)) { [string]$LocalCfg.socketHost } else { "127.0.0.1" }
}
if ($SocketPort -le 0) {
    $SocketPort = if ($null -ne $LocalCfg -and [int]$LocalCfg.socketPort -gt 0) { [int]$LocalCfg.socketPort } else { 6859 }
}
if ($GamePort -le 0) {
    $GamePort = if ($null -ne $LocalCfg -and [int]$LocalCfg.gamePort -gt 0) { [int]$LocalCfg.gamePort } else { 6567 }
}

$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$script:StaticCheckRunCount = 0
$script:LastStaticCheckResult = $null
$script:CachedCoreLibDiff = $null
$script:InvocationStartTime = Get-Date
$script:ExplicitTimeoutBound = $PSBoundParameters.ContainsKey("Timeout")
$script:ExplicitStartupTimeoutBound = $PSBoundParameters.ContainsKey("StartupTimeoutSec")

# ---------- 通用工具函数 ----------
function Get-NormalizedPathKey {
    param([string]$PathText)
    if ([string]::IsNullOrWhiteSpace($PathText)) { return "" }
    try {
        return [System.IO.Path]::GetFullPath($PathText).TrimEnd('\', '/').ToLowerInvariant()
    } catch {
        return $PathText.TrimEnd('\', '/').ToLowerInvariant()
    }
}

function Test-ProcessAlive {
    param([int]$ProcessId)
    if ($ProcessId -le 0) { return $false }
    try {
        $p = Get-Process -Id $ProcessId -ErrorAction SilentlyContinue
        return ($null -ne $p)
    } catch {
        return $false
    }
}

function Invoke-GitCapture {
    param([string[]]$GitArgs)
    $gitExe = Get-Command git -ErrorAction SilentlyContinue
    if ($null -eq $gitExe) { return [pscustomobject]@{ ExitCode = -1; Lines = @() } }
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $out = @(& $gitExe.Source -c core.quotepath=false -C $RepoRoot @GitArgs 2>$null)
        $code = if ($null -eq $LASTEXITCODE) { 0 } else { [int]$LASTEXITCODE }
        return [pscustomobject]@{ ExitCode = $code; Lines = $out }
    } finally {
        $ErrorActionPreference = $prevPref
    }
}

function Get-GitContext {
    $ctx = [ordered]@{
        repoRoot   = $RepoRoot
        repoLayout = $RepoLayout
        branch     = ""
        headCommit = ""
        headShort  = ""
        treeSha    = ""
        dirty      = $false
        dirtyCount = 0
    }
    if (-not (Test-Path -LiteralPath (Join-Path $RepoRoot ".git"))) {
        return $ctx
    }
    $br = Invoke-GitCapture @("rev-parse", "--abbrev-ref", "HEAD")
    if ($br.ExitCode -eq 0 -and $br.Lines.Count -gt 0) { $ctx.branch = ([string]$br.Lines[0]).Trim() }
    $hd = Invoke-GitCapture @("rev-parse", "HEAD")
    if ($hd.ExitCode -eq 0 -and $hd.Lines.Count -gt 0) {
        $sha = ([string]$hd.Lines[0]).Trim()
        $ctx.headCommit = $sha
        $ctx.headShort = if ($sha.Length -ge 7) { $sha.Substring(0, 7) } else { $sha }
    }
    $tr = Invoke-GitCapture @("rev-parse", "HEAD^{tree}")
    if ($tr.ExitCode -eq 0 -and $tr.Lines.Count -gt 0) { $ctx.treeSha = ([string]$tr.Lines[0]).Trim() }
    $st = Invoke-GitCapture @("status", "--porcelain", "-uall")
    if ($st.ExitCode -eq 0) {
        $nonEmpty = @($st.Lines | Where-Object { -not [string]::IsNullOrWhiteSpace([string]$_) })
        $ctx.dirtyCount = $nonEmpty.Count
        $ctx.dirty = ($nonEmpty.Count -gt 0)
    }
    return $ctx
}

function Get-ServerPropertiesMap {
    param([string]$TargetServerDir)
    $map = @{}
    if ([string]::IsNullOrWhiteSpace($TargetServerDir)) { return $map }
    $propPath = Join-Path $TargetServerDir "server.properties"
    if (-not (Test-Path -LiteralPath $propPath -PathType Leaf)) { return $map }
    try {
        foreach ($rawLine in [System.IO.File]::ReadAllLines($propPath, [System.Text.Encoding]::UTF8)) {
            $line = $rawLine.Trim()
            if ($line.Length -eq 0 -or $line.StartsWith("#") -or $line.StartsWith(";")) { continue }
            $eq = $line.IndexOf("=")
            if ($eq -le 0) { continue }
            $k = $line.Substring(0, $eq).Trim()
            $v = $line.Substring($eq + 1).Trim()
            if ($k.Length -gt 0) { $map[$k] = $v }
        }
    } catch { }
    return $map
}

# Match the trusted launcher role contract without showing local configuration.
function Get-LocalServerRole {
    param([Parameter(Mandatory=$true)][string]$TargetServerDir)
    $path = Join-Path $TargetServerDir 'server.properties'
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw '缺少目标 server.properties，无法核对启动角色。' }
    $role = 'main'
    $seen = $false
    foreach ($line in [System.IO.File]::ReadAllLines($path, [System.Text.Encoding]::UTF8)) {
        $m = [regex]::Match($line, '^\s*([^#;=\s][^=]*?)\s*=\s*(.*?)\s*$')
        if (-not $m.Success) { continue }
        $key = $m.Groups[1].Value.Trim()
        $value = $m.Groups[2].Value
        if ($key -ieq 'mdt.server.role') {
            if ($seen -or $key -cne 'mdt.server.role' -or $value -cnotin @('main','sub')) { throw '本地服务器角色重复或无效。' }
            $role = $value
            $seen = $true
        }
        if ($key -in @('javaOptions','javaOpts') -and $value -match '(?i)-Dmdt\.server\.role(?:[=\s]|$)') { throw 'JVM 角色须由独立本地配置键指定。' }
    }
    return $role
}
function Get-ReportedServerRole {
    param([string]$TargetServerDir)
    if (-not $TargetServerDir) { return 'not-applicable' }
    try { return (Get-LocalServerRole -TargetServerDir $TargetServerDir) } catch { return 'unverified' }
}
function Get-ObservedServerRole {
    param([string]$ConsolePath)
    if (-not $ConsolePath -or -not (Test-Path -LiteralPath $ConsolePath -PathType Leaf)) { return '' }
    try {
        $content = [System.IO.File]::ReadAllText($ConsolePath, [System.Text.Encoding]::UTF8)
        $roles = @([regex]::Matches($content, '\bMDT deployment role: (main|sub)\b') | ForEach-Object { $_.Groups[1].Value } | Select-Object -Unique)
        if ($roles.Count -eq 1) { return $roles[0] }
    } catch { }
    return ''
}

function Get-ServerPropValue {
    param([hashtable]$Props, [string[]]$Names, [string]$Default = "")
    if ($null -eq $Props) { return $Default }
    foreach ($n in $Names) {
        if ($Props.ContainsKey($n) -and -not [string]::IsNullOrWhiteSpace([string]$Props[$n])) {
            return [string]$Props[$n]
        }
    }
    return $Default
}

function Get-ServerJarName {
    param([string]$TargetServerDir, [hashtable]$Props)
    if ($null -ne $LocalCfg -and -not [string]::IsNullOrWhiteSpace([string]$LocalCfg.serverJar)) {
        return [System.IO.Path]::GetFileName([string]$LocalCfg.serverJar)
    }
    if ([string]::IsNullOrWhiteSpace($TargetServerDir) -or -not (Test-Path -LiteralPath $TargetServerDir)) { return "N/A" }
    $cfgJar = Get-ServerPropValue -Props $Props -Names @("jar", "serverJar") -Default ""
    if (-not [string]::IsNullOrWhiteSpace($cfgJar)) {
        return [System.IO.Path]::GetFileName($cfgJar)
    }
    $jar = Get-ChildItem -LiteralPath $TargetServerDir -Filter "server-*.jar" -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($null -ne $jar) { return $jar.Name }
    return "N/A"
}

function Get-ServerScriptAgentJarName {
    param([string]$TargetServerDir)
    if ([string]::IsNullOrWhiteSpace($TargetServerDir)) { return "N/A" }
    $modsDir = Join-Path $TargetServerDir "config\mods"
    if (-not (Test-Path -LiteralPath $modsDir -PathType Container)) { return "N/A" }
    $jar = Get-ChildItem -LiteralPath $modsDir -Filter "ScriptAgent*.jar" -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($null -ne $jar) { return $jar.Name }
    return "N/A"
}

function Get-OsFamily {
    if ($IsMacOS) { return "macos" }
    if ($IsLinux) { return "linux" }
    return "windows"
}

function Get-PlatformCapabilities {
    return [ordered]@{
        hostOs                    = (Get-OsFamily)
        productionTargetOs        = "windows"
        windowsOnlyCapabilities   = @(
            "smoke-web (stats-web/server/*.ps1 Windows HttpListener)",
            "smoke-email (email-service/server.ps1 Windows HttpListener)",
            "updater/*.ps1 (Windows production auto-updater)",
            "wayzer/reGrief/trafficMonitor.kts (Windows netstat -e bandwidth sampling)"
        )
        crossPlatformCapabilities = @(
            "check (static checks & subserver-diff path verification)",
            "start/stop/status/cmd/reload/verify (Java + MindustryX + ScriptAgent server)",
            "diff-subserver / sync-subserver (tools/subserver-diff.py)",
            "menu-preview (Node.js offline/live menu render)"
        )
    }
}

function Test-TargetPostgreSqlUrl {
    param([string]$TargetServerDir)
    try {
        $cf = Join-Path $TargetServerDir "config\scripts\data\config.conf"
        foreach ($line in [IO.File]::ReadAllLines($cf, [Text.Encoding]::UTF8)) {
            if ($line.TrimStart().StartsWith("#") -or $line.TrimStart().StartsWith("//")) { continue }
            if ($line -match '(?:^|[{,])\s*"?(?:[\w./-]+\.)?url"?\s*[=:]\s*"?jdbc:postgresql:') { return $true }
        }
    } catch { }
    return $false
}

function Test-DatabaseProviderReady {
    param(
        [string]$Content,
        [string]$ExpectedBackend = "PostgreSQL"
    )
    $pools = [regex]::Matches($Content, '\[数据库\] 连接池已建立\(([^)\r\n]+)\):')
    if (-not $pools.Count) { return $false }
    foreach ($m in $pools) { if ($m.Groups[1].Value -cne $ExpectedBackend) { return $false } }
    $last = $pools[$pools.Count - 1]
    return $Content.Substring($last.Index + $last.Length).Contains("[数据库] SA 3.4 Database Provider 已注册")
}

function Test-PostgreSqlProviderReady {
    param([string]$Content)
    return Test-DatabaseProviderReady -Content $Content -ExpectedBackend "PostgreSQL"
}

function Get-ServerDatabaseType {
    param([string]$TargetServerDir)
    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($TargetServerDir)) {
        $candidates.Add((Join-Path $TargetServerDir "config\scripts\data\config.conf"))
    }
    $candidates.Add((Join-Path $ScriptsSourceDir "data\config.conf"))

    foreach ($cf in $candidates) {
        if (-not (Test-Path -LiteralPath $cf -PathType Leaf)) { continue }
        try {
            $isPg = $false
            foreach ($rawLine in [System.IO.File]::ReadAllLines($cf, [System.Text.Encoding]::UTF8)) {
                $t = $rawLine.Trim()
                if ($t.Length -eq 0 -or $t.StartsWith("#") -or $t.StartsWith("//")) { continue }
                if ($t -match '(?i)(org\.postgresql\.Driver|jdbc:postgresql:)') {
                    $isPg = $true
                    break
                }
            }
            if ($isPg) { return "PostgreSQL" }
            return "H2"
        } catch { }
    }
    if (-not [string]::IsNullOrWhiteSpace($TargetServerDir)) { return "H2" }
    return "N/A"
}

function Get-JavaVersionSummary {
    param([hashtable]$Props)
    $javaExe = Get-ServerPropValue -Props $Props -Names @("java", "javaExe") -Default "java"
    try {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $javaExe
        $psi.Arguments = "-version"
        $psi.UseShellExecute = $false
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $psi.CreateNoWindow = $true
        $p = New-Object System.Diagnostics.Process
        $p.StartInfo = $psi
        if (-not $p.Start()) { return "unknown" }
        $errTxt = $p.StandardError.ReadToEnd()
        $outTxt = $p.StandardOutput.ReadToEnd()
        $p.WaitForExit(3000) | Out-Null
        $combined = if (-not [string]::IsNullOrWhiteSpace($errTxt)) { $errTxt } else { $outTxt }
        $first = ($combined -split '\r?\n' | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -First 1)
        if (-not [string]::IsNullOrWhiteSpace($first)) { return $first.Trim() }
    } catch { }
    return "unknown"
}

function Get-EnvironmentSummary {
    param([string]$TargetServerDir = "")
    $props = if (-not [string]::IsNullOrWhiteSpace($TargetServerDir)) { Get-ServerPropertiesMap -TargetServerDir $TargetServerDir } else { @{} }
    $editionName = if ($PSVersionTable.PSEdition) { [string]$PSVersionTable.PSEdition } else { "Desktop" }
    $psVer = "{0} ({1})" -f $PSVersionTable.PSVersion.ToString(), $editionName
    return [ordered]@{
        os             = [System.Environment]::OSVersion.VersionString
        osFamily       = (Get-OsFamily)
        runtime        = "powershell $psVer"
        tool           = "mdt-dev.ps1"
        powershell     = $psVer
        java           = Get-JavaVersionSummary -Props $props
        serverDir      = if ([string]::IsNullOrWhiteSpace($TargetServerDir)) { $null } else { $TargetServerDir }
        serverRole     = Get-ReportedServerRole -TargetServerDir $TargetServerDir
        serverJar      = Get-ServerJarName -TargetServerDir $TargetServerDir -Props $props
        scriptAgentJar = Get-ServerScriptAgentJarName -TargetServerDir $TargetServerDir
        database       = Get-ServerDatabaseType -TargetServerDir $TargetServerDir
        gamePort       = $GamePort
        socketHost     = $SocketHost
        socketPort     = $SocketPort
    }
}

function Get-CoreLibDiffInfo {
    param([switch]$ForceRefresh)
    if ($null -ne $script:CachedCoreLibDiff -and (-not $ForceRefresh)) {
        return $script:CachedCoreLibDiff
    }

    $committedKt = New-Object System.Collections.Generic.List[string]
    $uncommittedKt = New-Object System.Collections.Generic.List[string]
    $allScriptsSet = New-Object System.Collections.Generic.HashSet[string]([System.StringComparer]::OrdinalIgnoreCase)
    $allKtSet = New-Object System.Collections.Generic.HashSet[string]([System.StringComparer]::OrdinalIgnoreCase)
    $resolvedBaseRef = ""
    $mergeBaseSha = ""
    $mergeBaseShort = ""
    $detectionMode = "worktree-only"

    $isGit = Test-Path -LiteralPath (Join-Path $RepoRoot ".git")
    if ($isGit) {
        $branchRes = Invoke-GitCapture @("rev-parse", "--abbrev-ref", "HEAD")
        $curBranch = if ($branchRes.ExitCode -eq 0 -and $branchRes.Lines.Count -gt 0) { ([string]$branchRes.Lines[0]).Trim() } else { "" }

        if (-not [string]::IsNullOrWhiteSpace($BaseRef)) {
            $chk = Invoke-GitCapture @("rev-parse", "--verify", "${BaseRef}^{commit}")
            if ($chk.ExitCode -ne 0 -or $chk.Lines.Count -eq 0) {
                throw "无法解析指定的 -BaseRef 提交引用: $BaseRef"
            }
            $resolvedBaseRef = $BaseRef
            $mb = Invoke-GitCapture @("merge-base", $BaseRef, "HEAD")
            if ($mb.ExitCode -eq 0 -and $mb.Lines.Count -gt 0) {
                $mergeBaseSha = ([string]$mb.Lines[0]).Trim()
                $detectionMode = "explicit-merge-base"
            } else {
                $mergeBaseSha = ([string]$chk.Lines[0]).Trim()
                $detectionMode = "explicit-commit"
            }
        } else {
            $candidates = @("origin/main", "main")
            foreach ($cand in $candidates) {
                $chk = Invoke-GitCapture @("rev-parse", "--verify", "${cand}^{commit}")
                if ($chk.ExitCode -eq 0 -and $chk.Lines.Count -gt 0) {
                    $mb = Invoke-GitCapture @("merge-base", $cand, "HEAD")
                    if ($mb.ExitCode -eq 0 -and $mb.Lines.Count -gt 0) {
                        $resolvedBaseRef = $cand
                        $mergeBaseSha = ([string]$mb.Lines[0]).Trim()
                        $detectionMode = "auto-merge-base"
                        break
                    }
                }
            }
        }

        if (-not [string]::IsNullOrWhiteSpace($mergeBaseSha)) {
            $mergeBaseShort = if ($mergeBaseSha.Length -ge 7) { $mergeBaseSha.Substring(0, 7) } else { $mergeBaseSha }
            $diffRes = Invoke-GitCapture @("diff", "--name-only", $mergeBaseSha, "HEAD")
            if ($diffRes.ExitCode -eq 0) {
                foreach ($dl in $diffRes.Lines) {
                    $p = ([string]$dl).Trim().Trim('"').Replace('\', '/')
                    if ([string]::IsNullOrWhiteSpace($p)) { continue }
                    if ($p -match '(^|/)scripts/.*\.(kts|kt)$' -and $p -notmatch '/(cache|data|external-cp)/') {
                        [void]$allScriptsSet.Add($p)
                    }
                    if ($p -match '(^|/)scripts/.*\.kt$' -and $p -notmatch '/(cache|data|external-cp)/') {
                        $realChk = Invoke-GitCapture @("diff", "--ignore-cr-at-eol", "--quiet", $mergeBaseSha, "HEAD", "--", $p)
                        if ($realChk.ExitCode -ne 0) {
                            $committedKt.Add($p)
                            [void]$allKtSet.Add($p)
                        }
                    }
                }
            }
        }

        $stRes = Invoke-GitCapture @("status", "--porcelain", "-uall")
        if ($stRes.ExitCode -eq 0) {
            foreach ($sl in $stRes.Lines) {
                $sLine = [string]$sl
                if ($sLine.Length -lt 4) { continue }
                $statusTag = $sLine.Substring(0, 2)
                $pathPart = $sLine.Substring(3).Trim().Trim('"').Replace('\', '/')
                if ($pathPart.Contains(" -> ")) {
                    $pathPart = ($pathPart -split ' -> ', 2)[1].Trim().Trim('"')
                }
                if ($pathPart -match '(^|/)scripts/.*\.(kts|kt)$' -and $pathPart -notmatch '/(cache|data|external-cp)/') {
                    [void]$allScriptsSet.Add($pathPart)
                }
                if ($pathPart -match '(^|/)scripts/.*\.kt$' -and $pathPart -notmatch '/(cache|data|external-cp)/') {
                    $includeIt = $true
                    if ($statusTag -notmatch '\?' -and $statusTag -notmatch '[AD]') {
                        $realDiff = Invoke-GitCapture @("diff", "--ignore-cr-at-eol", "HEAD", "--", $pathPart)
                        if ($realDiff.ExitCode -eq 0 -and $realDiff.Lines.Count -eq 0) {
                            $includeIt = $false
                        }
                    }
                    if ($includeIt) {
                        $uncommittedKt.Add($pathPart)
                        [void]$allKtSet.Add($pathPart)
                    }
                }
            }
        }
    }

    $allKtSorted = @($allKtSet | Sort-Object)
    $info = [ordered]@{
        baseRef                = $resolvedBaseRef
        mergeBase              = $mergeBaseSha
        mergeBaseShort         = $mergeBaseShort
        detectionMode          = $detectionMode
        hasCoreLibChanges      = ($allKtSorted.Count -gt 0)
        committedKtFiles       = @($committedKt | Sort-Object -Unique)
        uncommittedKtFiles     = @($uncommittedKt | Sort-Object -Unique)
        allKtFiles             = $allKtSorted
        scriptChangeCount      = $allScriptsSet.Count
        clearCacheRequested    = [bool]$ClearCache
        clearCacheEffective    = [bool]$ClearCache
        clearCacheAutoUpgraded = $false
        upgradeReason          = ""
    }
    $script:CachedCoreLibDiff = $info
    return $info
}

function Assert-SafeServerDir {
    param(
        [Parameter(Mandatory = $true)][string]$TargetServerDir,
        [string]$Operation = "operation"
    )

    if ([string]::IsNullOrWhiteSpace($TargetServerDir)) {
        throw "拒绝执行 ${Operation}：测试服目录为空。"
    }
    if (-not (Test-Path -LiteralPath $TargetServerDir -PathType Container)) {
        throw "拒绝执行 ${Operation}：测试服目录不存在或不是目录: $TargetServerDir"
    }

    $fullSrv = (Resolve-Path -LiteralPath $TargetServerDir).Path
    $srvKey = Get-NormalizedPathKey $fullSrv
    $repoKey = Get-NormalizedPathKey $RepoRoot
    $scriptsKey = Get-NormalizedPathKey $ScriptsSourceDir

    # 1. 禁止目标目录含 .git（无论是普通仓库目录还是 worktree 的 .git 文件）
    if (Test-Path -LiteralPath (Join-Path $fullSrv ".git")) {
        throw "拒绝执行 ${Operation}：目标目录包含 .git（疑似 Git 源码仓或工作树），严禁当作测试服目录操作: $fullSrv"
    }

    # 2. 禁止目标目录本身是源码仓特征目录（含 tools/mdt-dev.ps1 或 tools/mdt-dev.py 或顶层 scripts/*.kt(s)）
    if ((Test-Path -LiteralPath (Join-Path $fullSrv "tools\mdt-dev.ps1")) -or (Test-Path -LiteralPath (Join-Path $fullSrv "tools\mdt-dev.py"))) {
        throw "拒绝执行 ${Operation}：目标目录包含 tools/mdt-dev 工具（疑似源码仓根目录），严禁当作测试服目录操作: $fullSrv"
    }
    $topScripts = Join-Path $fullSrv "scripts"
    if (Test-Path -LiteralPath $topScripts -PathType Container) {
        $hasKtInTop = Get-ChildItem -LiteralPath $topScripts -Recurse -File -Include "*.kts", "*.kt" -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($null -ne $hasKtInTop) {
            throw "拒绝执行 ${Operation}：目标目录存在顶层 scripts/ 源码目录，疑似插件源码仓而非独立测试服目录: $fullSrv"
        }
    }

    # 3. 禁止与当前工作树根目录 / 脚本源码目录非法重叠
    if ($srvKey -eq $repoKey -or $srvKey -eq $scriptsKey) {
        throw "拒绝执行 ${Operation}：目标目录与当前源码路径重叠，严禁操作: $fullSrv"
    }
    if ($repoKey.StartsWith($srvKey + "\")) {
        throw "拒绝执行 ${Operation}：目标目录是当前源码仓的上级目录，严禁操作: $fullSrv"
    }
    if ($srvKey.StartsWith($scriptsKey + "\")) {
        throw "拒绝执行 ${Operation}：目标目录位于当前脚本源码目录内部，严禁操作: $fullSrv"
    }
    if ($RepoLayout -eq "plugin-repo" -and $scriptsKey.StartsWith($srvKey + "\")) {
        throw "拒绝执行 ${Operation}：目标目录包含当前插件仓源码，严禁操作: $fullSrv"
    }
    if ($srvKey -match '\\scriptagent4mindustryext-mdtdo(\\|$)') {
        throw "拒绝执行 ${Operation}：目标目录位于开源插件仓路径下，严禁当作测试服目录操作: $fullSrv"
    }
    if ($RepoLayout -eq "mdtdo-workspace") {
        $expectedDefaultKey = Get-NormalizedPathKey $DefaultServerDir
        if ($srvKey.StartsWith($repoKey + "\") -and $srvKey -ne $expectedDefaultKey -and (-not $srvKey.StartsWith((Get-NormalizedPathKey (Join-Path $RepoRoot ".scratch")) + "\"))) {
            throw "拒绝执行 ${Operation}：主工作区内仅允许操作 mdtserver 或 .scratch 隔离测试目录: $fullSrv"
        }
    }

    # 4. 生产服保护标记检查
    foreach ($prodMarker in @(".mdt-prod-lock", ".production", "PRODUCTION.lock")) {
        if (Test-Path -LiteralPath (Join-Path $fullSrv $prodMarker)) {
            throw "拒绝执行 ${Operation}：目标目录存在生产保护标记 ($prodMarker)，严禁开发工具触碰生产服: $fullSrv"
        }
    }
    $props = Get-ServerPropertiesMap -TargetServerDir $fullSrv
    if ($Operation -notin @('stop','status')) {
        $actualRole = Get-LocalServerRole -TargetServerDir $fullSrv
        if ($ServerRole -and $ServerRole -cne $actualRole) { throw '期望服务器角色与目标启动配置不一致。' }
    }
    $forbidFlag = Get-ServerPropValue -Props $props -Names @("mdtDevForbid", "forbidMdtDev") -Default ""
    $envFlag = Get-ServerPropValue -Props $props -Names @("environment", "env", "serverEnv") -Default ""
    if ($forbidFlag -match '^(?i:true|1|yes|on)$' -or $envFlag -match '^(?i:prod|production)$') {
        throw "拒绝执行 ${Operation}：目标 server.properties 标记为生产服/禁止开发工具操作: $fullSrv"
    }

    # 5. 独立测试服基本特征检查
    $hasStartPs1 = Test-Path -LiteralPath (Join-Path $fullSrv "start-server.ps1") -PathType Leaf
    $hasStartSh = Test-Path -LiteralPath (Join-Path $fullSrv "start-server.sh") -PathType Leaf
    $hasProps = Test-Path -LiteralPath (Join-Path $fullSrv "server.properties") -PathType Leaf
    $hasJar = $null -ne (Get-ChildItem -LiteralPath $fullSrv -Filter "server-*.jar" -File -ErrorAction SilentlyContinue | Select-Object -First 1)
    if (-not ($hasStartPs1 -or $hasStartSh -or $hasProps -or $hasJar)) {
        throw "拒绝执行 ${Operation}：目标目录缺少独立测试服特征（未发现 start-server.ps1/sh、server.properties 或 server-*.jar）: $fullSrv"
    }
}

function Test-ServerPortConsistency {
    param([string]$TargetServerDir)
    $props = Get-ServerPropertiesMap -TargetServerDir $TargetServerDir
    if ($props.Count -eq 0) { return }

    $cfgGamePortStr = Get-ServerPropValue -Props $props -Names @("port") -Default "6567"
    $cfgSockPortStr = Get-ServerPropValue -Props $props -Names @("socketInputPort") -Default "6859"
    $cfgSockEnabled = Get-ServerPropValue -Props $props -Names @("socketInput") -Default "false"
    $cfgSockAddr = Get-ServerPropValue -Props $props -Names @("socketInputAddress") -Default "localhost"

    $cfgGamePort = 0
    if ([int]::TryParse($cfgGamePortStr, [ref]$cfgGamePort) -and $cfgGamePort -ne $GamePort) {
        Write-Warning ("端口不一致：当前探测 gamePort={0}，但目标 server.properties 的 port={1}（注意：修改 tools/dev-local.json 探测端口不会自动改变启动器实际监听端口）。" -f $GamePort, $cfgGamePort)
    }
    $cfgSockPort = 0
    if ([int]::TryParse($cfgSockPortStr, [ref]$cfgSockPort) -and $cfgSockPort -ne $SocketPort) {
        Write-Warning ("端口不一致：当前探测 socketPort={0}，但目标 server.properties 的 socketInputPort={1}（注意：修改 tools/dev-local.json 或 -SocketPort 不会自动改变启动器实际监听端口）。" -f $SocketPort, $cfgSockPort)
    }
    if ($cfgSockEnabled -notmatch '^(?i:true|1|yes|on)$') {
        Write-Warning ("目标 server.properties 未开启 socketInput=true（当前值: '{0}'，地址: '{1}'），冷启动诊断门禁将因无法连接控制台 Socket 而 FAIL。" -f $cfgSockEnabled, $cfgSockAddr)
    }
}

function Get-EffectiveServerPorts {
    param([string]$TargetServerDir)
    $gamePorts = New-Object System.Collections.Generic.List[int]
    $sockPorts = New-Object System.Collections.Generic.List[int]
    $gamePorts.Add($GamePort)
    $sockPorts.Add($SocketPort)
    $props = Get-ServerPropertiesMap -TargetServerDir $TargetServerDir
    if ($props.Count -gt 0) {
        $pGame = 0
        if ([int]::TryParse((Get-ServerPropValue -Props $props -Names @("port") -Default ""), [ref]$pGame) -and $pGame -gt 0 -and (-not $gamePorts.Contains($pGame))) {
            $gamePorts.Add($pGame)
        }
        $pSock = 0
        if ([int]::TryParse((Get-ServerPropValue -Props $props -Names @("socketInputPort") -Default ""), [ref]$pSock) -and $pSock -gt 0 -and (-not $sockPorts.Contains($pSock))) {
            $sockPorts.Add($pSock)
        }
    }
    return [pscustomobject]@{
        GamePorts   = @($gamePorts.ToArray())
        SocketPorts = @($sockPorts.ToArray())
    }
}

function Get-PortListeningPids {
    param([int]$PortNum)
    $pids = New-Object System.Collections.Generic.List[int]
    $seen = New-Object System.Collections.Generic.HashSet[int]
    if ($PortNum -le 0) { return @() }
    try {
        $lines = (& netstat -ano 2>$null)
        foreach ($line in $lines) {
            if ($line -match "[:\]]${PortNum}\s+" -and ($line -match "\bLISTENING\b" -or $line -match "^\s*UDP\b")) {
                $parts = ($line.Trim() -split '\s+')
                $lastTok = if ($parts.Count -gt 0) { $parts[$parts.Count - 1] } else { "" }
                $pidVal = 0
                if ([int]::TryParse($lastTok, [ref]$pidVal) -and $pidVal -gt 0 -and $seen.Add($pidVal)) {
                    $pids.Add($pidVal)
                }
            }
        }
    } catch { }
    return @($pids.ToArray())
}

function Get-ServerDirCmdlineProcesses {
    param([string]$TargetServerDir)
    $found = New-Object System.Collections.Generic.List[object]
    $seen = New-Object System.Collections.Generic.HashSet[int]
    if ([string]::IsNullOrWhiteSpace($TargetServerDir)) { return @() }
    $normSrv = Get-NormalizedPathKey $TargetServerDir
    $normSlash = $normSrv.Replace('\', '/')
    try {
        $allProcs = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue)
        $ppidMap = @{}
        foreach ($row in $allProcs) { $ppidMap[[int]$row.ProcessId] = [int]$row.ParentProcessId }
        $ancestors = New-Object System.Collections.Generic.HashSet[int]
        [void]$ancestors.Add($PID)
        $cur = $PID
        for ($i = 0; $i -lt 12; $i++) {
            if (-not $ppidMap.ContainsKey($cur)) { break }
            $nxt = $ppidMap[$cur]
            if ($nxt -le 0 -or (-not $ancestors.Add($nxt))) { break }
            $cur = $nxt
        }
        foreach ($proc in $allProcs) {
            $pidVal = [int]$proc.ProcessId
            if ($pidVal -le 0 -or $ancestors.Contains($pidVal) -or $seen.Contains($pidVal)) { continue }
            $pName = [string]$proc.Name
            if ($pName -notmatch '^(?i)(java|javaw|powershell|pwsh|cmd)\.exe$') { continue }
            $cmdLine = [string]$proc.CommandLine
            if ([string]::IsNullOrWhiteSpace($cmdLine)) { continue }
            $cmdLow = $cmdLine.ToLowerInvariant()
            if ($cmdLow.Contains("mdt-dev.ps1") -or $cmdLow.Contains("mdt-dev.py") -or $cmdLow.Contains("mdt-integrate.py")) { continue }
            $cmdSlash = $cmdLow.Replace('\', '/')
            $isServerCmd = ($cmdLow -match 'server-.*\.jar') -or $cmdLow.Contains("start-server.ps1") -or $cmdLow.Contains("start-server.sh")
            if (($cmdLow.Contains($normSrv) -or $cmdSlash.Contains($normSlash)) -and ($isServerCmd -or $pName -match '^(?i)(java|javaw)\.exe$')) {
                [void]$seen.Add($pidVal)
                $found.Add([pscustomobject]@{ Id = $pidVal; Name = $pName; Source = "cmdline" })
            }
        }
    } catch { }
    return @($found.ToArray())
}

function Get-UnownedServerOccupancy {
    param(
        [Parameter(Mandatory = $true)][string]$TargetServerDir,
        [int[]]$AllowedPids = @(),
        [bool]$LockExists = $false
    )
    $allow = New-Object System.Collections.Generic.HashSet[int]
    [void]$allow.Add($PID)
    foreach ($ap in $AllowedPids) {
        if ($ap -gt 0) { [void]$allow.Add($ap) }
    }
    $unownedProcs = New-Object System.Collections.Generic.List[object]
    $seenPids = New-Object System.Collections.Generic.HashSet[int]

    if (-not $LockExists) {
        $meta = Read-PidMeta -TargetServerDir $TargetServerDir
        if ($null -ne $meta) {
            foreach ($pair in @(@("javaPid", "java"), @("wrapperPid", "wrapper"))) {
                $pidVal = if ($meta.PSObject.Properties[$pair[0]]) { [int]$meta.($pair[0]) } else { 0 }
                if ($pidVal -gt 0 -and (-not $allow.Contains($pidVal)) -and $seenPids.Add($pidVal) -and (Test-ProcessAlive -ProcessId $pidVal)) {
                    $unownedProcs.Add([pscustomobject]@{ Id = $pidVal; Name = $pair[1]; Source = "orphan-pidfile" })
                }
            }
        }
    }

    foreach ($p in (Get-ServerDirCmdlineProcesses -TargetServerDir $TargetServerDir)) {
        if ((-not $allow.Contains([int]$p.Id)) -and $seenPids.Add([int]$p.Id)) {
            $unownedProcs.Add($p)
        }
    }

    $portsInfo = Get-EffectiveServerPorts -TargetServerDir $TargetServerDir
    $occupiedPorts = New-Object System.Collections.Generic.List[object]
    foreach ($entry in @(@("gamePort", $portsInfo.GamePorts), @("socketPort", $portsInfo.SocketPorts))) {
        $kind = $entry[0]
        foreach ($portNum in $entry[1]) {
            $lpids = @(Get-PortListeningPids -PortNum $portNum | Where-Object { -not $allow.Contains($_) })
            if ($lpids.Count -gt 0) {
                $occupiedPorts.Add([pscustomobject]@{ Kind = $kind; Port = $portNum; Pids = $lpids })
            } else {
                $isBusy = if ($kind -eq "socketPort") {
                    Test-TcpPortOpen -HostName $SocketHost -PortNum $portNum -TimeoutMs 200
                } else {
                    Test-UdpOrTcpPortListening -PortNum $portNum
                }
                if ($isBusy -and $allow.Count -le 1) {
                    $occupiedPorts.Add([pscustomobject]@{ Kind = $kind; Port = $portNum; Pids = @() })
                }
            }
        }
    }

    return [pscustomobject]@{
        Occupied         = ($unownedProcs.Count -gt 0 -or $occupiedPorts.Count -gt 0)
        UnownedProcesses = @($unownedProcs.ToArray())
        OccupiedPorts    = @($occupiedPorts.ToArray())
    }
}

function Assert-NoUnownedServerOccupancy {
    param(
        [Parameter(Mandatory = $true)][string]$TargetServerDir,
        [Parameter(Mandatory = $true)][string]$Operation,
        [int[]]$AllowedPids = @(),
        [bool]$LockExists = $false
    )
    $occ = Get-UnownedServerOccupancy -TargetServerDir $TargetServerDir -AllowedPids $AllowedPids -LockExists $LockExists
    if (-not $occ.Occupied) { return }
    $details = New-Object System.Collections.Generic.List[string]
    if ($occ.UnownedProcesses.Count -gt 0) {
        $pStr = ($occ.UnownedProcesses | ForEach-Object { "$($_.Name)#$($_.Id)($($_.Source))" }) -join ", "
        $details.Add("无锁/外部服务端进程=[$pStr]")
    }
    if ($occ.OccupiedPorts.Count -gt 0) {
        $ptStr = ($occ.OccupiedPorts | ForEach-Object {
            $pidTxt = if ($_.Pids.Count -gt 0) { ($_.Pids -join ",") } else { "unknown" }
            "$($_.Kind):$($_.Port)(PID=$pidTxt)"
        }) -join ", "
        $details.Add("占用端口=[$ptStr]")
    }
    throw ("检测到无 .mdt-dev-lock.json 归属或非本工作树锁的运行中服务端/端口占用，已阻断 {0}（未镜像任何脚本、未清缓存且未停止外部进程）：{1} | {2}。请先确认归属并手动停止原服务端进程，或改用独立测试服目录与空闲端口。" -f $Operation, $TargetServerDir, ($details -join " ; "))
}

function Compute-ManagedScriptsDigest {
    param([string]$ScriptsDir)
    if ([string]::IsNullOrWhiteSpace($ScriptsDir) -or (-not (Test-Path -LiteralPath $ScriptsDir -PathType Container))) {
        return ""
    }
    $rootFull = (Resolve-Path -LiteralPath $ScriptsDir).Path.TrimEnd('\', '/')
    $excludedDirs = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
    foreach ($d in @("cache", "data", "external-cp")) { [void]$excludedDirs.Add($d) }
    $entries = New-Object 'System.Collections.Generic.List[object]'

    $stack = New-Object 'System.Collections.Generic.Stack[System.IO.DirectoryInfo]'
    $stack.Push((New-Object System.IO.DirectoryInfo($rootFull)))
    while ($stack.Count -gt 0) {
        $curDir = $stack.Pop()
        foreach ($sub in $curDir.GetDirectories()) {
            if (-not $excludedDirs.Contains($sub.Name)) {
                $stack.Push($sub)
            }
        }
        foreach ($fi in $curDir.GetFiles()) {
            $low = $fi.Name.ToLowerInvariant()
            if ($low -eq ".gitkeep" -or $low.EndsWith(".ktc") -or $low.EndsWith(".db") -or $low.EndsWith(".log")) {
                continue
            }
            $rel = $fi.FullName.Substring($rootFull.Length + 1).Replace('\', '/')
            $entries.Add([pscustomobject]@{ Rel = $rel; FullName = $fi.FullName })
        }
    }
    if ($entries.Count -eq 0) { return "" }

    $arr = $entries.ToArray()
    [System.Array]::Sort($arr, [System.Comparison[object]]{
        param($a, $b)
        [System.StringComparer]::Ordinal.Compare($a.Rel, $b.Rel)
    })

    $sha = [System.Security.Cryptography.SHA256]::Create()
    $ms = New-Object System.IO.MemoryStream
    try {
        foreach ($item in $arr) {
            $fs = [System.IO.File]::OpenRead($item.FullName)
            try {
                $fHashBytes = $sha.ComputeHash($fs)
            } finally {
                $fs.Dispose()
            }
            $fHex = ([System.BitConverter]::ToString($fHashBytes).Replace("-", "")).ToLowerInvariant()
            $lineBytes = $Utf8NoBom.GetBytes(("{0}`0{1}`n" -f $item.Rel, $fHex))
            $ms.Write($lineBytes, 0, $lineBytes.Length)
        }
        $ms.Position = 0
        $aggBytes = $sha.ComputeHash($ms)
        return ([System.BitConverter]::ToString($aggBytes).Replace("-", "")).ToLowerInvariant()
    } finally {
        $ms.Dispose()
        $sha.Dispose()
    }
}

function Get-ServerLockFilePath {
    param([string]$TargetServerDir)
    return (Join-Path $TargetServerDir ".mdt-dev-lock.json")
}

function Get-ServerPidFilePath {
    param([string]$TargetServerDir)
    return (Join-Path $TargetServerDir ".mdt-dev-server.pid")
}

function Read-JsonFileSafe {
    param([string]$FilePath)
    if ([string]::IsNullOrWhiteSpace($FilePath) -or (-not (Test-Path -LiteralPath $FilePath -PathType Leaf))) {
        return $null
    }
    try {
        $raw = [System.IO.File]::ReadAllText($FilePath, [System.Text.Encoding]::UTF8)
        if ([string]::IsNullOrWhiteSpace($raw)) { return $null }
        return ($raw | ConvertFrom-Json)
    } catch {
        return $null
    }
}

function Get-ServerDirLockStatus {
    param([string]$TargetServerDir)
    $lockPath = Get-ServerLockFilePath -TargetServerDir $TargetServerDir
    $lockObj = Read-JsonFileSafe -FilePath $lockPath
    $exists = Test-Path -LiteralPath $lockPath -PathType Leaf

    $myWorktreeKey = Get-NormalizedPathKey $RepoRoot
    $lockWorktreeKey = if ($null -ne $lockObj -and $lockObj.worktreePath) { Get-NormalizedPathKey ([string]$lockObj.worktreePath) } else { "" }
    $isSameWorktree = ($exists -and (-not [string]::IsNullOrWhiteSpace($lockWorktreeKey)) -and ($lockWorktreeKey -eq $myWorktreeKey))

    $ownerPid = if ($null -ne $lockObj -and $lockObj.ownerPid) { [int]$lockObj.ownerPid } else { 0 }
    $ownerAlive = ($ownerPid -gt 0 -and $ownerPid -ne $PID -and (Test-ProcessAlive -ProcessId $ownerPid))

    $lockJavaPid = if ($null -ne $lockObj -and $lockObj.serverJavaPid) { [int]$lockObj.serverJavaPid } else { 0 }
    $lockWrapPid = if ($null -ne $lockObj -and $lockObj.serverWrapperPid) { [int]$lockObj.serverWrapperPid } else { 0 }
    $lockServerAlive = (Test-ProcessAlive -ProcessId $lockJavaPid) -or (Test-ProcessAlive -ProcessId $lockWrapPid)

    $dirProcs = Get-ServerManagedProcesses -TargetServerDir $TargetServerDir
    $anyServerAlive = $lockServerAlive -or ($dirProcs.Count -gt 0)

    $isActive = $ownerAlive -or $anyServerAlive
    $isForeignActive = $exists -and (-not $isSameWorktree) -and $isActive
    $isStale = $exists -and (-not $isActive)

    return [pscustomobject]@{
        LockPath        = $lockPath
        Exists          = $exists
        Lock            = $lockObj
        IsSameWorktree  = $isSameWorktree
        OwnerPid        = $ownerPid
        OwnerAlive      = $ownerAlive
        ServerAlive     = $anyServerAlive
        ManagedProcs    = $dirProcs
        IsActive        = $isActive
        IsForeignActive = $isForeignActive
        IsStale         = $isStale
    }
}

function Format-LockHolderSummary {
    param($LockStatus)
    $l = $LockStatus.Lock
    if ($null -eq $l) { return "锁文件存在但无法解析: $($LockStatus.LockPath)" }
    $wt = if ($l.worktreePath) { [string]$l.worktreePath } else { "(未知工作树)" }
    $op = if ($l.action) { [string]$l.action } else { "unknown" }
    $tool = if ($l.ownerTool) { [string]$l.ownerTool } else { "mdt-dev.ps1" }
    $sha = if ($l.headCommit) { ([string]$l.headCommit).Substring(0, [Math]::Min(7, ([string]$l.headCommit).Length)) } else { "?" }
    $at = if ($l.acquiredAt) { [string]$l.acquiredAt } else { "?" }
    $jPid = if ($l.serverJavaPid) { [int]$l.serverJavaPid } else { 0 }
    return ("持有工作树={0} | tool={1} | ownerPid={2}(alive={3}) | serverJavaPid={4}(serverAlive={5}) | action={6} | commit={7} | acquiredAt={8}" -f `
        $wt, $tool, $LockStatus.OwnerPid, $LockStatus.OwnerAlive, $jPid, $LockStatus.ServerAlive, $op, $sha, $at)
}

function Enter-ServerDirLock {
    param(
        [Parameter(Mandatory = $true)][string]$TargetServerDir,
        [Parameter(Mandatory = $true)][string]$Operation,
        [int]$WaitSec = 0
    )

    Assert-SafeServerDir -TargetServerDir $TargetServerDir -Operation $Operation
    $lockPath = Get-ServerLockFilePath -TargetServerDir $TargetServerDir
    $gitCtx = Get-GitContext
    $lockId = [Guid]::NewGuid().ToString("N")
    $deadline = (Get-Date).AddSeconds([Math]::Max(0, $WaitSec))
    $lastWaitLog = [datetime]::MinValue

    while ($true) {
        $st = Get-ServerDirLockStatus -TargetServerDir $TargetServerDir

        if ($st.IsForeignActive) {
            if ((Get-Date) -lt $deadline) {
                if (((Get-Date) - $lastWaitLog).TotalSeconds -ge 5) {
                    Write-Host ("[Lock] 目标测试服正被其他工作树占用，等待释放（剩余 {0}s）：{1}" -f [Math]::Ceiling(($deadline - (Get-Date)).TotalSeconds), (Format-LockHolderSummary $st)) -ForegroundColor Yellow
                    $lastWaitLog = Get-Date
                }
                Start-Sleep -Seconds 1
                continue
            }
            throw ("测试服目录占用锁冲突（已阻断，未镜像脚本且未触碰进程）：{0} | {1}。请等待对方完成、在对方工作树停服，或传入 -WaitLockSec <秒> 排队等待。" -f $TargetServerDir, (Format-LockHolderSummary $st))
        }

        if ($st.Exists -and $st.IsSameWorktree -and $st.OwnerAlive) {
            if ((Get-Date) -lt $deadline) {
                if (((Get-Date) - $lastWaitLog).TotalSeconds -ge 5) {
                    Write-Host ("[Lock] 本工作区已有另一个 mdt-dev 进程正在操作该测试服，等待释放：{0}" -f (Format-LockHolderSummary $st)) -ForegroundColor Yellow
                    $lastWaitLog = Get-Date
                }
                Start-Sleep -Seconds 1
                continue
            }
            throw ("本工作区已有并发 mdt-dev 进程正在操作该测试服：{0} | {1}" -f $TargetServerDir, (Format-LockHolderSummary $st))
        }

        $prevWrapPid = 0
        $prevJavaPid = 0
        $allowedPids = New-Object System.Collections.Generic.List[int]
        if ($st.Exists -and $st.IsSameWorktree -and (-not $st.IsStale) -and $null -ne $st.Lock) {
            if ($st.Lock.serverWrapperPid) { $prevWrapPid = [int]$st.Lock.serverWrapperPid }
            if ($st.Lock.serverJavaPid) { $prevJavaPid = [int]$st.Lock.serverJavaPid }
            foreach ($pv in @($prevWrapPid, $prevJavaPid)) {
                if ($pv -gt 0 -and (Test-ProcessAlive -ProcessId $pv)) { $allowedPids.Add($pv) }
            }
            $pidMeta = Read-PidMeta -TargetServerDir $TargetServerDir
            if ($null -ne $pidMeta) {
                foreach ($pv in @($pidMeta.javaPid, $pidMeta.wrapperPid)) {
                    if ($pv -and [int]$pv -gt 0 -and (Test-ProcessAlive -ProcessId ([int]$pv))) { $allowedPids.Add([int]$pv) }
                }
            }
        }

        # Bug 1 防护：即使没有 .mdt-dev-lock.json（或仅剩陈旧锁），在获取锁/镜像/清缓存/停服前
        # 先拦截任何指向该目录的存活旧服务端进程或未知端口占用，绝不覆盖脚本或误杀外部进程。
        Assert-NoUnownedServerOccupancy -TargetServerDir $TargetServerDir -Operation $Operation -AllowedPids $allowedPids.ToArray() -LockExists ($st.Exists -and (-not $st.IsStale))

        if ($st.IsStale) {
            Write-Host ("[Lock] 清理已失效陈旧锁：{0}" -f (Format-LockHolderSummary $st)) -ForegroundColor DarkYellow
            Remove-Item -LiteralPath $lockPath -Force -ErrorAction SilentlyContinue
            $stalePidFile = Get-ServerPidFilePath -TargetServerDir $TargetServerDir
            if (Test-Path -LiteralPath $stalePidFile) {
                Remove-Item -LiteralPath $stalePidFile -Force -ErrorAction SilentlyContinue
            }
        } elseif ($st.Exists -and $st.IsSameWorktree -and (-not $st.OwnerAlive)) {
            Remove-Item -LiteralPath $lockPath -Force -ErrorAction SilentlyContinue
        }

        $nowIso = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ssK")
        $lockPayload = [ordered]@{
            schemaVersion    = 1
            lockId           = $lockId
            ownerPid         = $PID
            ownerHost        = $env:COMPUTERNAME
            ownerTool        = "mdt-dev.ps1"
            worktreePath     = $RepoRoot
            repoLayout       = $RepoLayout
            branch           = $gitCtx.branch
            headCommit       = $gitCtx.headCommit
            action           = $Operation
            acquiredAt       = $nowIso
            updatedAt        = $nowIso
            serverDir        = $TargetServerDir
            serverWrapperPid = $prevWrapPid
            serverJavaPid    = $prevJavaPid
            keepRunning      = $false
        }
        $jsonText = ($lockPayload | ConvertTo-Json -Depth 4)

        try {
            $fs = [System.IO.File]::Open($lockPath, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
            try {
                $bytes = $Utf8NoBom.GetBytes($jsonText)
                $fs.Write($bytes, 0, $bytes.Length)
                $fs.Flush()
            } finally {
                $fs.Dispose()
            }
            return @{
                LockId          = $lockId
                LockPath        = $lockPath
                TargetServerDir = $TargetServerDir
                Payload         = $lockPayload
            }
        } catch [System.IO.IOException] {
            if ((Get-Date) -lt $deadline) {
                Start-Sleep -Milliseconds 300
                continue
            }
            $raceSt = Get-ServerDirLockStatus -TargetServerDir $TargetServerDir
            if ($raceSt.IsForeignActive -or ($raceSt.Exists -and $raceSt.OwnerAlive)) {
                throw ("测试服目录占用锁并发竞争失败：{0} | {1}" -f $TargetServerDir, (Format-LockHolderSummary $raceSt))
            }
            Start-Sleep -Milliseconds 200
            continue
        }
    }
}

function Update-ServerDirLock {
    param(
        [hashtable]$LockHandle,
        [int]$ServerWrapperPid = -1,
        [int]$ServerJavaPid = -1,
        [Nullable[bool]]$KeepRunningFlag = $null
    )
    if ($null -eq $LockHandle -or [string]::IsNullOrWhiteSpace($LockHandle.LockPath)) { return }
    if (-not (Test-Path -LiteralPath $LockHandle.LockPath -PathType Leaf)) { return }
    $cur = Read-JsonFileSafe -FilePath $LockHandle.LockPath
    if ($null -eq $cur -or ([string]$cur.lockId -ne [string]$LockHandle.LockId)) { return }

    if ($ServerWrapperPid -ge 0) { $LockHandle.Payload.serverWrapperPid = $ServerWrapperPid }
    if ($ServerJavaPid -ge 0) { $LockHandle.Payload.serverJavaPid = $ServerJavaPid }
    if ($null -ne $KeepRunningFlag) { $LockHandle.Payload.keepRunning = [bool]$KeepRunningFlag }
    $LockHandle.Payload.updatedAt = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ssK")
    try {
        [System.IO.File]::WriteAllText($LockHandle.LockPath, ($LockHandle.Payload | ConvertTo-Json -Depth 4), $Utf8NoBom)
    } catch { }
}

function Exit-ServerDirLock {
    param(
        [hashtable]$LockHandle,
        [switch]$KeepIfServerRunning
    )
    if ($null -eq $LockHandle -or [string]::IsNullOrWhiteSpace($LockHandle.LockPath)) { return }
    if (-not (Test-Path -LiteralPath $LockHandle.LockPath -PathType Leaf)) { return }
    $cur = Read-JsonFileSafe -FilePath $LockHandle.LockPath
    if ($null -eq $cur -or ([string]$cur.lockId -ne [string]$LockHandle.LockId)) { return }

    if ($KeepIfServerRunning) {
        $dirProcs = Get-ServerManagedProcesses -TargetServerDir $LockHandle.TargetServerDir
        if ($dirProcs.Count -gt 0) {
            Update-ServerDirLock -LockHandle $LockHandle -KeepRunningFlag $true
            return
        }
    }
    Remove-Item -LiteralPath $LockHandle.LockPath -Force -ErrorAction SilentlyContinue
}

function Assert-ServerDirCanStop {
    param([Parameter(Mandatory = $true)][string]$TargetServerDir)
    Assert-SafeServerDir -TargetServerDir $TargetServerDir -Operation "stop"
    $st = Get-ServerDirLockStatus -TargetServerDir $TargetServerDir
    if ($st.IsForeignActive) {
        throw ("拒绝停服：目标测试服正由另一工作树占用（未触碰对方进程）：{0} | {1}" -f $TargetServerDir, (Format-LockHolderSummary $st))
    }
    if ($st.Exists -and $st.IsSameWorktree -and $st.OwnerAlive) {
        throw ("拒绝停服：本工作区仍有活动 mdt-dev 进程持有占用锁：{0} | {1}" -f $TargetServerDir, (Format-LockHolderSummary $st))
    }
    $allowedPids = New-Object System.Collections.Generic.List[int]
    if ($st.Exists -and $st.IsSameWorktree -and $null -ne $st.Lock) {
        foreach ($pv in @($st.Lock.serverJavaPid, $st.Lock.serverWrapperPid)) {
            if ($pv -and [int]$pv -gt 0 -and (Test-ProcessAlive -ProcessId ([int]$pv))) { $allowedPids.Add([int]$pv) }
        }
        $pidMeta = Read-PidMeta -TargetServerDir $TargetServerDir
        if ($null -ne $pidMeta) {
            foreach ($pv in @($pidMeta.javaPid, $pidMeta.wrapperPid)) {
                if ($pv -and [int]$pv -gt 0 -and (Test-ProcessAlive -ProcessId ([int]$pv))) { $allowedPids.Add([int]$pv) }
            }
        }
    }
    Assert-NoUnownedServerOccupancy -TargetServerDir $TargetServerDir -Operation "stop" -AllowedPids $allowedPids.ToArray() -LockExists ($st.Exists -and (-not $st.IsStale))
}

function Test-TcpPortOpen {
    param([string]$HostName, [int]$PortNum, [int]$TimeoutMs = 400)
    $client = $null
    try {
        $client = New-Object System.Net.Sockets.TcpClient
        $ar = $client.BeginConnect($HostName, $PortNum, $null, $null)
        $ok = $ar.AsyncWaitHandle.WaitOne($TimeoutMs)
        if (-not $ok) { return $false }
        $client.EndConnect($ar)
        return $true
    } catch {
        return $false
    } finally {
        if ($null -ne $client) { try { $client.Close() } catch { } }
    }
}

function Test-UdpOrTcpPortListening {
    param([int]$PortNum)
    try {
        $lines = (& netstat -ano 2>$null)
        foreach ($line in $lines) {
            if ($line -match "[:\]]${PortNum}\s+" -and ($line -match "\bLISTENING\b" -or $line -match "^\s*UDP\b")) {
                return $true
            }
        }
    } catch { }
    return $false
}

function Invoke-ConsoleSocketCommand {
    param(
        [Parameter(Mandatory = $true)][string]$CmdText,
        [string]$HostName = $SocketHost,
        [int]$PortNum = $SocketPort,
        [int]$MaxWaitMs = $WaitMs,
        [int]$IdleTimeoutMs = $IdleMs
    )

    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $client.NoDelay = $true
        $ar = $client.BeginConnect($HostName, $PortNum, $null, $null)
        if (-not $ar.AsyncWaitHandle.WaitOne(3000)) {
            throw "连接控制台 Socket 超时（${HostName}:${PortNum}）"
        }
        $client.EndConnect($ar)
        $stream = $client.GetStream()
        $bytes = $Utf8NoBom.GetBytes($CmdText + "`n")
        $stream.Write($bytes, 0, $bytes.Length)
        $stream.Flush()

        $buf = New-Object byte[] 8192
        $sb = New-Object System.Text.StringBuilder
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        $lastDataMs = -1L

        while ($sw.ElapsedMilliseconds -lt $MaxWaitMs) {
            $gotData = $false
            while ($stream.DataAvailable) {
                $n = $stream.Read($buf, 0, $buf.Length)
                if ($n -le 0) { break }
                [void]$sb.Append($Utf8NoBom.GetString($buf, 0, $n))
                $lastDataMs = $sw.ElapsedMilliseconds
                $gotData = $true
            }
            if ($lastDataMs -ge 0 -and ($sw.ElapsedMilliseconds - $lastDataMs) -ge $IdleTimeoutMs) {
                break
            }
            if (-not $gotData) {
                Start-Sleep -Milliseconds 40
            }
        }

        return $sb.ToString().TrimEnd("`r", "`n")
    } finally {
        try { $client.Close() } catch { }
    }
}

function Get-CleanTextNoAnsi {
    param([string]$Text)
    if ($null -eq $Text) { return "" }
    $noAnsi = [regex]::Replace($Text, '\x1B\[[0-?]*[ -/]*[@-~]', '')
    return [regex]::Replace($noAnsi, '\[[a-zA-Z0-9_#]+\]', '')
}

function Get-FilteredListFailedOutput {
    param([string]$RawText)
    $clean = Get-CleanTextNoAnsi $RawText
    if ([string]::IsNullOrWhiteSpace($clean)) { return "" }
    $kept = New-Object System.Collections.Generic.List[string]
    foreach ($rawLine in ($clean -split '\r?\n')) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrWhiteSpace($line)) { continue }
        if ($line -match '(加载地图脚本完成:|卸载地图脚本完成:|已热注册/刷新 \d+ 个服务器小音效资产|自动存档|Opened a server on port)') { continue }
        if ($line -match '^(强制换图为MapInfo\(|Autosaving\.\.\.$|Autosave completed\.$|可使用/mapcmd .+来打开地图特定指令!$)') { continue }
        if ($line -match '^Modifying the tech tree is not allowed \(.+\.json\)$') { continue }
        $kept.Add($line)
    }
    return ($kept -join "`n").Trim()
}

function Invoke-ConsoleSocketListFailedVerified {
    param(
        [string]$HostName = $SocketHost,
        [int]$PortNum = $SocketPort,
        [int]$TotalWaitMs = 5500
    )

    $result = [ordered]@{
        SaListOk           = $false
        SaListRaw          = ""
        SentinelReceived   = $false
        ScriptDiagFailed   = -1
        ListFailedItems    = @()
        ListFailedRaw      = ""
        Error              = ""
    }

    # 步骤 1：确认 sa 主指令本身已注册且响应正常
    $saListOut = ""
    for ($try = 0; $try -lt 3; $try++) {
        try {
            $saListOut = Get-CleanTextNoAnsi (Invoke-ConsoleSocketCommand -CmdText "sa list" -HostName $HostName -PortNum $PortNum -MaxWaitMs 3000 -IdleTimeoutMs 500)
            if ($saListOut -match '已加载模块') {
                $result.SaListOk = $true
                $result.SaListRaw = $saListOut
                break
            }
        } catch {
            $result.Error = "调用 sa list 失败: $($_.Exception.Message)"
        }
        Start-Sleep -Milliseconds 350
    }
    if (-not $result.SaListOk) {
        if ([string]::IsNullOrWhiteSpace($result.Error)) {
            $preview = ($saListOut -replace '\r?\n', ' | ').Trim()
            $result.Error = "sa list 未返回已加载模块列表（回显: '$preview'）"
        }
        return [pscustomobject]$result
    }

    # 步骤 2：在单条 TCP 连接上顺序发送 sa listFailed + 哨兵指令 scriptdiag failed，
    # 确认 sa listFailed 确已执行完毕（因为 0 故障时 sa listFailed 本身无回显）。
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $client.NoDelay = $true
        $ar = $client.BeginConnect($HostName, $PortNum, $null, $null)
        if (-not $ar.AsyncWaitHandle.WaitOne(3000)) {
            $result.Error = "连接控制台 Socket 超时（${HostName}:${PortNum}）"
            return [pscustomobject]$result
        }
        $client.EndConnect($ar)
        $stream = $client.GetStream()

        $cmd1 = $Utf8NoBom.GetBytes("sa listFailed`n")
        $stream.Write($cmd1, 0, $cmd1.Length)
        $stream.Flush()
        Start-Sleep -Milliseconds 350

        $cmd2 = $Utf8NoBom.GetBytes("scriptdiag failed`n")
        $stream.Write($cmd2, 0, $cmd2.Length)
        $stream.Flush()

        $buf = New-Object byte[] 8192
        $sb = New-Object System.Text.StringBuilder
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        $sentinelSeenMs = -1L
        $lastDataMs = -1L

        while ($sw.ElapsedMilliseconds -lt $TotalWaitMs) {
            $gotData = $false
            while ($stream.DataAvailable) {
                $n = $stream.Read($buf, 0, $buf.Length)
                if ($n -le 0) { break }
                [void]$sb.Append($Utf8NoBom.GetString($buf, 0, $n))
                $lastDataMs = $sw.ElapsedMilliseconds
                $gotData = $true
            }
            $curClean = Get-CleanTextNoAnsi $sb.ToString()
            if ($sentinelSeenMs -lt 0 -and $curClean -match '失败脚本：(\d+)\s*个') {
                $sentinelSeenMs = $sw.ElapsedMilliseconds
            }
            if ($sentinelSeenMs -ge 0 -and $lastDataMs -ge 0 -and ($sw.ElapsedMilliseconds - $lastDataMs) -ge 400) {
                break
            }
            if (-not $gotData) {
                Start-Sleep -Milliseconds 40
            }
        }

        $allClean = Get-CleanTextNoAnsi $sb.ToString()
        $lines = @($allClean -split '\r?\n')
        $sentinelIdx = -1
        for ($i = 0; $i -lt $lines.Count; $i++) {
            $m = [regex]::Match($lines[$i], '失败脚本：(\d+)\s*个')
            if ($m.Success) {
                $sentinelIdx = $i
                $result.SentinelReceived = $true
                $result.ScriptDiagFailed = [int]$m.Groups[1].Value
                break
            }
        }

        if (-not $result.SentinelReceived) {
            $result.Error = "sa listFailed 执行完成哨兵（scriptdiag failed）未返回预期输出"
            return [pscustomobject]$result
        }

        $beforeSentinel = if ($sentinelIdx -gt 0) { ($lines[0..($sentinelIdx - 1)] -join "`n") } else { "" }
        $filtered = Get-FilteredListFailedOutput $beforeSentinel
        $result.ListFailedRaw = $filtered
        if (-not [string]::IsNullOrWhiteSpace($filtered)) {
            $items = @($filtered -split '\r?\n' | ForEach-Object { $_.Trim() } | Where-Object { $_ -ne "" })
            $result.ListFailedItems = $items
            $result.Error = "sa listFailed 返回非空异常/故障脚本: $($items[0])"
        } elseif ($result.ScriptDiagFailed -ne 0) {
            $result.Error = "scriptdiag failed 报告存在 $($result.ScriptDiagFailed) 个失败脚本"
        }

        return [pscustomobject]$result
    } catch {
        $result.Error = "执行 sa listFailed 校验异常: $($_.Exception.Message)"
        return [pscustomobject]$result
    } finally {
        try { $client.Close() } catch { }
    }
}

function Get-FirstLogErrorLine {
    param([string[]]$CandidatePaths)
    $errRegex = '(?i)(ERROR|SEVERE|Exception\b|Error\b|Unresolved reference|编译.*失败|加载失败|无法启用|BindException|StackOverflowError|OutOfMemoryError|\[E\])'
    foreach ($p in $CandidatePaths) {
        if ([string]::IsNullOrWhiteSpace($p) -or (-not (Test-Path -LiteralPath $p -PathType Leaf))) { continue }
        try {
            $fs = [System.IO.File]::Open($p, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
            try {
                $sr = New-Object System.IO.StreamReader($fs, [System.Text.Encoding]::UTF8)
                while ($null -ne ($ln = $sr.ReadLine())) {
                    $clean = (Get-CleanTextNoAnsi $ln).Trim()
                    if ([string]::IsNullOrWhiteSpace($clean)) { continue }
                    if ($clean -match $errRegex) {
                        return $clean
                    }
                }
            } finally {
                $fs.Dispose()
            }
        } catch { }
    }
    return ""
}

function New-VerificationSummary {
    param(
        [Parameter(Mandatory = $true)][string]$ActionName,
        [Parameter(Mandatory = $true)][string]$Scope,
        [Parameter(Mandatory = $true)][bool]$Passed,
        [string]$TargetServerDir = "",
        [hashtable]$CoreLibDiff = $null,
        [hashtable]$Metrics = $null,
        [string[]]$Untested = @(),
        [hashtable]$Failure = $null,
        $ScriptsVerification = $null
    )

    $finishedAt = Get-Date
    $durationSec = [Math]::Round(($finishedAt - $script:InvocationStartTime).TotalSeconds, 1)
    $gitCtx = Get-GitContext
    $envInfo = Get-EnvironmentSummary -TargetServerDir $TargetServerDir

    $coreInfo = if ($null -ne $CoreLibDiff) {
        [ordered]@{
            baseRef                = $CoreLibDiff.baseRef
            mergeBase              = $CoreLibDiff.mergeBase
            detectionMode          = $CoreLibDiff.detectionMode
            hasCoreLibChanges      = [bool]$CoreLibDiff.hasCoreLibChanges
            committedKtFiles       = @($CoreLibDiff.committedKtFiles)
            uncommittedKtFiles     = @($CoreLibDiff.uncommittedKtFiles)
            clearCacheRequested    = [bool]$CoreLibDiff.clearCacheRequested
            clearCacheEffective    = [bool]$CoreLibDiff.clearCacheEffective
            clearCacheAutoUpgraded = [bool]$CoreLibDiff.clearCacheAutoUpgraded
            upgradeReason          = [string]$CoreLibDiff.upgradeReason
        }
    } else {
        $null
    }

    $untestedList = New-Object System.Collections.Generic.List[string]
    foreach ($u in $Untested) {
        if (-not [string]::IsNullOrWhiteSpace($u) -and (-not $untestedList.Contains($u))) {
            $untestedList.Add($u)
        }
    }
    if ($envInfo.database -eq "H2" -and ($Scope -match '^(cold|hot)')) {
        $pgNote = "PostgreSQL 数据库路径（当前实测环境为 H2）"
        if (-not $untestedList.Contains($pgNote)) { $untestedList.Add($pgNote) }
    }
    if ($envInfo.serverJar -ne "N/A" -and ($envInfo.serverJar -notmatch 'B513') -and ($Scope -match '^(cold|hot)')) {
        $b513Note = "MindustryX B513 生产基线版本（当前实测 JAR 为 $($envInfo.serverJar)）"
        if (-not $untestedList.Contains($b513Note)) { $untestedList.Add($b513Note) }
    }
    $osFam = [string]$envInfo.osFamily
    $osNote = if ($osFam -eq "windows") {
        "macOS 平台实机验证（当前运行于 Windows）"
    } elseif ($osFam -eq "macos") {
        "Windows 生产平台专属能力（smoke-web / smoke-email / updater/*.ps1 / trafficMonitor.kts netstat -e，当前运行于 macOS）"
    } else {
        "Windows 生产平台专属能力与 macOS 平台实机验证（当前运行于 Linux）"
    }
    if (-not $untestedList.Contains($osNote)) { $untestedList.Add($osNote) }

    $summaryObj = [ordered]@{
        schemaVersion        = 1
        action               = $ActionName
        scope                = $Scope
        result               = if ($Passed) { "PASS" } else { "FAIL" }
        startedAt            = $script:InvocationStartTime.ToString("yyyy-MM-ddTHH:mm:ssK")
        finishedAt           = $finishedAt.ToString("yyyy-MM-ddTHH:mm:ssK")
        durationSec          = $durationSec
        git                  = $gitCtx
        environment          = $envInfo
        platformCapabilities = (Get-PlatformCapabilities)
        coreLibDiff          = $coreInfo
        metrics              = if ($null -ne $Metrics) { $Metrics } else { [ordered]@{} }
        untested             = @($untestedList.ToArray())
        failure              = $Failure
    }
    if ($null -ne $ScriptsVerification) {
        $summaryObj["scriptsVerification"] = $ScriptsVerification
    }
    return $summaryObj
}

function Write-VerificationSummary {
    param(
        [Parameter(Mandatory = $true)]$Summary,
        [string]$SummaryJsonPath = ""
    )

    $isPass = ($Summary.result -eq "PASS")
    $color = if ($isPass) { "Green" } else { "Red" }
    $git = $Summary.git
    $envInfo = $Summary.environment
    $treeShort = if ($git.treeSha -and $git.treeSha.Length -ge 7) { $git.treeSha.Substring(0, 7) } else { [string]$git.treeSha }

    Write-Host ""
    Write-Host ("=== 验收摘要 [{0}] scope={1} duration={2}s ===" -f $Summary.result, $Summary.scope, $Summary.durationSec) -ForegroundColor $color
    Write-Host ("  目标版本 : branch={0} | head={1} | tree={2} | dirty={3}" -f `
        $(if ($git.branch) { $git.branch } else { "N/A" }), `
        $(if ($git.headShort) { $git.headShort } else { "N/A" }), `
        $(if ($treeShort) { $treeShort } else { "N/A" }), `
        $git.dirty)
    Write-Host ("  运行环境 : OS={0} ({1}) | Runtime={2} ({3}) | Java={4} | JAR={5} | DB={6}" -f `
        $envInfo.os, $envInfo.osFamily, $envInfo.runtime, $envInfo.tool, $envInfo.java, $envInfo.serverJar, $envInfo.database)
    if ($null -ne $Summary.platformCapabilities -and $Summary.platformCapabilities.windowsOnlyCapabilities) {
        Write-Host ("  平台标注 : 生产目标={0} | Windows专属={1}项（smoke-web/smoke-email/updater/*.ps1/trafficMonitor netstat -e）" -f `
            $Summary.platformCapabilities.productionTargetOs, $Summary.platformCapabilities.windowsOnlyCapabilities.Count)
    }

    if ($null -ne $Summary.coreLibDiff) {
        $cd = $Summary.coreLibDiff
        $baseLabel = if ($cd.baseRef) { "$($cd.baseRef)($($cd.mergeBase.Substring(0, [Math]::Min(7, $cd.mergeBase.Length))))" } else { "worktree-only" }
        $ktDesc = if ($cd.hasCoreLibChanges) {
            "有改动（committed=$($cd.committedKtFiles.Count), uncommitted=$($cd.uncommittedKtFiles.Count)）"
        } else {
            "无 .kt 核心库改动"
        }
        $cacheDesc = if ($cd.clearCacheAutoUpgraded) { " | 已自动升级为清缓存" } elseif ($cd.clearCacheEffective) { " | 清缓存=true" } else { "" }
        Write-Host ("  核心库检 : base={0} -> {1}{2}" -f $baseLabel, $ktDesc, $cacheDesc)
    }

    if ($Summary.Contains("scriptsVerification") -and $null -ne $Summary.scriptsVerification) {
        $sv = $Summary.scriptsVerification
        $wtD = if ($sv.worktreeScriptsDigest) { ([string]$sv.worktreeScriptsDigest).Substring(0, [Math]::Min(12, ([string]$sv.worktreeScriptsDigest).Length)) } else { "N/A" }
        $srvD = if ($sv.serverScriptsDigest) { ([string]$sv.serverScriptsDigest).Substring(0, [Math]::Min(12, ([string]$sv.serverScriptsDigest).Length)) } else { "N/A" }
        Write-Host ("  脚本一致 : match={0} | syncedFromWorktree={1} | worktree={2} | server={3}" -f $sv.scriptsContentMatch, $sv.syncedFromWorktree, $wtD, $srvD)
    }

    $m = $Summary.metrics
    if ($null -ne $m) {
        $parts = New-Object System.Collections.Generic.List[string]
        if ($m.Contains("staticCheckRuns")) { $parts.Add("checkRuns=$($m['staticCheckRuns'])") }
        if ($m.Contains("banner") -and (-not [string]::IsNullOrWhiteSpace([string]$m["banner"]))) { $parts.Add("banner=$($m['banner'])") }
        if ($m.Contains("scriptDiagFailed") -and $null -ne $m["scriptDiagFailed"]) {
            $parts.Add("scriptdiag=失败$($m['scriptDiagFailed'])/根指令$($m['rootCommands'])")
        }
        if ($m.Contains("listFailedVerified")) {
            $lfStr = if ($m["listFailedVerified"]) { "verified(count=$($m['listFailedCount']))" } else { "UNVERIFIED" }
            $parts.Add("listFailed=$lfStr")
        }
        if ($m.Contains("reloadedScripts") -and $null -ne $m["reloadedScripts"]) {
            $parts.Add("reloaded=$($m['reloadedScripts'])")
        }
        if ($m.Contains("smokeTarget") -and (-not [string]::IsNullOrWhiteSpace([string]$m["smokeTarget"]))) {
            $parts.Add("smoke=$($m['smokeTarget'])")
        }
        if ($parts.Count -gt 0) {
            Write-Host ("  实测指标 : {0}" -f ($parts -join " | "))
        }
    }

    if ($Summary.untested -and $Summary.untested.Count -gt 0) {
        Write-Host ("  未测项   : {0}" -f ($Summary.untested -join "；")) -ForegroundColor DarkGray
    }

    if ((-not $isPass) -and $null -ne $Summary.failure) {
        Write-Host ("  首个错误 : [{0}] {1}" -f $Summary.failure.stage, $Summary.failure.firstError) -ForegroundColor Red
        if ($null -ne $Summary.failure.logs) {
            foreach ($k in $Summary.failure.logs.Keys) {
                $lp = [string]$Summary.failure.logs[$k]
                if (-not [string]::IsNullOrWhiteSpace($lp)) {
                    Write-Host ("  日志路径 : {0}={1}" -f $k, $lp) -ForegroundColor Yellow
                }
            }
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($SummaryJsonPath)) {
        $parent = Split-Path -Parent $SummaryJsonPath
        if (-not [string]::IsNullOrWhiteSpace($parent) -and (-not (Test-Path -LiteralPath $parent))) {
            New-Item -ItemType Directory -Force -Path $parent | Out-Null
        }
        $jsonOut = $Summary | ConvertTo-Json -Depth 8
        [System.IO.File]::WriteAllText($SummaryJsonPath, $jsonOut, $Utf8NoBom)
        Write-Host ("  摘要JSON : {0}" -f $SummaryJsonPath) -ForegroundColor DarkCyan
    }
}

function Sync-RepoScriptsToServer {
    param(
        [string]$TargetServerDir,
        [switch]$LockHeld
    )
    Assert-SafeServerDir -TargetServerDir $TargetServerDir -Operation "SyncToServer"
    if (-not $LockHeld) {
        $st = Get-ServerDirLockStatus -TargetServerDir $TargetServerDir
        if ($st.IsForeignActive) {
            throw ("拒绝镜像脚本：目标测试服正被其他工作树占用：{0} | {1}" -f $TargetServerDir, (Format-LockHolderSummary $st))
        }
        $allowedPids = New-Object System.Collections.Generic.List[int]
        if ($st.Exists -and $st.IsSameWorktree -and $null -ne $st.Lock) {
            foreach ($pv in @($st.Lock.serverJavaPid, $st.Lock.serverWrapperPid)) {
                if ($pv -and [int]$pv -gt 0) { $allowedPids.Add([int]$pv) }
            }
        }
        Assert-NoUnownedServerOccupancy -TargetServerDir $TargetServerDir -Operation "SyncToServer" -AllowedPids $allowedPids.ToArray() -LockExists ($st.Exists -and (-not $st.IsStale))
    }
    $dstScripts = Join-Path $TargetServerDir "config\scripts"
    if ([string]::Equals($ScriptsSourceDir.TrimEnd('\'), $dstScripts.TrimEnd('\'), [System.StringComparison]::OrdinalIgnoreCase)) {
        return
    }
    if (-not (Test-Path -LiteralPath $dstScripts)) {
        New-Item -ItemType Directory -Force -Path $dstScripts | Out-Null
    }
    Write-Host "[Sync] 镜像脚本 $ScriptsSourceDir -> $dstScripts（保护 data / external-cp / cache）" -ForegroundColor Cyan
    & robocopy $ScriptsSourceDir $dstScripts /MIR /XD cache data external-cp /XF .gitkeep /NFL /NDL /NJH /NJS /NP | Out-Null
    if ($LASTEXITCODE -ge 8) {
        throw "robocopy 同步脚本失败（退出码 $LASTEXITCODE）"
    }
    $srcAssets = Join-Path $RepoRoot "assets"
    $dstAssets = Join-Path $TargetServerDir "config\assets"
    if ((Test-Path -LiteralPath $srcAssets -PathType Container) -and
        -not [string]::Equals($srcAssets.TrimEnd('\'), $dstAssets.TrimEnd('\'), [System.StringComparison]::OrdinalIgnoreCase)) {
        if (-not (Test-Path -LiteralPath $dstAssets)) {
            New-Item -ItemType Directory -Force -Path $dstAssets | Out-Null
        }
        Write-Host "[Sync] 同步服务器资源 $srcAssets -> $dstAssets（只新增/更新）" -ForegroundColor Cyan
        & robocopy $srcAssets $dstAssets /E /NFL /NDL /NJH /NJS /NP | Out-Null
        if ($LASTEXITCODE -ge 8) {
            throw "robocopy 同步服务器资源失败（退出码 $LASTEXITCODE）"
        }
    }
}

function Read-PidMeta {
    param([string]$TargetServerDir = "")
    if (-not [string]::IsNullOrWhiteSpace($TargetServerDir)) {
        $dirPidPath = Get-ServerPidFilePath -TargetServerDir $TargetServerDir
        $meta = Read-JsonFileSafe -FilePath $dirPidPath
        if ($null -ne $meta) { return $meta }
    }
    $legacy = Read-JsonFileSafe -FilePath $PidFilePath
    if ($null -ne $legacy) {
        if ([string]::IsNullOrWhiteSpace($TargetServerDir)) { return $legacy }
        $legacySrv = if ($legacy.serverDir) { Get-NormalizedPathKey ([string]$legacy.serverDir) } else { "" }
        if ([string]::IsNullOrWhiteSpace($legacySrv) -or $legacySrv -eq (Get-NormalizedPathKey $TargetServerDir)) {
            return $legacy
        }
    }
    return $null
}

function Get-ServerManagedProcesses {
    param([string]$TargetServerDir)
    $result = New-Object System.Collections.Generic.List[object]
    $seen = New-Object System.Collections.Generic.HashSet[int]

    $meta = Read-PidMeta -TargetServerDir $TargetServerDir
    if ($null -ne $meta) {
        foreach ($pidVal in @($meta.javaPid, $meta.wrapperPid)) {
            if ($pidVal -and [int]$pidVal -gt 0 -and $seen.Add([int]$pidVal)) {
                $p = Get-Process -Id ([int]$pidVal) -ErrorAction SilentlyContinue
                if ($null -ne $p) {
                    $result.Add([pscustomobject]@{ Id = $p.Id; Name = $p.ProcessName; Source = "pidfile" })
                }
            }
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($TargetServerDir)) {
        $lockObj = Read-JsonFileSafe -FilePath (Get-ServerLockFilePath -TargetServerDir $TargetServerDir)
        if ($null -ne $lockObj) {
            foreach ($pidVal in @($lockObj.serverJavaPid, $lockObj.serverWrapperPid)) {
                if ($pidVal -and [int]$pidVal -gt 0 -and $seen.Add([int]$pidVal)) {
                    $p = Get-Process -Id ([int]$pidVal) -ErrorAction SilentlyContinue
                    if ($null -ne $p) {
                        $result.Add([pscustomobject]@{ Id = $p.Id; Name = $p.ProcessName; Source = "lockfile" })
                    }
                }
            }
        }

        $escaped = [regex]::Escape($TargetServerDir)
        try {
            $procs = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
                ($_.Name -ieq "java.exe" -or $_.Name -ieq "powershell.exe" -or $_.Name -ieq "pwsh.exe") -and
                $_.CommandLine -match $escaped -and
                $_.ProcessId -ne $PID -and
                ($_.CommandLine -match "server-.*\.jar" -or $_.CommandLine -match "start-server\.ps1")
            }
            foreach ($proc in $procs) {
                if ($seen.Add([int]$proc.ProcessId)) {
                    $result.Add([pscustomobject]@{ Id = [int]$proc.ProcessId; Name = $proc.Name; Source = "cmdline" })
                }
            }
        } catch { }
    }
    return ,$result.ToArray()
}

function Stop-DevServerInternal {
    param(
        [string]$TargetServerDir,
        [int]$WaitSec = 20,
        [switch]$SkipLockCheck,
        [switch]$ClearLockFile
    )
    if (-not [string]::IsNullOrWhiteSpace($TargetServerDir)) {
        if (-not $SkipLockCheck) {
            Assert-ServerDirCanStop -TargetServerDir $TargetServerDir
        } else {
            Assert-SafeServerDir -TargetServerDir $TargetServerDir -Operation "stop"
        }
    }

    $dirPidPath = if (-not [string]::IsNullOrWhiteSpace($TargetServerDir)) { Get-ServerPidFilePath -TargetServerDir $TargetServerDir } else { "" }
    $procs = Get-ServerManagedProcesses -TargetServerDir $TargetServerDir
    if ($procs.Count -eq 0) {
        if (-not [string]::IsNullOrWhiteSpace($dirPidPath) -and (Test-Path -LiteralPath $dirPidPath)) {
            Remove-Item -LiteralPath $dirPidPath -Force -ErrorAction SilentlyContinue
        }
        if (Test-Path -LiteralPath $PidFilePath) { Remove-Item -LiteralPath $PidFilePath -Force -ErrorAction SilentlyContinue }
        if ($ClearLockFile -and (-not [string]::IsNullOrWhiteSpace($TargetServerDir))) {
            $lp = Get-ServerLockFilePath -TargetServerDir $TargetServerDir
            if (Test-Path -LiteralPath $lp) { Remove-Item -LiteralPath $lp -Force -ErrorAction SilentlyContinue }
        }
        Write-Host "[Stop] 未发现运行中的目标测试服进程。" -ForegroundColor DarkGray
        return $true
    }

    # 先停 wrapper（避免任何潜在重启），再停 java
    $ordered = @($procs | Sort-Object { if ($_.Name -like "java*") { 1 } else { 0 } })
    foreach ($p in $ordered) {
        Write-Host ("[Stop] 结束进程 PID={0} ({1}, {2})" -f $p.Id, $p.Name, $p.Source) -ForegroundColor Yellow
        try { Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue } catch { }
    }

    if (-not [string]::IsNullOrWhiteSpace($dirPidPath) -and (Test-Path -LiteralPath $dirPidPath)) {
        Remove-Item -LiteralPath $dirPidPath -Force -ErrorAction SilentlyContinue
    }
    if (Test-Path -LiteralPath $PidFilePath) {
        Remove-Item -LiteralPath $PidFilePath -Force -ErrorAction SilentlyContinue
    }
    if ($ClearLockFile -and (-not [string]::IsNullOrWhiteSpace($TargetServerDir))) {
        $lp = Get-ServerLockFilePath -TargetServerDir $TargetServerDir
        if (Test-Path -LiteralPath $lp) { Remove-Item -LiteralPath $lp -Force -ErrorAction SilentlyContinue }
    }

    $deadline = (Get-Date).AddSeconds($WaitSec)
    while ((Get-Date) -lt $deadline) {
        $stillProcs = Get-ServerManagedProcesses -TargetServerDir $TargetServerDir
        $busyGame = Test-UdpOrTcpPortListening -PortNum $GamePort
        $busySock = Test-TcpPortOpen -HostName $SocketHost -PortNum $SocketPort -TimeoutMs 200
        if ($stillProcs.Count -eq 0 -and (-not $busyGame) -and (-not $busySock)) {
            Write-Host ("[Stop] 开发服已停止，端口 {0}/{1} 已释放。" -f $GamePort, $SocketPort) -ForegroundColor Green
            return $true
        }
        Start-Sleep -Milliseconds 300
    }
    Write-Warning ("端口 {0}/{1} 在 {2}s 后仍未完全释放（procs={3}, gameBusy={4}, sockBusy={5}），请手工检查。" -f $GamePort, $SocketPort, $WaitSec, $stillProcs.Count, $busyGame, $busySock)
    return $false
}

# ---------- 1. 静态体检（check） ----------
function Invoke-StaticChecks {
    $script:StaticCheckRunCount++
    $errors = New-Object System.Collections.Generic.List[string]
    $warnings = New-Object System.Collections.Generic.List[string]

    Write-Host ("=== MDT DO 轻量静态预检（布局: {0}；仅文本/正则检查，不编译 Kotlin）===" -f $RepoLayout) -ForegroundColor Cyan

    $scriptFiles = @(Get-ChildItem -LiteralPath $ScriptsSourceDir -Recurse -File | Where-Object {
        ($_.Extension -ieq ".kts" -or $_.Extension -ieq ".kt") -and
        $_.FullName -notmatch '\\(cache|data|external-cp)\\'
    })

    # [1/7] KDoc 嵌套块注释扫描
    $kdocHits = New-Object System.Collections.Generic.List[string]
    foreach ($f in $scriptFiles) {
        $text = [System.IO.File]::ReadAllText($f.FullName, [System.Text.Encoding]::UTF8)
        $line = 1; $inBlock = $false; $inLine = $false; $inStr = $false; $inChar = $false; $i = 0
        while ($i -lt $text.Length) {
            $c = $text[$i]
            $next = if ($i + 1 -lt $text.Length) { $text[$i + 1] } else { [char]0 }
            if ($c -eq "`n") { $line++; $inLine = $false; $i++; continue }
            if ($inLine) { $i++; continue }
            if ($inStr) { if ($c -eq '\') { $i += 2; continue }; if ($c -eq '"') { $inStr = $false }; $i++; continue }
            if ($inChar) { if ($c -eq '\') { $i += 2; continue }; if ($c -eq "'") { $inChar = $false }; $i++; continue }
            if ($inBlock) {
                if ($c -eq '/' -and $next -eq '*') {
                    $rel = $f.FullName.Substring($ScriptsSourceDir.Length + 1).Replace('\', '/')
                    $kdocHits.Add("${rel}:${line} 块注释内出现 '/*'")
                }
                if ($c -eq '*' -and $next -eq '/') { $inBlock = $false; $i += 2; continue }
                $i++; continue
            }
            if ($c -eq '/' -and $next -eq '/') { $inLine = $true; $i += 2; continue }
            if ($c -eq '/' -and $next -eq '*') { $inBlock = $true; $i += 2; continue }
            if ($c -eq '"') { $inStr = $true; $i++; continue }
            if ($c -eq "'") { $inChar = $true; $i++; continue }
            $i++
        }
    }
    if ($kdocHits.Count -eq 0) {
        Write-Host ("[1/7] KDoc 嵌套块注释扫描：PASS（{0} 文件，0 命中）" -f $scriptFiles.Count) -ForegroundColor Green
    } else {
        Write-Host ("[1/7] KDoc 嵌套块注释扫描：FAIL（{0} 处命中）" -f $kdocHits.Count) -ForegroundColor Red
        foreach ($h in $kdocHits) { $errors.Add("KDoc 嵌套注释: $h") }
    }

    # [2/7] SA 事件监听 listen<T> 误用扫描
    $listenAllow = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
    foreach ($allowed in @("TextInputEvent", "WorldLoadBeginEvent", "ResetEvent", "Any")) { [void]$listenAllow.Add($allowed) }
    $listenHits = New-Object System.Collections.Generic.List[string]
    foreach ($f in $scriptFiles) {
        $rel = $f.FullName.Substring($ScriptsSourceDir.Length + 1).Replace('\', '/')
        $lines = [System.IO.File]::ReadAllLines($f.FullName, [System.Text.Encoding]::UTF8)
        for ($ln = 0; $ln -lt $lines.Count; $ln++) {
            $raw = $lines[$ln]
            $trimmed = $raw.TrimStart()
            if ($trimmed.StartsWith("//") -or $trimmed.StartsWith("*")) { continue }
            foreach ($m in [regex]::Matches($raw, '\blisten\s*<\s*([A-Za-z0-9_.]+)\s*>')) {
                $tName = $m.Groups[1].Value
                if (-not $tName.StartsWith("EventType.") -and -not $listenAllow.Contains($tName)) {
                    $listenHits.Add("${rel}:$($ln+1) 非原生 EventType 使用了 listen<${tName}>（自定义事件必须用 listenTo<T>）")
                }
            }
        }
    }
    if ($listenHits.Count -eq 0) {
        Write-Host "[2/7] SA 事件监听 listen<T> 扫描：PASS（0 误用）" -ForegroundColor Green
    } else {
        Write-Host ("[2/7] SA 事件监听 listen<T> 扫描：FAIL（{0} 处疑似误用）" -f $listenHits.Count) -ForegroundColor Red
        foreach ($h in $listenHits) { $errors.Add("listen<T> 误用: $h") }
    }

    # [3/7] contextScript<T>() <-> @file:Depends 静态一致性扫描（防止 PR #14 类漏依赖编译事故）
    $ktsFiles = @($scriptFiles | Where-Object { $_.Extension -ieq ".kts" })
    $classToScriptIds = @{}
    $directDepends = @{}
    $fileTextCache = @{}

    foreach ($f in $ktsFiles) {
        $relNoExt = $f.FullName.Substring($ScriptsSourceDir.Length + 1).Replace('\', '/')
        $scriptId = $relNoExt.Substring(0, $relNoExt.Length - 4)
        $baseName = [System.IO.Path]::GetFileNameWithoutExtension($f.Name)
        # ScriptAgent 将文件名转为类名：按非字母数字分段并首字母大写（或直接首字母大写）
        $parts = @($baseName -split '[^A-Za-z0-9]+' | Where-Object { $_ -ne '' })
        $clsName = ($parts | ForEach-Object { $_.Substring(0,1).ToUpperInvariant() + $_.Substring(1) }) -join ''
        if (-not $classToScriptIds.ContainsKey($clsName)) {
            $classToScriptIds[$clsName] = New-Object System.Collections.Generic.List[string]
        }
        $classToScriptIds[$clsName].Add($scriptId)
        $txt = [System.IO.File]::ReadAllText($f.FullName, [System.Text.Encoding]::UTF8)
        $fileTextCache[$scriptId] = $txt

        $deps = New-Object System.Collections.Generic.HashSet[string]([System.StringComparer]::OrdinalIgnoreCase)
        foreach ($dm in [regex]::Matches($txt, '@file:Depends\(\s*"([^"]+)"')) {
            [void]$deps.Add($dm.Groups[1].Value.Trim('/'))
        }
        # 同模块 module.kts 默认隐式依赖
        $topMod = $scriptId.Split('/')[0]
        if ($scriptId -ne "$topMod/module") { [void]$deps.Add("$topMod/module") }
        $directDepends[$scriptId] = $deps
    }

    $depMissHits = New-Object System.Collections.Generic.List[string]
    foreach ($scriptId in ($fileTextCache.Keys | Sort-Object)) {
        $txt = $fileTextCache[$scriptId]
        $ctxMatches = [regex]::Matches($txt, '\bcontextScript\s*<\s*([A-Za-z0-9_.]+)\s*>')
        if ($ctxMatches.Count -eq 0) { continue }

        # 计算所有传递依赖（含模块内 lib/module 默认可见关系）
        $reachable = New-Object System.Collections.Generic.HashSet[string]([System.StringComparer]::OrdinalIgnoreCase)
        $queue = New-Object System.Collections.Generic.Queue[string]
        [void]$reachable.Add($scriptId)
        foreach ($d in $directDepends[$scriptId]) {
            if ($reachable.Add($d)) { $queue.Enqueue($d) }
        }
        while ($queue.Count -gt 0) {
            $cur = $queue.Dequeue()
            if ($directDepends.ContainsKey($cur)) {
                foreach ($nx in $directDepends[$cur]) {
                    if ($reachable.Add($nx)) { $queue.Enqueue($nx) }
                }
            }
            # 如果依赖了某个模块名（如 coreLibrary / coreMindustry / wayzer），也把该模块 module 节点加入
            if ($directDepends.ContainsKey("$cur/module") -and $reachable.Add("$cur/module")) {
                $queue.Enqueue("$cur/module")
            }
        }

        $checkedClasses = New-Object System.Collections.Generic.HashSet[string]
        foreach ($cm in $ctxMatches) {
            $rawType = $cm.Groups[1].Value
            $simpleType = $rawType.Split('.')[-1]
            if (-not $checkedClasses.Add($simpleType)) { continue }
            if (-not $classToScriptIds.ContainsKey($simpleType)) { continue }

            $candidates = $classToScriptIds[$simpleType]
            $matched = $false
            foreach ($cand in $candidates) {
                if ($reachable.Contains($cand)) { $matched = $true; break }
                # 允许对模块本身（例如 contextScript<Module>() 或依赖了整个子目录前缀）
                if ($cand.EndsWith("/module") -and $reachable.Contains($cand.Substring(0, $cand.Length - 7))) { $matched = $true; break }
            }
            if (-not $matched) {
                $depMissHits.Add("${scriptId}.kts 使用 contextScript<${rawType}>() 但未通过 @file:Depends 声明依赖（候选: $($candidates -join ', ')）")
            }
        }
    }
    if ($depMissHits.Count -eq 0) {
        Write-Host "[3/7] contextScript/@file:Depends 依赖扫描：PASS（0 遗漏）" -ForegroundColor Green
    } else {
        Write-Host ("[3/7] contextScript/@file:Depends 依赖扫描：FAIL（{0} 处缺失）" -f $depMissHits.Count) -ForegroundColor Red
        foreach ($h in $depMissHits) { $errors.Add("缺失 @file:Depends: $h") }
    }

    # [4/7] PowerShell UTF-8 BOM 与 .bat/.cmd ASCII+CRLF 编码检查
    $bomMiss = New-Object System.Collections.Generic.List[string]
    $batIssues = New-Object System.Collections.Generic.List[string]
    $skipDirRegex = '^\\(\.git|\.tmp-160test|ScriptAgent4MindustryExt-mdtdo|logs|cache|data|web-data|backups|sa-cache-backups|\.scratch|external-cp)\\|\\(\.git|logs|cache|data|web-data|backups|sa-cache-backups|\.scratch|external-cp)\\'
    $allWinScripts = @(Get-ChildItem -LiteralPath $RepoRoot -Recurse -File -ErrorAction SilentlyContinue | Where-Object {
        ($_.Extension -ieq ".ps1" -or $_.Extension -ieq ".bat" -or $_.Extension -ieq ".cmd") -and
        ('\' + $_.FullName.Substring($RepoRoot.Length + 1)) -notmatch $skipDirRegex
    })
    foreach ($f in $allWinScripts) {
        $rel = $f.FullName.Substring($RepoRoot.Length + 1).Replace('\', '/')
        $bytes = [System.IO.File]::ReadAllBytes($f.FullName)
        if ($f.Extension -ieq ".ps1") {
            if ($bytes.Length -lt 3 -or $bytes[0] -ne 0xEF -or $bytes[1] -ne 0xBB -or $bytes[2] -ne 0xBF) {
                $bomMiss.Add($rel)
            }
        } else {
            $nonAscii = $false
            for ($k = 0; $k -lt $bytes.Length; $k++) { if ($bytes[$k] -gt 127) { $nonAscii = $true; break } }
            $rawStr = [System.Text.Encoding]::ASCII.GetString($bytes)
            $hasBareLf = [regex]::IsMatch($rawStr, '(?<!\r)\n')
            if ($nonAscii -or $hasBareLf) {
                $batIssues.Add("${rel} (nonAscii=${nonAscii}, bareLF=${hasBareLf})")
            }
        }
    }
    if ($bomMiss.Count -eq 0 -and $batIssues.Count -eq 0) {
        Write-Host ("[4/7] 脚本编码检查（.ps1 BOM / .bat ASCII+CRLF）：PASS（{0} 文件）" -f $allWinScripts.Count) -ForegroundColor Green
    } else {
        Write-Host ("[4/7] 脚本编码检查：FAIL（缺 BOM=$($bomMiss.Count)，bat 违规=$($batIssues.Count)）" -f $bomMiss.Count, $batIssues.Count) -ForegroundColor Red
        foreach ($x in $bomMiss) { $errors.Add("缺少 UTF-8 BOM: $x") }
        foreach ($x in $batIssues) { $errors.Add(".bat/.cmd 编码违规: $x") }
    }

    # [5/7] 文档防退化卫生 Linter
    if ($SkipDocLint) {
        Write-Host "[5/7] 文档卫生检查：SKIPPED（-SkipDocLint）" -ForegroundColor Yellow
    } else {
        $docErrors = New-Object System.Collections.Generic.List[string]
        $docWarns = New-Object System.Collections.Generic.List[string]
        $docsDir = Join-Path $RepoRoot "docs"

        # 5a. 禁止的过程性/临时文档文件名
        $bannedFileRegex = '(?i)^(scripts-maintenance|doc-sync-audit|temp-.*|.*-test-plan|.*-audit|.*-report|.*-changelog|.*-draft|session-.*|upstream-review-.*|issue-.*)\.md$'
        if (Test-Path -LiteralPath $docsDir) {
            Get-ChildItem -LiteralPath $docsDir -Filter "*.md" -File | ForEach-Object {
                if ($_.Name -match $bannedFileRegex) {
                    $docErrors.Add("docs/$($_.Name) 属于禁止提交的过程性/临时文档名（临时草稿请放入 .scratch/，进度请走 GitHub Issue/PR）")
                }
            }
        }

        # 5b. 扫描黑话、绝对路径、遗留归档路径
        $bannedPatterns = @(
            @{ Name = "多Agent角色黑话"; Regex = '\b(punish-docs|punish-system|ipguard-audit|docs-diag|task-\d+)\b|(由|交给)\s*Lead\b|子\s*Agent\s*(负责|干活|分工)' },
            @{ Name = "历史批次/会话代号"; Regex = '第[一二三四五六七八九十百\d]+批|已闭环基线|待[^\s。，]{1,10}回写|本轮实测|\b(N1[-~～]N3|N4/D5|D1[-~～]D4|Q1[-~～]Q\d)\b' },
            @{ Name = "本机硬编码/归档旧路径"; Regex = 'C:\\Users\\|mdt保留[/\\]mdtdo|\.agents[/\\]|复制插件用|\.\.[/\\]参考项目' }
        )

        $docFilesToScan = New-Object System.Collections.Generic.List[System.IO.FileInfo]
        foreach ($topMd in @("README.md", "AGENTS.md", "CONTRIBUTING.md", "CHANGELOG.md")) {
            $tp = Join-Path $RepoRoot $topMd
            if (Test-Path -LiteralPath $tp) { $docFilesToScan.Add((Get-Item -LiteralPath $tp)) }
        }
        foreach ($subMd in @("stats-web\README.md", "updater\README.md", "email-service\README.md", "mdtserver\启动说明.md")) {
            $sp = Join-Path $RepoRoot $subMd
            if (Test-Path -LiteralPath $sp) { $docFilesToScan.Add((Get-Item -LiteralPath $sp)) }
        }
        if (Test-Path -LiteralPath $docsDir) {
            Get-ChildItem -LiteralPath $docsDir -Filter "*.md" -File | ForEach-Object { $docFilesToScan.Add($_) }
        }

        foreach ($df in $docFilesToScan) {
            $rel = $df.FullName.Substring($RepoRoot.Length + 1).Replace('\', '/')
            $lines = [System.IO.File]::ReadAllLines($df.FullName, [System.Text.Encoding]::UTF8)
            $lintDisabled = $false
            for ($ln = 0; $ln -lt $lines.Count; $ln++) {
                $line = $lines[$ln]
                if ($line -match '<!--\s*doc-lint-disable\s*-->') { $lintDisabled = $true; continue }
                if ($line -match '<!--\s*doc-lint-enable\s*-->')  { $lintDisabled = $false; continue }
                if ($lintDisabled -or $line -match '<!--\s*doc-lint-ignore\s*-->') { continue }
                foreach ($bp in $bannedPatterns) {
                    if ($line -match $bp.Regex) {
                        $docErrors.Add("${rel}:$($ln+1) 命中禁写项[$($bp.Name)]: $($Matches[0])")
                    }
                }
            }

            # 5c. docs/backlog.md 禁止残留已完成项
            if ($rel -ieq "docs/backlog.md") {
                for ($ln = 0; $ln -lt $lines.Count; $ln++) {
                    if ($lines[$ln] -match '✅|历史快照|^\s*-\s*\[x\]') {
                        $docErrors.Add("docs/backlog.md:$($ln+1) 存在已完成或历史快照项（backlog.md 仅保留未完成项，完成后请直接删除）")
                    }
                }
            }

            # 5d. 文档体量告警（docs/ 下单文件超过 450 行）
            if ($rel.StartsWith("docs/") -and $lines.Count -gt 450) {
                $docWarns.Add("${rel} 共 $($lines.Count) 行（超过 450 行推荐上限，建议精简或拆归 Issue/PR）")
            }

            # 5f. 显式源码/文档路径与 Markdown 相对断链/锚点检查（兼容主工作区与独立插件仓布局）
            if ($null -eq $mdAnchorCache) {
                $mdAnchorCache = @{}
                $isSubserverTree = (-not (Test-Path -LiteralPath (Join-Path $RepoRoot "email-service"))) -and
                    (-not (Test-Path -LiteralPath (Join-Path $RepoRoot "docs\account-email-binding.md"))) -and
                    ((Test-Path -LiteralPath (Join-Path $RepoRoot "docs\architecture.md")) -or (Test-Path -LiteralPath (Join-Path $RepoRoot "docs\mdc-do-sync.md")))
                $mainOnlyExact = @(
                    "docs/account-email-binding.md",
                    "docs/email-service.md",
                    "scripts/wayzer/user/accountMigrate.kts",
                    "scripts/wayzer/user/emailBind.kts",
                    "scripts/wayzer/user/emailOnboarding.kts",
                    "updater/update-email-service.bat",
                    "updater/update-email-service.ps1",
                    "updater/update-mainserver-scripts.bat"
                )
            }
            $allowDocPaths = @("email-service/config.json", "stats-web/web-config.json", "mdtserver/server.properties", "tools/dev-local.json", "tools/sync-repo.ps1")
            $isChangelogDoc = ($rel -ieq "CHANGELOG.md")
            $inFence = $false
            $lintDisPath = $false
            for ($ln = 0; $ln -lt $lines.Count; $ln++) {
                $rawLine = $lines[$ln]
                if ($rawLine.Trim().StartsWith('```')) {
                    $inFence = -not $inFence
                    continue
                }
                if ($rawLine -match '<!--\s*doc-lint-disable\s*-->') { $lintDisPath = $true; continue }
                if ($rawLine -match '<!--\s*doc-lint-enable\s*-->')  { $lintDisPath = $false; continue }
                if ($lintDisPath -or ($rawLine -match '<!--\s*doc-lint-ignore\s*-->')) { continue }

                if ($inFence) { continue }

                $lineNoCode = [regex]::Replace($rawLine, '``.*?``|`[^`]+`', '')
                $linkMatches = [regex]::Matches($lineNoCode, '\[[^\]]+\]\(([^)]+)\)')
                foreach ($lm in $linkMatches) {
                    $rawTarget = $lm.Groups[1].Value.Trim()
                    if ([string]::IsNullOrWhiteSpace($rawTarget) -or $rawTarget -match '^(https?://|mailto:)') { continue }
                    $hashIdx = $rawTarget.IndexOf('#')
                    if ($hashIdx -ge 0) {
                        $lTarget = $rawTarget.Substring(0, $hashIdx).Trim()
                        $lAnchor = $rawTarget.Substring($hashIdx + 1).Trim()
                    } else {
                        $lTarget = $rawTarget
                        $lAnchor = ""
                    }

                    $anchorTargetPath = $null
                    if (-not [string]::IsNullOrWhiteSpace($lTarget)) {
                        $cleanTarget = $lTarget.TrimEnd('/')
                        $resolvedTarget = Join-Path $df.DirectoryName ($cleanTarget.Replace('/', [System.IO.Path]::DirectorySeparatorChar))
                        $targetExists = Test-Path -LiteralPath $resolvedTarget
                        if (-not $targetExists -and $RepoLayout -eq "mdtdo-workspace") {
                            $fullCand = [System.IO.Path]::GetFullPath($resolvedTarget)
                            $scriptsPrefix = (Join-Path $RepoRoot "scripts")
                            $assetsPrefix = (Join-Path $RepoRoot "assets")
                            if ($fullCand.Equals($scriptsPrefix, [System.StringComparison]::OrdinalIgnoreCase)) {
                                $resolvedTarget = $ScriptsSourceDir
                                $targetExists = Test-Path -LiteralPath $resolvedTarget
                            } elseif ($fullCand.StartsWith($scriptsPrefix + [System.IO.Path]::DirectorySeparatorChar, [System.StringComparison]::OrdinalIgnoreCase)) {
                                $resolvedTarget = Join-Path $ScriptsSourceDir $fullCand.Substring($scriptsPrefix.Length + 1)
                                $targetExists = Test-Path -LiteralPath $resolvedTarget
                            } elseif ($fullCand.Equals($assetsPrefix, [System.StringComparison]::OrdinalIgnoreCase)) {
                                $resolvedTarget = Join-Path $RepoRoot "mdtserver\config\assets"
                                $targetExists = Test-Path -LiteralPath $resolvedTarget
                            } elseif ($fullCand.StartsWith($assetsPrefix + [System.IO.Path]::DirectorySeparatorChar, [System.StringComparison]::OrdinalIgnoreCase)) {
                                $resolvedTarget = Join-Path (Join-Path $RepoRoot "mdtserver\config\assets") $fullCand.Substring($assetsPrefix.Length + 1)
                                $targetExists = Test-Path -LiteralPath $resolvedTarget
                            } elseif ($cleanTarget -ieq "LICENSE.md") {
                                $nestedLic = Join-Path $RepoRoot "ScriptAgent4MindustryExt-mdtdo\LICENSE.md"
                                if (Test-Path -LiteralPath $nestedLic) {
                                    $resolvedTarget = $nestedLic
                                    $targetExists = $true
                                }
                            }
                        }
                        if (-not $targetExists) {
                            $docErrors.Add("${rel}:$($ln+1) Markdown 断链 -> $lTarget")
                            continue
                        }
                        $anchorTargetPath = [System.IO.Path]::GetFullPath($resolvedTarget)
                    } else {
                        $anchorTargetPath = $df.FullName
                    }

                    if (-not [string]::IsNullOrWhiteSpace($lAnchor) -and $anchorTargetPath.EndsWith(".md", [System.StringComparison]::OrdinalIgnoreCase) -and (Test-Path -LiteralPath $anchorTargetPath -PathType Leaf)) {
                        if (-not $mdAnchorCache.ContainsKey($anchorTargetPath)) {
                            $aSet = New-Object System.Collections.Generic.HashSet[string]([System.StringComparer]::OrdinalIgnoreCase)
                            $aCounts = @{}
                            $aInFence = $false
                            foreach ($aLine in [System.IO.File]::ReadAllLines($anchorTargetPath, [System.Text.Encoding]::UTF8)) {
                                if ($aLine.Trim().StartsWith('```')) { $aInFence = -not $aInFence; continue }
                                if ($aInFence) { continue }
                                if ($aLine -match '^#{1,6}\s+(.+?)\s*#*\s*$') {
                                    $hTxt = [regex]::Replace($Matches[1].Trim(), '\[([^\]]+)\]\([^)]+\)', '$1').Replace('`', '').ToLowerInvariant()
                                    $sbSlug = New-Object System.Text.StringBuilder
                                    foreach ($ch in $hTxt.ToCharArray()) {
                                        if ([char]::IsLetterOrDigit($ch) -or $ch -eq ' ' -or $ch -eq '-' -or $ch -eq '_') {
                                            [void]$sbSlug.Append($ch)
                                        }
                                    }
                                    $baseSlug = $sbSlug.ToString().Replace(' ', '-')
                                    if (-not [string]::IsNullOrEmpty($baseSlug)) {
                                        $cnt = if ($aCounts.ContainsKey($baseSlug)) { $aCounts[$baseSlug] } else { 0 }
                                        $aCounts[$baseSlug] = $cnt + 1
                                        $finalSlug = if ($cnt -eq 0) { $baseSlug } else { "${baseSlug}-${cnt}" }
                                        [void]$aSet.Add($finalSlug)
                                    }
                                }
                            }
                            $mdAnchorCache[$anchorTargetPath] = $aSet
                        }
                        if (-not $mdAnchorCache[$anchorTargetPath].Contains($lAnchor.ToLowerInvariant())) {
                            $docErrors.Add("${rel}:$($ln+1) Markdown 锚点断链 -> $rawTarget")
                        }
                    }
                }

                if ($isChangelogDoc) { continue }

                $scMatches = [regex]::Matches($rawLine, '(?:mdtserver/config/)?(scripts/[a-zA-Z0-9_./-]+\.(?:kts|kt))')
                foreach ($sm in $scMatches) {
                    $sp = $sm.Groups[1].Value
                    if ($sp.Contains('*') -or $sp.Contains('xxx') -or $sp.Contains('<')) { continue }
                    $spSub = $sp.Substring("scripts/".Length).Replace('/', [System.IO.Path]::DirectorySeparatorChar)
                    $spAbs = Join-Path $ScriptsSourceDir $spSub
                    if (-not (Test-Path -LiteralPath $spAbs)) {
                        $isMainOnlyRef = ($mainOnlyExact -contains $sp) -or $sp.StartsWith("email-service/")
                        if (-not ($isSubserverTree -and $isMainOnlyRef -and ($rel -ieq "docs/mdc-do-sync.md" -or $rawLine.Contains("主服")))) {
                            $docErrors.Add("${rel}:$($ln+1) 失效脚本路径 -> $sp")
                        }
                    }
                }

                $shortMatches = [regex]::Matches($rawLine, '(?<![a-zA-Z0-9_./-])((?:coreMindustry|coreLibrary|wayzer|mapScript|lemon|bootStrap|ext|user|cmds|map|reGrief|security)/[a-zA-Z0-9_./-]+\.(?:kts|kt))\b')
                foreach ($shm in $shortMatches) {
                    $sh = $shm.Groups[1].Value
                    if ($sh.Contains('*') -or $sh.Contains('xxx') -or $sh.Contains('<')) { continue }
                    $shFs = $sh.Replace('/', [System.IO.Path]::DirectorySeparatorChar)
                    $ok = $false
                    $cands = @()
                    if ($sh -match '^(ext|user|cmds|map|reGrief|security)/') {
                        $c1 = Join-Path (Join-Path $ScriptsSourceDir "wayzer") $shFs
                        $c2 = Join-Path (Join-Path $ScriptsSourceDir "wayzer\user") $shFs
                        $ok = (Test-Path -LiteralPath $c1) -or (Test-Path -LiteralPath $c2)
                        $cands = @("scripts/wayzer/$sh", "scripts/wayzer/user/$sh")
                    } else {
                        $c3 = Join-Path $ScriptsSourceDir $shFs
                        $ok = Test-Path -LiteralPath $c3
                        $cands = @("scripts/$sh")
                    }
                    if (-not $ok) {
                        $exemptShort = $false
                        if ($isSubserverTree -and ($rel -ieq "docs/mdc-do-sync.md" -or $rawLine.Contains("主服"))) {
                            foreach ($cand in $cands) {
                                if ($mainOnlyExact -contains $cand) { $exemptShort = $true; break }
                            }
                        }
                        if (-not $exemptShort) {
                            $docErrors.Add("${rel}:$($ln+1) 失效脚本简写路径 -> $sh")
                        }
                    }
                }

                $rpMatches = [regex]::Matches($rawLine, '`((?:docs|tools|updater|stats-web|email-service)/[a-zA-Z0-9_./-]+)`')
                foreach ($rm in $rpMatches) {
                    $rp = $rm.Groups[1].Value
                    if (($allowDocPaths -contains $rp) -or $rp.Contains('*') -or $rp.Contains('<') -or $rp.Contains('xxx')) { continue }
                    if ($rp -match '^(scripts/data/|scripts/cache/|scripts/external-cp/|stats-web/web-data/)') { continue }
                    $rpAbs = Join-Path $RepoRoot ($rp.Replace('/', [System.IO.Path]::DirectorySeparatorChar))
                    if (-not (Test-Path -LiteralPath $rpAbs)) {
                        $isMainOnlyRef = ($mainOnlyExact -contains $rp) -or $rp.StartsWith("email-service/")
                        if (-not ($isSubserverTree -and $isMainOnlyRef -and ($rel -ieq "docs/mdc-do-sync.md" -or $rawLine.Contains("主服")))) {
                            $docErrors.Add("${rel}:$($ln+1) 失效仓库相对路径 -> $rp")
                        }
                    }
                }
            }
        }

        # 5e. 路由表登记检查：docs/*.md 必须在 docs/architecture.md 中出现引用
        $archPath = Join-Path $docsDir "architecture.md"
        if ((Test-Path -LiteralPath $archPath) -and (Test-Path -LiteralPath $docsDir)) {
            $archText = [System.IO.File]::ReadAllText($archPath, [System.Text.Encoding]::UTF8)
            $coreSkip = @("architecture.md", "workflow.md", "dev-and-debug.md", "deployment.md", "backlog.md")
            Get-ChildItem -LiteralPath $docsDir -Filter "*.md" -File | ForEach-Object {
                if ($coreSkip -notcontains $_.Name -and $archText -notmatch [regex]::Escape($_.Name)) {
                    $docWarns.Add("docs/$($_.Name) 未登记在 docs/architecture.md 路由表中")
                }
            }
        }

        if ($docErrors.Count -eq 0) {
            Write-Host ("[5/7] 文档防退化卫生 Linter：PASS（{0} 篇文档，0 违规，{1} 告警）" -f $docFilesToScan.Count, $docWarns.Count) -ForegroundColor Green
        } else {
            Write-Host ("[5/7] 文档防退化卫生 Linter：FAIL（{0} 处违规）" -f $docErrors.Count) -ForegroundColor Red
            foreach ($de in $docErrors) { $errors.Add("文档卫生: $de") }
        }
        foreach ($dw in $docWarns) { $warnings.Add("文档建议: $dw") }
    }

    # [6/7] 敏感文件防泄漏 & 核心库/脚本变更识别（覆盖基线..HEAD 已提交改动 + 工作区未提交改动）
    $sensitiveHits = New-Object System.Collections.Generic.List[string]
    $coreDiff = Get-CoreLibDiffInfo -ForceRefresh
    if (Test-Path -LiteralPath (Join-Path $RepoRoot ".git")) {
        $stCap = Invoke-GitCapture @("status", "--porcelain", "-uall")
        foreach ($sl in $stCap.Lines) {
            $sLine = [string]$sl
            if ($sLine.Length -lt 4) { continue }
            $pathPart = $sLine.Substring(3).Trim().Trim('"').Replace('\', '/')
            if ($pathPart -match '(^|/)(email-service/config\.json|mdtserver/server\.properties|tools/dev-local\.json|tools/\.dev-server\.pid|\.mdt-dev-lock\.json|\.mdt-dev-server\.pid)$' -or
                $pathPart -match '(^|/)(web-data/|scripts/data/|scripts/cache/|\.scratch/(?!README\.md$))' -or
                $pathPart -match '\.(mv\.db|sqlite|sqlite3|pid)$') {
                $sensitiveHits.Add($pathPart)
            }
        }
    }
    if ($sensitiveHits.Count -eq 0) {
        $coreTag = if ($coreDiff.hasCoreLibChanges) {
            "发现 $($coreDiff.allKtFiles.Count) 个 .kt 核心库改动（committed=$($coreDiff.committedKtFiles.Count), uncommitted=$($coreDiff.uncommittedKtFiles.Count)）"
        } else {
            "0 敏感泄漏，无 .kt 核心库改动"
        }
        Write-Host ("[6/7] 敏感文件与核心库检查：PASS（{0}）" -f $coreTag) -ForegroundColor Green
    } else {
        Write-Host ("[6/7] 敏感文件检查：FAIL（{0} 个敏感/运行文件出现在 git 状态）" -f $sensitiveHits.Count) -ForegroundColor Red
        foreach ($sh in $sensitiveHits) { $errors.Add("敏感/运行文件不可入库: $sh") }
    }
    foreach ($lw in $coreDiff.committedKtFiles) {
        $warnings.Add("检测到已提交核心库改动 ($lw，基线 $($coreDiff.baseRef)@$($coreDiff.mergeBaseShort)..HEAD)：严禁热重载，必须执行 verify -Mode cold -ClearCache 全量验证")
    }
    foreach ($lw in $coreDiff.uncommittedKtFiles) {
        $warnings.Add("检测到未提交核心库改动 ($lw)：严禁热重载，必须执行 verify -Mode cold -ClearCache 全量验证")
    }

    # [7/7] 双仓同步漂移检查（仅主工作区）
    $syncScript = Join-Path $ToolDir "sync-repo.ps1"
    if ($RepoLayout -eq "mdtdo-workspace" -and (Test-Path -LiteralPath $syncScript)) {
        Write-Host "[7/7] 双仓同步状态：" -ForegroundColor Cyan
        & $syncScript -Action status -Brief
    } else {
        Write-Host "[7/7] 双仓同步状态：N/A（独立插件仓库布局）" -ForegroundColor DarkGray
    }

    if ($warnings.Count -gt 0) {
        Write-Host "`n--- 告警 ($($warnings.Count)) ---" -ForegroundColor Yellow
        foreach ($w in $warnings) { Write-Host "  [WARN] $w" -ForegroundColor Yellow }
    }

    $script:LastStaticCheckResult = [ordered]@{
        passed       = ($errors.Count -eq 0)
        warningCount = $warnings.Count
        errorCount   = $errors.Count
        firstError   = if ($errors.Count -gt 0) { [string]$errors[0] } else { "" }
    }

    if ($errors.Count -gt 0) {
        Write-Host "`n--- 失败详情 ($($errors.Count)) ---" -ForegroundColor Red
        foreach ($e in $errors) { Write-Host "  [ERR]  $e" -ForegroundColor Red }
        Write-Host "`n静态预检结果：FAIL" -ForegroundColor Red
        return $false
    }

    Write-Host "`n静态预检结果：PASS（7/7 静态规则通过；仅轻量文本预检，不编译 Kotlin，不能替代服务端冷启动）" -ForegroundColor Green
    if ($coreDiff.hasCoreLibChanges) {
        Write-Host "  [必做下一步] 检测到核心库 .kt 改动 -> 最终交付前必须执行: pwsh -NoProfile -File tools\mdt-dev.ps1 verify -Mode cold -ClearCache" -ForegroundColor Yellow
    } elseif ($coreDiff.scriptChangeCount -gt 0) {
        Write-Host ("  [必做下一步] 检测到 {0} 个脚本文件改动 -> 最终交付前必须冷启动验收: pwsh -NoProfile -File tools\mdt-dev.ps1 verify -Mode cold" -f $coreDiff.scriptChangeCount) -ForegroundColor Yellow
    } else {
        Write-Host "  [提示] 如本次任务改动了任何 .kts/.kt（含已提交或待同步脚本），最终交付前仍须执行: verify -Mode cold" -ForegroundColor DarkGray
    }
    return $true
}

# ---------- 2. 冷启动开发服（start） ----------
function Start-DevServerInternal {
    param(
        [switch]$EffectiveClearCache,
        [int]$EffectiveTimeoutSec = 0,
        [hashtable]$LockHandle = $null,
        [hashtable]$RunReport = $null,
        [switch]$RequireScriptsMatch,
        [switch]$AllowH2Fallback
    )

    $srvDir = Get-EffectiveServerDir
    Assert-SafeServerDir -TargetServerDir $srvDir -Operation "start"
    $expectedRole = Get-LocalServerRole -TargetServerDir $srvDir
    Test-ServerPortConsistency -TargetServerDir $srvDir

    $useClearCache = ([bool]$ClearCache) -or ([bool]$EffectiveClearCache)
    $cacheDirCheck = Join-Path $srvDir "config\scripts\cache"
    $hasWarmCache = (Test-Path -LiteralPath $cacheDirCheck -PathType Container) -and
        ($null -ne (Get-ChildItem -LiteralPath $cacheDirCheck -Recurse -File -Filter "*.ktc" -ErrorAction SilentlyContinue | Select-Object -First 1))
    $needsFullCompile = $useClearCache -or (-not $hasWarmCache)
    $startTimeout = if ($EffectiveTimeoutSec -gt 0) {
        $EffectiveTimeoutSec
    } elseif ($script:ExplicitStartupTimeoutBound -and $StartupTimeoutSec -gt 0) {
        $StartupTimeoutSec
    } elseif ($script:ExplicitTimeoutBound -and $Timeout -gt 0) {
        $Timeout
    } elseif ($needsFullCompile) {
        300
    } else {
        180
    }

    $ownedLock = $false
    $activeLock = $LockHandle
    if ($null -eq $activeLock) {
        $activeLock = Enter-ServerDirLock -TargetServerDir $srvDir -Operation "start" -WaitSec $WaitLockSec
        $ownedLock = $true
    }

    $logsDir = Join-Path $srvDir "config\logs"
    $log0 = Join-Path $logsDir "log-0.txt"
    $scriptLoadLog = Join-Path $logsDir "script-load\current.log"
    $scriptErrorLog = Join-Path $logsDir "script-load\last-error.log"
    $launcherOut = Join-Path $logsDir "dev-launcher.out.log"
    $launcherErr = Join-Path $logsDir "dev-launcher.err.log"
    $dirPidPath = Get-ServerPidFilePath -TargetServerDir $srvDir
    $meta = $null
    $passed = $false

    function Set-StartFailure {
        param([string]$Stage, [string]$Message, [string]$ExtraLogKey = "", [string]$ExtraLogPath = "")
        if ($null -eq $RunReport) { return }
        $logMap = [ordered]@{}
        if ($null -ne $meta -and (-not [string]::IsNullOrWhiteSpace([string]$meta.consoleLog))) {
            $logMap["consoleLog"] = [string]$meta.consoleLog
        }
        if (Test-Path -LiteralPath $scriptLoadLog) { $logMap["scriptLoadLog"] = $scriptLoadLog }
        if (Test-Path -LiteralPath $scriptErrorLog) { $logMap["scriptErrorLog"] = $scriptErrorLog }
        if (Test-Path -LiteralPath $log0) { $logMap["gameLog"] = $log0 }
        if (Test-Path -LiteralPath $launcherErr) {
            $errItem = Get-Item -LiteralPath $launcherErr -ErrorAction SilentlyContinue
            if ($null -ne $errItem -and $errItem.Length -gt 0) { $logMap["launcherErr"] = $launcherErr }
        }
        if (-not [string]::IsNullOrWhiteSpace($ExtraLogKey) -and (-not [string]::IsNullOrWhiteSpace($ExtraLogPath))) {
            $logMap[$ExtraLogKey] = $ExtraLogPath
        }
        $RunReport["failure"] = [ordered]@{
            stage      = $Stage
            firstError = $Message
            logs       = $logMap
        }
    }

    try {
        # 先检查并处理既有进程/端口，再镜像脚本，避免在冲突/停服前覆盖运行中脚本
        $existing = Get-ServerManagedProcesses -TargetServerDir $srvDir
        $portBusy = (Test-UdpOrTcpPortListening -PortNum $GamePort) -or (Test-TcpPortOpen -HostName $SocketHost -PortNum $SocketPort -TimeoutMs 250)
        if ($existing.Count -gt 0 -or $portBusy) {
            if ($ForceRestart) {
                $stopped = Stop-DevServerInternal -TargetServerDir $srvDir -WaitSec 20 -SkipLockCheck
                if (-not $stopped) {
                    $msg = "强制停服后端口 ${GamePort}/${SocketPort} 仍被占用，无法启动。"
                    Set-StartFailure -Stage "pre-start" -Message $msg
                    throw $msg
                }
            } else {
                $msg = "端口 ${GamePort}/${SocketPort} 已被占用或已有开发服在运行。可先执行 stop，或传入 -ForceRestart。"
                Set-StartFailure -Stage "pre-start" -Message $msg
                throw $msg
            }
        }

        $dstScriptsDir = Join-Path $srvDir "config\scripts"
        $sameScriptsDir = [string]::Equals((Get-NormalizedPathKey $ScriptsSourceDir), (Get-NormalizedPathKey $dstScriptsDir), [System.StringComparison]::OrdinalIgnoreCase)
        $didSync = $false
        if ($SyncToServer) {
            Sync-RepoScriptsToServer -TargetServerDir $srvDir -LockHeld
            $didSync = $true
        }
        $syncedFromWorktree = ($didSync -or $sameScriptsDir)

        if ($useClearCache) {
            $cacheDir = Join-Path $srvDir "config\scripts\cache"
            if (Test-Path -LiteralPath $cacheDir) {
                Write-Host "[Start] 清空编译缓存: $cacheDir" -ForegroundColor Cyan
                Get-ChildItem -LiteralPath $cacheDir -Force | Remove-Item -Recurse -Force
            }
        }

        $startPs1 = Join-Path $srvDir "start-server.ps1"
        if (-not (Test-Path -LiteralPath $startPs1)) {
            $msg = "未在测试服目录找到 start-server.ps1: $startPs1"
            Set-StartFailure -Stage "pre-start" -Message $msg
            throw $msg
        }
        $launcherText = [System.IO.File]::ReadAllText($startPs1, [System.Text.Encoding]::UTF8)
        $supportsHeadless = ($launcherText -match '\$Headless' -and $launcherText -match '\$PidFile')
        if (-not $supportsHeadless) {
            $msg = "测试服的 start-server.ps1 缺少 -Headless / -PidFile 支持，请先更新到最新版 start-server.ps1。"
            Set-StartFailure -Stage "pre-start" -Message $msg
            throw $msg
        }

        if (Test-Path -LiteralPath $dirPidPath) { Remove-Item -LiteralPath $dirPidPath -Force -ErrorAction SilentlyContinue }
        if (Test-Path -LiteralPath $PidFilePath) { Remove-Item -LiteralPath $PidFilePath -Force -ErrorAction SilentlyContinue }

        $psExe = (Get-Command powershell.exe -ErrorAction SilentlyContinue).Source
        if ([string]::IsNullOrWhiteSpace($psExe)) { $psExe = "pwsh" }

        if (-not (Test-Path -LiteralPath $logsDir)) { New-Item -ItemType Directory -Force -Path $logsDir | Out-Null }
        $previousConsoles = @(Get-ChildItem -LiteralPath $logsDir -Filter "console-*.log" -File | ForEach-Object { $_.FullName })
        $pgReady = $false
        $h2Ready = $false
        $startWallTime = Get-Date

        $launcherArgs = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "`"$startPs1`"", "-Once", "-Headless", "-PidFile", "`"$dirPidPath`"")
        if ($null -ne $LocalCfg -and (-not [string]::IsNullOrWhiteSpace([string]$LocalCfg.serverJar)) -and ($launcherText -match '\$Jar')) {
            $launcherArgs += @("-Jar", "`"$([string]$LocalCfg.serverJar)`"")
        }

        $proc = Start-Process -FilePath $psExe `
            -ArgumentList $launcherArgs `
            -WorkingDirectory $srvDir -WindowStyle Hidden `
            -RedirectStandardOutput $launcherOut -RedirectStandardError $launcherErr -PassThru
        if ($null -eq $proc) {
            $msg = "拉起开发服启动器失败。"
            Set-StartFailure -Stage "launch" -Message $msg
            throw $msg
        }
        Update-ServerDirLock -LockHandle $activeLock -ServerWrapperPid $proc.Id

        Write-Host ("[Start] 已启动后台开发服（wrapper PID={0}，目录={1}，clearCache={2}，超时={3}s）..." -f $proc.Id, $srvDir, $useClearCache, $startTimeout) -ForegroundColor Cyan

        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        $bannerLine = ""
        $bannerTotal = -1
        $bannerLoaded = -1
        $bannerEnabled = -1
        $bannerErrs = -1
        $serverLoaded = $false
        $readyObservedAt = $null

        while ($sw.Elapsed.TotalSeconds -lt $startTimeout) {
            if ($null -eq $meta) {
                $candMeta = Read-JsonFileSafe -FilePath $dirPidPath
                if ($null -ne $candMeta -and $candMeta.wrapperPid -and ([int]$candMeta.wrapperPid -eq $proc.Id)) {
                    $meta = $candMeta
                    if ($meta.javaPid) {
                        Update-ServerDirLock -LockHandle $activeLock -ServerWrapperPid $proc.Id -ServerJavaPid ([int]$meta.javaPid)
                    }
                }
            }

            if ($proc.HasExited) {
                $firstLogErr = Get-FirstLogErrorLine -CandidatePaths @(
                    $(if ($null -ne $meta) { [string]$meta.consoleLog } else { "" }),
                    $scriptErrorLog,
                    $launcherErr
                )
                $msg = if (-not [string]::IsNullOrWhiteSpace($firstLogErr)) {
                    "启动器提前退出（exit=$($proc.ExitCode)）：$firstLogErr"
                } else {
                    "启动器提前退出（exit=$($proc.ExitCode)）"
                }
                Write-Host ("[Start] FAIL: {0}" -f $msg) -ForegroundColor Red
                Set-StartFailure -Stage "cold-start-process" -Message $msg
                return $false
            }

            # 严格只读取本次启动生成的新日志（由本次 wrapperPid 写入的 consoleLog，以及 LastWriteTime 晚于 startWallTime 的 log-0.txt）
            $candidateFiles = New-Object System.Collections.Generic.List[string]
            if ($null -ne $meta -and (-not [string]::IsNullOrWhiteSpace([string]$meta.consoleLog))) {
                $candidateFiles.Add([string]$meta.consoleLog)
            }
            if ((Test-Path -LiteralPath $log0) -and ((Get-Item -LiteralPath $log0).LastWriteTime -gt $startWallTime)) {
                $candidateFiles.Add($log0)
            }

            foreach ($cf in $candidateFiles) {
                if (-not (Test-Path -LiteralPath $cf)) { continue }
                try {
                    $fs = [System.IO.File]::Open($cf, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
                    try {
                        $sr = New-Object System.IO.StreamReader($fs, [System.Text.Encoding]::UTF8)
                        $content = $sr.ReadToEnd()
                    } finally { $fs.Dispose() }

                    if ($null -ne $meta -and $cf -eq [string]$meta.consoleLog -and $cf -notin $previousConsoles) {
                        $pgReady = Test-PostgreSqlProviderReady $content
                        $h2Ready = Test-DatabaseProviderReady -Content $content -ExpectedBackend "H2"
                    }
                    if ([string]::IsNullOrEmpty($bannerLine)) {
                        $bm = [regex]::Match($content, '共找到(\d+)脚本,加载成功(\d+),启用成功(\d+),出错(\d+)')
                        if ($bm.Success) {
                            $bannerLine = $bm.Value
                            $bannerTotal = [int]$bm.Groups[1].Value
                            $bannerLoaded = [int]$bm.Groups[2].Value
                            $bannerEnabled = [int]$bm.Groups[3].Value
                            $bannerErrs = [int]$bm.Groups[4].Value
                        }
                    }
                    if (-not $serverLoaded -and $content -match 'Server loaded\.') {
                        $serverLoaded = $true
                    }
                } catch { }
            }

            if (-not [string]::IsNullOrEmpty($bannerLine) -and $serverLoaded) {
                if (Test-TcpPortOpen -HostName $SocketHost -PortNum $SocketPort -TimeoutMs 300) {
                    break
                }
                if ($null -eq $readyObservedAt) {
                    $readyObservedAt = Get-Date
                } elseif (((Get-Date) - $readyObservedAt).TotalSeconds -ge 12) {
                    # Server 已就绪但目标 Socket 端口 12s 内未监听，立即进入严格诊断门禁并判 FAIL
                    break
                }
            }
            Start-Sleep -Milliseconds 500
        }

        if ([string]::IsNullOrEmpty($bannerLine) -or (-not $serverLoaded)) {
            $firstLogErr = Get-FirstLogErrorLine -CandidatePaths @(
                $scriptErrorLog,
                $(if ($null -ne $meta) { [string]$meta.consoleLog } else { "" }),
                $launcherErr
            )
            $msg = "等待冷启动就绪超时（${startTimeout}s）：banner='$bannerLine', serverLoaded=$serverLoaded"
            if (-not [string]::IsNullOrWhiteSpace($firstLogErr)) {
                $msg += " | 首个日志错误: $firstLogErr"
            }
            Write-Host ("[Start] FAIL: {0}" -f $msg) -ForegroundColor Red
            $dumpPath = ""
            if ($null -ne $meta -and $meta.javaPid) {
                $jstack = Get-Command jstack -ErrorAction SilentlyContinue
                if ($null -ne $jstack) {
                    $dumpPath = Join-Path $logsDir "dev-timeout-jstack.txt"
                    $prevPref = $ErrorActionPreference
                    $ErrorActionPreference = "Continue"
                    try { & $jstack.Source $meta.javaPid > $dumpPath 2>&1 } finally { $ErrorActionPreference = $prevPref }
                    Write-Host "[Start] 已抓取 jstack 堆栈到: $dumpPath" -ForegroundColor Yellow
                }
            }
            Set-StartFailure -Stage "cold-start-timeout" -Message $msg -ExtraLogKey "jstackDump" -ExtraLogPath $dumpPath
            return $false
        }

        # 硬证据 2：通过控制台 Socket 获取可解析的 scriptdiag count（含失败数与根指令注册数）
        $diagOut = ""
        $diagParsed = $false
        $diagTotal = $null
        $diagLoaded = $null
        $diagEnabled = $null
        $diagFails = $null
        $rootCommands = $null
        $diagErr = ""

        $socketOk = Test-TcpPortOpen -HostName $SocketHost -PortNum $SocketPort -TimeoutMs 500
        if (-not $socketOk) {
            $diagErr = "无法连接控制台 Socket（${SocketHost}:${SocketPort}），缺失 scriptdiag count 与 sa listFailed 硬证据（请检查 server.properties 的 socketInput=true 与 socketInputPort 是否一致）。"
        } else {
            for ($try = 0; $try -lt 10; $try++) {
                if ($try -gt 0) { Start-Sleep -Milliseconds 500 }
                try {
                    $diagOut = Get-CleanTextNoAnsi (Invoke-ConsoleSocketCommand -CmdText "scriptdiag count" -MaxWaitMs 3500 -IdleTimeoutMs 600)
                    $mCount = [regex]::Match($diagOut, '脚本统计：共(\d+)\s+加载(\d+)\s+启用(\d+)\s+失败(\d+)')
                    $mRoot = [regex]::Match($diagOut, '根指令注册数=(\d+)')
                    if ($mCount.Success -and $mRoot.Success) {
                        $diagParsed = $true
                        $diagTotal = [int]$mCount.Groups[1].Value
                        $diagLoaded = [int]$mCount.Groups[2].Value
                        $diagEnabled = [int]$mCount.Groups[3].Value
                        $diagFails = [int]$mCount.Groups[4].Value
                        $rootCommands = [int]$mRoot.Groups[1].Value
                        break
                    }
                } catch {
                    $diagErr = "调用 scriptdiag count 失败: $($_.Exception.Message)"
                }
            }
            if (-not $diagParsed -and [string]::IsNullOrWhiteSpace($diagErr)) {
                $preview = ($diagOut -replace '\r?\n', ' | ').Trim()
                $diagErr = "scriptdiag count 输出不可解析（期望包含 '脚本统计：共N 加载N 启用N 失败N' 与 '根指令注册数=N'，实际: '$preview'）"
            }
        }

        # 硬证据 3：确认 sa 可用且 sa listFailed 实际执行完成并返回空故障列表
        $lfRes = $null
        $listFailedVerified = $false
        $listFailedItems = @()
        $listFailedErr = ""
        if ($socketOk) {
            $lfRes = Invoke-ConsoleSocketListFailedVerified -HostName $SocketHost -PortNum $SocketPort
            $listFailedItems = @($lfRes.ListFailedItems)
            $listFailedVerified = ($lfRes.SaListOk -and $lfRes.SentinelReceived)
            if (-not $listFailedVerified) {
                $listFailedErr = $lfRes.Error
            } elseif ($listFailedItems.Count -gt 0 -or $lfRes.ScriptDiagFailed -ne 0) {
                $listFailedErr = $lfRes.Error
            }
        } else {
            $listFailedErr = "控制台 Socket 不可达，无法执行 sa listFailed"
        }

        if ($null -ne $RunReport) {
            if (-not $RunReport.Contains("metrics")) { $RunReport["metrics"] = [ordered]@{} }
            $RunReport["metrics"]["postgresqlProviderReady"] = $pgReady
            if ($AllowH2Fallback) {
                $RunReport["metrics"]["h2FallbackUsed"] = $true
                $RunReport["metrics"]["databaseProviderReady"] = $h2Ready
            }
            $RunReport["metrics"]["banner"] = $bannerLine
            $RunReport["metrics"]["scriptsTotal"] = $bannerTotal
            $RunReport["metrics"]["scriptsLoaded"] = $bannerLoaded
            $RunReport["metrics"]["scriptsEnabled"] = $bannerEnabled
            $RunReport["metrics"]["scriptsErrors"] = $bannerErrs
            $RunReport["metrics"]["scriptDiagParsed"] = $diagParsed
            $RunReport["metrics"]["scriptDiagTotal"] = $diagTotal
            $RunReport["metrics"]["scriptDiagLoaded"] = $diagLoaded
            $RunReport["metrics"]["scriptDiagEnabled"] = $diagEnabled
            $RunReport["metrics"]["scriptDiagFailed"] = $diagFails
            $RunReport["metrics"]["rootCommands"] = $rootCommands
            $RunReport["metrics"]["saListVerified"] = if ($null -ne $lfRes) { [bool]$lfRes.SaListOk } else { $false }
            $RunReport["metrics"]["listFailedVerified"] = $listFailedVerified
            $RunReport["metrics"]["listFailedCount"] = $listFailedItems.Count
            $RunReport["metrics"]["listFailedItems"] = $listFailedItems
            $RunReport["consoleLog"] = if ($null -ne $meta) { [string]$meta.consoleLog } else { "" }
            $RunReport["javaPid"] = if ($null -ne $meta) { [int]$meta.javaPid } else { 0 }
        }

        # 严格三项硬证据联合判定（任一缺失、不可解析、超时或非零故障一律 FAIL）
        $failReasons = New-Object System.Collections.Generic.List[string]
        if ($RequireScriptsMatch) {
            if ($AllowH2Fallback) {
                if (-not $h2Ready) {
                    $failReasons.Add("本次 H2 降级冷启动未确认 H2 连接池及数据库 Provider 就绪，不能通过验收。")
                }
            } elseif (-not $pgReady) {
                $failReasons.Add("本次冷启动未确认 PostgreSQL 连接池及数据库 Provider 就绪，不能通过正式验收。")
            }
        }
        $roleLog = if ($meta) { [string]$meta.consoleLog } else { '' }
        $observedRole = if ($roleLog -and $roleLog -notin $previousConsoles) { Get-ObservedServerRole -ConsolePath $roleLog } else { '' }
        $roleVerified = $observedRole -ceq $expectedRole
        if ($RunReport) {
            $RunReport["metrics"]["expectedServerRole"] = $expectedRole
            $RunReport["metrics"]["observedServerRole"] = $observedRole
            $RunReport["metrics"]["serverRoleVerified"] = $roleVerified
        }
        if (-not $roleVerified) { $failReasons.Add('未取得与本地启动配置一致的本次运行角色日志。') }
        if ($bannerTotal -le 0 -or $bannerErrs -ne 0) {
            $failReasons.Add("启动汇总异常：$bannerLine（要求 scriptsTotal>0 且 出错0）")
        }
        if (-not $socketOk) {
            $failReasons.Add($diagErr)
        } else {
            if (-not $diagParsed) {
                $failReasons.Add($diagErr)
            } elseif ($diagFails -ne 0) {
                $failReasons.Add("scriptdiag count 报告失败数=$diagFails（要求为 0）")
            } elseif ($rootCommands -le 0) {
                $failReasons.Add("scriptdiag count 报告根指令注册数=$rootCommands（要求 > 0）")
            }

            if (-not $listFailedVerified) {
                $failReasons.Add("sa listFailed 未确认执行完成：$listFailedErr")
            } elseif ($listFailedItems.Count -gt 0 -or $lfRes.ScriptDiagFailed -ne 0) {
                $failReasons.Add("sa listFailed / scriptdiag failed 报告存在故障脚本：$listFailedErr")
            }
        }

        $elapsedSec = [Math]::Round($sw.Elapsed.TotalSeconds, 1)

        # Bug 2 证明：计算当前候选工作树 scripts/ 与受测服务端 config/scripts 的确定性 SHA256 摘要
        $wtDigest = Compute-ManagedScriptsDigest -ScriptsDir $ScriptsSourceDir
        $srvDigest = Compute-ManagedScriptsDigest -ScriptsDir (Join-Path $srvDir "config\scripts")
        $scriptsMatch = (-not [string]::IsNullOrWhiteSpace($wtDigest)) -and (-not [string]::IsNullOrWhiteSpace($srvDigest)) -and ($wtDigest -eq $srvDigest)
        $scriptsVerification = [ordered]@{
            syncedFromWorktree    = [bool]$syncedFromWorktree
            worktreeScriptsDigest = $wtDigest
            serverScriptsDigest   = $srvDigest
            scriptsContentMatch   = $scriptsMatch
        }
        if ($null -ne $RunReport) {
            $RunReport["scriptsVerification"] = $scriptsVerification
        }

        if ($failReasons.Count -gt 0) {
            $firstReason = $failReasons[0]
            $firstLogErr = Get-FirstLogErrorLine -CandidatePaths @(
                $scriptErrorLog,
                $(if ($null -ne $meta) { [string]$meta.consoleLog } else { "" })
            )
            if ($bannerErrs -ne 0 -and (-not [string]::IsNullOrWhiteSpace($firstLogErr))) {
                $firstReason += " | 首个日志错误: $firstLogErr"
            }
            Write-Host ("[Start] 冷启动硬证据门禁 FAIL（{0}s）：{1}" -f $elapsedSec, $firstReason) -ForegroundColor Red
            Set-StartFailure -Stage "cold-start-diagnostics" -Message $firstReason
            return $false
        }

        if (-not $scriptsMatch) {
            $wtShort = if ($wtDigest.Length -ge 12) { $wtDigest.Substring(0, 12) } elseif ($wtDigest) { $wtDigest } else { "empty" }
            $srvShort = if ($srvDigest.Length -ge 12) { $srvDigest.Substring(0, 12) } elseif ($srvDigest) { $srvDigest } else { "empty" }
            $mismatchMsg = "受测服务端 config/scripts 与当前工作树 scripts/ 内容不一致（worktree=$wtShort vs server=$srvShort, syncedFromWorktree=$syncedFromWorktree）。请传入 -SyncToServer 重新运行，拒绝将旧脚本冷启冒充为当前候选通过。"
            if ($RequireScriptsMatch) {
                Write-Host ("[Start] 源码一致性门禁 FAIL（{0}s）：{1}" -f $elapsedSec, $mismatchMsg) -ForegroundColor Red
                Set-StartFailure -Stage "scripts-verification" -Message $mismatchMsg
                return $false
            }
            Write-Warning $mismatchMsg
        }

        Write-Host ("[Start] 冷启动三项硬证据全部通过（{0}s | PID={1} | {2} | scriptdiag 失败0/根指令={3} | sa listFailed=空(已确认执行) | scriptsMatch={4}）" -f `
            $elapsedSec, $(if ($null -ne $meta) { $meta.javaPid } else { 0 }), $bannerLine, $rootCommands, $scriptsMatch) -ForegroundColor Green
        $passed = $true
        return $true
    } finally {
        if ($ownedLock) {
            Exit-ServerDirLock -LockHandle $activeLock -KeepIfServerRunning:$passed
        }
    }
}

# ---------- 3. 热重载指定脚本（reload） ----------
function Invoke-HotReloadInternal {
    param(
        [switch]$SkipStaticCheck,
        [hashtable]$RunReport = $null
    )

    $srvDir = Get-EffectiveServerDir
    Assert-SafeServerDir -TargetServerDir $srvDir -Operation "reload"
    Test-ServerPortConsistency -TargetServerDir $srvDir

    $scriptList = New-Object System.Collections.Generic.List[string]
    foreach ($item in $Scripts) {
        foreach ($part in ($item -split ",")) {
            $t = $part.Trim()
            if ($t -ne "") { $scriptList.Add($t) }
        }
    }
    if (-not [string]::IsNullOrWhiteSpace($Target)) {
        foreach ($part in ($Target -split ",")) {
            $t = $part.Trim()
            if ($t -ne "") { $scriptList.Add($t) }
        }
    }
    if ($scriptList.Count -eq 0) {
        throw "请通过 -Scripts 或位置参数指定至少一个脚本 ID（例如 wayzer/cmds/scriptDiag）。"
    }

    # 检查基线..HEAD 已提交与未提交 .kt 核心库改动：有核心库改动一律拒绝热重载
    $coreDiff = Get-CoreLibDiffInfo -ForceRefresh
    if ($coreDiff.hasCoreLibChanges) {
        $ktList = ($coreDiff.allKtFiles -join ", ")
        $msg = "检测到 .kt 核心库改动（committed=$($coreDiff.committedKtFiles.Count), uncommitted=$($coreDiff.uncommittedKtFiles.Count): $ktList），严禁热重载，请执行: verify -Mode cold -ClearCache"
        if ($null -ne $RunReport) {
            $RunReport["failure"] = [ordered]@{ stage = "core-lib-guard"; firstError = $msg; logs = [ordered]@{} }
        }
        throw $msg
    }

    foreach ($sid in $scriptList) {
        if ($sid.Trim().EndsWith(".kt")) {
            $msg = "禁止对 .kt 库文件执行热重载（$sid），请使用: verify -Mode cold -ClearCache"
            if ($null -ne $RunReport) {
                $RunReport["failure"] = [ordered]@{ stage = "core-lib-guard"; firstError = $msg; logs = [ordered]@{} }
            }
            throw $msg
        }
    }

    # 先过静态红线检查，避免把截断脚本喂给运行服（verify 调用时通过 -SkipStaticCheck 避免重复 check）
    if (-not ($SkipStaticCheck -or $SkipCheck)) {
        $okCheck = Invoke-StaticChecks
        if (-not $okCheck) {
            $msg = "静态体检未通过，已中止热重载。"
            if ($null -ne $RunReport) {
                $RunReport["failure"] = [ordered]@{ stage = "static-check"; firstError = $msg; logs = [ordered]@{} }
            }
            throw $msg
        }
    }

    $lockHandle = Enter-ServerDirLock -TargetServerDir $srvDir -Operation "reload" -WaitSec $WaitLockSec
    try {
        if ($SyncToServer) {
            Sync-RepoScriptsToServer -TargetServerDir $srvDir -LockHeld
        }

        if (-not (Test-TcpPortOpen -HostName $SocketHost -PortNum $SocketPort -TimeoutMs 500)) {
            $msg = "开发服控制台 Socket (${SocketHost}:${SocketPort}) 未监听，请先运行 start。"
            if ($null -ne $RunReport) {
                $RunReport["failure"] = [ordered]@{ stage = "reload-socket"; firstError = $msg; logs = [ordered]@{} }
            }
            throw $msg
        }

        $reloadLog = Join-Path $srvDir "config\logs\script-load\current.log"
        if ($Scan) {
            Write-Host "[Reload] 执行 sa scan..." -ForegroundColor Cyan
            $scanOut = Invoke-ConsoleSocketCommand -CmdText "sa scan" -MaxWaitMs 3000 -IdleTimeoutMs 600
            if (-not [string]::IsNullOrWhiteSpace($scanOut)) { Write-Host (Get-CleanTextNoAnsi $scanOut) }
        }

        $allOk = $true
        $firstErr = ""
        foreach ($sid in $scriptList) {
            $normId = $sid.Trim('/').Replace('\', '/')
            if ($normId.EndsWith(".kts")) { $normId = $normId.Substring(0, $normId.Length - 4) }

            $offset = if (Test-Path -LiteralPath $reloadLog) { (Get-Item -LiteralPath $reloadLog).Length } else { 0L }
            Write-Host ("[Reload] sa load {0}" -f $normId) -ForegroundColor Cyan
            $cmdEcho = Get-CleanTextNoAnsi (Invoke-ConsoleSocketCommand -CmdText ("sa load " + $normId) -MaxWaitMs 3000 -IdleTimeoutMs 600)
            if (-not [string]::IsNullOrWhiteSpace($cmdEcho)) { Write-Host ("  echo: {0}" -f $cmdEcho) }

            # 等待 script-load/current.log 出现完成标记或静默缓存命中
            $sw = [System.Diagnostics.Stopwatch]::StartNew()
            $sawLogActivity = $false
            $done = $false
            while ($sw.Elapsed.TotalSeconds -lt $Timeout) {
                if (Test-Path -LiteralPath $reloadLog) {
                    $len = (Get-Item -LiteralPath $reloadLog).Length
                    if ($len -gt $offset) {
                        $sawLogActivity = $true
                        $fs = [System.IO.File]::Open($reloadLog, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
                        try {
                            [void]$fs.Seek($offset, [System.IO.SeekOrigin]::Begin)
                            $sr = New-Object System.IO.StreamReader($fs, [System.Text.Encoding]::UTF8)
                            $delta = $sr.ReadToEnd()
                        } finally { $fs.Dispose() }
                        if ($delta -match '加载模块|启用脚本|无法启用|编译.*失败|加载失败') {
                            Start-Sleep -Milliseconds 1200
                            $done = $true
                            break
                        }
                    }
                }
                if (-not $sawLogActivity -and $sw.ElapsedMilliseconds -ge 2500) {
                    # 源码未变动时 SA 会静默命中缓存
                    $done = $true
                    break
                }
                Start-Sleep -Milliseconds 250
            }

            $stateOut = Get-CleanTextNoAnsi (Invoke-ConsoleSocketCommand -CmdText ("scriptdiag state " + $normId) -MaxWaitMs 3000 -IdleTimeoutMs 600)
            Write-Host ("  state: {0}" -f (($stateOut -replace '\r?\n', ' | ').Trim()))
            if (-not $done -or $stateOut -notmatch 'Enabled' -or $stateOut -notmatch 'failReason=无') {
                $allOk = $false
                if ([string]::IsNullOrWhiteSpace($firstErr)) { $firstErr = "$normId 未处于健康 Enabled 状态" }
                Write-Host ("  [FAIL] {0} 未处于健康 Enabled 状态" -f $normId) -ForegroundColor Red
            }
        }

        $diagOut = Get-CleanTextNoAnsi (Invoke-ConsoleSocketCommand -CmdText "scriptdiag count" -MaxWaitMs 3000 -IdleTimeoutMs 600)
        $mCount = [regex]::Match($diagOut, '脚本统计：共(\d+)\s+加载(\d+)\s+启用(\d+)\s+失败(\d+)')
        $mRoot = [regex]::Match($diagOut, '根指令注册数=(\d+)')
        $diagFails = if ($mCount.Success) { [int]$mCount.Groups[4].Value } else { -1 }
        $rootCmds = if ($mRoot.Success) { [int]$mRoot.Groups[1].Value } else { -1 }

        $lfRes = Invoke-ConsoleSocketListFailedVerified -HostName $SocketHost -PortNum $SocketPort
        $lfOk = ($lfRes.SaListOk -and $lfRes.SentinelReceived -and $lfRes.ListFailedItems.Count -eq 0 -and $lfRes.ScriptDiagFailed -eq 0)

        Write-Host ("  scriptdiag : {0}" -f (($diagOut -replace '\r?\n', ' | ').Trim()))
        Write-Host ("  listFailed : {0}" -f $(if ($lfOk) { "(空，已确认执行)" } else { $lfRes.Error }))

        if ($diagFails -ne 0 -or $rootCmds -le 0 -or (-not $lfOk)) {
            $allOk = $false
            if ([string]::IsNullOrWhiteSpace($firstErr)) {
                $firstErr = if ($diagFails -ne 0) { "scriptdiag count 失败或不可解析（diagFails=$diagFails）" } else { $lfRes.Error }
            }
        }

        if ($null -ne $RunReport) {
            if (-not $RunReport.Contains("metrics")) { $RunReport["metrics"] = [ordered]@{} }
            $RunReport["metrics"]["reloadedScripts"] = $scriptList.Count
            $RunReport["metrics"]["scriptDiagFailed"] = $diagFails
            $RunReport["metrics"]["rootCommands"] = $rootCmds
            $RunReport["metrics"]["listFailedVerified"] = ($lfRes.SaListOk -and $lfRes.SentinelReceived)
            $RunReport["metrics"]["listFailedCount"] = $lfRes.ListFailedItems.Count
            if (-not $allOk) {
                $RunReport["failure"] = [ordered]@{
                    stage      = "hot-reload"
                    firstError = $firstErr
                    logs       = [ordered]@{ scriptLoadLog = $reloadLog }
                }
            }
        }
        return $allOk
    } finally {
        Exit-ServerDirLock -LockHandle $lockHandle -KeepIfServerRunning
    }
}

# ---------- 4. 日志查看（logs） ----------
function Show-DevLogs {
    $srvDir = Get-EffectiveServerDir
    $logsDir = Join-Path $srvDir "config\logs"
    $logKind = if (-not [string]::IsNullOrWhiteSpace($Target) -and $Target -in @("console", "game", "script", "error")) { $Target } else { $Type }

    $filePath = switch ($logKind) {
        "game" {
            $p = Join-Path $logsDir "log-0.txt"
            if (Test-Path -LiteralPath $p) { $p } else { Join-Path $logsDir "last.log" }
        }
        "script" {
            $p = Join-Path $logsDir "script-load\current.log"
            if (Test-Path -LiteralPath $p) { $p } else { Join-Path $logsDir "script-load\last.log" }
        }
        "error" { Join-Path $logsDir "script-load\last-error.log" }
        default {
            $latest = Get-ChildItem -LiteralPath $logsDir -Filter "console-*.log" -File -ErrorAction SilentlyContinue |
                Sort-Object LastWriteTime -Descending | Select-Object -First 1
            if ($null -ne $latest) { $latest.FullName } else { Join-Path $logsDir "log-0.txt" }
        }
    }

    if (-not (Test-Path -LiteralPath $filePath)) {
        Write-Warning "未找到日志文件: $filePath"
        return
    }
    Write-Host ("=== {0} (最后 {1} 行) ===" -f $filePath, $Tail) -ForegroundColor Cyan
    Get-Content -LiteralPath $filePath -Tail $Tail -Encoding UTF8 | ForEach-Object { Write-Output $_ }
}

# ---------- 5. Web / Email 隔离冒烟测试 ----------
function Invoke-SmokeWeb {
    $webDir = Join-Path $RepoRoot "stats-web"
    $startWeb = Join-Path $webDir "start-web.ps1"
    if (-not (Test-Path -LiteralPath $startWeb)) { throw "未找到 stats-web/start-web.ps1" }

    $testPort = if ($Port -gt 0) { $Port } else { 18090 }
    $tmpDir = Join-Path $env:TEMP ("mdt-smoke-web-" + $PID + "-" + (Get-Date -Format "HHmmss"))
    New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
    $cfgPath = Join-Path $tmpDir "web-config.smoke.json"
    $dataDir = Join-Path $tmpDir "web-data"
    $emptyStats = Join-Path $tmpDir "server-status.json"
    $emptyEvents = Join-Path $tmpDir "live-events.jsonl"
    $dummyLogs = Join-Path $tmpDir "logs"
    New-Item -ItemType Directory -Force -Path $dummyLogs | Out-Null
    [System.IO.File]::WriteAllText($emptyStats, '{"schema":2,"online":0,"maxPlayers":16}', $Utf8NoBom)
    [System.IO.File]::WriteAllText($emptyEvents, "", $Utf8NoBom)

    $smokePass = "Smoke_" + [Guid]::NewGuid().ToString("N").Substring(0, 12)
    $cfgObj = [ordered]@{
        bind        = "127.0.0.1"
        port        = $testPort
        statsJson   = $emptyStats
        eventsJsonl = $emptyEvents
        dataDir     = $dataDir
        admin       = @{ username = "smoke"; password = $smokePass }
        console     = @{ enabled = $false; host = "127.0.0.1"; port = 6859 }
        logs        = @{ enabled = $true; dir = $dummyLogs; requireLogin = $true }
        bandwidth   = @{ enabled = $false }
    }
    [System.IO.File]::WriteAllText($cfgPath, ($cfgObj | ConvertTo-Json -Depth 6), $Utf8NoBom)

    $psExe = (Get-Command powershell.exe -ErrorAction SilentlyContinue).Source
    if ([string]::IsNullOrWhiteSpace($psExe)) { $psExe = "pwsh" }

    $outLog = Join-Path $tmpDir "web.out.log"
    $errLog = Join-Path $tmpDir "web.err.log"
    $proc = $null
    try {
        $proc = Start-Process -FilePath $psExe `
            -ArgumentList @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "`"$startWeb`"", "-Config", "`"$cfgPath`"", "-Bind", "127.0.0.1", "-Port", "$testPort") `
            -WorkingDirectory $webDir -WindowStyle Hidden `
            -RedirectStandardOutput $outLog -RedirectStandardError $errLog -PassThru
        Write-Host ("[Smoke-Web] 临时实例已启动 (PID={0}, http://127.0.0.1:{1})" -f $proc.Id, $testPort) -ForegroundColor Cyan

        $ready = $false
        for ($i = 0; $i -lt 30; $i++) {
            if ($proc.HasExited) { throw "Web 进程提前退出（exit=$($proc.ExitCode)）" }
            if (Test-TcpPortOpen -HostName "127.0.0.1" -PortNum $testPort -TimeoutMs 250) { $ready = $true; break }
            Start-Sleep -Milliseconds 300
        }
        if (-not $ready) { throw "等待 Web 端口 $testPort 就绪超时。" }

        $baseUrl = "http://127.0.0.1:$testPort"
        $health = Invoke-RestMethod -Uri "$baseUrl/api/health" -TimeoutSec 5
        if (-not $health.ok) { throw "/api/health 返回 ok=false" }
        $status = Invoke-RestMethod -Uri "$baseUrl/api/status" -TimeoutSec 5
        $events = Invoke-RestMethod -Uri "$baseUrl/api/events" -TimeoutSec 5
        $leaderboard = Invoke-RestMethod -Uri "$baseUrl/api/public/leaderboards" -TimeoutSec 5
        if ($leaderboard.available -ne $false -or $leaderboard.rows.Count -ne 0) {
            throw "PG 未启用时，公开排行榜应返回 available=false 和空列表。"
        }
        foreach ($page in @("/", "/rules.html", "/upload.html", "/admin.html")) {
            $r = Invoke-WebRequest -Uri "$baseUrl$page" -UseBasicParsing -TimeoutSec 5
            if ($r.StatusCode -ne 200) { throw "页面 $page 返回 HTTP $($r.StatusCode)" }
        }
        $loginBody = (@{ username = "smoke"; password = $smokePass } | ConvertTo-Json -Compress)
        $login = Invoke-RestMethod -Method Post -Uri "$baseUrl/api/login" -ContentType "application/json" -Body $loginBody -TimeoutSec 5
        if (-not $login.ok -or [string]::IsNullOrWhiteSpace([string]$login.data.token)) { throw "/api/login 未返回有效 token" }
        $authHdr = @{ Authorization = "Bearer $($login.data.token)" }
        $review = Invoke-RestMethod -Uri "$baseUrl/api/review/list?kind=dp" -Headers $authHdr -TimeoutSec 5
        if (-not $review.ok) { throw "/api/review/list 返回 ok=false" }
        $logsRes = Invoke-RestMethod -Uri "$baseUrl/api/logs" -Headers $authHdr -TimeoutSec 5
        if (-not $logsRes.ok) { throw "/api/logs 返回 ok=false" }
        $logout = Invoke-RestMethod -Method Post -Uri "$baseUrl/api/logout" -Headers $authHdr -TimeoutSec 5
        if (-not $logout.ok) { throw "/api/logout 返回 ok=false" }
        Write-Host "[Smoke-Web] PASS：公开接口、五页面及管理员登录/审核列表/日志/登出链路均正常。" -ForegroundColor Green
        return $true
    } finally {
        if ($null -ne $proc -and -not $proc.HasExited) { try { Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue } catch { } }
        Start-Sleep -Milliseconds 300
        Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

function Invoke-SmokeEmail {
    $emailDir = Join-Path $RepoRoot "email-service"
    $srvPs1 = Join-Path $emailDir "server.ps1"
    if (-not (Test-Path -LiteralPath $srvPs1)) { throw "未找到 email-service/server.ps1" }

    $testPort = if ($Port -gt 0) { $Port } else { 40159 }
    $tmpDir = Join-Path $env:TEMP ("mdt-smoke-email-" + $PID + "-" + (Get-Date -Format "HHmmss"))
    New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
    $cfgPath = Join-Path $tmpDir "email-config.smoke.json"
    $token = "smoke-" + [Guid]::NewGuid().ToString("N")
    $cfgObj = [ordered]@{
        listen        = @{ host = "127.0.0.1"; port = $testPort }
        internalToken = $token
        aliyun        = @{ endpoint = "https://dm.aliyuncs.com/"; accessKeyId = "MOCK"; accessKeySecret = "MOCK"; senderAddress = "noreply@example.com"; fromAlias = "MDT-Smoke" }
        allowDomains  = @("qq.com", "foxmail.com")
        limits        = @{ perEmailCooldownSeconds = 60; perEmailDailyLimit = 5; globalDailyLimit = 100 }
        mockSend      = $true
        logDir        = (Join-Path $tmpDir "logs")
    }
    [System.IO.File]::WriteAllText($cfgPath, ($cfgObj | ConvertTo-Json -Depth 5), $Utf8NoBom)

    $psExe = (Get-Command powershell.exe -ErrorAction SilentlyContinue).Source
    if ([string]::IsNullOrWhiteSpace($psExe)) { $psExe = "pwsh" }

    $outLog = Join-Path $tmpDir "email.out.log"
    $errLog = Join-Path $tmpDir "email.err.log"
    $proc = $null
    try {
        $proc = Start-Process -FilePath $psExe `
            -ArgumentList @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "`"$srvPs1`"", "-Config", "`"$cfgPath`"") `
            -WorkingDirectory $emailDir -WindowStyle Hidden `
            -RedirectStandardOutput $outLog -RedirectStandardError $errLog -PassThru
        Write-Host ("[Smoke-Email] 临时 mock 实例已启动 (PID={0}, http://127.0.0.1:{1})" -f $proc.Id, $testPort) -ForegroundColor Cyan

        $ready = $false
        for ($i = 0; $i -lt 30; $i++) {
            if ($proc.HasExited) { throw "email-service 提前退出（exit=$($proc.ExitCode)）" }
            if (Test-TcpPortOpen -HostName "127.0.0.1" -PortNum $testPort -TimeoutMs 250) { $ready = $true; break }
            Start-Sleep -Milliseconds 300
        }
        if (-not $ready) { throw "等待邮件服务端口 $testPort 就绪超时。" }

        $baseUrl = "http://127.0.0.1:$testPort"
        $health = Invoke-RestMethod -Uri "$baseUrl/health" -TimeoutSec 5
        if (-not $health.ok) { throw "/health 返回 ok=false" }

        # 无 token 必须返回 401
        $got401 = $false
        try {
            $bodyBytes = $Utf8NoBom.GetBytes('{"email":"123456@qq.com","code":"123456"}')
            Invoke-RestMethod -Uri "$baseUrl/send" -Method Post -ContentType "application/json; charset=utf-8" -Body $bodyBytes -TimeoutSec 5 | Out-Null
        } catch {
            if ($_.Exception.Response -and [int]$_.Exception.Response.StatusCode -eq 401) { $got401 = $true }
        }
        if (-not $got401) { throw "缺少 X-Internal-Token 时未返回 HTTP 401" }

        # 非 QQ 域名必须返回 400
        $got400 = $false
        try {
            $bodyBytes = $Utf8NoBom.GetBytes('{"email":"test@example.com","code":"123456"}')
            Invoke-RestMethod -Uri "$baseUrl/send" -Method Post -ContentType "application/json; charset=utf-8" -Headers @{ "X-Internal-Token" = $token } -Body $bodyBytes -TimeoutSec 5 | Out-Null
        } catch {
            if ($_.Exception.Response -and [int]$_.Exception.Response.StatusCode -eq 400) { $got400 = $true }
        }
        if (-not $got400) { throw "非 QQ 邮箱域名时未返回 HTTP 400" }

        # 合法 QQ 邮箱 + token（mockSend=true）必须返回 200 ok=true
        $okBytes = $Utf8NoBom.GetBytes('{"email":"123456789@qq.com","code":"654321","expireMinutes":10}')
        $sendResp = Invoke-RestMethod -Uri "$baseUrl/send" -Method Post -ContentType "application/json; charset=utf-8" -Headers @{ "X-Internal-Token" = $token } -Body $okBytes -TimeoutSec 5
        if (-not $sendResp.ok) { throw "合法 mock /send 返回 ok=false" }

        Write-Host "[Smoke-Email] PASS：/health(200)、无鉴权(401)、非法域名(400)、合法 mock 发信(200) 全部符合契约。" -ForegroundColor Green
        return $true
    } finally {
        if ($null -ne $proc -and -not $proc.HasExited) { try { Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue } catch { } }
        Start-Sleep -Milliseconds 300
        Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# ---------- 6. 菜单可视化渲染与布局体检（menu-preview） ----------
function Invoke-MenuPreview {
    param(
        [hashtable]$BoundParams = @{}
    )

    $previewDir = Join-Path $ToolDir "menu-preview"
    $renderScript = Join-Path $previewDir "render.mjs"
    if (-not (Test-Path -LiteralPath $renderScript)) {
        throw "未找到菜单渲染脚本: $renderScript"
    }
    $nodeExe = (Get-Command node -ErrorAction SilentlyContinue).Source
    if ([string]::IsNullOrWhiteSpace($nodeExe)) {
        throw "未找到 Node.js，请安装 Node.js 22+ 后重试。"
    }

    $targetOutDir = if (-not [string]::IsNullOrWhiteSpace($OutDir)) {
        $OutDir
    } else {
        Join-Path $RepoRoot (".scratch\menu-preview\" + (Get-Date -Format "yyyyMMdd-HHmmss"))
    }
    New-Item -ItemType Directory -Force -Path $targetOutDir | Out-Null
    $targetOutDir = (Resolve-Path -LiteralPath $targetOutDir).Path

    function Invoke-NodeRender {
        param(
            [string]$InputPath,
            [string]$RenderOutDir,
            [string]$VpSpec
        )
        $nodeArgs = New-Object System.Collections.Generic.List[string]
        $nodeArgs.Add($renderScript)
        $nodeArgs.Add("--input"); $nodeArgs.Add($InputPath)
        $nodeArgs.Add("--out-dir"); $nodeArgs.Add($RenderOutDir)
        $nodeArgs.Add("--viewports"); $nodeArgs.Add($VpSpec)
        $nodeArgs.Add("--frame"); $nodeArgs.Add($Frame)
        if ($DebugOverlay) { $nodeArgs.Add("--debug") }
        if ($NoContactSheet) { $nodeArgs.Add("--no-contact-sheet") }
        $effAssetsDir = $AssetsDir
        if ([string]::IsNullOrWhiteSpace($effAssetsDir) -and $null -ne $LocalCfg -and -not [string]::IsNullOrWhiteSpace([string]$LocalCfg.mindustryAssetsDir)) {
            $effAssetsDir = [string]$LocalCfg.mindustryAssetsDir
        }
        if (-not [string]::IsNullOrWhiteSpace($effAssetsDir)) { $nodeArgs.Add("--assets-dir"); $nodeArgs.Add($effAssetsDir) }
        if ($null -ne $LocalCfg -and -not [string]::IsNullOrWhiteSpace([string]$LocalCfg.browserPath)) {
            $nodeArgs.Add("--browser"); $nodeArgs.Add([string]$LocalCfg.browserPath)
        }
        if (-not [string]::IsNullOrWhiteSpace($Title)) { $nodeArgs.Add("--title"); $nodeArgs.Add($Title) }
        if ($FillScreen) { $nodeArgs.Add("--fill-screen"); $nodeArgs.Add("true") }

        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        try {
            & $nodeExe @($nodeArgs.ToArray()) 2>&1 | ForEach-Object {
                if ($_ -is [System.Management.Automation.ErrorRecord]) {
                    Write-Host $_.ToString() -ForegroundColor Red
                } else {
                    Write-Host ([string]$_)
                }
            }
            $exitCode = [int]$LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        return $exitCode
    }

    # 模式 A：离线文件直接渲染（.json / .msui，无需启动开发服）
    if (-not [string]::IsNullOrWhiteSpace($InputFile)) {
        $absIn = (Resolve-Path -LiteralPath $InputFile).Path
        Write-Host ("[MenuPreview] 离线渲染: {0} -> {1}" -f $absIn, $targetOutDir) -ForegroundColor Cyan
        $renderExit = Invoke-NodeRender -InputPath $absIn -RenderOutDir $targetOutDir -VpSpec $Viewports
        if ($renderExit -ne 0) {
            Write-Host ("[MenuPreview][FAIL] 离线渲染返回非零退出码 {0}（输入: {1}）" -f $renderExit, $absIn) -ForegroundColor Red
            return $false
        }
        return $true
    }

    # 模式 B：开发服实时抓包（支持 -Suite 或单条 -Command）
    $explicitMobile = $BoundParams.ContainsKey("Mobile") -or $Mobile.IsPresent
    $explicitRole = $BoundParams.ContainsKey("Role")
    $explicitViewports = $BoundParams.ContainsKey("Viewports")
    $explicitClicks = $BoundParams.ContainsKey("Clicks")

    $items = New-Object System.Collections.Generic.List[object]
    if (-not [string]::IsNullOrWhiteSpace($Suite)) {
        $suitesFile = Join-Path $previewDir "suites.json"
        if (-not (Test-Path -LiteralPath $suitesFile)) { throw "未找到预设套件文件: $suitesFile" }
        $suitesData = Get-Content -LiteralPath $suitesFile -Raw -Encoding UTF8 | ConvertFrom-Json
        $suiteProp = $suitesData.suites.PSObject.Properties[$Suite]
        if ($null -eq $suiteProp) {
            $avail = ($suitesData.suites.PSObject.Properties.Name -join ", ")
            throw "未知套件 '$Suite'，可选: $avail"
        }
        foreach ($entry in $suiteProp.Value) {
            $items.Add($entry)
        }
    } else {
        $cmdStr = if (-not [string]::IsNullOrWhiteSpace($Command)) { $Command } else { $Target }
        if ([string]::IsNullOrWhiteSpace($cmdStr)) {
            throw "请指定 -Command `"/help`"、-Suite core 或离线 -InputFile <file.json|.msui>。"
        }
        $safeName = [regex]::Replace($cmdStr.TrimStart('/'), '[^a-zA-Z0-9_-]+', '_').Trim('_')
        if ([string]::IsNullOrWhiteSpace($safeName)) { $safeName = "menu" }
        $items.Add([pscustomobject]@{
            name    = $safeName
            command = $cmdStr
            role    = $Role
            mobile  = [bool]$Mobile
            clicks  = $Clicks
            desc    = $cmdStr
        })
    }

    $srvDir = Get-EffectiveServerDir
    $startedByUs = $false
    $sockOpen = Test-TcpPortOpen -HostName $SocketHost -PortNum $SocketPort -TimeoutMs 300
    if (-not $sockOpen) {
        if (-not $AutoStart) {
            throw "本地开发服未运行（${SocketHost}:${SocketPort} 不可达）。请先执行 mdt-dev.ps1 start，或追加 -AutoStart 自动启停。"
        }
        Write-Host "[MenuPreview] 开发服未启动，按 -AutoStart 自动启动开发服..." -ForegroundColor Cyan
        $okStart = Start-DevServerInternal
        if (-not $okStart) { throw "自动启动开发服失败。" }
        $startedByUs = $true
    } elseif ($SyncToServer) {
        Sync-RepoScriptsToServer -TargetServerDir $srvDir
    }

    $stageRunId = (Get-Date -Format "yyyyMMddHHmmss") + "-" + $PID
    $stageRunDir = Join-Path $srvDir ("config\menu-preview\stage-" + $stageRunId)

    try {
        $statusResp = Get-CleanTextNoAnsi (Invoke-ConsoleSocketCommand -CmdText "menupreview status" -MaxWaitMs 4000 -IdleTimeoutMs 600)
        if ($statusResp -notmatch 'MENUPREVIEW_STATUS ready=true') {
            throw "开发服未加载 wayzer/cmds/menuPreviewCapture 脚本（回显: $statusResp）。请执行 reload 或冷启动。"
        }
        if ($statusResp -notmatch 'netServer=true') {
            throw "开发服尚未 host 地图（netServer=false），无法触发 Call.menu/Call.menuBuilder 抓包。"
        }

        $suiteResults = New-Object System.Collections.Generic.List[object]
        $failedCount = 0
        $idx = 0
        foreach ($item in $items) {
            $idx++
            $itemDir = if ($items.Count -eq 1) { $targetOutDir } else { Join-Path $targetOutDir ("{0:D2}-{1}" -f $idx, $item.name) }
            New-Item -ItemType Directory -Force -Path $itemDir | Out-Null
            $capJson = Join-Path $itemDir "capture.json"
            if (Test-Path -LiteralPath $capJson) { Remove-Item -LiteralPath $capJson -Force }

            # 统一在服务端允许目录 config/menu-preview/ 下落盘后取回当前工作树，
            # 兼容独立克隆/worktree、外部测试服与含空格输出路径，且不放松服务端路径白名单。
            $stageItemRel = ("config/menu-preview/stage-{0}/item-{1:D2}" -f $stageRunId, $idx)
            $stageCapRel = "$stageItemRel/capture.json"
            $stageItemAbs = Join-Path $srvDir ($stageItemRel -replace '/', '\')
            $stageCapAbs = Join-Path $stageItemAbs "capture.json"
            if (Test-Path -LiteralPath $stageItemAbs) {
                Remove-Item -LiteralPath $stageItemAbs -Recurse -Force -ErrorAction SilentlyContinue
            }

            $itemRole = if ($explicitRole) { $Role } elseif ($item.role) { [string]$item.role } else { $Role }
            $itemMobileBool = if ($explicitMobile) { [bool]$Mobile } elseif ($null -ne $item.mobile) { [bool]$item.mobile } else { $false }
            $itemMobile = $itemMobileBool.ToString().ToLowerInvariant()
            $itemClicks = if ($explicitClicks) { $Clicks } elseif ($item.clicks) { [string]$item.clicks } else { "" }
            $itemCmd = [string]$item.command
            $capCmd = "menupreview out=$stageCapRel role=$itemRole mobile=$itemMobile wait=$WaitMs"
            if (-not [string]::IsNullOrWhiteSpace($itemClicks)) {
                $capCmd += " clicks=$itemClicks"
            }
            $capCmd += " -- $itemCmd"

            Write-Host ("`n[MenuPreview {0}/{1}] 抓包 {2} (role={3}, mobile={4}, clicks='{5}')" -f $idx, $items.Count, $itemCmd, $itemRole, $itemMobile, $itemClicks) -ForegroundColor Cyan
            $resp = Get-CleanTextNoAnsi (Invoke-ConsoleSocketCommand -CmdText $capCmd -MaxWaitMs ([Math]::Max($WaitMs * 4, 10000)) -IdleTimeoutMs 1500)

            $itemOk = $true
            $itemFailReasons = New-Object System.Collections.Generic.List[string]
            $lintFile = Join-Path $itemDir "lint.json"
            $lintObj = $null

            if ($resp -match 'MENUPREVIEW_ERR') {
                $itemOk = $false
                $itemFailReasons.Add("capture_error: $resp")
                Write-Host ("[MenuPreview][FAIL] 抓包脚本报错: {0}" -f $resp) -ForegroundColor Red
            } else {
                # 异步命令体写盘可能需要额外数百毫秒，补充短暂等待
                $fileDeadline = (Get-Date).AddSeconds(12)
                while (-not (Test-Path -LiteralPath $stageCapAbs) -and (Get-Date) -lt $fileDeadline) {
                    Start-Sleep -Milliseconds 120
                }
                if (-not (Test-Path -LiteralPath $stageCapAbs)) {
                    $itemOk = $false
                    $itemFailReasons.Add("missing_capture_file: $stageCapAbs (console=$resp)")
                    Write-Host ("[MenuPreview][FAIL] 抓包未生成快照文件: {0}（控制台回显: {1}）" -f $stageCapAbs, $resp) -ForegroundColor Red
                } else {
                    Copy-Item -LiteralPath $stageCapAbs -Destination $capJson -Force
                    $stageTexDir = Join-Path $stageItemAbs "textures"
                    if (Test-Path -LiteralPath $stageTexDir -PathType Container) {
                        $dstTexDir = Join-Path $itemDir "textures"
                        if (Test-Path -LiteralPath $dstTexDir) {
                            Remove-Item -LiteralPath $dstTexDir -Recurse -Force -ErrorAction SilentlyContinue
                        }
                        Copy-Item -LiteralPath $stageTexDir -Destination $dstTexDir -Recurse -Force
                    }

                    $vpSpec = $Viewports
                    if ($itemMobileBool -and -not $explicitViewports -and $Viewports -eq "desktop-1080p,desktop-720p,mobile-portrait") {
                        $vpSpec = "mobile-portrait,mobile-hi,mobile-landscape,mobile-landscape-720"
                    }
                    $renderExit = Invoke-NodeRender -InputPath $capJson -RenderOutDir $itemDir -VpSpec $vpSpec
                    if (Test-Path -LiteralPath $lintFile) {
                        $lintObj = Get-Content -LiteralPath $lintFile -Raw -Encoding UTF8 | ConvertFrom-Json
                    }
                    if ($renderExit -ne 0) {
                        $itemOk = $false
                        if ($null -ne $lintObj -and $null -ne $lintObj.failureReasons -and $lintObj.failureReasons.Count -gt 0) {
                            foreach ($fr in $lintObj.failureReasons) { $itemFailReasons.Add([string]$fr) }
                        } else {
                            $itemFailReasons.Add("render_exit_$renderExit")
                        }
                    } elseif ($null -eq $lintObj -or [int]$lintObj.renderedFrames -le 0) {
                        $itemOk = $false
                        $itemFailReasons.Add("zero_renderable_frames")
                    }
                }
            }

            if (-not $itemOk) { $failedCount++ }
            $suiteResults.Add([ordered]@{
                name           = $item.name
                desc           = $item.desc
                command        = $itemCmd
                role           = $itemRole
                mobile         = $itemMobileBool
                clicks         = $itemClicks
                ok             = $itemOk
                failureReasons = @($itemFailReasons)
                dir            = $itemDir
                capture        = $capJson
                lint           = $lintFile
                frames         = if ($null -ne $lintObj) { [int]$lintObj.renderedFrames } else { 0 }
            })
        }

        if ($items.Count -gt 1) {
            $summaryPath = Join-Path $targetOutDir "suite-summary.json"
            [System.IO.File]::WriteAllText($summaryPath, ($suiteResults | ConvertTo-Json -Depth 6), $Utf8NoBom)
            if ($failedCount -gt 0) {
                Write-Host ("`n[MenuPreview][FAIL] 套件 '{0}' 有 {1}/{2} 项失败，汇总: {3}" -f $Suite, $failedCount, $items.Count, $summaryPath) -ForegroundColor Red
            } else {
                Write-Host ("`n[MenuPreview] 套件 '{0}' 全部完成，汇总: {1}" -f $Suite, $summaryPath) -ForegroundColor Green
            }
        }
        return ($failedCount -eq 0)
    } finally {
        if (Test-Path -LiteralPath $stageRunDir) {
            Remove-Item -LiteralPath $stageRunDir -Recurse -Force -ErrorAction SilentlyContinue
        }
        if ($startedByUs -and -not $KeepRunning) {
            Write-Host "[MenuPreview] 清理自动启动的开发服..." -ForegroundColor DarkGray
            $null = Stop-DevServerInternal -TargetServerDir $srvDir -WaitSec 20
        }
    }
}

# ---------- 7. 状态面板（status） ----------
function Show-DevStatus {
    Write-Host ("=== MDT DO 本地开发环境状态（布局: {0}）===" -f $RepoLayout) -ForegroundColor Cyan
    $srvDir = ""
    try { $srvDir = Get-EffectiveServerDir } catch { $srvDir = "(未配置)" }
    Write-Host ("  测试服目录 : {0}" -f $srvDir)

    if ($srvDir -ne "(未配置)" -and (Test-Path -LiteralPath $srvDir -PathType Container)) {
        $lockSt = Get-ServerDirLockStatus -TargetServerDir $srvDir
        $lockDesc = if (-not $lockSt.Exists) {
            $occ = Get-UnownedServerOccupancy -TargetServerDir $srvDir -AllowedPids @() -LockExists $false
            if ($occ.Occupied) {
                $pStr = if ($occ.UnownedProcesses.Count -gt 0) { ($occ.UnownedProcesses | ForEach-Object { "$($_.Name)#$($_.Id)" }) -join ", " } else { "无" }
                $ptStr = if ($occ.OccupiedPorts.Count -gt 0) { ($occ.OccupiedPorts | ForEach-Object { "$($_.Kind):$($_.Port)" }) -join ", " } else { "无" }
                "无锁但被旧/外部服务占用（进程=$pStr | 端口=$ptStr）"
            } else {
                "空闲（无锁）"
            }
        } elseif ($lockSt.IsForeignActive) {
            "被其他工作树占用 -> " + (Format-LockHolderSummary $lockSt)
        } elseif ($lockSt.IsActive) {
            "本工作区占用中 -> " + (Format-LockHolderSummary $lockSt)
        } else {
            "陈旧死锁（下次操作自动清理） -> " + (Format-LockHolderSummary $lockSt)
        }
        Write-Host ("  目录占用锁 : {0}" -f $lockDesc)
        Test-ServerPortConsistency -TargetServerDir $srvDir
    }

    $procs = if ($srvDir -ne "(未配置)") { Get-ServerManagedProcesses -TargetServerDir $srvDir } else { @() }
    Write-Host ("  托管进程   : {0}" -f $(if ($procs.Count -eq 0) { "无" } else { ($procs | ForEach-Object { "$($_.Name)#$($_.Id)" }) -join ", " }))
    Write-Host ("  游戏端口   : {0} -> {1}" -f $GamePort, $(if (Test-UdpOrTcpPortListening -PortNum $GamePort) { "LISTENING" } else { "空闲" }))
    $sockOpen = Test-TcpPortOpen -HostName $SocketHost -PortNum $SocketPort -TimeoutMs 300
    Write-Host ("  命令Socket : {0}:{1} -> {2}" -f $SocketHost, $SocketPort, $(if ($sockOpen) { "可达" } else { "未监听" }))
    Write-Host ("  Web 门户   : 127.0.0.1:8090 -> {0}" -f $(if (Test-TcpPortOpen -HostName "127.0.0.1" -PortNum 8090 -TimeoutMs 200) { "运行中" } else { "未监听" }))
    Write-Host ("  邮件服务   : 127.0.0.1:40150 -> {0}" -f $(if (Test-TcpPortOpen -HostName "127.0.0.1" -PortNum 40150 -TimeoutMs 200) { "运行中" } else { "未监听" }))

    if ($sockOpen) {
        $diagOut = Get-CleanTextNoAnsi (Invoke-ConsoleSocketCommand -CmdText "scriptdiag count" -MaxWaitMs 2500 -IdleTimeoutMs 500)
        $failedOut = Get-FilteredListFailedOutput (Invoke-ConsoleSocketCommand -CmdText "sa listFailed" -MaxWaitMs 2500 -IdleTimeoutMs 500)
        Write-Host ("  scriptdiag : {0}" -f (($diagOut -replace '\r?\n', ' | ').Trim()))
        Write-Host ("  listFailed : {0}" -f $(if ([string]::IsNullOrWhiteSpace($failedOut)) { "(空)" } else { ($failedOut -replace '\r?\n', ' | ').Trim() }))
    }

    if ($srvDir -ne "(未配置)") {
        $log0 = Join-Path $srvDir "config\logs\log-0.txt"
        if (-not (Test-Path -LiteralPath $log0)) { $log0 = Join-Path $srvDir "config\logs\last.log" }
        if (Test-Path -LiteralPath $log0) {
            $b = Select-String -LiteralPath $log0 -Pattern '共找到\d+脚本' -ErrorAction SilentlyContinue | Select-Object -Last 1
            if ($null -ne $b) { Write-Host ("  最近加载   : {0}" -f $b.Line.Trim()) }
        }
    }

    $syncScript = Join-Path $ToolDir "sync-repo.ps1"
    if ($RepoLayout -eq "mdtdo-workspace" -and (Test-Path -LiteralPath $syncScript)) {
        Write-Host "  双仓状态   :"
        & $syncScript -Action status -Brief
    }
}

# ---------- 8. 主服 / 分服比较与候选生成 & 轻量 Python CLI 薄转发 ----------
function Invoke-PythonDevCli {
    param(
        [Parameter(Mandatory = $true)][string]$SubAction,
        [hashtable]$BoundParams = @{}
    )
    $pyExe = $null
    foreach ($cand in @("python", "python3")) {
        $found = Get-Command $cand -ErrorAction SilentlyContinue
        if ($null -ne $found) { $pyExe = $found.Source; break }
    }
    if ([string]::IsNullOrWhiteSpace($pyExe)) {
        throw "未找到 Python 3，无法执行 $SubAction（请安装 Python 3 并确保在 PATH 中）。"
    }
    $pyArgs = New-Object System.Collections.Generic.List[string]
    $pyArgs.Add("-X"); $pyArgs.Add("utf8")
    $pyArgs.Add((Join-Path $ToolDir "mdt-dev.py"))
    $pyArgs.Add($SubAction)
    if ($BoundParams.ContainsKey("ServerDir") -and (-not [string]::IsNullOrWhiteSpace($ServerDir))) { $pyArgs.Add("--server-dir"); $pyArgs.Add($ServerDir) }
    if ($ServerRole) { $pyArgs.Add("--server-role"); $pyArgs.Add($ServerRole) }
    if ($BoundParams.ContainsKey("SocketHost") -and (-not [string]::IsNullOrWhiteSpace($SocketHost))) { $pyArgs.Add("--socket-host"); $pyArgs.Add($SocketHost) }
    if ($BoundParams.ContainsKey("SocketPort") -and $SocketPort -gt 0) { $pyArgs.Add("--socket-port"); $pyArgs.Add("$SocketPort") }
    if ($BoundParams.ContainsKey("GamePort") -and $GamePort -gt 0) { $pyArgs.Add("--game-port"); $pyArgs.Add("$GamePort") }
    if ($BoundParams.ContainsKey("ServerJar") -and (-not [string]::IsNullOrWhiteSpace($ServerJar))) { $pyArgs.Add("--server-jar"); $pyArgs.Add($ServerJar) }
    if ($SubAction -eq "setup") {
        if ($BoundParams.ContainsKey("SaJar") -and (-not [string]::IsNullOrWhiteSpace($SaJar))) { $pyArgs.Add("--sa-jar"); $pyArgs.Add($SaJar) }
        if ($BoundParams.ContainsKey("LibsDir") -and (-not [string]::IsNullOrWhiteSpace($LibsDir))) { $pyArgs.Add("--libs-dir"); $pyArgs.Add($LibsDir) }
        if ($NonInteractive) { $pyArgs.Add("--non-interactive") }
    }
    if ($SubAction -eq "smoke-biz") {
        if ($BoundParams.ContainsKey("Mode") -and ($Mode -in @("main", "sub", "subserver"))) { $pyArgs.Add("--mode"); $pyArgs.Add($Mode) }
        if ($AutoStart) { $pyArgs.Add("--auto-start") }
        if ($WithMenuPreview) { $pyArgs.Add("--with-menu-preview") }
        if ($SyncToServer) { $pyArgs.Add("--sync-to-server") }
        if ($KeepRunning) { $pyArgs.Add("--keep-running") }
        if ($BoundParams.ContainsKey("WaitLockSec") -and $WaitLockSec -gt 0) { $pyArgs.Add("--wait-lock-sec"); $pyArgs.Add("$WaitLockSec") }
    }
    if ($Json) { $pyArgs.Add("--json") }
    foreach ($ea in $ExtraArgs) {
        if (-not [string]::IsNullOrWhiteSpace($ea)) { $pyArgs.Add($ea) }
    }
    & $pyExe @($pyArgs.ToArray())
    exit $LASTEXITCODE
}

function Invoke-Subserver {
    $python = if ($IsLinux -or $IsMacOS) { "python3" } else { "python" }
    $options = @("--repo", $RepoRoot, "--main", $MainRef, "--sub", $SubRef)
    if ($Action -eq "sync-subserver") {
        if (-not $MainBase -or -not $CandidateDir) { throw "请指定 -MainBase 和 -CandidateDir。" }
        $options += @("--main-base", $MainBase, "--prepare-candidate", $CandidateDir)
    }
    if ($Json) { $options += "--json" }
    & $python -X utf8 (Join-Path $ToolDir "subserver-diff.py") @options
    exit $LASTEXITCODE
}

# ---------- 帮助信息 ----------
function Show-Help {
    @"
MDT DO 标准化开发调试与验收工具（tools/mdt-dev.ps1）

常用命令：
  context [-Json]                   一键输出确定性项目上下文（薄转发至 tools/mdt-dev.py context）
  doctor [-Json]                    环境诊断、能力清单与缺失外部包说明（薄转发至 tools/mdt-dev.py doctor）
  setup [-ServerDir ...] [-ServerJar ...] [-SaJar ...] [-LibsDir ...] [-GamePort ...] [-SocketPort ...] [-NonInteractive] [-Json]
                                    幂等初始化隔离测试服骨架与 tools/dev-local.json（薄转发至 tools/mdt-dev.py setup）
  smoke-biz [-Mode main|subserver] [-AutoStart] [-WithMenuPreview] [-Json]
                                    轻量业务命令接线与主分服注册边界回归（薄转发至 tools/mdt-dev.py smoke-biz）
  check [-BaseRef <ref>] [-SummaryJson <path>]
                                    轻量快速静态预检（含基线..HEAD 已提交 .kt 核心库改动检测；不编译 Kotlin，不能替代 verify -Mode cold）
  start [-ClearCache] [-ForceRestart] [-SyncToServer] [-StartupTimeoutSec <n>] [-WaitLockSec <n>] [-SummaryJson <path>]
                                    非阻塞冷启动开发服并强制校验三项硬证据（本次启动汇总、scriptdiag count、sa listFailed）；缺任一项即 FAIL
  stop                              精准停止本工作区占用的开发服并释放目录锁与端口（拒绝跨工作树误杀）
  status                            查看开发服目录锁/进程/端口/Web/邮件服务/双仓状态
  cmd "<控制台指令>"                 通过控制台 Socket 发送指令（UTF-8 无 BOM）
  reload <脚本ID[,ID2]> [-Scan] [-SyncToServer] [-BaseRef <ref>] [-WaitLockSec <n>]
                                    先静态体检与 .kt 核心库门禁再热重载 .kts 脚本，并校验 Enabled 状态
  verify [-Mode cold|hot] [-ClearCache] [-Scripts ...] [-KeepRunning] [-SyncToServer]
         [-BaseRef <ref>] [-StartupTimeoutSec <n>] [-WaitLockSec <n>] [-SummaryJson <path>]
                                    标准交付前一键验收（仅执行 1 次 check；检测到基线..HEAD 或工作区 .kt 改动时拒绝 hot 并自动升级 cold 为清缓存；默认超时 cold=180s / clearCache=300s）
  logs [-Type console|game|script|error] [-Tail 80]
                                    查看最新控制台/游戏/脚本加载/错误日志
  smoke-web [-Port 18090] [-SummaryJson <path>]
                                    隔离端口冒烟测试 stats-web（不触碰正式配置与运行数据）
  smoke-email [-Port 40159] [-SummaryJson <path>]
                                    隔离端口 mock 冒烟测试 email-service（不真实发信）
  menu-preview [-Command "/posts"] [-Role admin4|level1|guest] [-Mobile] [-Clicks "0,next"]
               [-Suite core|v4|v3|v2] [-InputFile draft.msui|cap.json] [-Viewports ...]
               [-DebugOverlay] [-AutoStart] [-KeepRunning] [-OutDir ...]
                                    抓取真实菜单并渲染多视口 PNG + 拼图 + 自动布局体检报告（输出到 .scratch/menu-preview/）
  diff-subserver [-MainRef main] [-SubRef mdc-do] [-Json]
                                    只读比较主/分服提交，按主服独有/两服定制/待同步/无法判断分类输出
  sync-subserver -MainBase <已核对的主服提交> -CandidateDir <新目录> [-MainRef main] [-SubRef mdc-do]
                                    在独立工作树暂存通用更新并逐处合并定制文件，输出 JSON

跨工作树并发与安全机制：
  1) 所有镜像、清缓存、启停操作前校验目标目录独立且安全（禁止 .git 源码目录与生产标记目录）；
  2) 占用锁（.mdt-dev-lock.json）与托管 PID（.mdt-dev-server.pid）落盘于目标测试服目录内，多工作树指向同一目录时自动阻断或按 -WaitLockSec 排队；
  3) 修改 tools/dev-local.json 探测端口不会自动改变 server.properties 监听端口，存在不一致时会明确预警。
"@ | Write-Host
}

# ---------- 路由执行 ----------
switch ($Action) {
    "help" { Show-Help; exit 0 }
    "context" { Invoke-PythonDevCli -SubAction "context" -BoundParams $PSBoundParameters }
    "doctor" { Invoke-PythonDevCli -SubAction "doctor" -BoundParams $PSBoundParameters }
    "setup" { Invoke-PythonDevCli -SubAction "setup" -BoundParams $PSBoundParameters }
    "smoke-biz" { Invoke-PythonDevCli -SubAction "smoke-biz" -BoundParams $PSBoundParameters }
    "check" {
        $ok = Invoke-StaticChecks
        $coreDiff = Get-CoreLibDiffInfo
        $metrics = [ordered]@{
            staticCheckRuns   = $script:StaticCheckRunCount
            staticCheckPassed = $ok
            staticWarnings    = if ($null -ne $script:LastStaticCheckResult) { $script:LastStaticCheckResult.warningCount } else { 0 }
            staticErrors      = if ($null -ne $script:LastStaticCheckResult) { $script:LastStaticCheckResult.errorCount } else { 0 }
        }
        $failObj = if (-not $ok) {
            [ordered]@{
                stage      = "static-check"
                firstError = if ($null -ne $script:LastStaticCheckResult -and $script:LastStaticCheckResult.firstError) { $script:LastStaticCheckResult.firstError } else { "静态预检失败" }
                logs       = [ordered]@{}
            }
        } else { $null }
        $untested = @(
            "服务端冷启动与 Kotlin 脚本编译（check 仅做轻量文本扫描）",
            "Web 门户冒烟（smoke-web）",
            "邮件服务冒烟（smoke-email）",
            "菜单可视化预览（menu-preview）"
        )
        $summary = New-VerificationSummary -ActionName "check" -Scope "check" -Passed $ok -CoreLibDiff $coreDiff -Metrics $metrics -Untested $untested -Failure $failObj
        Write-VerificationSummary -Summary $summary -SummaryJsonPath $SummaryJson
        if ($ok) { exit 0 } else { exit 1 }
    }
    "status" {
        Show-DevStatus; exit 0
    }
    "start" {
        $srvDir = ""
        $coreDiff = Get-CoreLibDiffInfo -ForceRefresh
        $runReport = @{ metrics = [ordered]@{}; failure = $null }
        $ok = $false
        $scope = if ($ClearCache) { "cold+clearCache" } else { "cold" }
        try {
            $srvDir = Get-EffectiveServerDir
            if ($coreDiff.hasCoreLibChanges -and (-not $ClearCache)) {
                Write-Warning ("检测到 .kt 核心库改动（{0}），建议使用 -ClearCache 或执行 verify -Mode cold。" -f ($coreDiff.allKtFiles -join ", "))
            }
            $ok = Start-DevServerInternal -EffectiveClearCache:$ClearCache -RunReport $runReport
        } catch {
            $ok = $false
            if ($null -eq $runReport["failure"]) {
                $runReport["failure"] = [ordered]@{ stage = "start"; firstError = $_.Exception.Message; logs = [ordered]@{} }
            }
        }
        $untested = @("静态预检（check）", "Web 门户冒烟（smoke-web）", "邮件服务冒烟（smoke-email）", "菜单可视化预览（menu-preview）", "真实客户端联机交互")
        $summary = New-VerificationSummary -ActionName "start" -Scope $scope -Passed $ok -TargetServerDir $srvDir -CoreLibDiff $coreDiff -Metrics $runReport["metrics"] -Untested $untested -Failure $runReport["failure"] -ScriptsVerification $runReport["scriptsVerification"]
        Write-VerificationSummary -Summary $summary -SummaryJsonPath $SummaryJson
        if ($ok) { exit 0 } else { exit 1 }
    }
    "stop" {
        $srvDir = Get-EffectiveServerDir
        try {
            if (Stop-DevServerInternal -TargetServerDir $srvDir -WaitSec ([Math]::Min($Timeout, 30)) -ClearLockFile) { exit 0 } else { exit 1 }
        } catch {
            Write-Host ("[Stop] FAIL: {0}" -f $_.Exception.Message) -ForegroundColor Red
            exit 1
        }
    }
    "cmd" {
        $cmdToSend = if (-not [string]::IsNullOrWhiteSpace($Command)) { $Command } else { $Target }
        if ([string]::IsNullOrWhiteSpace($cmdToSend)) { throw "请提供要执行的控制台指令，例如: mdt-dev.ps1 cmd `"scriptdiag count`"" }
        $resp = Invoke-ConsoleSocketCommand -CmdText $cmdToSend
        if (-not [string]::IsNullOrWhiteSpace($resp)) { Write-Output (Get-CleanTextNoAnsi $resp) }
        exit 0
    }
    "reload" {
        $srvDir = ""
        $coreDiff = Get-CoreLibDiffInfo -ForceRefresh
        $runReport = @{ metrics = [ordered]@{}; failure = $null }
        $ok = $false
        try {
            $srvDir = Get-EffectiveServerDir
            $ok = Invoke-HotReloadInternal -RunReport $runReport
        } catch {
            $ok = $false
            if ($null -eq $runReport["failure"]) {
                $runReport["failure"] = [ordered]@{ stage = "reload"; firstError = $_.Exception.Message; logs = [ordered]@{} }
            }
        }
        $runReport["metrics"]["staticCheckRuns"] = $script:StaticCheckRunCount
        $untested = @("全量冷启动验收（verify -Mode cold）", "Web 门户冒烟（smoke-web）", "邮件服务冒烟（smoke-email）", "菜单可视化预览（menu-preview）")
        $summary = New-VerificationSummary -ActionName "reload" -Scope "hot" -Passed $ok -TargetServerDir $srvDir -CoreLibDiff $coreDiff -Metrics $runReport["metrics"] -Untested $untested -Failure $runReport["failure"]
        Write-VerificationSummary -Summary $summary -SummaryJsonPath $SummaryJson
        if ($ok) { exit 0 } else { exit 1 }
    }
    "logs" {
        Show-DevLogs; exit 0
    }
    "smoke-web" {
        $ok = $false
        $failObj = $null
        $testPort = if ($Port -gt 0) { $Port } else { 18090 }
        try {
            $ok = Invoke-SmokeWeb
        } catch {
            $ok = $false
            $failObj = [ordered]@{ stage = "smoke-web"; firstError = $_.Exception.Message; logs = [ordered]@{} }
        }
        $metrics = [ordered]@{ smokeTarget = "stats-web (127.0.0.1:$testPort)" }
        $untested = @("服务端冷启动验收（verify -Mode cold）", "邮件服务冒烟（smoke-email）", "PostgreSQL 生产排行榜查询")
        $summary = New-VerificationSummary -ActionName "smoke-web" -Scope "smoke-web" -Passed $ok -Metrics $metrics -Untested $untested -Failure $failObj
        Write-VerificationSummary -Summary $summary -SummaryJsonPath $SummaryJson
        if ($ok) { exit 0 } else { exit 1 }
    }
    "smoke-email" {
        $ok = $false
        $failObj = $null
        $testPort = if ($Port -gt 0) { $Port } else { 40159 }
        try {
            $ok = Invoke-SmokeEmail
        } catch {
            $ok = $false
            $failObj = [ordered]@{ stage = "smoke-email"; firstError = $_.Exception.Message; logs = [ordered]@{} }
        }
        $metrics = [ordered]@{ smokeTarget = "email-service mock (127.0.0.1:$testPort)" }
        $untested = @("真实阿里云邮件投递（mockSend=true）", "服务端冷启动验收（verify -Mode cold）", "Web 门户冒烟（smoke-web）")
        $summary = New-VerificationSummary -ActionName "smoke-email" -Scope "smoke-email" -Passed $ok -Metrics $metrics -Untested $untested -Failure $failObj
        Write-VerificationSummary -Summary $summary -SummaryJsonPath $SummaryJson
        if ($ok) { exit 0 } else { exit 1 }
    }
    "menu-preview" {
        if (Invoke-MenuPreview -BoundParams $PSBoundParameters) { exit 0 } else { exit 1 }
    }
    "diff-subserver" { Invoke-Subserver }
    "sync-subserver" { Invoke-Subserver }
    "verify" {
        $srvDir = ""
        $coreDiff = $null
        $runReport = @{ metrics = [ordered]@{}; failure = $null }
        $scope = if ($Mode -eq "hot") { "hot" } elseif ($ClearCache) { "cold+clearCache" } else { "cold" }
        $okFinal = $false

        try {
            $coreDiff = Get-CoreLibDiffInfo -ForceRefresh

            if ($Mode -eq "hot") {
                if ($coreDiff.hasCoreLibChanges) {
                    $ktList = ($coreDiff.allKtFiles -join ", ")
                    $msg = "检测到基线..HEAD 或工作区存在 .kt 核心库改动（$ktList），verify -Mode hot 已直接拒绝；请执行 verify -Mode cold -ClearCache。"
                    $runReport["failure"] = [ordered]@{ stage = "core-lib-guard"; firstError = $msg; logs = [ordered]@{} }
                    throw $msg
                }
                if ($Scripts.Count -eq 0 -and [string]::IsNullOrWhiteSpace($Target)) {
                    $msg = "verify -Mode hot 必须通过 -Scripts 指定要热重载的 .kts 脚本 ID。"
                    $runReport["failure"] = [ordered]@{ stage = "verify-args"; firstError = $msg; logs = [ordered]@{} }
                    throw $msg
                }
                $srvDir = Get-EffectiveServerDir
                Assert-SafeServerDir -TargetServerDir $srvDir -Operation "verify"

                $okCheck = if ($SkipCheck) { $true } else { Invoke-StaticChecks }
                $runReport["metrics"]["staticCheckRuns"] = $script:StaticCheckRunCount
                $runReport["metrics"]["staticCheckPassed"] = $okCheck
                if (-not $okCheck) {
                    $errTxt = if ($null -ne $script:LastStaticCheckResult -and $script:LastStaticCheckResult.firstError) { $script:LastStaticCheckResult.firstError } else { "静态预检未通过" }
                    $runReport["failure"] = [ordered]@{ stage = "static-check"; firstError = $errTxt; logs = [ordered]@{} }
                } else {
                    # 传入 -SkipStaticCheck，避免 verify 内重复执行 check
                    $okFinal = Invoke-HotReloadInternal -SkipStaticCheck -RunReport $runReport
                }
            } else {
                $srvDir = Get-EffectiveServerDir
                Assert-SafeServerDir -TargetServerDir $srvDir -Operation "verify"

                $hasPgUrl = Test-TargetPostgreSqlUrl $srvDir
                if ((-not $hasPgUrl) -and (-not $AllowH2Fallback)) {
                    throw "正式冷启动验收优先使用隔离 PostgreSQL 测试库；目标 config.conf 缺少明确的 PostgreSQL JDBC URL。如当前环境确实无法运行 PostgreSQL，可显式传入 -AllowH2Fallback 降级执行 H2 冷启动验收。"
                }
                $useH2Fallback = (-not $hasPgUrl) -and [bool]$AllowH2Fallback
                if ($useH2Fallback) {
                    Write-Host "[Verify] 目标未配置 PostgreSQL 且已启用 -AllowH2Fallback，降级执行 H2 冷启动验收（摘要将标注未测 PostgreSQL）。" -ForegroundColor Yellow
                }
                # 必须在镜像/清缓存/停服前先取得目录级占用锁，阻断跨工作树并发覆盖或误杀进程
                $lockHandle = Enter-ServerDirLock -TargetServerDir $srvDir -Operation "verify" -WaitSec $WaitLockSec
                $startedServer = $false
                try {
                    $effectiveClearCache = [bool]$ClearCache
                    if ($coreDiff.hasCoreLibChanges -and (-not $effectiveClearCache)) {
                        $effectiveClearCache = $true
                        $coreDiff.clearCacheEffective = $true
                        $coreDiff.clearCacheAutoUpgraded = $true
                        $ktList = ($coreDiff.allKtFiles -join ", ")
                        $coreDiff.upgradeReason = "检测到 .kt 核心库改动（$ktList），自动升级为清缓存冷启动"
                        Write-Host ("[Verify] {0}（避免命中旧 .ktc 缓存）" -f $coreDiff.upgradeReason) -ForegroundColor Yellow
                    }
                    $scope = if ($effectiveClearCache) { "cold+clearCache" } else { "cold" }

                    $okCheck = if ($SkipCheck) { $true } else { Invoke-StaticChecks }
                    $runReport["metrics"]["staticCheckRuns"] = $script:StaticCheckRunCount
                    $runReport["metrics"]["staticCheckPassed"] = $okCheck
                    if ($null -ne $script:LastStaticCheckResult) {
                        $runReport["metrics"]["staticWarnings"] = $script:LastStaticCheckResult.warningCount
                        $runReport["metrics"]["staticErrors"] = $script:LastStaticCheckResult.errorCount
                    }

                    if (-not $okCheck) {
                        $errTxt = if ($null -ne $script:LastStaticCheckResult -and $script:LastStaticCheckResult.firstError) { $script:LastStaticCheckResult.firstError } else { "静态预检未通过" }
                        $runReport["failure"] = [ordered]@{ stage = "static-check"; firstError = $errTxt; logs = [ordered]@{} }
                    } else {
                        $ForceRestart = $true
                        $startedServer = $true
                        $okFinal = Start-DevServerInternal -EffectiveClearCache:$effectiveClearCache -LockHandle $lockHandle -RunReport $runReport -RequireScriptsMatch -AllowH2Fallback:$useH2Fallback
                    }
                } finally {
                    if ($startedServer -and (-not $KeepRunning)) {
                        $null = Stop-DevServerInternal -TargetServerDir $srvDir -WaitSec 20 -SkipLockCheck
                    }
                    Exit-ServerDirLock -LockHandle $lockHandle -KeepIfServerRunning:($KeepRunning -and $okFinal)
                }
            }
        } catch {
            $okFinal = $false
            if ($null -eq $runReport["failure"]) {
                $runReport["failure"] = [ordered]@{ stage = "verify"; firstError = $_.Exception.Message; logs = [ordered]@{} }
            }
        }

        $untested = if ($Mode -eq "hot") {
            @("全量冷启动验证（verify -Mode cold）", "Web 门户冒烟（smoke-web）", "邮件服务冒烟（smoke-email）", "菜单可视化预览（menu-preview）", "真实客户端联机交互")
        } else {
            @("Web 门户冒烟（smoke-web）", "邮件服务冒烟（smoke-email）", "菜单可视化预览（menu-preview）", "真实客户端联机交互")
        }
        $summary = New-VerificationSummary -ActionName "verify" -Scope $scope -Passed $okFinal -TargetServerDir $srvDir -CoreLibDiff $coreDiff -Metrics $runReport["metrics"] -Untested $untested -Failure $runReport["failure"] -ScriptsVerification $runReport["scriptsVerification"]
        Write-VerificationSummary -Summary $summary -SummaryJsonPath $SummaryJson
        if ($okFinal) { exit 0 } else { exit 1 }
    }
}

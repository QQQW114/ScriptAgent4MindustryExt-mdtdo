<#
.SYNOPSIS
    MDT 分服（MDC DO）快速同步：只同步插件 scripts（统一 main 主线），不部署 email-service。

.DESCRIPTION
    两个服的分支约定（按锁定的提交下载，不切换分支）：
      * 主服 MDT DO：仓库分支 main（含账号/邮箱验证系统），用 update-mainserver.bat 同步。
      * 分服 MDC DO：统一 main 主线（本地 sub 角色）——本脚本默认分支。

    行为与 update-plugins 相同：仓库 scripts/** → serverScriptsPath 严格镜像（新增/覆盖 +
    删除仓库中已不存在的文件），默认保护 data\、external-cp\、cache\（不复制、不备份、不删除）；
    服务器运行中且 console socket 可用时逐个 sa unload/load 热重载，否则按停服流程更新。
    本脚本**不同步** email-service、不同步 stats-web、不部署邮箱绑定服务。

    停服要求：含 .kt 库/模块改动时必须停服（工具会在改动文件前拒绝并退出码 2）。
    退出码：0 = 成功/已是最新/预览完成；1 = 失败（目标未被破坏）；2 = 拒绝执行（目标未改动）；
    3 = 文件已更新但运行中热重载失败/超时。

.PARAMETER DryRun
    只下载、校验并显示将「新增/修改/删除」的文件清单与热重载计划，不备份、不改目标、不发 sa 命令。

.PARAMETER Branch
    统一 main 主线；旧 mdc-do 参数兼容，服务器身份仍由本地 sub 角色决定。

.PARAMETER NoHotReload
    关闭运行中热重载（等同 -HotReload off）：服务器运行中时按 requireServerStopped 处理（默认拒绝，退出码 2）。

.PARAMETER HotReload
    覆盖 config.json 的 hotReloadMode：socket（默认）| auto | off。

.PARAMETER Force
    忽略「已是最新」判断，强制重新下载并执行严格镜像。

.PARAMETER Proxy
    下载代理，如 http://127.0.0.1:7897。为空时若设置了环境变量 HTTPS_PROXY 会自动使用。

.PARAMETER ProxyPort
    本机代理端口快捷方式，等价于 -Proxy http://127.0.0.1:<port>。

.PARAMETER Config
    配置文件路径，默认使用本目录下的 config.json（分服机器上同样要填 serverScriptsPath/backupPath）。

.PARAMETER NoBackup
    跳过备份（不建议）：更新失败时无法自动恢复。

.PARAMETER Rollback
    回滚到最近一次更新前的备份。

.PARAMETER RollbackTo
    回滚到指定备份（备份目录名，如 20261018-173000；也可传备份目录完整路径）。

.PARAMETER KeepBackups
    覆盖配置中的备份保留份数（默认 5）。

.PARAMETER Repo
    覆盖仓库（默认 QQQW114/ScriptAgent4MindustryExt-mdtdo）。

.PARAMETER Commit
    锁定目标分支上的提交 SHA 或 ref，默认锁定分支头。

.PARAMETER SourceRepo
    离线使用本地 Git 仓库，按锁定 SHA 导出归档。

.PARAMETER SourceZip
    可信的 git archive zip，必须含提交 SHA。指定 -Commit 时须提供匹配的完整 SHA。

.PARAMETER KeepTemp
    保留本次下载解压的临时目录（排障用）。

.EXAMPLE
    .\update-subserver.bat -DryRun
    预览分服插件 scripts 会新增/修改/删除哪些文件（运行中也可以安全预览）。

.EXAMPLE
    .\update-subserver.bat
    从 main 主线正式同步分服插件 scripts（运行中经 socket 逐个热重载）。

.EXAMPLE
    .\update-subserver.bat -Branch main -ProxyPort 7897
    显式指定分服分支并走本机 7897 代理。

.EXAMPLE
    .\update-subserver.bat -Rollback
    回滚分服插件 scripts 到最近一次更新前的备份。
#>

#Requires -Version 5.1

[CmdletBinding()]
param(
    [switch]$DryRun,
    [switch]$Force,
    [string]$Proxy = '',
    [int]$ProxyPort = 0,
    [string]$Config = '',
    [switch]$NoBackup,
    [switch]$Rollback,
    [string]$RollbackTo = '',
    [int]$KeepBackups = 0,
    [string]$Branch = '',
    [string]$Repo = '',
    [ValidateNotNullOrEmpty()][string]$Commit,
    [string]$SourceRepo = '',
    [string]$SourceZip = '',
    [switch]$KeepTemp,
    [switch]$NoHotReload,
    [string]$HotReload = '',
    [switch]$NoAssets,
    [switch]$ClearCache
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$UpdaterDir = Split-Path -Parent $MyInvocation.MyCommand.Path
. (Join-Path $UpdaterDir 'UpdateCommon.ps1')

if ($Branch -and $Branch -cnotin @('main','mdc-do')) { Write-Host '统一发布只使用 main（mdc-do 仅为旧入口兼容）。' -ForegroundColor Red; exit 2 }
$subBranch = 'main'

Write-Host ('=' * 78) -ForegroundColor Cyan
Write-Host 'MDT 分服（MDC DO）快速同步：插件 scripts + 服务器资源 assets' -ForegroundColor Cyan
Write-Host ('  分支：{0}（分服使用独立 sub 角色）{1}' -f $subBranch, $(if ($DryRun) { '    [DryRun 预览]' } else { '' }))
Write-Host '  不部署 email-service / 邮箱绑定；scripts 严格镜像（保护 data/external-cp/cache），assets 只新增/更新' -ForegroundColor DarkGray
Write-Host ('=' * 78) -ForegroundColor Cyan

$cli = @{
    DryRun      = [bool]$DryRun
    Force       = [bool]$Force
    Proxy       = $Proxy
    ProxyPort   = $ProxyPort
    Config      = $Config
    NoBackup    = [bool]$NoBackup
    Rollback    = [bool]$Rollback
    RollbackTo  = $RollbackTo
    KeepBackups = $KeepBackups
    Branch      = $subBranch
    ExpectedRole = 'sub'
    Repo        = $Repo
    Commit      = $Commit
    SourceRepo  = $SourceRepo
    SourceZip   = $SourceZip
    KeepTemp    = [bool]$KeepTemp
    NoHotReload = [bool]$NoHotReload
    HotReload   = $HotReload
}

$isRollback = ([bool]$Rollback -or -not [string]::IsNullOrWhiteSpace($RollbackTo))
$runAssets = (-not [bool]$NoAssets -and -not $isRollback)
$exitCodes = New-Object System.Collections.Generic.List[int]

$pluginKind = if ($ClearCache) { 'plugins-clear-cache' } else { 'plugins' }
$scriptExit = [int](Invoke-MdtUpdater -Kind $pluginKind -UpdaterDir $UpdaterDir -Cli $cli)
$exitCodes.Add($scriptExit)

if ($runAssets) {
    if ($scriptExit -ne 0 -and $scriptExit -ne 3) {
        Write-Host ''
        Write-Host ('插件阶段未成功（退出码 {0}），跳过服务器资源 assets 同步。' -f $scriptExit) -ForegroundColor Yellow
    } else {
        Write-Host ''
        Write-Host '---------- 阶段 2/2：服务器资源 assets（只新增/更新，同步贴图/音效）----------' -ForegroundColor Cyan
        $assetsExit = [int](Invoke-MdtUpdater -Kind 'assets' -UpdaterDir $UpdaterDir -Cli $cli)
        $exitCodes.Add($assetsExit)
        Write-Host ''
        Write-Host ('阶段 2/2 结果：服务器资源 assets 退出码 {0}' -f $assetsExit) -ForegroundColor $(if ($assetsExit -eq 0) { 'Green' } else { 'Yellow' })
    }
}

$exitCode = 0
foreach ($code in $exitCodes) { if ($code -eq 1) { $exitCode = 1; break } }
if ($exitCode -eq 0) { foreach ($code in $exitCodes) { if ($code -eq 2) { $exitCode = 2; break } } }
if ($exitCode -eq 0) { foreach ($code in $exitCodes) { if ($code -eq 3) { $exitCode = 3; break } } }

Write-Host ''
Write-Host ('分服快速同步结束：退出码 {0}。' -f $exitCode) -ForegroundColor $(if ($exitCode -eq 0) { 'Green' } else { 'Yellow' })
exit $exitCode

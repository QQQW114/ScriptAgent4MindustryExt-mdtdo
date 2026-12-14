<#
.SYNOPSIS
    MDT 更新器：同步服务器静态资源 assets（仓库 assets/** → config.json 的 serverAssetsPath 或 <serverScriptsPath>\..\assets）。

.DESCRIPTION
    用于同步服务器级贴图、音效等静态资源（例如 config\assets\sounds\omg.ogg）：
      * 默认只新增/更新，不删除目标目录中仓库没有的本地资源（如需严格镜像可设 serverAssetsPruneDeleted=true）；
      * 无需停服，不触发 ScriptAgent 热重载；若新增或替换了小音效，换图或执行 /sfx reload 后客户端即可加载；
      * 独立备份到 <backupPath>\assets\，支持 -Rollback / -RollbackTo 回滚。

    退出码：0 = 成功/已是最新/预览完成；1 = 失败（目标未被破坏）；2 = 拒绝执行（配置缺失等）。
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
    [switch]$KeepTemp
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$UpdaterDir = Split-Path -Parent $MyInvocation.MyCommand.Path
. (Join-Path $UpdaterDir 'UpdateCommon.ps1')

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
    Branch      = $Branch
    Repo        = $Repo
    Commit      = $Commit
    SourceRepo  = $SourceRepo
    SourceZip   = $SourceZip
    KeepTemp    = [bool]$KeepTemp
    NoHotReload = $true
    HotReload   = ''
}

$exitCode = Invoke-MdtUpdater -Kind 'assets' -UpdaterDir $UpdaterDir -Cli $cli
exit $exitCode

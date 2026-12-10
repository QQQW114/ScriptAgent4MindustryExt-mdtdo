$script:PortalLeaderboardCategories = @("points_current", "playtime", "achievements", "forum_posts", "received_likes")
$script:PortalLeaderboardMaxRows = 50
$script:PortalLeaderboardCache = @{}
$script:PortalLeaderboardPending = @{}
$script:PortalLeaderboardConnectionString = ""
$script:PortalLeaderboardSql = @'
SELECT json_build_object('rows', coalesce(json_agg(
    json_build_object('rank', ranked.rank, 'displayName', ranked.display_name, 'value', ranked.value)
    ORDER BY ranked.rank), '[]'::json))::text
FROM (
    SELECT rank, display_name, value
    FROM public.v_public_leaderboards
    WHERE category = @category
    ORDER BY rank
    LIMIT @limit
) AS ranked
'@

function Initialize-PortalLeaderboards {
    param([System.Collections.IDictionary]$Config)
    $pg = $Config.pg
    if (-not (Get-PortalBool $pg.enabled $false) -or [string]::IsNullOrWhiteSpace($pg.database)) { return }

    try {
        if ($PSVersionTable.PSEdition -eq "Desktop") {
            $driverFolder = Join-Path $Config.webRoot "libs\net462"
            # CLR 4.7.2 enforces the assembly versions referenced by the provider and its dependencies.
            Add-Type -TypeDefinition @'
using System;
using System.IO;
using System.Reflection;

public static class PortalNpgsqlBinding {
    public static void Register(string directory) {
        AppDomain.CurrentDomain.AssemblyResolve += (sender, args) => {
            var name = new AssemblyName(args.Name).Name;
            switch (name) {
                case "Microsoft.Bcl.AsyncInterfaces":
                case "System.Buffers":
                case "System.Memory":
                case "System.Numerics.Vectors":
                case "System.Runtime.CompilerServices.Unsafe":
                case "System.Text.Encodings.Web":
                case "System.Text.Json":
                case "System.Threading.Tasks.Extensions":
                    return Assembly.LoadFrom(Path.Combine(directory, name + ".dll"));
                default:
                    return null;
            }
        };
    }
}
'@
            [PortalNpgsqlBinding]::Register($driverFolder)
        } else {
            $driverFolder = Join-Path $Config.webRoot "libs\netcoreapp3.0"
        }
        $driver = Join-Path $driverFolder "Npgsql.dll"
        [void][Reflection.Assembly]::LoadFrom($driver)
        $builder = [Npgsql.NpgsqlConnectionStringBuilder]::new()
        $builder.Host = Get-PortalString $pg.host "127.0.0.1"
        $builder.Port = Get-PortalInt $pg.port 5432 1 65535
        $builder.Database = $pg.database
        $builder["Username"] = Get-PortalString $pg.username "web_readonly"
        $builder["Password"] = [string]$pg.password
        $builder.Timeout = 3
        $builder.ApplicationName = "MDT-DO-Portal"
        $script:PortalLeaderboardConnectionString = $builder.ConnectionString
    } catch {
        Write-PortalLog -Config $Config -Level "WARN" -Message ("无法初始化 PostgreSQL 公开排行榜驱动（{0}）。" -f $_.Exception.GetBaseException().GetType().Name)
    }
}

function Send-PortalLeaderboard {
    param($Context, [string]$Category, [int]$Limit, [object[]]$Rows)
    Send-PortalJson -Context $Context -StatusCode 200 -Object ([ordered]@{
        available = ($null -ne $Rows)
        category = $Category
        rows = @($Rows | Select-Object -First $Limit)
    })
}

function Handle-PortalLeaderboardRequest {
    param($Context)
    $category = (Get-PortalQueryValue -Context $Context -Name "category" -Default "points_current").ToLowerInvariant()
    if ($script:PortalLeaderboardCategories -cnotcontains $category) {
        Send-PortalApiError -Context $Context -StatusCode 400 -Code "INVALID_CATEGORY" -Message "未知排行榜类别"
        return
    }
    $limit = Get-PortalQueryInt -Context $Context -Name "limit" -Default 10 -Min 1 -Max $script:PortalLeaderboardMaxRows
    if (-not $script:PortalLeaderboardConnectionString) {
        Send-PortalLeaderboard -Context $Context -Category $category -Limit $limit
        return
    }

    $cached = $script:PortalLeaderboardCache[$category]
    if ($null -ne $cached -and $cached.expires -gt (Get-PortalNowMillis)) {
        Send-PortalLeaderboard -Context $Context -Category $category -Limit $limit -Rows $cached.rows
        return
    }

    $pending = $script:PortalLeaderboardPending[$category]
    if ($null -eq $pending) {
        $connection = $null
        try {
            $connection = [Npgsql.NpgsqlConnection]::new($script:PortalLeaderboardConnectionString)
            $pending = @{
                connection = $connection
                command = $null
                task = $connection.OpenAsync()
                requests = [System.Collections.Generic.List[object]]::new()
            }
        } catch {
            if ($null -ne $connection) { $connection.Dispose() }
            $script:PortalLeaderboardCache[$category] = @{ expires = (Get-PortalNowMillis) + 30000; rows = $null }
            Send-PortalLeaderboard -Context $Context -Category $category -Limit $limit
            return
        }
        $script:PortalLeaderboardPending[$category] = $pending
    }
    if ($pending.requests.Count -ge 16) {
        Send-PortalLeaderboard -Context $Context -Category $category -Limit $limit -Rows $cached.rows
        return
    }
    $pending.requests.Add(@{ context = $Context; limit = $limit })
    $script:PortalResponseDeferred = $true
}

function Invoke-PortalLeaderboardPump {
    foreach ($category in @($script:PortalLeaderboardPending.Keys)) {
        $pending = $script:PortalLeaderboardPending[$category]
        if (-not $pending.task.IsCompleted) { continue }

        $rows = $null
        try {
            $value = $pending.task.GetAwaiter().GetResult()
            if ($null -eq $pending.command) {
                $command = $pending.connection.CreateCommand()
                $pending.command = $command
                $command.CommandText = $script:PortalLeaderboardSql
                $command.CommandTimeout = 3
                $command.Parameters.Add("category", [Enum]::Parse([NpgsqlTypes.NpgsqlDbType], "Text")).Value = $category
                $command.Parameters.Add("limit", [Enum]::Parse([NpgsqlTypes.NpgsqlDbType], "Integer")).Value = $script:PortalLeaderboardMaxRows
                $pending.task = $command.ExecuteScalarAsync()
                continue
            }
            $rows = (ConvertFrom-Json -InputObject ([string]$value)).rows
        } catch {
            # 榜单不可用时短期复用失败结果，其他门户请求继续处理。
        }

        if ($null -ne $pending.command) { $pending.command.Dispose() }
        $pending.connection.Dispose()
        $script:PortalLeaderboardPending.Remove($category)
        $script:PortalLeaderboardCache[$category] = @{ expires = (Get-PortalNowMillis) + 30000; rows = $rows }
        foreach ($request in $pending.requests) {
            Send-PortalLeaderboard -Context $request.context -Category $category -Limit $request.limit -Rows $rows
        }
    }
}

function Close-PortalLeaderboards {
    foreach ($pending in $script:PortalLeaderboardPending.Values) {
        foreach ($request in $pending.requests) {
            try { $request.context.Response.Abort() } catch { }
        }
        if ($null -ne $pending.command) { $pending.command.Dispose() }
        $pending.connection.Dispose()
    }
    $script:PortalLeaderboardPending.Clear()
}

[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string]$H2File,
    [Parameter(Mandatory)] [string]$KvFile,
    [Parameter(Mandatory)] [string]$JdbcUrl,
    [Parameter(Mandatory)] [string]$Username,
    [string]$AsOf,
    [switch]$VerifyOnly,
    [string]$LibDir = (Join-Path $PSScriptRoot '../../mdtserver/libs')
)

$ErrorActionPreference = 'Stop'

$mdtJdbcUrl = [Uri]::UnescapeDataString($JdbcUrl)
if (-not $JdbcUrl.StartsWith('jdbc:postgresql:', [StringComparison]::Ordinal) -or
    $mdtJdbcUrl -match '^jdbc:postgresql://[^/]*@|[?&](?:user|password|sslpassword)=') {
    throw '请提供不含账号或密码的 PostgreSQL JDBC URL。'
}

$mdtH2Jar = (Resolve-Path -LiteralPath (Join-Path $LibDir 'h2-2.0.206.jar')).Path
$mdtPgJar = (Resolve-Path -LiteralPath (Join-Path $LibDir 'postgresql-42.7.5.jar')).Path
$mdtMvStoreJar = (Resolve-Path -LiteralPath (Join-Path $LibDir 'h2-mvstore-2.3.232.jar')).Path
$mdtClassPath = @($mdtH2Jar, $mdtPgJar) -join [IO.Path]::PathSeparator
$mdtJava = (Get-Command java -CommandType Application).Source
$mdtJavaArgs = @(
    '--class-path', $mdtClassPath, (Join-Path $PSScriptRoot 'MdtPgMigration.java'),
    '--h2', (Resolve-Path -LiteralPath $H2File).Path,
    '--kv', (Resolve-Path -LiteralPath $KvFile).Path,
    '--mvstore', $mdtMvStoreJar,
    '--jdbc', $JdbcUrl,
    '--user', $Username
)
if ($AsOf) { $mdtJavaArgs += @('--as-of', $AsOf) }
if ($VerifyOnly) { $mdtJavaArgs += '--verify-only' }

$mdtPromptForPassword = [string]::IsNullOrEmpty($env:PGPASSWORD)
try {
    if ($mdtPromptForPassword) {
        $mdtSecurePassword = Read-Host -Prompt 'PostgreSQL 密码' -AsSecureString
        try {
            $env:PGPASSWORD = [Net.NetworkCredential]::new('', $mdtSecurePassword).Password
        } finally {
            $mdtSecurePassword.Dispose()
        }
    }
    & $mdtJava @mdtJavaArgs
    $mdtMigrationExitCode = $LASTEXITCODE
} finally {
    if ($mdtPromptForPassword) { Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue }
}
exit $mdtMigrationExitCode

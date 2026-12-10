param(
    [Parameter(Mandatory = $true)]
    [string]$MariaDbHome,
    [switch]$Distributed,
    [switch]$AcceptMinecraftEula,
    [switch]$ProxyFence,
    [switch]$ProxyDrain,
    [switch]$ProxyDecisions,
    [switch]$ProxyStall,
    [switch]$ProxyProcessStall,
    [switch]$ProxyLinkPartition,
    [switch]$ProxyDatabaseOutage,
    [switch]$SharedDatabaseOutage,
    [switch]$ProxyRestart,
    [switch]$ProxyActiveRestart,
    [switch]$ProxyPrefixRestart,
    [switch]$ProxyRestartTampered,
    [string[]]$Boundary,
    [string[]]$Direction,
    [int]$TransportDelayMs
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$bin = Join-Path (Resolve-Path -LiteralPath $MariaDbHome).Path 'bin'
$fixture = Join-Path $root ".local/mariadb-tests/$([guid]::NewGuid())"
$datadir = Join-Path $fixture 'data'
[void][IO.Directory]::CreateDirectory($fixture)
$listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
$listener.Start()
$port = $listener.LocalEndpoint.Port
$listener.Stop()
$rootPassword = [guid]::NewGuid().ToString('N')
$testPassword = [guid]::NewGuid().ToString('N')
& (Join-Path $bin 'mariadb-install-db.exe') "--datadir=$datadir" "--password=$rootPassword" "--port=$port"
if ($LASTEXITCODE -ne 0) { throw 'Fixture initialization failed.' }

$stdout = Join-Path $fixture 'stdout.log'
$stderr = Join-Path $fixture 'stderr.log'
$arguments = @('--no-defaults', ('"--datadir=' + $datadir + '"'), "--port=$port",
    '--bind-address=127.0.0.1', '--console', '--innodb-flush-log-at-trx-commit=1')
$process = Start-Process -FilePath (Join-Path $bin 'mariadbd.exe') -ArgumentList $arguments `
    -WorkingDirectory $fixture -RedirectStandardOutput $stdout -RedirectStandardError $stderr -WindowStyle Hidden -PassThru
Write-Output "MariaDB fixture logs: $fixture"
$fixtureEnv = @{
    MYSQL_PWD = $rootPassword
    FAILGUARD_TEST_MARIADB_URL = "jdbc:mariadb://127.0.0.1:${port}/failguard_fixture?sslMode=disable&connectTimeout=3000&socketTimeout=10000"
    FAILGUARD_TEST_MARIADB_USER = 'failguard_fixture'
    FAILGUARD_TEST_MARIADB_PASSWORD = $testPassword
}
$saved = @{}
foreach ($key in $fixtureEnv.Keys) {
    $saved[$key] = [Environment]::GetEnvironmentVariable($key)
    [Environment]::SetEnvironmentVariable($key, $fixtureEnv[$key], 'Process')
}
try {
    $clock = [Diagnostics.Stopwatch]::StartNew()
    while (!(Select-String -Quiet -LiteralPath @($stdout, $stderr) -Pattern 'ready for connections')) {
        if ($process.HasExited -or $clock.Elapsed.TotalSeconds -gt 30) {
            throw 'MariaDB fixture did not become ready.'
        }
        Start-Sleep -Milliseconds 250
    }
    $provision = "CREATE DATABASE failguard_fixture; CREATE USER 'failguard_fixture'@'127.0.0.1' IDENTIFIED BY '$testPassword'; GRANT CREATE, SELECT, INSERT, UPDATE ON failguard_fixture.* TO 'failguard_fixture'@'127.0.0.1';"
    $provision | & (Join-Path $bin 'mariadb.exe') --protocol=tcp --host=127.0.0.1 "--port=$port" --user=root --connect-timeout=5
    if ($LASTEXITCODE -ne 0) { throw 'Fixture user provisioning failed.' }
    [Environment]::SetEnvironmentVariable('MYSQL_PWD', $saved['MYSQL_PWD'], 'Process')
    if ($Distributed) {
        if (!$AcceptMinecraftEula) { throw 'Distributed Paper fixtures require explicit Minecraft EULA acceptance.' }
        $options = @('--transport-delay-ms', $TransportDelayMs)
        if ($ProxyFence) { $options += @('--proxy-fence', '--velocity-jar', (Join-Path $root '.local/velocity.jar')) }
        if ($ProxyDrain) { $options += '--proxy-drain' }
        if ($ProxyDecisions) { $options += '--proxy-decisions' }
        if ($ProxyStall) { $options += '--proxy-stall' }
        if ($ProxyProcessStall) { $options += '--proxy-process-stall' }
        if ($ProxyLinkPartition) { $options += '--proxy-link-partition' }
        if ($ProxyDatabaseOutage) { $options += '--proxy-database-outage' }
        if ($SharedDatabaseOutage) { $options += '--shared-database-outage' }
        if ($ProxyRestart) { $options += '--proxy-restart' }
        if ($ProxyActiveRestart) { $options += '--proxy-active-restart' }
        if ($ProxyPrefixRestart) { $options += '--proxy-prefix-restart' }
        if ($ProxyRestartTampered) { $options += '--proxy-restart-tampered' }
        foreach ($transfer in $Direction) { $options += @('--direction', $transfer) }
        foreach ($stage in $Boundary) { $options += @('--boundary', $stage) }
        & python (Join-Path $root 'tools/paper-integration.py') --accept-minecraft-eula --distributed --paper-jar (Join-Path $root '.local/paper.jar') @options
    } else {
        & (Join-Path $root 'gradlew.bat') -p $root --no-daemon :failguard-database:mariadbTest --warning-mode fail
    }
    if ($LASTEXITCODE -ne 0) { throw 'MariaDB integration tests failed.' }
} finally {
    foreach ($key in $saved.Keys) {
        [Environment]::SetEnvironmentVariable($key, $saved[$key], 'Process')
    }
    if (!$process.HasExited) { $process.Kill(); $process.WaitForExit() }
    $process.Dispose()
}

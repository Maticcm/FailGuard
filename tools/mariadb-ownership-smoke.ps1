param(
    [Parameter(Mandatory = $true)]
    [string]$MariaDbHome,
    [switch]$Distributed,
    [switch]$AcceptMinecraftEula,
    [switch]$ProxyFence,
    [switch]$ProxyDrain,
    [switch]$ProxySerialTransfers,
    [switch]$ProxyDecisions,
    [switch]$ProxyStall,
    [switch]$ProxyProcessStall,
    [switch]$ProxyLinkPartition,
    [switch]$ProxyDatabaseOutage,
    [switch]$SharedDatabaseOutage,
    [switch]$SharedDatabaseProcessCrash,
    [switch]$AmbiguousDatabaseProcessCrash,
    [switch]$RollbackDatabaseProcessCrash,
    [switch]$ProxyRestart,
    [switch]$ProxyRepeatRestart,
    [switch]$ProxyActiveRestart,
    [switch]$ProxyPrefixRestart,
    [switch]$ProxyPreownershipRestart,
    [switch]$ProxyPreclosureRestart,
    [switch]$ProxyUnreleasedRestart,
    [switch]$ProxyRestartTampered,
    [switch]$ProxyRestartPinTampered,
    [switch]$ProxyRestartChestTampered,
    [string[]]$Boundary,
    [string[]]$Direction,
    [int]$TransportDelayMs,
    [string]$FaultSchedule
)

$ErrorActionPreference = 'Stop'
$superviseCrash = $SharedDatabaseProcessCrash -or $AmbiguousDatabaseProcessCrash -or $RollbackDatabaseProcessCrash
if ($FaultSchedule -and (!$Distributed -or !$AcceptMinecraftEula)) {
    throw 'A fault schedule requires -Distributed and -AcceptMinecraftEula.'
}
$schedulePath = if ($FaultSchedule) { (Resolve-Path -LiteralPath $FaultSchedule).Path }
if ($superviseCrash -and (!$Distributed -or !$ProxyFence)) {
    throw 'The database crash control requires -Distributed and -ProxyFence.'
}
$root = Split-Path -Parent $PSScriptRoot
$bin = Join-Path (Resolve-Path -LiteralPath $MariaDbHome).Path 'bin'
$fixture = Join-Path $root ".local/mariadb-tests/$([guid]::NewGuid())"
$datadir = Join-Path $fixture 'data'
. (Join-Path $PSScriptRoot 'fixture-result.ps1')
$record = Start-RecordedFixture $fixture
$nativeStatus = $null
$status = $null
Write-Output "MariaDB fixture logs: $fixture"
try {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    $listener.Start()
    $port = $listener.LocalEndpoint.Port
    $listener.Stop()
    $rootPassword = [guid]::NewGuid().ToString('N')
    $testPassword = [guid]::NewGuid().ToString('N')
    & (Join-Path $bin 'mariadb-install-db.exe') "--datadir=$datadir" "--password=$rootPassword" "--port=$port"
    $nativeStatus = $LASTEXITCODE
    if ($LASTEXITCODE -ne 0) { throw 'Fixture initialization failed.' }

    $arguments = @('--no-defaults', ('"--datadir=' + $datadir + '"'), "--port=$port",
        '--bind-address=127.0.0.1', '--console', '--innodb-flush-log-at-trx-commit=1')

    function Start-FixtureDatabase([string]$logName) {
        Start-Process -FilePath (Join-Path $bin 'mariadbd.exe') -ArgumentList $arguments `
            -WorkingDirectory $fixture -RedirectStandardOutput (Join-Path $fixture "$logName.out.log") `
            -RedirectStandardError (Join-Path $fixture "$logName.err.log") -WindowStyle Hidden -PassThru
    }

    function Wait-FixtureDatabase([Diagnostics.Process]$server, [string]$logName) {
        $files = @((Join-Path $fixture "$logName.out.log"), (Join-Path $fixture "$logName.err.log"))
        $clock = [Diagnostics.Stopwatch]::StartNew()
        while (!(Select-String -Quiet -LiteralPath $files -Pattern 'ready for connections')) {
            if ($server.HasExited -or $clock.Elapsed.TotalSeconds -gt 20) {
                throw 'MariaDB fixture did not become ready.'
            }
            Start-Sleep -Milliseconds 100
        }
    }

    $process = Start-FixtureDatabase 'initial'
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
        Wait-FixtureDatabase $process 'initial'
        $provision = "CREATE DATABASE failguard_fixture; CREATE USER 'failguard_fixture'@'127.0.0.1' IDENTIFIED BY '$testPassword'; GRANT CREATE, SELECT, INSERT, UPDATE ON failguard_fixture.* TO 'failguard_fixture'@'127.0.0.1';"
        $provision | & (Join-Path $bin 'mariadb.exe') --protocol=tcp --host=127.0.0.1 "--port=$port" --user=root --connect-timeout=5
        $nativeStatus = $LASTEXITCODE
        if ($LASTEXITCODE -ne 0) { throw 'Fixture user provisioning failed.' }
        [Environment]::SetEnvironmentVariable('MYSQL_PWD', $saved['MYSQL_PWD'], 'Process')
        if ($Distributed) {
            if (!$AcceptMinecraftEula) { throw 'Distributed Paper fixtures require explicit Minecraft EULA acceptance.' }
            $options = @('--transport-delay-ms', $TransportDelayMs)
            if ($schedulePath) { $options += @('--fault-schedule', $schedulePath) }
            if ($ProxyFence) { $options += @('--proxy-fence', '--velocity-jar', (Join-Path $root '.local/velocity.jar')) }
            if ($ProxyDrain) { $options += '--proxy-drain' }
            if ($ProxySerialTransfers) { $options += '--proxy-serial-transfers' }
            if ($ProxyDecisions) { $options += '--proxy-decisions' }
            if ($ProxyStall) { $options += '--proxy-stall' }
            if ($ProxyProcessStall) { $options += '--proxy-process-stall' }
            if ($ProxyLinkPartition) { $options += '--proxy-link-partition' }
            if ($ProxyDatabaseOutage) { $options += '--proxy-database-outage' }
            if ($SharedDatabaseOutage -or $SharedDatabaseProcessCrash) { $options += '--shared-database-outage' }
            if ($AmbiguousDatabaseProcessCrash) { $options += '--ambiguous-database-crash' }
            if ($RollbackDatabaseProcessCrash) { $options += '--rollback-database-crash' }
            if ($ProxyRestart) { $options += '--proxy-restart' }
            if ($ProxyRepeatRestart) { $options += '--proxy-repeat-restart' }
            if ($ProxyActiveRestart) { $options += '--proxy-active-restart' }
            if ($ProxyPrefixRestart) { $options += '--proxy-prefix-restart' }
            if ($ProxyPreownershipRestart) { $options += '--proxy-preownership-restart' }
            if ($ProxyPreclosureRestart) { $options += '--proxy-preclosure-restart' }
            if ($ProxyUnreleasedRestart) { $options += '--proxy-unreleased-restart' }
            if ($ProxyRestartTampered) { $options += '--proxy-restart-tampered' }
            if ($ProxyRestartPinTampered) { $options += '--proxy-restart-pin-tampered' }
            if ($ProxyRestartChestTampered) { $options += '--proxy-restart-chest-tampered' }
            foreach ($transfer in $Direction) { $options += @('--direction', $transfer) }
            foreach ($stage in $Boundary) { $options += @('--boundary', $stage) }
            $runnerArgs = @((Join-Path $root 'tools/paper-integration.py'), '--accept-minecraft-eula', '--distributed',
                '--paper-jar', (Join-Path $root '.local/paper.jar')) + $options
            if ($superviseCrash) {
                $control = Join-Path $fixture 'control'
                [void][IO.Directory]::CreateDirectory($control)
                $runnerArgs += @('--database-crash-control', $control)
                $quoted = @($runnerArgs | ForEach-Object {
                    if ([string]$_ -match '["\r\n]') { throw 'Invalid fixture runner argument.' }
                    '"' + $_ + '"'
                })
                $runnerLog = Join-Path $fixture 'runner.log'
                $runnerError = Join-Path $fixture 'runner.err.log'
                $python = (Get-Command python -CommandType Application | Select-Object -First 1).Source
                $runner = Start-Process -FilePath $python `
                    -ArgumentList $quoted -WorkingDirectory $root -WindowStyle Hidden -PassThru `
                    -RedirectStandardOutput $runnerLog -RedirectStandardError $runnerError
                try {
                    # Retain the handle so Windows PowerShell can read the exit status after the runner exits.
                    [void]$runner.Handle
                    while (!$runner.WaitForExit(100)) {
                        foreach ($request in (Get-ChildItem -LiteralPath $control -Directory -Filter 'request-*')) {
                            $stopped = Join-Path $request.FullName 'stopped'
                            $ready = Join-Path $request.FullName 'ready'
                            if ((Test-Path -LiteralPath (Join-Path $request.FullName 'crash')) -and
                                !(Test-Path -LiteralPath $stopped)) {
                                if ($process.HasExited) { throw 'MariaDB exited before the fixture requested termination.' }
                                $process.Kill()
                                if (!$process.WaitForExit(5000)) { throw 'MariaDB fixture did not terminate.' }
                                Set-Content -LiteralPath $stopped -Value $process.Id
                            }
                            if ((Test-Path -LiteralPath (Join-Path $request.FullName 'restart')) -and
                                (Test-Path -LiteralPath $stopped) -and !(Test-Path -LiteralPath $ready)) {
                                $process.Dispose()
                                $process = Start-FixtureDatabase $request.Name
                                Wait-FixtureDatabase $process $request.Name
                                Set-Content -LiteralPath $ready -Value $process.Id
                            }
                        }
                    }
                    $runner.WaitForExit()
                    $nativeStatus = $runner.ExitCode
                    Get-Content -LiteralPath $runnerLog, $runnerError
                    if ($runner.ExitCode -ne 0) { throw 'Connected database process-crash fixture failed.' }
                } finally {
                    if (!$runner.HasExited) {
                        [void][IO.File]::Create((Join-Path $control 'failed')).Dispose()
                        if (!$runner.WaitForExit(5000)) { $runner.Kill(); $runner.WaitForExit() }
                    }
                    $runner.Dispose()
                }
            } else {
                & python @runnerArgs
                $nativeStatus = $LASTEXITCODE
            }
        } else {
            & (Join-Path $root 'gradlew.bat') -p $root --no-daemon :failguard-database:mariadbTest --warning-mode fail
            $nativeStatus = $LASTEXITCODE
        }
        if ($nativeStatus -ne 0) { throw 'MariaDB integration tests failed.' }
    } finally {
        foreach ($key in $saved.Keys) {
            [Environment]::SetEnvironmentVariable($key, $saved[$key], 'Process')
        }
        if (!$process.HasExited) { $process.Kill(); $process.WaitForExit() }
        $process.Dispose()
    }
    $status = 0
} catch {
    $status = if ($nativeStatus -and $nativeStatus -ne 0) { $nativeStatus } else { 1 }
    [Console]::Error.WriteLine($_.ToString())
} finally {
    if ($null -ne $status) { Write-RecordedFixture $record $status }
}
exit $status

param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Paper', 'Velocity')]
    [string]$Platform,

    [Parameter(Mandatory = $true)]
    [string]$ServerJar,

    [switch]$AcceptMinecraftEula,
    [switch]$TickProbe,
    [ValidateSet('source', 'destination', 'connected')]
    [string]$NativeMode,
    [string]$Snapshot,
    [switch]$Deposit,
    [switch]$NativeSideEffects,
    [switch]$NativeProgression,
    [string]$ConnectedClientModule
)

$ErrorActionPreference = 'Stop'
if ($Platform -eq 'Paper' -and !$AcceptMinecraftEula) {
    throw 'Paper fixtures require explicit acceptance of https://www.minecraft.net/en-us/eula.'
}
if (($TickProbe -or $NativeMode) -and $Platform -ne 'Paper') {
    throw 'The tick probe requires Paper.'
}
if ($NativeMode -and (($NativeMode -ne 'connected' -and !$Snapshot) -or $TickProbe)) {
    throw 'The native probe needs its own fixture run and a snapshot path.'
}
if ($NativeSideEffects -and ($NativeMode -ne 'source' -or $Deposit)) {
    throw 'The side-effect probe requires the native withdrawal source fixture.'
}
if ($NativeMode -eq 'connected' -and !$ConnectedClientModule) {
    throw 'The connected probe requires a pinned protocol client module directory.'
}
if ($NativeProgression -and ($NativeMode -notin @('source', 'destination') -or $NativeSideEffects)) {
    throw 'The progression fixture requires a native source or destination without the negative control.'
}
$root = Split-Path -Parent $PSScriptRoot
$server = (Resolve-Path -LiteralPath $ServerJar).Path
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java' } else { (Get-Command java).Source }
$work = Join-Path $root ".local/smoke/$([guid]::NewGuid())"
. (Join-Path $PSScriptRoot 'fixture-result.ps1')
$record = Start-RecordedFixture $work
$status = $null
try {
    $plugins = Join-Path $work 'plugins'
    [void][IO.Directory]::CreateDirectory($plugins)
    $pluginName = "FailGuard-$Platform-0.1.0-SNAPSHOT.jar"
    Copy-Item -LiteralPath (Join-Path $root "failguard-$($Platform.ToLowerInvariant())/build/libs/$pluginName") -Destination $plugins
    if ($Platform -eq 'Paper') {
        Set-Content -LiteralPath (Join-Path $work 'eula.txt') -Value 'eula=true'
        Set-Content -LiteralPath (Join-Path $work 'server.properties') -Value @(
            'server-ip=127.0.0.1', 'server-port=0', 'view-distance=3', 'simulation-distance=3',
            'level-type=minecraft:flat', 'level-seed=9150', 'enable-query=false'
        )
        if ($NativeMode -eq 'connected') {
            $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
            $listener.Start()
            $port = $listener.LocalEndpoint.Port
            $listener.Stop()
            $properties = Join-Path $work 'server.properties'
            (Get-Content -LiteralPath $properties) -replace '^server-port=0$', "server-port=$port" |
                Set-Content -LiteralPath $properties
            Add-Content -LiteralPath $properties -Value 'online-mode=false', 'enforce-secure-profile=false', 'white-list=true'
            Set-Content -LiteralPath (Join-Path $work 'whitelist.json') -Value '[{"uuid":"c71e422e-8688-3b05-a59b-6ca59170a5e9","name":"FailGuardProbe"}]'
        }
        if ($NativeMode) {
            Copy-Item -LiteralPath (Join-Path $root 'failguard-testing/build/libs/FailGuard-NativeTransferProbe-0.1.0-SNAPSHOT.jar') -Destination $plugins
            if ($Snapshot) {
                $Snapshot = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Snapshot)
            }
        }
        if ($TickProbe) {
            Copy-Item -LiteralPath (Join-Path $root 'failguard-testing/build/libs/failguard-testing-0.1.0-SNAPSHOT.jar') -Destination $plugins
        }
    } else {
        Set-Content -LiteralPath (Join-Path $work 'velocity.toml') -Value 'bind = "127.0.0.1:0"'
    }
    Copy-Item -LiteralPath $server -Destination (Join-Path $work 'server.jar')
    $stdout = Join-Path $work 'stdout.log'
    $stderr = Join-Path $work 'stderr.log'
    $arguments = @('-Xms256m', '-Xmx1g')
    if ($NativeMode) {
        $depositValue = $Deposit.IsPresent.ToString().ToLowerInvariant()
        $arguments += @("-Dfailguard.fixture.mode=$NativeMode", "-Dfailguard.fixture.deposit=$depositValue",
            "-Dfailguard.fixture.progression=$($NativeProgression.IsPresent.ToString().ToLowerInvariant())",
            "-Dfailguard.fixture.sideEffects=$($NativeSideEffects.IsPresent.ToString().ToLowerInvariant())",
            ('"-Dfailguard.fixture.snapshot=' + $Snapshot + '"'))
    }
    $arguments += @('-jar', 'server.jar')
    if ($Platform -eq 'Paper') { $arguments += '--nogui' }
    $process = Start-Process -FilePath $java -ArgumentList $arguments -WorkingDirectory $work `
        -RedirectStandardOutput $stdout -RedirectStandardError $stderr -WindowStyle Hidden -PassThru
    Write-Output "Smoke logs: $work"
    try {
        $clock = [Diagnostics.Stopwatch]::StartNew()
        while ($clock.Elapsed.TotalSeconds -lt 180) {
            $output = Get-Content -LiteralPath $stdout -Raw
            $ready = if ($Platform -eq 'Paper') { $output -match 'Done \([^)]+\)!' } else { $output -match 'Listening on .+127\.0\.0\.1' }
            $loaded = $output -match "FailGuard $Platform loaded\."
            if ($NativeMode -and $output -match 'FAILGUARD_NATIVE_PROBE_FAIL|Error occurred while enabling FailGuardNativeTransferProbe') {
                throw 'Native transfer probe failed. See fixture logs.'
            }
            if ($NativeMode -eq 'connected' -and $ready -and $loaded) {
                $direction = if ($Deposit) { 'deposit' } else { 'withdrawal' }
                & node.exe (Join-Path $PSScriptRoot 'connected-transfer-client.cjs') $ConnectedClientModule $port $direction
                if ($LASTEXITCODE -ne 0 -or !(Select-String -Quiet -LiteralPath $stdout -Pattern 'FAILGUARD_CONNECTED_PASS')) {
                    throw 'Connected transfer fixture failed.'
                }
                $status = 0
                return
            }
            $nativeMarker = if ($NativeSideEffects) { 'FAILGUARD_NATIVE_SIDE_EFFECT_PASS' } else {
                "FAILGUARD_NATIVE_$($NativeMode.ToUpperInvariant())_PASS"
            }
            $nativeReady = !$NativeMode -or $output -match $nativeMarker
            if ($ready -and $loaded -and $nativeReady -and (!$TickProbe -or $output -match 'FAILGUARD_TICK_PROBE_PASS')) {
                Write-Output "$Platform startup verified."
                if ($TickProbe) { Write-Output 'Tick probe passed.' }
                if ($NativeMode) {
                    Select-String -LiteralPath $stdout -Pattern 'FAILGUARD_NATIVE_' | ForEach-Object { Write-Output $_.Line }
                    if ($NativeSideEffects -and (Test-Path -LiteralPath $Snapshot)) {
                        throw 'The rejected operation unexpectedly wrote a snapshot.'
                    }
                }
                $status = 0
                return
            }
            if ($process.HasExited) { throw "$Platform exited with code $($process.ExitCode)." }
            Start-Sleep -Milliseconds 250
        }
        throw "$Platform startup verification timed out."
    } finally {
        if (!$process.HasExited) { $process.Kill(); $process.WaitForExit() }
        $process.Dispose()
    }
} catch {
    $status = 1
    throw
} finally {
    if ($null -ne $status) { Write-RecordedFixture $record $status }
}

param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Paper', 'Velocity')]
    [string]$Platform,

    [Parameter(Mandatory = $true)]
    [string]$ServerJar,

    [switch]$AcceptMinecraftEula,
    [switch]$TickProbe
)

$ErrorActionPreference = 'Stop'
if ($Platform -eq 'Paper' -and !$AcceptMinecraftEula) {
    throw 'Paper fixtures require explicit acceptance of https://www.minecraft.net/en-us/eula.'
}
if ($TickProbe -and $Platform -ne 'Paper') {
    throw 'The tick probe requires Paper.'
}
$root = Split-Path -Parent $PSScriptRoot
$server = (Resolve-Path -LiteralPath $ServerJar).Path
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java' } else { (Get-Command java).Source }
$work = Join-Path $root ".local/smoke/$([guid]::NewGuid())"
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
    if ($TickProbe) {
        Copy-Item -LiteralPath (Join-Path $root 'failguard-testing/build/libs/failguard-testing-0.1.0-SNAPSHOT.jar') -Destination $plugins
    }
} else {
    Set-Content -LiteralPath (Join-Path $work 'velocity.toml') -Value 'bind = "127.0.0.1:0"'
}
Copy-Item -LiteralPath $server -Destination (Join-Path $work 'server.jar')
$stdout = Join-Path $work 'stdout.log'
$stderr = Join-Path $work 'stderr.log'
$arguments = @('-Xms256m', '-Xmx1g', '-jar', 'server.jar')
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
        if ($ready -and $loaded -and (!$TickProbe -or $output -match 'FAILGUARD_TICK_PROBE_PASS')) {
            Write-Output "$Platform startup verified."
            if ($TickProbe) { Write-Output 'Tick probe passed.' }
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

param(
    [Parameter(Mandatory = $true)]
    [string]$ServerJar,
    [switch]$AcceptMinecraftEula
)

$ErrorActionPreference = 'Stop'
if (!$AcceptMinecraftEula) {
    throw 'The disposable Paper instances require explicit Minecraft EULA acceptance.'
}
$root = Split-Path -Parent $PSScriptRoot
$probe = Join-Path $PSScriptRoot 'server-smoke.ps1'
$run = Join-Path $root ".local/native-transfers/$([guid]::NewGuid())"
[void][IO.Directory]::CreateDirectory($run)
$fixture = @{ Platform = 'Paper'; ServerJar = $ServerJar; AcceptMinecraftEula = $true }
$withdrawal = Join-Path $run 'withdrawal.nbt'
$deposit = Join-Path $run 'deposit.nbt'
$rejected = Join-Path $run 'rejected.nbt'
& $probe @fixture -NativeMode source -Snapshot $withdrawal
& $probe @fixture -NativeMode destination -Snapshot $withdrawal
& $probe @fixture -NativeMode source -Snapshot $deposit -Deposit
& $probe @fixture -NativeMode destination -Snapshot $deposit -Deposit
& $probe @fixture -NativeMode source -Snapshot $rejected -NativeSideEffects

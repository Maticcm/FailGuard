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
$run = Join-Path $root ".local/connected-transfer/$([guid]::NewGuid())"
. (Join-Path $PSScriptRoot 'fixture-result.ps1')
$record = Start-RecordedFixture $run
$status = $null
try {
    [void][IO.Directory]::CreateDirectory($run)
    $manifests = Join-Path $PSScriptRoot 'connected-client'
    Copy-Item -LiteralPath (Join-Path $manifests 'package.json'), (Join-Path $manifests 'package-lock.json') -Destination $run
    & npm.cmd ci --prefix $run --ignore-scripts --no-audit --no-fund
    if ($LASTEXITCODE -ne 0) { throw 'Protocol client installation failed.' }

    $dataSha = '312f3cada17a7d9e2e1a1834fe26f17296163096'
    $dataArchive = Join-Path $run 'data.tgz'
    & curl.exe -fsSL --max-time 60 "https://codeload.github.com/suisarbre/minecraft-data/tar.gz/$dataSha" -o $dataArchive
    if ($LASTEXITCODE -ne 0) { throw 'Pinned protocol data download failed.' }
    if ((Get-FileHash -LiteralPath $dataArchive).Hash -ne 'EBC54C6A833C98F3F00DC5C1AC92D35A83844C69879A73B7FDAC3495FA5385D2') {
        throw 'Pinned protocol data checksum mismatch.'
    }
    & tar.exe -xf $dataArchive -C $run
    if ($LASTEXITCODE -ne 0) { throw 'Pinned protocol data extraction failed.' }

    $dataPackage = Join-Path $run 'node_modules/minecraft-data'
    $installedData = Join-Path $dataPackage 'minecraft-data'
    $baseline = Join-Path $dataPackage 'minecraft-data-baseline'
    Move-Item -LiteralPath $installedData -Destination $baseline
    New-Item -ItemType Junction -Path $installedData -Target (Join-Path $run "minecraft-data-$dataSha") | Out-Null
    & node.exe (Join-Path $dataPackage 'bin/generate_data.js')
    if ($LASTEXITCODE -ne 0) { throw 'Protocol data generation failed.' }

    $fixture = @{
        Platform = 'Paper'; ServerJar = $ServerJar; AcceptMinecraftEula = $true; NativeMode = 'connected'
        ConnectedClientModule = Join-Path $run 'node_modules/minecraft-protocol'
    }
    $smoke = Join-Path $PSScriptRoot 'server-smoke.ps1'
    & $smoke @fixture
    & $smoke @fixture -Deposit
    $status = 0
} catch {
    $status = 1
    throw
} finally {
    if ($null -ne $status) { Write-RecordedFixture $record $status }
}

function Get-FixturePort {
    if ($null -ne [Environment]::GetEnvironmentVariable('FAILGUARD_TEST_PORT_RANGE')) {
        $port = & python (Join-Path $PSScriptRoot 'fixture_ports.py')
        if ($LASTEXITCODE -ne 0) { throw 'Could not allocate a configured fixture port.' }
        return [int]$port
    }

    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    try {
        $listener.Start()
        return $listener.LocalEndpoint.Port
    } finally {
        $listener.Stop()
    }
}

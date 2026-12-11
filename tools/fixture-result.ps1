function Start-RecordedFixture([string]$Directory) {
    [void][IO.Directory]::CreateDirectory($Directory)
    $result = @{
        path = Join-Path $Directory 'result.json'
        started = [DateTimeOffset]::UtcNow.ToString('o')
    }
    Write-RecordedFixture $result $null
    return $result
}

function Write-RecordedFixture($Result, $Code) {
    $state = if ($null -eq $Code) { 'running' } else { 'finished' }
    $finished = if ($state -eq 'finished') { [DateTimeOffset]::UtcNow.ToString('o') } else { $null }
    $temporary = $Result.path + '.tmp'
    [IO.File]::WriteAllText($temporary, (@{
        schema = 1; state = $state; exitCode = $Code; startedAt = $Result.started; finishedAt = $finished
    } | ConvertTo-Json -Compress))
    if ([IO.File]::Exists($Result.path)) {
        [IO.File]::Replace($temporary, $Result.path, [NullString]::Value)
    } else {
        [IO.File]::Move($temporary, $Result.path)
    }
}

# Same exclusive marker contract as build_module.release_lock / file_transactions.
function Invoke-StoreCleanReleaseLock {
    param([string]$Root, [scriptblock]$Action)
    $lockDir = Join-Path $Root 'module\build'
    $path = Join-Path $lockDir '.release-transaction.lock'
    [IO.Directory]::CreateDirectory($lockDir) | Out-Null
    try {
        $marker = [IO.File]::Open($path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
    } catch [IO.IOException] {
        throw "Release transaction already active or interrupted; inspect $path"
    }
    $owner = "pid=$PID token=$([Guid]::NewGuid().ToString('N'))`n"
    $status = 'failed'
    try {
        try {
            $bytes = [Text.Encoding]::UTF8.GetBytes($owner)
            $marker.Write($bytes, 0, $bytes.Length)
        } finally {
            $marker.Dispose()
        }
        & $Action
        $status = 'completed'
    } finally {
        try {
            if ([IO.File]::ReadAllText($path) -cne $owner) { throw 'Lock owner changed' }
            try {
                [IO.File]::Delete($path)
            } catch {
                [IO.File]::AppendAllText($path, "status=$status`n")
                throw
            }
        } catch {
            Write-Warning "Release transaction $status; lock cleanup needs attention: $path ($_)"
        }
    }
}

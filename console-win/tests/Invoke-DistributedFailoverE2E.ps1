# Requires Windows PowerShell 7.4+, JDK 17+, both packaged JARs and the Release test EXE.
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'E2E.Common.ps1')

function Stop-ActiveNode($Node, $Port, $Name) {
    if ($Node.HasExited) { throw "$Name exited before the planned outage." }
    Stop-E2EProcess $Node
    $socket = [Net.Sockets.TcpClient]::new()
    try {
        $connect = $socket.ConnectAsync([Net.IPAddress]::Loopback, $Port)
        try {
            if (-not $connect.Wait(3000) -or $socket.Connected) {
                throw "$Name TCP port $Port did not close after termination."
            }
        } catch {
            if ($_.Exception.GetBaseException() -isnot [Net.Sockets.SocketException] -or
                $_.Exception.GetBaseException().SocketErrorCode -ne [Net.Sockets.SocketError]::ConnectionRefused) { throw }
        }
    } finally { $socket.Dispose() }
    Write-Host "Force-stopped $Name PID $($Node.Id); TCP port $Port is closed."
}

function Wait-TestStage($Context, $Client, $Stage, [int] $TimeoutSeconds) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $ready = Join-Path $Context.Root "$Stage.ready"
    while ($timer.Elapsed.TotalSeconds -lt $TimeoutSeconds) {
        if ($Client.HasExited) { throw "C# client exited before $Stage (exit $($Client.ExitCode))." }
        if ([IO.File]::Exists($ready)) { return $ready }
        Start-Sleep -Milliseconds 100
    }
    throw "C# client did not reach $Stage."
}

function Complete-TestStage($Context, $Stage) {
    $staging = Join-Path $Context.Root "$Stage.tmp"
    [IO.File]::WriteAllText($staging, '')
    [IO.File]::Move($staging, (Join-Path $Context.Root "$Stage.done"))
}

$fixture = New-E2EContext (Get-E2EPrerequisites) 'file-manager-distributed-e2e-'
$drillFailed = $false
try {
    $primaryDir = (New-Item -ItemType Directory -Path (Join-Path $fixture.Root 'primary-agent')).FullName
    $replicaDir = (New-Item -ItemType Directory -Path (Join-Path $fixture.Root 'standby-agent')).FullName
    $controlDir = (New-Item -ItemType Directory -Path (Join-Path $fixture.Root 'control-agent')).FullName
    $mainDir = (New-Item -ItemType Directory -Path (Join-Path $fixture.Root 'server')).FullName
    $primaryRoot = (New-Item -ItemType Directory -Path (Join-Path $fixture.Root 'primary-data')).FullName
    $replicaRoot = (New-Item -ItemType Directory -Path (Join-Path $fixture.Root 'standby-data')).FullName
    $controlTokenFile = Join-Path $fixture.Root 'control.token'
    New-E2ECertificate $fixture $primaryDir 'primary'
    New-E2ECertificate $fixture $replicaDir 'standby'
    New-E2ECertificate $fixture $controlDir 'control'

    $dataArgs = @('--agent.data.enabled=true', '--agent.data.token-file=./data.token')
    $primaryArgs = $dataArgs + "--agent.data.root-dir=$primaryRoot"
    $replicaArgs = $dataArgs + "--agent.data.root-dir=$replicaRoot"
    $primaryDiscovery = Join-Path $primaryDir 'control.token'
    $replicaDiscovery = Join-Path $replicaDir 'control.token'
    $primary = Start-E2EAgent $fixture $primaryDir 'primary' $primaryDiscovery $primaryArgs
    $replica = Start-E2EAgent $fixture $replicaDir 'standby' $replicaDiscovery $replicaArgs

    $circuitOpenMs = 5000
    $main = Start-E2EServer $fixture $mainDir $controlTokenFile @('--storage.replication.worker-poll-interval-ms=500',
        '--storage.replication.circuit-failure-threshold=1', "--storage.replication.circuit-open-duration-ms=$circuitOpenMs")
    $control = Start-E2EAgent $fixture $controlDir 'control' $controlTokenFile
    $primaryEndpoint = Get-E2EEndpoint $primary $primaryDir 'data.token'
    $replicaEndpoint = Get-E2EEndpoint $replica $replicaDir 'data.token'
    $primaryEndpoint.root = $primaryRoot
    $replicaEndpoint.root = $replicaRoot
    $configPath = Join-Path $fixture.Root 'client.json'
    $config = @{
        businessUrl = "http://127.0.0.1:$($main.Port)"
        businessUsername = 'admin'; businessPassword = 'admin123'; mainPid = $main.Process.Id
        control = (Get-E2EEndpoint $control $controlDir 'agent.token')
        primary = $primaryEndpoint; replica = $replicaEndpoint
    }
    [IO.File]::WriteAllText($configPath, (ConvertTo-Json -InputObject $config -Depth 4))
    $client = Start-E2EProcess $fixture $fixture.Paths.Tests @('--remote-reliability-e2e', $configPath) $fixture.Root 'client'

    # The outer waits allow time for setup/verification in addition to the client's 120 s operation budgets.
    $stopMarker = Wait-TestStage $fixture $client 'primary-stop' 240
    $primaryId = [IO.File]::ReadAllText($stopMarker)
    $parsedPrimaryId = [Guid]::Empty
    if (-not [Guid]::TryParseExact($primaryId, 'D', [ref]$parsedPrimaryId)) { throw 'Invalid Primary datasource ID.' }
    $mainLog = Join-Path $fixture.Root 'main.log'
    $startOfOutage = (Read-E2ELog $mainLog).Length
    Stop-ActiveNode $primary.Process $primary.Port 'Primary Node'
    Complete-TestStage $fixture 'primary-stop'

    # Each download group issues six business requests with a 30 s per-request timeout.
    $null = Wait-TestStage $fixture $client 'primary-restart' 200
    $outageLog = (Read-E2ELog $mainLog).Substring($startOfOutage)
    $primaryLine = [regex]::Escape("PrimaryCircuitBreaker - 主数据源 $primaryId")
    if ($outageLog -notmatch "$primaryLine 已熔断，$circuitOpenMs ms 后允许探测") {
        throw 'Primary circuit breaker did not open during the outage.'
    }
    Write-Host "Primary datasource $primaryId circuit opened during the outage."

    # Replace only the stopped Primary's raw disk. Keep its TLS identity and both token files.
    Assert-E2ENoSQLite $primaryRoot
    Remove-E2EDirectory $primaryRoot (Join-Path $fixture.Root 'primary-data')
    $null = New-Item -ItemType Directory -Path $primaryRoot
    if (Get-ChildItem -LiteralPath $primaryRoot -Force) { throw 'Replacement Primary disk is not empty.' }
    $restarted = Start-E2EAgent $fixture $primaryDir 'primary-restarted' $primaryDiscovery $primaryArgs $primary.Port
    $newEndpoint = Get-E2EEndpoint $restarted $primaryDir 'data.token'
    if ($newEndpoint.url -cne $primaryEndpoint.url -or $newEndpoint.certSha256 -cne $primaryEndpoint.certSha256 -or
        $newEndpoint.token -cne $primaryEndpoint.token) { throw 'Restarted Primary identity changed.' }
    Complete-TestStage $fixture 'primary-restart'

    $null = Wait-TestStage $fixture $client 'replica-stop' 180
    Stop-ActiveNode $replica.Process $replica.Port 'Standby Node'
    # Let any still-open Primary circuit enter half-open before the Primary-only assertion.
    Start-Sleep -Milliseconds $circuitOpenMs
    Complete-TestStage $fixture 'replica-stop'
    if (-not $client.WaitForExit(200000)) { throw 'C# client timed out during the final Primary-only read.' }
    if ($client.ExitCode -ne 0) { throw "C# client failed (exit $($client.ExitCode))." }
    $circuitEvents = [regex]::Matches((Read-E2ELog $mainLog).Substring($startOfOutage),
        "$primaryLine (?:已熔断|已恢复读访问)")
    if ($circuitEvents.Count -lt 2 -or -not $circuitEvents[-1].Value.EndsWith('已恢复读访问')) {
        throw 'Primary circuit breaker did not end closed after recovery.'
    }
    Write-Host "Primary datasource $primaryId circuit closed again."
    $output = Read-E2ELog (Join-Path $fixture.Root 'client.log')
    if ($output -notmatch '(?m)^PASS 双远端 Agent ASYNC 复制、故障回退与 SHA-256 回迁\s*$') {
        throw 'C# client did not report completion of the SHA-256 recovery checks.'
    }
    Write-Host $output
    foreach ($process in $main.Process, $control.Process, $restarted.Process) {
        if ($process.HasExited) { throw "PID $($process.Id) exited before the end of the drill." }
    }
    foreach ($directory in $primaryDir, $replicaDir, $controlDir, $primaryRoot, $replicaRoot) {
        Assert-E2ENoSQLite $directory
    }
} catch {
    $drillFailed = $true
    Show-E2ELogs $fixture
    throw
} finally {
    Remove-E2EContext $fixture $drillFailed
}
Write-Host 'Distributed TLS failover and SHA-256 recovery passed.'

# Requires Windows PowerShell 7.4+, JDK 17+, both packaged JARs and the Release test EXE.
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'E2E.Common.ps1')

function Stop-E2EJavaGracefully($Context, $Process) {
    if ($Process.HasExited) { throw "Java PID $($Process.Id) exited before shutdown (exit $($Process.ExitCode))." }
    # Attach in a separate helper: never detach this runner or signal its console.
    # Only send Ctrl+C if the console contains exactly this Java child and the helper.
    $sendCtrlC = @'
$ErrorActionPreference = 'Stop'
Add-Type -TypeDefinition @"
using System.Runtime.InteropServices;
public static class FixtureConsole {
    [DllImport("kernel32.dll")] public static extern bool FreeConsole();
    [DllImport("kernel32.dll")] public static extern bool AttachConsole(uint pid);
    [DllImport("kernel32.dll")] public static extern uint GetConsoleProcessList(uint[] list, uint length);
    [DllImport("kernel32.dll")] public static extern bool SetConsoleCtrlHandler(System.IntPtr handler, bool add);
    [DllImport("kernel32.dll")] public static extern bool GenerateConsoleCtrlEvent(uint signal, uint group);
}
"@
$javaPid = __JAVA_PID__
try {
    $null = [FixtureConsole]::FreeConsole()
    if (-not [FixtureConsole]::AttachConsole($javaPid)) { throw 'Cannot attach to Java fixture console.' }
    $attached = [uint[]]::new(2)
    if ([FixtureConsole]::GetConsoleProcessList($attached, 2) -ne 2 -or
        $javaPid -notin $attached -or $PID -notin $attached) { throw 'Fixture console is not isolated.' }
    if (-not [FixtureConsole]::SetConsoleCtrlHandler([IntPtr]::Zero, $true) -or
        -not [FixtureConsole]::GenerateConsoleCtrlEvent(0, 0)) { throw 'Cannot signal Java fixture console.' }
} finally {
    $null = [FixtureConsole]::FreeConsole()
}
'@
    $command = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes(
        $sendCtrlC.Replace('__JAVA_PID__', [string]$Process.Id)))
    $helper = Start-E2EProcess $Context (Join-Path $PSHOME 'pwsh.exe') `
        @('-NoProfile', '-NonInteractive', '-EncodedCommand', $command) $Context.Root "stop-$($Process.Id)"
    if (-not $helper.WaitForExit(15000) -or $helper.ExitCode -ne 0 -or
        -not $Process.WaitForExit(20000) -or $Process.ExitCode -notin 0, 130) {
        throw "Java PID $($Process.Id) did not shut down gracefully."
    }
    Write-Host "Java PID $($Process.Id) stopped gracefully (Ctrl+C, exit $($Process.ExitCode))."
}

function Invoke-E2EDesktopTests($Context, $Endpoint, [string] $Mode, [int] $MainPid = 0) {
    $testEnvironment = @{
        AGENT_E2E_URL = $Endpoint.url
        AGENT_E2E_TOKEN = $Endpoint.token
        AGENT_E2E_CERT_SHA256 = $Endpoint.certSha256
        AGENT_E2E_ROOT = (New-Item -ItemType Directory -Path (Join-Path $Context.Root "storage-$Mode")).FullName
        AGENT_E2E_CONTROL_MODE = $Mode
        AGENT_E2E_MAIN_PID = if ($MainPid -gt 0) { [string]$MainPid } else { $null }
    }
    $process = Start-E2EProcess $Context $Context.Paths.Tests @() $Context.Root "client-$Mode" $testEnvironment
    if (-not $process.WaitForExit(180000)) { throw "C# test suite timed out ($Mode)." }
    if ($process.ExitCode -ne 0) { throw "C# test suite failed ($Mode, exit $($process.ExitCode))." }
    $output = Read-E2ELog (Join-Path $Context.Root "client-$Mode.log")
    if ($output -notmatch '(?m)^PASS 真实 Java Agent TLS 联调\s*$') { throw "C# Agent E2E did not run ($Mode)." }
    Write-Host "PASS: desktop Agent E2E ($Mode)."
}

$fixture = New-E2EContext (Get-E2EPrerequisites) 'file-manager-agent-e2e-'
$agent = $main = $null
$testFailed = $false
$controlTokenFile = Join-Path $fixture.Root 'control.token'
try {
    $agentDir = (New-Item -ItemType Directory -Path (Join-Path $fixture.Root 'agent')).FullName
    $mainDir = (New-Item -ItemType Directory -Path (Join-Path $fixture.Root 'server')).FullName
    New-E2ECertificate $fixture $agentDir 'agent'
    $agent = Start-E2EAgent $fixture $agentDir 'agent' $controlTokenFile
    $agentPid = $agent.Process.Id
    $endpoint = Get-E2EEndpoint $agent $agentDir 'agent.token'

    # Before starting Server, the client verifies the handshake pin, info/ping offline and management HTTP 503.
    Invoke-E2EDesktopTests $fixture $endpoint offline
    Assert-E2ENoSQLite $fixture.Root
    if (Test-Path -LiteralPath $controlTokenFile) { throw 'Server discovery unexpectedly exists before Server startup.' }
    Write-Host 'Standalone Agent: TLS pin, info/ping offline and management 503 verified; no SQLite files.'

    $main = Start-E2EServer $fixture $mainDir $controlTokenFile
    # Reuse the original Agent URL, token and pin; C# checks info/ping report this Server PID and exercises PUT zone.
    Invoke-E2EDesktopTests $fixture $endpoint online $main.Process.Id
    if ($agent.Process.HasExited -or $agent.Process.Id -ne $agentPid -or $main.Process.HasExited) {
        throw 'Original Agent or Server did not stay alive through the online tests.'
    }
    Assert-E2ENoSQLite $agentDir
    Write-Host "Original Agent PID $agentPid is online with Server PID $($main.Process.Id); online storage and PUT zone regressions passed."

    Stop-E2EJavaGracefully $fixture $main.Process
    if (Test-Path -LiteralPath $controlTokenFile) { throw 'Server left its control discovery file after shutdown.' }
    Stop-E2EJavaGracefully $fixture $agent.Process
} catch {
    $testFailed = $true
    Show-E2ELogs $fixture
    throw
} finally {
    # Includes keytool, both clients and Ctrl+C helpers; force-terminate survivors on errors.
    Remove-E2EContext $fixture $testFailed
}
Write-Host 'No SQLite lock conflicts in the Agent or Server logs (including shutdown).'

# Shared lifecycle for the Windows E2E scripts. Never copy deployment configuration.
function Get-E2EPrerequisites {
    if (-not $IsWindows -or $PSVersionTable.PSVersion -lt [version]'7.4') {
        throw 'Run this fixture on Windows with PowerShell 7.4 or newer.'
    }
    $repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
    $version = ([xml][IO.File]::ReadAllText((Join-Path $repo 'pom.xml'))).project.version
    if (-not $env:JAVA_HOME) { throw 'Set JAVA_HOME to a JDK 17+ installation.' }
    $jdkBin = Join-Path $env:JAVA_HOME 'bin'
    $jdkRelease = Join-Path $env:JAVA_HOME 'release'
    if (-not (Test-Path -LiteralPath $jdkRelease -PathType Leaf) -or
        [IO.File]::ReadAllText($jdkRelease) -notmatch '(?m)^JAVA_VERSION="(\d+)[."+\-]' -or [int]$Matches[1] -lt 17) {
        throw 'JAVA_HOME must point to a JDK 17+ installation.'
    }
    $paths = @{
        Java = Join-Path $jdkBin 'java.exe'
        Keytool = Join-Path $jdkBin 'keytool.exe'
        AgentJar = Join-Path $repo "agent/target/file-manager-agent-$version.jar"
        ServerJar = Join-Path $repo "server/target/file-manager-server-$version.jar"
        Tests = Join-Path $PSScriptRoot 'FileManagerStorageConsole.Tests/bin/Release/net48/FileManagerStorageConsole.Tests.exe'
    }
    foreach ($path in $paths.Values) {
        if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Missing prerequisite: $path" }
    }
    return $paths
}

function New-E2EContext($Paths, [string] $Prefix) {
    # No Java, Spring, Agent, HTTP proxy or console test configuration may leak in.
    $windowsEnvironment = 'SystemRoot', 'WINDIR', 'SystemDrive', 'ComSpec', 'OS',
        'PROCESSOR_ARCHITECTURE', 'NUMBER_OF_PROCESSORS'
    $environment = @{}
    foreach ($name in (Get-ChildItem Env:).Name) {
        if ($name -notin $windowsEnvironment) { $environment[$name] = $null }
    }
    $root = [IO.Directory]::CreateTempSubdirectory($Prefix).FullName
    $environment['TEMP'] = $root
    $environment['TMP'] = $root
    return @{
        Root = $root; Prefix = $Prefix; Paths = $Paths; Environment = $environment
        Children = [Collections.Generic.List[Diagnostics.Process]]::new()
    }
}

function Start-E2EProcess($Context, [string] $Executable, [string[]] $Arguments,
    [string] $Directory, [string] $Name, [hashtable] $ExtraEnvironment = @{}) {
    $environment = $Context.Environment.Clone()
    foreach ($key in $ExtraEnvironment.Keys) { $environment[$key] = $ExtraEnvironment[$key] }
    # Start-Process joins arguments itself; quote single arguments containing spaces (e.g. a temp path).
    $argsLine = ($Arguments | ForEach-Object { if ($_ -match '\s') { '"' + $_ + '"' } else { $_ } }) -join ' '
    $start = @{
        FilePath = $Executable; WorkingDirectory = $Directory; Environment = $environment
        WindowStyle = 'Hidden'; PassThru = $true
        RedirectStandardOutput = (Join-Path $Context.Root "$Name.log")
        RedirectStandardError = (Join-Path $Context.Root "$Name.err")
    }
    if ($argsLine) { $start.ArgumentList = $argsLine }
    $process = Start-Process @start
    $Context.Children.Add($process)
    return $process
}

function Read-E2ELog([string] $Path) {
    $stream = [IO.File]::Open($Path, 'Open', 'Read', 'ReadWrite')
    try {
        $reader = [IO.StreamReader]::new($stream)
        try { return $reader.ReadToEnd() } finally { $reader.Dispose() }
    } finally { $stream.Dispose() }
}

function Wait-E2ELog($Context, $Process, [string] $Name, [string[]] $Patterns, [int] $TimeoutSeconds = 120) {
    $log = Join-Path $Context.Root "$Name.log"
    $timer = [Diagnostics.Stopwatch]::StartNew()
    while ($timer.Elapsed.TotalSeconds -lt $TimeoutSeconds) {
        if ($Process.HasExited) { throw "$Name exited before readiness (exit $($Process.ExitCode))." }
        $text = Read-E2ELog $log
        $found = @($Patterns | ForEach-Object { [regex]::Match($text, $_) })
        if (-not ($found | Where-Object { -not $_.Success })) { return $found }
        Start-Sleep -Milliseconds 200
    }
    throw "$Name did not become ready."
}

function Stop-E2EProcess($Process) {
    if (-not $Process.HasExited) {
        try { $Process.Kill($true) }
        catch [InvalidOperationException] { if (-not $Process.HasExited) { throw } }
    }
    if (-not $Process.WaitForExit(10000)) { throw "PID $($Process.Id) did not exit." }
}

function New-E2ECertificate($Context, [string] $Directory, [string] $Name) {
    $keyArgs = @('-genkeypair', '-alias', 'fixture', '-keyalg', 'RSA', '-keysize', '2048', '-sigalg', 'SHA256withRSA',
        '-validity', '2', '-dname', 'CN=127.0.0.1', '-ext', 'SAN=IP:127.0.0.1', '-storetype', 'PKCS12',
        '-keystore', 'fixture.p12', '-storepass', 'fixture-only', '-noprompt')
    $process = Start-E2EProcess $Context $Context.Paths.Keytool $keyArgs $Directory "$Name-keytool"
    if (-not $process.WaitForExit(30000)) { throw "$Name keytool timed out." }
    if ($process.ExitCode -ne 0) { throw "$Name keytool failed (exit $($process.ExitCode))." }
}

function Start-E2EAgent($Context, [string] $Directory, [string] $Name, [string] $ControlTokenFile,
    [string[]] $DataArguments = @('--agent.data.enabled=false'), [int] $Port = 0) {
    $agentJar = Join-Path $Context.Root 'fixture-agent.jar'
    if (-not [IO.File]::Exists($agentJar)) { Copy-Item -LiteralPath $Context.Paths.AgentJar -Destination $agentJar }
    $agentArgs = @('-Dfile.encoding=UTF-8', '-Dsun.stdout.encoding=UTF-8', '-Dsun.stderr.encoding=UTF-8',
        '-jar', $agentJar, '--agent.bind=127.0.0.1', "--agent.port=$Port",
        '--agent.token-file=./agent.token', "--agent.control-token-file=$ControlTokenFile",
        '--agent.ssl.enabled=true', '--agent.ssl.key-store=file:./fixture.p12',
        '--agent.ssl.key-store-type=PKCS12', '--agent.ssl.key-store-password=fixture-only', '--agent.ssl.key-alias=fixture')
    $process = Start-E2EProcess $Context $Context.Paths.Java ($agentArgs + $DataArguments) $Directory $Name
    $listener, $pin = Wait-E2ELog $Context $process $Name @(
        '\[StorageAgent\] HTTPS[^\r\n]+?127\.0\.0\.1[^\r\n]+?(\d+)\s*\r?\n',
        '\[StorageAgent\] TLS[^\r\n]+?((?:[A-F0-9]{2}:){31}[A-F0-9]{2})')
    $actualPort = [int]$listener.Groups[1].Value
    if ($actualPort -notin 1..65535 -or ($Port -ne 0 -and $actualPort -ne $Port)) {
        throw "$Name did not bind the expected TLS port."
    }
    Write-Host "$Name PID $($process.Id) listening on TLS port $actualPort."
    return @{ Process = $process; Port = $actualPort; CertSha256 = $pin.Groups[1].Value }
}

function Start-E2EServer($Context, [string] $Directory, [string] $ControlTokenFile, [string[]] $Extra = @()) {
    $serverJar = Join-Path $Context.Root 'fixture-server.jar'
    Copy-Item -LiteralPath $Context.Paths.ServerJar -Destination $serverJar
    $jwtSecret = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
    $serverArgs = @('-Dfile.encoding=UTF-8', '-Dsun.stdout.encoding=UTF-8', '-Dsun.stderr.encoding=UTF-8',
        '-jar', $serverJar, '--spring.config.location=optional:classpath:/',
        '--spring.datasource.type=com.zaxxer.hikari.HikariDataSource', '--spring.datasource.url=jdbc:sqlite:./fixture.db',
        '--spring.datasource.hikari.jdbc-url=jdbc:sqlite:./fixture.db', '--spring.datasource.driver-class-name=org.sqlite.JDBC',
        '--spring.jpa.database-platform=com.lan4jn.file.config.StorageSqliteDialect', '--spring.jpa.hibernate.ddl-auto=update',
        '--storage.type=local', '--storage.local.root-dir=./local-storage', '--storage.local.encryption.enabled=false',
        '--storage.routing.enabled=true', '--app.datasource-mirror.enabled=false', '--app.storage-migration.enabled=false',
        '--server.address=127.0.0.1', '--server.port=0', '--server.ssl.enabled=false', '--app.security.http-port=-1',
        '--server.shutdown=graceful', '--storage.control.enabled=true', '--storage.control.host=127.0.0.1',
        '--storage.control.port=0', "--storage.control.token-file=$ControlTokenFile", "--jwt.secret=$jwtSecret", '--jwt.expiration=900000')
    $process = Start-E2EProcess $Context $Context.Paths.Java ($serverArgs + $Extra) $Directory 'main'
    $listener, $null = Wait-E2ELog $Context $process 'main' @(
        'Tomcat started on port (\d+) \(http\)', '本机控制面已监听 127\.0\.0\.1:\d+')
    if (-not [IO.File]::Exists((Join-Path $Directory 'fixture.db')) -or -not [IO.File]::Exists($ControlTokenFile)) {
        throw 'Server did not create the isolated SQLite database and control discovery file.'
    }
    return @{ Process = $process; Port = [int]$listener.Groups[1].Value }
}

function Get-E2EEndpoint($Agent, [string] $Directory, [string] $TokenFile) {
    $token = [IO.File]::ReadAllText((Join-Path $Directory $TokenFile)).Trim()
    if ($token -cnotmatch '^[0-9a-f]{64}$') { throw "$TokenFile did not contain a generated 256-bit token." }
    return @{ url = "https://127.0.0.1:$($Agent.Port)"; token = $token; certSha256 = $Agent.CertSha256 }
}

function Assert-E2ENoSQLite([string] $Directory) {
    $database = Get-ChildItem -LiteralPath $Directory -Recurse -Force -File | Where-Object {
        $_.Name -match '\.(db|sqlite|sqlite3)(-(wal|shm|journal)|(?:\.storage)?\.lock)?$'
    } | Select-Object -First 1
    if ($database) { throw "Unexpected SQLite file in Agent fixture: $($database.FullName)" }
}

function Show-E2ELogs($Context) {
    try {
        # Read only stdout/stderr files that the fixture itself created, not config, tokens, or SQLite.
        foreach ($log in Get-ChildItem -LiteralPath $Context.Root -File | Where-Object Extension -in '.log', '.err') {
            $lines = (Read-E2ELog $log.FullName) -split '\r?\n' | Select-Object -Last 120
            $safe = ($lines -join "`n") -replace '(?i)\b[0-9a-f]{64}\b', '[redacted-hex]'
            Write-Host "--- $($log.Name) ---`n$safe"
        }
    } catch { Write-Warning "Unable to collect fixture logs: $_" }
}

function Remove-E2EDirectory([string] $Path, [string] $ExpectedPath) {
    $directory = Get-Item -LiteralPath $Path -Force
    if (-not $directory.PSIsContainer -or $directory.FullName -cne $ExpectedPath -or
        ($directory.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw "Refusing to delete unexpected fixture directory: $($directory.FullName)"
    }
    for ($attempt = 1; $attempt -le 5; $attempt++) {
        try { Remove-Item -LiteralPath $directory.FullName -Recurse -Force; break }
        catch {
            if (-not (Test-Path -LiteralPath $directory.FullName)) { break }
            if ($attempt -eq 5) { throw }
            Start-Sleep -Milliseconds 200
        }
    }
    if (Test-Path -LiteralPath $ExpectedPath) { throw "Fixture directory still exists: $ExpectedPath" }
}

function Remove-E2EContext($Context, [bool] $TestFailed, [object[]] $CleanupFailures = @()) {
    for ($i = $Context.Children.Count - 1; $i -ge 0; $i--) {
        $process = $Context.Children[$i]
        try { Stop-E2EProcess $process }
        catch { $CleanupFailures += $_ }
        finally { $process.Dispose() }
    }
    try {
        foreach ($log in Get-ChildItem -LiteralPath $Context.Root -File | Where-Object Extension -in '.log', '.err') {
            if ((Read-E2ELog $log.FullName) -match 'SQLITE_(BUSY|LOCKED)|database (table )?is locked') {
                $CleanupFailures += "SQLite lock conflict in $($log.Name)."
            }
        }
    } catch { $CleanupFailures += $_ }
    try {
        if (-not (Split-Path -Leaf $Context.Root).StartsWith($Context.Prefix, [StringComparison]::Ordinal)) {
            throw "Unexpected fixture directory name: $($Context.Root)"
        }
        Remove-E2EDirectory $Context.Root $Context.Root
    } catch { $CleanupFailures += $_ }
    if ($CleanupFailures.Count -gt 0) {
        if (-not $TestFailed) { throw ($CleanupFailures -join "`n") }
        Write-Warning "Cleanup also failed: $($CleanupFailures -join '; ')"
    } else {
        Write-Host "All $($Context.Children.Count) fixture child processes exited; removed isolated fixture: $($Context.Root)"
    }
}

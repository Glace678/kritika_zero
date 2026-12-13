param([ValidateSet('Start','Stop','Status')][string]$Action = 'Start',[switch]$Eco,[switch]$Phase9,[switch]$Guard,[string]$NavFile)
$ErrorActionPreference = 'Stop'
$serRoot = Split-Path -Parent $PSScriptRoot
$stateFile = Join-Path $PSScriptRoot 'run\control.json'
$logRoot = Join-Path $PSScriptRoot 'logs'

function Send-Control([string]$Verb) {
    if (-not (Test-Path -LiteralPath $stateFile)) { return $null }
    $state = Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json
    $tcp = New-Object Net.Sockets.TcpClient
    try {
        $connect = $tcp.ConnectAsync('127.0.0.1', [int]$state.port)
        if (-not $connect.Wait(1500)) { return $null }
        $stream = $tcp.GetStream()
        $stream.ReadTimeout = 2000
        $bytes = [Text.Encoding]::ASCII.GetBytes($Verb + ' ' + $state.token + "`n")
        $stream.Write($bytes, 0, $bytes.Length)
        $reader = New-Object IO.StreamReader($stream)
        $reply = $reader.ReadLine()
        if ($reply -eq ('OK ' + $state.pid)) { return $state }
        return $null
    } catch { return $null } finally { $tcp.Dispose() }
}

$running = Send-Control 'PING'
if ($Action -eq 'Status') {
    if ($running) { Write-Output ('RUNNING PID=' + $running.pid); exit 0 }
    Write-Output 'STOPPED'; exit 1
}
if ($Action -eq 'Stop') {
    if (-not $running) { Write-Output 'Server is not running under this manager.'; exit 0 }
    $stopped = Send-Control 'STOP'
    if (-not $stopped) { throw 'Graceful stop request failed.' }
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        if (-not (Get-Process -Id $running.pid -ErrorAction SilentlyContinue)) {
            Write-Output 'Server stopped cleanly.'; exit 0
        }
        Start-Sleep -Milliseconds 300
    }
    throw 'Server is still stopping; inspect the log. No unrelated process was terminated.'
}
if ($running) { Write-Output ('Already running. PID=' + $running.pid); exit 0 }
$java = Join-Path $serRoot 'runtime\bin\java.exe'
$jar = Join-Path $PSScriptRoot 'build\server.jar'
if (-not (Test-Path -LiteralPath $jar)) { throw 'Build server-source first: python build.py' }
New-Item -ItemType Directory -Force -Path $logRoot | Out-Null
$memory = @('-Xms256m','-Xmx1024m')
if ($Eco) { $memory=@('-Xms96m','-Xmx256m','-XX:+UseSerialGC','-Djfzr.p9.eco=true') }
if ($Guard) { $memory += '-Djfzr.p9.guardian=true' }
if ($Phase9) { $memory += @('-Djfzr.p9.endgame=true','-Djfzr.p9.raid=true') }
if ($NavFile) {
    $nav = (Get-Item -LiteralPath $NavFile -ErrorAction Stop)
    if ($nav.PSIsContainer -or $nav.Length -gt 8388608) {throw 'Invalid navigation file'}
    $memory += @('-Djfzr.p9.physics=true',('"-Djfzr.p9.waterNav=' + $nav.FullName + '"'))
}
$arguments = $memory + @('-Dfile.encoding=UTF-8',
    '--enable-native-access=ALL-UNNAMED','-Djfzr.config=config.properties',
    '-Djfzr.log.dir=server-source/logs','-Djfzr.control.file=server-source/run/control.json',
    '-cp','"server-source/build/server.jar;app/lib/*"','org.jfzr.Bootstrap')
$process = Start-Process -FilePath $java -ArgumentList $arguments -WorkingDirectory $serRoot -WindowStyle Hidden -PassThru `
    -RedirectStandardOutput (Join-Path $logRoot 'console.log') -RedirectStandardError (Join-Path $logRoot 'console-error.log')
$deadline = (Get-Date).AddSeconds(120)
while ((Get-Date) -lt $deadline) {
    $process.Refresh()
    if ($process.HasExited) { throw ('Server exited. Read ' + (Join-Path $logRoot 'console-error.log')) }
    $ready = Send-Control 'PING'
    if ($ready) {
        $pMap = @{ worldstatus = 23333; gateway = 23332; game = 23331 }
        $cfgFile = Join-Path $serRoot 'config.properties'
        if (Test-Path -LiteralPath $cfgFile) {
            foreach ($line in Get-Content -LiteralPath $cfgFile -Encoding UTF8) {
                if ($line.Trim() -match '^port\.(worldstatus|gateway|game)\s*=\s*(\d+)$') { $pMap[$Matches[1]] = [int]$Matches[2] }
            }
        }
        Write-Output ('READY PID=' + $ready.pid + ' WS=' + $pMap.worldstatus + ' GW=' + $pMap.gateway + ' GAME=' + $pMap.game); exit 0
    }
    Start-Sleep -Milliseconds 500
}
throw 'Startup did not finish in 120 seconds. Inspect server-source/logs before retrying.'

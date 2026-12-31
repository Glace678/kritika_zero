param([ValidateSet('Start', 'Stop', 'Status')][string]$Action = 'Start', [switch]$Eco, [switch]$Phase9, `
    [switch]$Aoi, [switch]$CheckDamage, [switch]$Guard, [string]$NavFile, [string]$ObstacleFile,
[ValidateRange(0, 65535)][int]$AdminPort = 0, [string]$AdminBind = "127.0.0.1", [string]$AdminAllow = "", `
    [switch]$AdminWrite, [switch]$FairPlayEnforce, [switch]$FastStart)
$ErrorActionPreference = 'Stop'
$serRoot = Split-Path -Parent $PSScriptRoot
$stateFile = Join-Path $PSScriptRoot 'run\control.json'
$logRoot = Join-Path $PSScriptRoot 'logs'

function Set-ConfiguredPortsFromLines($Lines, [hashtable]$pMap) {
    foreach ($line in $Lines) {
        if ($line.Trim() -match '^port\.(worldstatus|gateway|game)\s*=\s*(\d+)$') {
            $pMap[$Matches[1]] = [int]$Matches[2]
        }
    }
}

function Read-ControlState([string]$Path) {
    $raw = [IO.File]::ReadAllText($Path, [Text.Encoding]::UTF8)
    if (Get-Command ConvertFrom-Json -ErrorAction SilentlyContinue) {
        return ($raw | ConvertFrom-Json)
    }
    # Windows 7 PowerShell 2.0 fallback (no ConvertFrom-Json cmdlet)
    $pm = [Regex]::Match($raw, '"port"\s*:\s*(\d+)')
    $tm = [Regex]::Match($raw, '"token"\s*:\s*"([^"]+)"')
    $im = [Regex]::Match($raw, '"pid"\s*:\s*(\d+)')
    if (-not ($pm.Success -and $tm.Success -and $im.Success)) {
        return $null
    }
    return (New-Object PSObject -Property @{
        port = [int]$pm.Groups[1].Value
        token = $tm.Groups[1].Value
        pid = [int]$im.Groups[1].Value
    })
}

function Get-ServerArchiveOptions([string]$JavaPath) {
    $runtime = Split-Path -Parent (Split-Path -Parent $JavaPath)
    $release = Join-Path $runtime 'release'
    if (-not (Test-Path -LiteralPath $release -PathType Leaf)) {
        return
    }
    $metadata = [IO.File]::ReadAllText($release)
    $version = [Regex]::Match($metadata, '(?m)^JAVA_VERSION="([0-9]+)\b')
    if (-not $version.Success -or [int]$version.Groups[1].Value -lt 21) {
        return
    }
    if ($metadata -notmatch '(?im)^JVM_VARIANT="hotspot"\s*$') {
        return
    }
    # Only this installation's rebuildable cache; HotSpot validates its class path on every open.
    return @('-Xshare:auto', '-XX:+AutoCreateSharedArchive',
        '-XX:SharedArchiveFile=server-source/build/server-startup.jsa')
}

function Test-SupportsZgc() {
    if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT) {
        return $true
    }
    try {
        $reg = Get-ItemProperty -LiteralPath 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion' -ErrorAction Stop
        $build = 0
        if ($null -ne $reg.CurrentBuildNumber -and [int]::TryParse([string]$reg.CurrentBuildNumber, [ref]$build)) {
            return ($build -ge 17134)
        }
    } catch [System.Management.Automation.ItemNotFoundException] {
        Write-Verbose 'CurrentBuildNumber is unavailable; using the Windows version.'
    } catch [System.UnauthorizedAccessException] {
        Write-Verbose 'Windows build registry access denied; using the Windows version.'
    }
    $v = [Environment]::OSVersion.Version
    return ($v.Major -gt 10 -or ($v.Major -eq 10 -and $v.Build -ge 17134))
}

function Send-Control([string]$Verb) {
    if (-not (Test-Path -LiteralPath $stateFile)) {
        return $null
    }
    $state = Read-ControlState $stateFile
    if ($null -eq $state) {
        return $null
    }
    $tcp = New-Object Net.Sockets.TcpClient
    try {
        $ar = $tcp.BeginConnect('127.0.0.1', [int]$state.port, $null, $null)
        if (-not $ar.AsyncWaitHandle.WaitOne(1500, $false)) {
            return $null
        }
        $tcp.EndConnect($ar)
        $stream = $tcp.GetStream()
        $stream.ReadTimeout = 2000
        $bytes = [Text.Encoding]::ASCII.GetBytes($Verb + ' ' + $state.token + "`n")
        $stream.Write($bytes, 0, $bytes.Length)
        $reader = New-Object IO.StreamReader($stream)
        $reply = $reader.ReadLine()
        if ($reply -eq ('OK ' + $state.pid)) {
            return $state
        }
        return $null
    } catch {
        return $null
    } finally {
        $tcp.Dispose()
    }
}

$running = Send-Control 'PING'
if ($Action -eq 'Status') {
    if ($running) {
        Write-Output ('RUNNING PID=' + $running.pid)
        exit 0
    }
    Write-Output 'STOPPED'
    exit 1
}
if ($Action -eq 'Stop') {
    if (-not $running) {
        Write-Output 'Server is not running under this manager.'
        exit 0
    }
    $stopped = Send-Control 'STOP'
    if (-not $stopped) {
        throw 'Graceful stop request failed.'
    }
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        if (-not (Get-Process -Id $running.pid -ErrorAction SilentlyContinue)) {
            Write-Output 'Server stopped cleanly.'
            exit 0
        }
        Start-Sleep -Milliseconds 300
    }
    throw 'Server is still stopping; inspect the log. No unrelated process was terminated.'
}
if ($running) {
    Write-Output ('Already running. PID=' + $running.pid)
    exit 0
}
$windowsHost = [Environment]::OSVersion.Platform -eq [PlatformID]::Win32NT
if ($windowsHost) {
    $java = Join-Path $serRoot 'runtime\bin\java.exe'
    if (-not (Test-Path -LiteralPath $java -PathType Leaf)) {
        if (-not $env:JAVA_HOME) {
            throw 'Install the bundled runtime or set JAVA_HOME to an installed JDK 21 or newer.'
        }
        $java = Join-Path $env:JAVA_HOME 'bin\java.exe'
        if (-not (Test-Path -LiteralPath $java -PathType Leaf)) {
            throw 'JAVA_HOME does not contain bin\java.exe.'
        }
    }
} else {
    $java = (Get-Command java -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
}
$classpath = '"server-source/build/server.jar' + [IO.Path]::PathSeparator + 'app/lib/*"'
$jar = Join-Path $PSScriptRoot 'build\server.jar'
if (-not (Test-Path -LiteralPath $jar)) {
    throw 'Build server-source first: python build.py'
}
New-Item -ItemType Directory -Force -Path $logRoot | Out-Null
if (Test-SupportsZgc) {
    $memory = @('-XX:+UseZGC', '-Xms48m', '-Xmx512m', '-XX:ZUncommitDelay=30', '-XX:ActiveProcessorCount=4', `
        '-Dio.netty.allocator.numHeapArenas=2', '-Dio.netty.allocator.numDirectArenas=2')
} else {
    # Windows 7 SP1 / Windows 8 / Windows 8.1 / Windows 10 < 1803: ZGC requires Win10 1803+, use low-pause G1GC safely.
    $memory = @('-XX:+UseG1GC', '-XX:MaxGCPauseMillis=10', '-Xms48m', '-Xmx384m', '-XX:ActiveProcessorCount=4', `
        '-XX:MinHeapFreeRatio=10', '-XX:MaxHeapFreeRatio=30', '-Dio.netty.allocator.numHeapArenas=2', `
            '-Dio.netty.allocator.numDirectArenas=2')
}
if ($Eco) {
    $memory = @('-Xms24m', '-Xmx160m', '-XX:+UseSerialGC', '-XX:TieredStopAtLevel=1', `
        '-XX:ActiveProcessorCount=2', '-XX:MinHeapFreeRatio=5', '-XX:MaxHeapFreeRatio=20', `
            '-XX:-ShrinkHeapInSteps', '-XX:PerfDataSamplingInterval=5000', '-XX:ReservedCodeCacheSize=48m', `
                '-Djfzr.p9.eco=true', '-Dio.netty.allocator.numHeapArenas=1', `
                    '-Dio.netty.allocator.numDirectArenas=1')
}
$generatedPassword = $null
if ($Aoi) {
    $memory += '-Djfzr.p9.aoi=true'
}
if ($CheckDamage) {
    $memory += '-Djfzr.p9.checkDamage=true'
}
if ($AdminPort) {
    if ($AdminPort -lt 1024) {
        throw 'AdminPort must be >= 1024'
    }
    if (-not $env:P9_ADMIN_PASSWORD -and -not $env:P9_OPERATOR_PASSWORD -and -not $env:P9_VIEWER_PASSWORD) {
        if ([Console]::IsOutputRedirected) {
            throw 'Set a one-time P9_ADMIN_PASSWORD before unattended startup.'
        }
        $bytes = New-Object byte[] 24
        $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
        try {
            $rng.GetBytes($bytes)
        } finally {
            $rng.Dispose()
        }
        $generatedPassword = [Convert]::ToBase64String($bytes)
        [Array]::Clear($bytes, 0, $bytes.Length)
    }
    $memory += @("-Djfzr.p9.adminPort=$AdminPort", "-Djfzr.p9.adminBind=$AdminBind")
    if ($AdminAllow) {
        $memory += "-Djfzr.p9.adminAllow=$AdminAllow"
    }
    if ($AdminWrite) {
        $memory += '-Djfzr.p9.adminWrite=true'
    }
}
if ($FairPlayEnforce) {
    $memory += '-Djfzr.p9.fairplayEnforce=true'
}
if ($Guard) {
    $memory += '-Djfzr.p9.guardian=true'
}
if ($Phase9) {
    $memory += @('-Djfzr.p9.endgame=true', '-Djfzr.p9.raid=true')
}
$enablePhysics = $false
if ($NavFile) {
    $nav = (Get-Item -LiteralPath $NavFile -ErrorAction Stop)
    if ($nav.PSIsContainer -or $nav.Length -gt 8388608) {
        throw 'Invalid navigation file'
    }
    $enablePhysics = $true
    $memory += ('"-Djfzr.p9.waterNav=' + $nav.FullName + '"')
}
$resolvedObstacleFile = $ObstacleFile
if (-not $resolvedObstacleFile) {
    $defaultObstacleFile = Join-Path $serRoot 'data\stage_obstacles.json'
    if (Test-Path -LiteralPath $defaultObstacleFile -PathType Leaf) {
        $resolvedObstacleFile = $defaultObstacleFile
    }
}
if ($resolvedObstacleFile) {
    $obs = (Get-Item -LiteralPath $resolvedObstacleFile -ErrorAction Stop)
    if ($obs.PSIsContainer -or $obs.Length -gt 16777216) {
        throw 'Invalid obstacle catalog file'
    }
    $enablePhysics = $true
    $memory += ('"-Djfzr.p9.obstacleCatalog=' + $obs.FullName + '"')
}
if ($enablePhysics) {
    $memory += '-Djfzr.p9.physics=true'
}
$archiveOptions = @()
if ($FastStart -or $env:JFZR_FAST_START -eq '1') {
    $archiveOptions = @(Get-ServerArchiveOptions $java)
}
$arguments = $memory + $archiveOptions + @('-Dfile.encoding=UTF-8',
'--enable-native-access=ALL-UNNAMED', '-Djfzr.config=config.properties',
'-Djfzr.log.dir=server-source/logs', '-Djfzr.control.file=server-source/run/control.json',
'-cp', $classpath, 'org.jfzr.Bootstrap')
$launch = @{
    FilePath = $java
    ArgumentList = $arguments
    WorkingDirectory = $serRoot
    PassThru = $true
    RedirectStandardOutput = (Join-Path $logRoot 'console.log')
    RedirectStandardError = (Join-Path $logRoot 'console-error.log')
}
if ($windowsHost) {
    $launch.WindowStyle = 'Hidden'
}
try {
    if ($generatedPassword) {
        $env:P9_ADMIN_PASSWORD = $generatedPassword
        $modeLabel = if ($AdminWrite) {
            'Read-Write GM'
        } else {
            'Read-only'
        }
        [Console]::WriteLine($modeLabel + ' / admin / password this boot: ' + $generatedPassword)
    }
    $process = Start-Process @launch
} finally {
    if ($generatedPassword) {
        Remove-Item Env:P9_ADMIN_PASSWORD -ErrorAction SilentlyContinue
        $generatedPassword = $null
    }
}
$deadline = (Get-Date).AddSeconds(120)
while ((Get-Date) -lt $deadline) {
    $process.Refresh()
    if ($process.HasExited) {
        throw ('Server exited. Read ' + (Join-Path $logRoot 'console-error.log'))
    }
    $ready = Send-Control 'PING'
    if ($ready) {
        $pMap = @{
            worldstatus = 23333
            gateway = 23332
            game = 23331
        }
        $cfgFile = Join-Path $serRoot 'config.properties'
        if (Test-Path -LiteralPath $cfgFile) {
            Set-ConfiguredPortsFromLines @(Get-Content -LiteralPath $cfgFile -Encoding UTF8) $pMap
        }
        Write-Output ('READY PID=' + $ready.pid + ' WS=' + $pMap.worldstatus + ' GW=' + $pMap.gateway + `
            ' GAME=' + $pMap.game)
        exit 0
    }
    Start-Sleep -Milliseconds 500
}
throw 'Startup did not finish in 120 seconds. Inspect server-source/logs before retrying.'

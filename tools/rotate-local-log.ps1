[CmdletBinding()]
param(
    [string] $ServerRoot = '',
    [string] $LogDir = '',
    [ValidateRange(1, 9223372036854775807)][long] $MaxBytes = 52428800,
    [ValidateRange(1, 1000)][int] $MaxArchives = 10,
    [ValidateRange(1048576, 10737418240)][long] $MaxTotalBytes = 209715200,
    [switch] $Compress
)
$ErrorActionPreference = 'Stop'

function Assert-NoParentTraversal([string] $RawPath, [string] $ParamName) {
    if ([string]::IsNullOrWhiteSpace($RawPath)) {
        return
    }
    foreach ($segment in ($RawPath -split '[\\/]')) {
        if ($segment -eq '..') {
            throw ("Parameter {0} must not contain '..': {1}" -f $ParamName, $RawPath)
        }
    }
}

function Test-IsReparsePoint([string] $Path) {
    if ([string]::IsNullOrWhiteSpace($Path)) {
        return $false
    }
    $item = Get-Item -LiteralPath $Path -Force -ErrorAction SilentlyContinue
    if ($null -eq $item) {
        return $false
    }
    return (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0)
}

function Assert-NotReparsePoint([string] $Path, [string] $Label) {
    if ([string]::IsNullOrWhiteSpace($Path)) {
        return
    }
    $fullPath = [IO.Path]::GetFullPath($Path)
    $root = [IO.Path]::GetPathRoot($fullPath)
    $current = $fullPath
    if ($current.Length -gt $root.Length) {
        $current = $current.TrimEnd('\', '/')
    }
    while (-not [string]::IsNullOrWhiteSpace($current)) {
        if (Test-IsReparsePoint $current) {
            throw ("Refusing symlink or reparse point for {0}: {1}" -f $Label, $current)
        }
        if ($current -eq $root) {
            break
        }
        $parent = [IO.Path]::GetDirectoryName($current)
        if ([string]::IsNullOrWhiteSpace($parent) -or $parent -eq $current) {
            break
        }
        $current = $parent
    }
}

function Resolve-LogDirectory([string] $RootArg, [string] $LogDirArg, [string] $ScriptDir) {
    Assert-NoParentTraversal $RootArg 'ServerRoot'
    Assert-NoParentTraversal $LogDirArg 'LogDir'
    if (-not [string]::IsNullOrWhiteSpace($LogDirArg)) {
        $resolved = $LogDirArg
        if (-not [IO.Path]::IsPathRooted($resolved)) {
            $base = if ([string]::IsNullOrWhiteSpace($RootArg)) { (Get-Location).Path } else { $RootArg }
            $resolved = Join-Path $base $resolved
        }
        $resolved = [IO.Path]::GetFullPath($resolved)
        Assert-NotReparsePoint $resolved 'LogDir'
        return $resolved
    }
    if (-not [string]::IsNullOrWhiteSpace($RootArg)) {
        $fullRoot = [IO.Path]::GetFullPath($RootArg)
        Assert-NotReparsePoint $fullRoot 'ServerRoot'
        $explicitLogs = Join-Path $fullRoot 'logs'
        Assert-NotReparsePoint $explicitLogs 'logs directory'
        return $explicitLogs
    }
    $repoRoot = Split-Path -Parent $ScriptDir
    $serverSource = Join-Path $repoRoot 'server-source'
    Assert-NotReparsePoint $serverSource 'server-source directory'
    $preferred = Join-Path $serverSource 'logs'
    Assert-NotReparsePoint $preferred 'server-source/logs directory'
    if ([IO.Directory]::Exists($preferred)) {
        return $preferred
    }
    $fallback = Join-Path $repoRoot 'logs'
    Assert-NotReparsePoint $fallback 'logs directory'
    return $fallback
}

function Compress-ArchiveFile([string] $SourcePath, [string] $GzipPath) {
    $inputStream = $null
    $outputStream = $null
    $gzipStream = $null
    try {
        $inputStream = [IO.File]::OpenRead($SourcePath)
        $outputStream = [IO.File]::Create($GzipPath)
        $gzipStream = New-Object IO.Compression.GZipStream(
            $outputStream, [IO.Compression.CompressionMode]::Compress
        )
        $inputStream.CopyTo($gzipStream)
    } finally {
        if ($null -ne $gzipStream) { $gzipStream.Dispose() }
        if ($null -ne $outputStream) { $outputStream.Dispose() }
        if ($null -ne $inputStream) { $inputStream.Dispose() }
    }
    [IO.File]::Delete($SourcePath)
}

function Remove-PartialArchive([string] $Path) {
    if ([string]::IsNullOrWhiteSpace($Path) -or -not [IO.File]::Exists($Path)) {
        return
    }
    try {
        [IO.File]::Delete($Path)
    } catch [IO.IOException], [UnauthorizedAccessException] {
        [Console]::Error.WriteLine(
            "Warning: failed to remove partial archive {0}: {1}",
            $Path, $_.Exception.Message
        )
    }
}

function Clear-SourceLogContent([string] $SourcePath) {
    $truncStream = $null
    try {
        $truncStream = [IO.File]::Open(
            $SourcePath, [IO.FileMode]::Open, [IO.FileAccess]::Write, [IO.FileShare]::ReadWrite
        )
        $truncStream.SetLength(0)
        return $true
    } catch [IO.IOException], [UnauthorizedAccessException] {
        [Console]::Error.WriteLine(
            "Error: copied {0} but could not truncate active handle: {1}",
            $SourcePath, $_.Exception.Message
        )
        return $false
    } finally {
        if ($null -ne $truncStream) { $truncStream.Dispose() }
    }
}

function Copy-LockedLog([string] $SourcePath, [string] $DestinationPath, [bool] $UseGzip) {
    $reader = $null
    $writer = $null
    $gzip = $null
    $copyError = $null
    try {
        $reader = [IO.File]::Open(
            $SourcePath, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::ReadWrite
        )
        $writer = [IO.File]::Create($DestinationPath)
        if ($UseGzip) {
            $gzip = New-Object IO.Compression.GZipStream(
                $writer, [IO.Compression.CompressionMode]::Compress
            )
            $reader.CopyTo($gzip)
        } else {
            $reader.CopyTo($writer)
        }
    } catch [IO.IOException], [UnauthorizedAccessException] {
        $copyError = $_
    } finally {
        if ($null -ne $gzip) { $gzip.Dispose() }
        if ($null -ne $writer) { $writer.Dispose() }
        if ($null -ne $reader) { $reader.Dispose() }
    }
    if ($null -ne $copyError) {
        Remove-PartialArchive $DestinationPath
        throw $copyError
    }
    $truncated = Clear-SourceLogContent $SourcePath
    if (-not $truncated) {
        [Console]::Error.WriteLine(
            "Error: archived {0} to {1}, but unable to truncate exclusively held log handle",
            $SourcePath, $DestinationPath
        )
        return $false
    }
    return $true
}

function Invoke-RotateSingleLog(
    [string] $LogsDir, [string] $ArchiveDir, [string] $FileName, [long] $Threshold, [bool] $UseGzip
) {
    $source = Join-Path $LogsDir $FileName
    if (-not [IO.File]::Exists($source)) {
        return $true
    }
    Assert-NotReparsePoint $source $FileName
    if (([IO.FileInfo]$source).Length -lt $Threshold) {
        return $true
    }
    Assert-NotReparsePoint $ArchiveDir 'archive directory'
    [IO.Directory]::CreateDirectory($ArchiveDir) | Out-Null
    $baseName = [IO.Path]::GetFileNameWithoutExtension($FileName)
    $time = [DateTime]::UtcNow.ToString(
        'yyyyMMdd-HHmmss-fffffff', [Globalization.CultureInfo]::InvariantCulture
    )
    $rawDest = Join-Path $ArchiveDir ("{0}-{1}-{2}.log" -f $baseName, $time, [Guid]::NewGuid().ToString('N'))
    $finalDest = if ($UseGzip) { $rawDest + '.gz' } else { $rawDest }
    try {
        [IO.File]::Move($source, $rawDest)
        if ($UseGzip) {
            Compress-ArchiveFile $rawDest $finalDest
        }
        [Console]::Out.WriteLine("Rotated to {0}", $finalDest)
        return $true
    } catch [IO.IOException] {
        if (Copy-LockedLog $source $finalDest $UseGzip) {
            [Console]::Out.WriteLine("Rotated (copytruncate) to {0}", $finalDest)
            return $true
        }
        return $false
    }
}

function Clear-ExcessArchives([string] $ArchiveDir, [int] $LimitCount, [long] $LimitBytes) {
    if (-not [IO.Directory]::Exists($ArchiveDir)) {
        return
    }
    Assert-NotReparsePoint $ArchiveDir 'archive directory'
    $dirInfo = New-Object IO.DirectoryInfo($ArchiveDir)
    $byTime = @{
        Expression = 'LastWriteTimeUtc'
        Descending = $true
    }
    $byName = @{
        Expression = 'Name'
        Descending = $true
    }
    $archivePattern = '^(server|console|console-error)-\d{8}-\d{6}-\d{7}-[0-9a-fA-F]{32}\.log(\.gz)?$'
    $items = @(
        $dirInfo.GetFiles() |
            Where-Object { $_.Name -match $archivePattern } |
            Sort-Object -Property @($byTime, $byName)
    )
    $keptCount = 0
    [long] $keptBytes = 0
    foreach ($item in $items) {
        $exceedsLimits = ($keptCount -ge $LimitCount) -or (($keptBytes + $item.Length) -gt $LimitBytes)
        if (($keptCount -gt 0) -and $exceedsLimits) {
            [IO.File]::Delete($item.FullName)
        } else {
            $keptCount += 1
            $keptBytes += $item.Length
        }
    }
}

function Invoke-RotationWork(
    [string] $LogsDir, [long] $Threshold, [int] $LimitCount, [long] $LimitBytes, [bool] $UseGzip
) {
    $archiveDir = Join-Path $LogsDir 'archive'
    $targets = @('server.log', 'console.log', 'console-error.log')
    $allSucceeded = $true
    foreach ($name in $targets) {
        if (-not (Invoke-RotateSingleLog $LogsDir $archiveDir $name $Threshold $UseGzip)) {
            $allSucceeded = $false
        }
    }
    Clear-ExcessArchives $archiveDir $LimitCount $LimitBytes
    if (-not $allSucceeded) {
        throw 'One or more locked logs could not be truncated after copy'
    }
}

$lockStream = $null
$lockPath = ''
try {
    $logs = Resolve-LogDirectory $ServerRoot $LogDir $PSScriptRoot
    if (-not [IO.Directory]::Exists($logs)) {
        exit 0
    }
    $lockPath = Join-Path $logs '.rotate.lock'
    Assert-NotReparsePoint $lockPath 'lock file'
    $lockStream = [IO.File]::Open(
        $lockPath, [IO.FileMode]::OpenOrCreate, [IO.FileAccess]::ReadWrite, [IO.FileShare]::None
    )
    Invoke-RotationWork $logs $MaxBytes $MaxArchives $MaxTotalBytes $Compress.IsPresent
    exit 0
} catch {
    [Console]::Error.WriteLine("Log rotation failed: {0}", $_.Exception.Message)
    exit 1
} finally {
    if ($null -ne $lockStream) {
        $lockStream.Dispose()
    }
}

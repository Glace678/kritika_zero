[CmdletBinding()]
param(
[string] $ServerRoot = '',
[ValidateRange(1, 9223372036854775807)][long] $MaxBytes = 52428800
)
$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($ServerRoot)) {
    $ServerRoot = Split-Path -Parent $PSScriptRoot
}
try {
    $logs = Join-Path $ServerRoot 'logs'
    $source = Join-Path $logs 'server.log'
    if (-not [IO.File]::Exists($source)) {
        exit 0
    }
    if (([IO.FileInfo]$source).Length -lt $MaxBytes) {
        exit 0
    }
    $archive = Join-Path $logs 'archive'
    [IO.Directory]::CreateDirectory($archive) | Out-Null
    $time = [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss-fffffff', [Globalization.CultureInfo]::InvariantCulture)
    $destination = Join-Path $archive ("server-{0}-{1}.log" -f $time, [Guid]::NewGuid().ToString('N'))
    [IO.File]::Move($source, $destination)
    Write-Output "Rotated to $destination"
    exit 0
} catch {
    [Console]::Error.WriteLine("Log rotation failed: {0}", $_.Exception.Message)
    exit 1
}

[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^[A-Za-z0-9][A-Za-z0-9._-]{2,63}$')]
    [string]$CustomerId,

    [ValidatePattern('^$|^[A-Za-z0-9][A-Za-z0-9._-]{2,63}$')]
    [string]$BuildId = '',

    [string]$PrivateKeyPath = ''
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$expectedRoot = 'CobbleRanked_v2'
if ((Split-Path -Leaf $repoRoot) -ne $expectedRoot) {
    throw "Unexpected repository root: $repoRoot"
}

$runningJava = @(Get-Process -Name java, javaw -ErrorAction SilentlyContinue)
if ($runningJava.Count -ne 0) {
    throw 'A Java process is already running. Close Minecraft, Gradle, and other Java applications before building.'
}

if ([string]::IsNullOrWhiteSpace($BuildId)) {
    $timestamp = [DateTimeOffset]::UtcNow.ToString('yyyyMMddHHmmss')
    $suffix = [Guid]::NewGuid().ToString('N').Substring(0, 8)
    $BuildId = "cr-$timestamp-$suffix"
}

if ([string]::IsNullOrWhiteSpace($PrivateKeyPath)) {
    $PrivateKeyPath = Join-Path $repoRoot '.secrets\cobbleranked-watermark-private.pk8'
} elseif (-not [System.IO.Path]::IsPathRooted($PrivateKeyPath)) {
    $PrivateKeyPath = Join-Path $repoRoot $PrivateKeyPath
}
$PrivateKeyPath = [System.IO.Path]::GetFullPath($PrivateKeyPath)
if (-not (Test-Path -LiteralPath $PrivateKeyPath -PathType Leaf)) {
    throw "Watermark signing key was not found: $PrivateKeyPath"
}

$issuedAt = [DateTimeOffset]::UtcNow.ToString('o')
$environmentNames = @(
    'COBBLERANKED_CUSTOMER_ID',
    'COBBLERANKED_BUILD_ID',
    'COBBLERANKED_ISSUED_AT',
    'COBBLERANKED_WATERMARK_PRIVATE_KEY'
)
$previousEnvironment = @{}
foreach ($name in $environmentNames) {
    $previousEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}

try {
    $env:COBBLERANKED_CUSTOMER_ID = $CustomerId
    $env:COBBLERANKED_BUILD_ID = $BuildId
    $env:COBBLERANKED_ISSUED_AT = $issuedAt
    $env:COBBLERANKED_WATERMARK_PRIVATE_KEY = $PrivateKeyPath

    Push-Location $repoRoot
    try {
        & .\gradlew.bat clean build --no-daemon --no-parallel --max-workers=1 `
            -Pkotlin.compiler.execution.strategy=in-process
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle build failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
    }

    $releaseJars = @(
        Get-ChildItem -LiteralPath (Join-Path $repoRoot 'build\libs') -Filter 'cobbleranked-*.jar' |
            Where-Object { $_.Name -notmatch '-(sources|dev|shadow)\.jar$' }
    )
    if ($releaseJars.Count -ne 1) {
        throw "Expected one release JAR, found $($releaseJars.Count)."
    }

    $sourceJar = $releaseJars[0]
    $version = $sourceJar.BaseName -replace '^cobbleranked-', ''
    $outputDirectory = Join-Path $repoRoot "release-output\$CustomerId\$BuildId"
    New-Item -ItemType Directory -Path $outputDirectory -Force | Out-Null
    $outputJar = Join-Path $outputDirectory "CobbleRanked-$version-$CustomerId-$BuildId.jar"
    Copy-Item -LiteralPath $sourceJar.FullName -Destination $outputJar

    $sha256 = (Get-FileHash -Algorithm SHA256 -LiteralPath $outputJar).Hash
    $releaseRecord = [ordered]@{
        product = 'CobbleRanked'
        version = $version
        customerId = $CustomerId
        buildId = $BuildId
        issuedAt = $issuedAt
        sha256 = $sha256
        jar = [System.IO.Path]::GetFileName($outputJar)
    }
    $releaseRecord | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $outputDirectory 'release.json') -Encoding UTF8

    Write-Host "Customer release created: $outputJar"
    Write-Host "SHA-256: $sha256"
} finally {
    foreach ($name in $environmentNames) {
        $previous = $previousEnvironment[$name]
        if ($null -eq $previous) {
            Remove-Item -Path "Env:$name" -ErrorAction SilentlyContinue
        } else {
            [Environment]::SetEnvironmentVariable($name, $previous, 'Process')
        }
    }
}

$remainingJava = @(Get-Process -Name java, javaw -ErrorAction SilentlyContinue)
if ($remainingJava.Count -ne 0) {
    throw 'The build finished, but one or more Java processes are still running.'
}

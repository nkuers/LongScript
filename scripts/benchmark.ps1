[CmdletBinding(DefaultParameterSetName='Mock')]
param(
    [Parameter(Mandatory=$true)][string]$SamplePath,
    [Parameter(Mandatory=$true)][ValidatePattern('^[a-zA-Z0-9][a-zA-Z0-9._-]*$')][string]$SampleId,
    [Parameter(ParameterSetName='Mock')][switch]$Mock,
    [Parameter(Mandatory=$true,ParameterSetName='Real')][switch]$Real,
    [Parameter(ParameterSetName='Mock')][ValidateRange(1,30)][int]$Runs = 1,
    [Parameter(ParameterSetName='Mock')][switch]$Warmup,
    [Parameter(ParameterSetName='Mock')][string]$InvalidSamplePath,
    [Parameter(ParameterSetName='Mock')][string]$OversizeSamplePath,
    [Parameter(ParameterSetName='Real')][double]$EstimatedRateCnyPerSecond,
    [string]$ReferencePath,
    [string]$BrowserPath,
    [string]$JarPath,
    [string]$OutputCsv,
    [ValidateRange(1024,65535)][int]$Port = 8087,
    [ValidatePattern('^[a-zA-Z0-9][a-zA-Z0-9._-]*$')][string]$Phase = 'baseline'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$source = Get-Item -LiteralPath $SamplePath
if ($source.PSIsContainer -or $source.Extension -ne '.mp4') { throw 'Provide an MP4 file.' }
$mode = if ($Real) { 'real' } else { 'mock' }
$invalidPath = if ($InvalidSamplePath) { (Resolve-Path -LiteralPath $InvalidSamplePath).Path } else { '' }
$oversizeSample = if ($OversizeSamplePath) { Get-Item -LiteralPath $OversizeSamplePath }
if ($oversizeSample -and ($oversizeSample.PSIsContainer -or $oversizeSample.Length -le $source.Length)) {
    throw 'The size regression requires a fixture larger than SamplePath.'
}
$reference = if ($ReferencePath) {
    Get-Content -LiteralPath $ReferencePath -Encoding UTF8 | Where-Object { $_.Trim() }
}
if ($ReferencePath -and @($reference).Count -ne 3) { throw 'ReferencePath must contain exactly three nonempty UTF-8 lines.' }
if (-not $OutputCsv) { $OutputCsv = Join-Path $root 'benchmarks/v0.1.0/raw.csv' }
$OutputCsv = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputCsv)
$version = ([xml](Get-Content -Raw -LiteralPath (Join-Path $root 'backend/pom.xml'))).project.version
if (-not $JarPath) { $JarPath = Join-Path $root "backend/target/longscript-$version.jar" }
if (-not (Test-Path -LiteralPath $JarPath -PathType Leaf)) { throw "Build the JAR first: $JarPath" }
$jar = (Resolve-Path -LiteralPath $JarPath).Path
$java = (Get-Command java -CommandType Application | Select-Object -First 1).Source
$node = (Get-Command node -CommandType Application | Select-Object -First 1).Source
if ([int]((& $node --version).TrimStart('v').Split('.')[0]) -lt 22) { throw 'Node.js 22+ is required for the browser check.' }
if (-not $BrowserPath) {
    $windowsDrive = [IO.Path]::GetPathRoot([Environment]::SystemDirectory)
    $BrowserPath = @(
        "${env:ProgramFiles(x86)}/Microsoft/Edge/Application/msedge.exe"
        "$env:ProgramFiles/Microsoft/Edge/Application/msedge.exe"
        "$env:ProgramFiles/Google/Chrome/Application/chrome.exe"
        "${env:ProgramFiles(x86)}/Google/Chrome/Application/chrome.exe"
        (Join-Path $windowsDrive 'Program Files (x86)/Microsoft/Edge/Application/msedge.exe')
        (Join-Path $windowsDrive 'Program Files/Google/Chrome/Application/chrome.exe')
    ) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
}
if (-not $BrowserPath) { throw 'Provide the path to Edge or Chrome via BrowserPath.' }
$BrowserPath = (Resolve-Path -LiteralPath $BrowserPath).Path
if ($Real -and -not $env:DASHSCOPE_API_KEY) { throw 'Set DASHSCOPE_API_KEY in the current environment before a real run.' }
$stamp = [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfffZ') + '-' + [Guid]::NewGuid().ToString('n').Substring(0, 8)
$workspace = Join-Path $PSScriptRoot ".work/$stamp"
$temp = Join-Path $workspace 'temp'
$null = New-Item -Path $temp -ItemType Directory -Force
$stdout = Join-Path $workspace 'server.log'
$stderr = Join-Path $workspace 'server.err.log'
$baseUrl = "http://127.0.0.1:$Port"
$revision = 'jar-' + (Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash.ToLowerInvariant().Substring(0, 16)
$expectedMock = if ($Real) { 'false' } else { 'true' }

Add-Type -AssemblyName System.Net.Http
$handler = New-Object Net.Http.HttpClientHandler
$handler.UseProxy = $false
$http = New-Object Net.Http.HttpClient($handler)
$http.Timeout = [TimeSpan]::FromSeconds(2)
$javaTask = $null
$hasFailures = $false
try {
    try {
        $oldKey = $env:DASHSCOPE_API_KEY
        if (-not $Real) { $env:DASHSCOPE_API_KEY = $null }
        $javaArguments = @(
            '-jar', ('"{0}"' -f $jar), "--server.port=$Port",
            "--longscript.asr-mock=$expectedMock",
            ('"--spring.servlet.multipart.location={0}"' -f $temp), ('"--longscript.work-directory={0}"' -f $temp)
        )
        if ($oversizeSample) {
            # Use the valid sample's exact size as the upload boundary.
            $javaArguments += "--spring.servlet.multipart.max-file-size=$($source.Length)B"
        }
        $javaTask = Start-Process -FilePath $java -ArgumentList $javaArguments -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru
    } finally {
        $env:DASHSCOPE_API_KEY = $oldKey
    }
    $deadline = [DateTime]::UtcNow.AddSeconds(30)
    $ready = $false
    do {
        if ($javaTask.HasExited) { throw "Application exited during startup. See $stdout." }
        try {
            $config = $http.GetStringAsync("$baseUrl/api/config").GetAwaiter().GetResult() | ConvertFrom-Json
            # Confirm this invocation owns the listener before sending a sample.
            $ready = $config.mode -eq $mode -and (Select-String -LiteralPath $stdout -SimpleMatch 'Started LongScriptApplication' -Quiet)
        } catch {
            $ready = $false
        }
        if (-not $ready) { Start-Sleep -Milliseconds 150 }
    } until ($ready -or [DateTime]::UtcNow -ge $deadline)
    if (-not $ready) { throw "Application readiness timed out. See $stdout." }

    $first = if ($Warmup) { 0 } else { 1 }
    for ($index = $first; $index -le $Runs; $index++) {
        $location = Join-Path $workspace "round-$index"
        $downloads = Join-Path $location 'downloads'
        $profile = Join-Path $location 'profile'
        $arguments = @((Join-Path $PSScriptRoot 'browser-check.mjs'), $BrowserPath, $profile,
            $baseUrl, $source.FullName, $mode, $downloads)
        if ($oversizeSample) {
            $arguments += $(if ($invalidPath) { $invalidPath } else { '-' })
            $arguments += $oversizeSample.FullName
        } elseif ($invalidPath) {
            $arguments += $invalidPath
        }
        try {
            $env:DASHSCOPE_API_KEY = $null
            $check = & $node @arguments | ConvertFrom-Json
            if ($LASTEXITCODE -ne 0) { throw 'Browser check could not complete.' }
        } finally {
            $env:DASHSCOPE_API_KEY = $oldKey
        }
        $browserRun = $check.measurement
        $javaTask.Refresh()
        $peak = [Math]::Round($javaTask.PeakWorkingSet64 / 1MB, 3)
        $errorCode = $browserRun.error_code
        if ($check.failure) {
            $hasFailures = $true
            if (-not $errorCode) { $errorCode = 'BROWSER_CHECK_FAILED' }
            Write-Warning $check.failure
        }
        $success = [bool]($browserRun.success -and $check.downloadCount -eq 3 -and -not $check.failure)
        if (-not $success) { $hasFailures = $true }
        $quality = $null
        if ($success -and $reference) {
            $text = (Get-Content -LiteralPath (Join-Path $downloads '1/transcript.txt') -Raw -Encoding UTF8) -replace '[\s\p{P}]',''
            $quality = ($reference | ForEach-Object { $text.Contains(($_ -replace '[\s\p{P}]','')) }) -join '/'
        }
        $cost = if ($Real -and $EstimatedRateCnyPerSecond -gt 0 -and $browserRun.success) {
            [Math]::Round(([double]$browserRun.audio_duration_s) * $EstimatedRateCnyPerSecond, 8)
        }
        if ($index -gt 0) {
            [pscustomobject][ordered]@{
                run_id = "$stamp-$index"; revision = $revision; sample_id = $SampleId; mode = $mode; phase = $Phase
                video_bytes = $source.Length; duration_s = $browserRun.duration_s; audio_bytes = $browserRun.audio_bytes
                audio_duration_s = $browserRun.audio_duration_s; upload_ms = $browserRun.upload_ms; http_ms = $browserRun.http_ms
                save_probe_ms = $browserRun.save_probe_ms; extract_ms = $browserRun.extract_ms; asr_ms = $browserRun.asr_ms
                txt_ms = $browserRun.txt_ms; total_ms = $browserRun.total_ms; java_peak_mib = $peak
                actual_cost_cny = ''; estimated_cost_cny = $cost; success = $success; error_code = $errorCode
                request_id = $browserRun.request_id; http_status = $browserRun.status; downloads_verified = $check.downloadCount
                browser_posts = $check.posts; stale_result_cleared = $check.staleCleared; reference_matches = $quality
            } | Export-Csv -LiteralPath $OutputCsv -NoTypeInformation -Append -Encoding UTF8
        }
        Write-Host "Run $index ($mode): success=$success status=$($browserRun.status) error=$errorCode downloads=$($check.downloadCount)"
        if ($success -and $check.oversizeBlocked) { Write-Host 'T05 browser rejected oversized file before sending any POST and accepted the boundary-size sample.' }
        if ($Real) { break }
    }
    if (Get-ChildItem -LiteralPath $temp -Force) { throw "Request working directory was not fully cleaned. See $stdout." }
    Write-Host "Local evidence (includes private downloads): $workspace"
    if ($hasFailures) { throw 'One or more checks failed. See the CSV and local evidence.' }
} finally {
    $http.Dispose()
    if ($javaTask -and -not $javaTask.HasExited) {
        Stop-Process -Id $javaTask.Id -ErrorAction SilentlyContinue
        $null = $javaTask.WaitForExit(5000)
    }
}

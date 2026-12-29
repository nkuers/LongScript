[CmdletBinding(DefaultParameterSetName='Mock')]
param(
    [string]$SamplePath,
    [Parameter(ParameterSetName='Real',Mandatory=$true)][switch]$Real,
    [Parameter(ParameterSetName='Mock')][switch]$Mock,
    [string]$ReferencePath,
    [string]$BrowserPath,
    [string]$JarPath,
    [ValidateRange(1024,65534)][int]$Port = 8086
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$workspace = Join-Path $PSScriptRoot ('.work/smoke-' + [Guid]::NewGuid().ToString('n'))
$temp = Join-Path $workspace 'temp'
$null = New-Item -Path $temp -ItemType Directory -Force
$browserScript = Join-Path $PSScriptRoot 'benchmark.ps1'
$browserArguments = @{
    SampleId = 'smoke'; Port = $Port + 1; Phase = 'smoke'; OutputCsv = (Join-Path $workspace 'browser.csv')
}
if ($BrowserPath) { $browserArguments.BrowserPath = $BrowserPath }
if ($JarPath) { $browserArguments.JarPath = $JarPath }
if ($ReferencePath) { $browserArguments.ReferencePath = $ReferencePath }
if ($Real) {
    if (-not $SamplePath) { throw 'Real mode requires an explicitly authorized SamplePath.' }
    & $browserScript @browserArguments -SamplePath $SamplePath -Real
    return
}

$ffmpeg = if ($env:FFMPEG_PATH) { $env:FFMPEG_PATH } else { (Get-Command ffmpeg -CommandType Application | Select-Object -First 1).Source }
$java = (Get-Command java -CommandType Application | Select-Object -First 1).Source
$version = ([xml](Get-Content -Raw -LiteralPath (Join-Path $root 'backend/pom.xml'))).project.version
if (-not $JarPath) { $JarPath = Join-Path $root "backend/target/longscript-$version.jar" }
if (-not (Test-Path -LiteralPath $JarPath -PathType Leaf)) { throw "Build the JAR first: $JarPath" }
$jar = (Resolve-Path -LiteralPath $JarPath).Path
$first = Join-Path $workspace 'tone.mp4'
$second = Join-Path $workspace 'other.mp4'
$silent = Join-Path $workspace 'no-audio.mp4'
$long = Join-Path $workspace 'too-long.mp4'
$corrupt = Join-Path $workspace 'corrupt.mp4'
[IO.File]::WriteAllText($corrupt, 'This is plain text.')

function New-Fixture([string]$Path, [string]$Duration, [int]$Frequency) {
    $arguments = @('-v','error','-nostdin','-n','-f','lavfi','-i',"color=c=black:s=160x90:r=10:d=$Duration")
    if ($Frequency) { $arguments += @('-f','lavfi','-i',"sine=frequency=${Frequency}:duration=$Duration",'-c:a','aac','-shortest') }
    & $ffmpeg @arguments -c:v libx264 -pix_fmt yuv420p $Path
    if ($LASTEXITCODE -ne 0) { throw "FFmpeg failed to generate $Path." }
}

New-Fixture $first '1' 440
New-Fixture $second '1.5' 880
New-Fixture $silent '1' 0
New-Fixture $long '3' 440
$baseUrl = "http://127.0.0.1:$Port"
$stdout = Join-Path $workspace 'server.log'
$stderr = Join-Path $workspace 'server.err.log'
Add-Type -AssemblyName System.Net.Http
$handler = New-Object Net.Http.HttpClientHandler
$handler.UseProxy = $false
$http = New-Object Net.Http.HttpClient($handler)
$http.Timeout = [TimeSpan]::FromSeconds(10)
$server = $null

function New-Part([string]$Path, [string]$Name = 'same.mp4') {
    $content = New-Object Net.Http.StreamContent([IO.File]::OpenRead($Path))
    $content.Headers.ContentType = [Net.Http.Headers.MediaTypeHeaderValue]::Parse('video/mp4')
    [pscustomobject]@{ Content = $content; Name = $Name }
}

function Assert-Upload([string]$Case, [int]$Status, [string]$Code, [object[]]$Parts = @()) {
    $form = New-Object Net.Http.MultipartFormDataContent
    try {
        foreach ($part in $Parts) { $form.Add($part.Content, 'file', $part.Name) }
        $response = $http.PostAsync("$baseUrl/api/transcriptions", $form).GetAwaiter().GetResult()
        try {
            $payload = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json
            if ([int]$response.StatusCode -ne $Status -or [string]$payload.code -ne $Code) {
                throw "$Case expected status=$Status code=$Code but got status=$([int]$response.StatusCode) code=$($payload.code)."
            }
            $bytes = $null
            if ($Status -eq 200) {
                if (-not $payload.text -or $payload.fileName -ne 'transcript.txt') { throw "$Case returned an invalid transcript." }
                $bytes = [long](@($response.Headers.GetValues('X-Audio-Bytes'))[0])
            } elseif (-not $payload.message -or $payload.text) { throw "$Case returned an invalid error." }
            Write-Host "$Case passed ($Status $Code)"
            return $bytes
        } finally {
            $response.Dispose()
        }
    } finally {
        $form.Dispose()
    }
}

$sourceHash = (Get-FileHash -LiteralPath $first).Hash
try {
    $savedKey = $env:DASHSCOPE_API_KEY
    try {
        $env:DASHSCOPE_API_KEY = $null
        $server = Start-Process -FilePath $java -ArgumentList @(
            '-jar', ('"{0}"' -f $jar), "--server.port=$Port", '--longscript.asr-mock=true',
            ('"--spring.servlet.multipart.location={0}"' -f $temp), ('"--longscript.work-directory={0}"' -f $temp),
            '--longscript.max-duration=2s',
            '--spring.servlet.multipart.max-file-size=32KB', '--spring.servlet.multipart.max-request-size=40KB'
        ) -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru
    } finally {
        $env:DASHSCOPE_API_KEY = $savedKey
    }
    $deadline = [DateTime]::UtcNow.AddSeconds(30)
    $ready = $false
    do {
        if ($server.HasExited) { throw "Application exited during startup. See $stdout." }
        try {
            $page = $http.GetStringAsync("$baseUrl/").GetAwaiter().GetResult()
            $ready = $page.Contains('id="start"') -and (Select-String -LiteralPath $stdout -SimpleMatch 'Started LongScriptApplication' -Quiet)
        } catch {
            $ready = $false
        }
        if (-not $ready) { Start-Sleep -Milliseconds 150 }
    } until ($ready -or [DateTime]::UtcNow -ge $deadline)
    if (-not $ready) { throw "Application readiness timed out. See $stdout." }

    $empty = Join-Path $workspace 'empty.mp4'
    $oversize = Join-Path $workspace 'oversize.mp4'
    $chunk = Join-Path $workspace 'chunk.mp4'
    [IO.File]::WriteAllBytes($empty, [byte[]]::new(0))
    [IO.File]::WriteAllBytes($oversize, [byte[]]::new(35KB))
    [IO.File]::WriteAllBytes($chunk, [byte[]]::new(24KB))
    Assert-Upload 'T02 missing' 400 'INVALID_FILE'
    Assert-Upload 'T02 empty' 400 'INVALID_FILE' @((New-Part $empty))
    Assert-Upload 'T02 multiple' 400 'INVALID_FILE' @((New-Part $first), (New-Part $second))
    Assert-Upload 'T03 no audio' 422 'NO_AUDIO' @((New-Part $silent))
    Assert-Upload 'T04 corrupt' 422 'INVALID_MEDIA' @((New-Part $corrupt))
    Assert-Upload 'T05 file size' 413 'FILE_TOO_LARGE' @((New-Part $oversize))
    Assert-Upload 'T05 request size' 413 'FILE_TOO_LARGE' @((New-Part $chunk), (New-Part $chunk))
    Assert-Upload 'T05 duration' 422 'TOO_LONG' @((New-Part $long))
    $firstBytes = Assert-Upload 'T07 first' 200 $null @((New-Part $first))
    $secondBytes = Assert-Upload 'T07 second, same client filename' 200 $null @((New-Part $second))
    if ($firstBytes -eq $secondBytes) { throw 'Different source audio must produce different extracted byte counts.' }
    Assert-Upload 'T07 invalid after success' 422 'INVALID_MEDIA' @((New-Part $corrupt))
    if ((Get-FileHash -LiteralPath $first).Hash -ne $sourceHash) { throw 'Source file was changed.' }
    if (Get-ChildItem -LiteralPath $temp -Force) { throw 'Temporary files were left behind.' }
    $records = @(Select-String -LiteralPath $stdout -Pattern 'request_id=.* timing=')
    $calledAsr = @($records | Where-Object Line -Match 'asr;dur=')
    if ($calledAsr.Count -ne 2 -or @($calledAsr | Where-Object Line -NotMatch 'result=OK').Count) {
        throw 'Expected ASR only for the two valid inputs.'
    }
    Write-Host 'T08 cleanup and source integrity passed.'
} finally {
    $http.Dispose()
    if ($server -and -not $server.HasExited) {
        Stop-Process -Id $server.Id -ErrorAction SilentlyContinue
        $null = $server.WaitForExit(5000)
    }
}
if (-not $SamplePath) {
    $SamplePath = $first
    $browserArguments.OversizeSamplePath = $oversize
}
& $browserScript @browserArguments -SamplePath $SamplePath -Mock -InvalidSamplePath $corrupt
Write-Host "Smoke evidence: $workspace"

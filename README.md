# LongScript V0.2.0

在本机网页选择一份普通话 MP4，等待同步转写完成，再下载与预览一致的 UTF-8 TXT。应用在本地提取第一条音轨，真实模式把该音频发送到阿里云百炼的 qwen3-asr-flash。

启用大文件功能后，同一个页面可以把 MP4 按 16 MiB 分片直传到私有 S3 兼容桶。暂停、刷新或重启服务后，使用原浏览器配置和原文件继续。页面显示确认字节数和最终 SHA-256。完成上传后可单独点击转写，仍受媒体时长和模型输入限制。普通的同步转写入口继续可用。

## 启动

需要 JDK 21、FFmpeg 和 FFprobe。FFmpeg 需要包含 libmp3lame 编码器。Maven Wrapper 固定 Maven 3.9.11，第一次构建需要访问 Maven Central。现有 Maven 也可以运行同一组目标。

在已加载 Windows 用户环境变量的 PowerShell 中执行。将媒体工具路径换成本机路径，工具已在 PATH 中时可省略前两行。

```powershell
$env:FFMPEG_PATH = 'F:/ffmpeg-2026-12-24/bin/ffmpeg.exe'
$env:FFPROBE_PATH = 'F:/ffmpeg-2026-12-24/bin/ffprobe.exe'
Set-Location backend
.\mvnw.cmd clean verify
java -jar .\target\longscript-0.2.0.jar
```

打开 [本机转写页](http://127.0.0.1:8080/)，选择获准发送给百炼的 MP4，点击「开始转写」。网页会按服务端公布的文件上限在上传前拦截超限文件。成功后可以反复点「下载 TXT」。按 Ctrl+C 退出应用。开发时也可在 `backend` 运行 `.\mvnw.cmd spring-boot:run`。

如果当前工作区已经预填本次验收的 Maven 缓存，可在 `backend` 中用下列命令复跑。若缓存不存在且 Wrapper 的首次下载遇到 TLS 错误，可用已安装的 Maven 3.9.x 执行 `mvn clean verify`。

```powershell
$env:MAVEN_USER_HOME = Join-Path (Get-Location) '.work/maven-home'
.\mvnw.cmd -B -ntp '-Dmaven.repo.local=.work/repository' clean verify
```

| 环境变量 | 默认值与用途 |
|---|---|
| `DASHSCOPE_API_KEY` | 真实模式必填。由运行 Java 的进程环境提供 |
| `ASR_ENDPOINT` | 默认 `https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions`。使用地域或业务空间地址时设置完整 HTTPS 路径 |
| `ASR_MODEL` | `qwen3-asr-flash` |
| `ASR_MOCK` | `false`。显式设为 `true` 启用显示测试稿件的模拟模式 |
| `FFMPEG_PATH`、`FFPROBE_PATH` | 默认从 PATH 查找 `ffmpeg`、`ffprobe`。也可指定可执行文件的绝对路径 |
| `MAX_FILE_SIZE`、`MAX_REQUEST_SIZE` | 日常默认 `200MB`、`205MB`。大文件实验显式使用 `10240MB`、`10245MB`，请求上限包含 multipart 封装 |
| `MAX_VIDEO_DURATION` | 日常默认 `180s`，大文件实验显式使用 `2h`。适配器另行校验提取后音频最长 5 分钟、Base64 Data URI 最大 10 MB |
| `FFPROBE_TIMEOUT`、`FFMPEG_TIMEOUT` | 每次探测 `10s`、提取 `45s` |
| `ASR_CONNECT_TIMEOUT`、`ASR_RESPONSE_TIMEOUT` | `8s`、`90s`，后者覆盖完整响应读取 |
| `PORT`、`LONGSCRIPT_TEMP_DIR` | `8080`、Java 启动时的工作目录。multipart 暂存与媒体处理共用此位置，可指定已存在且可写的绝对路径 |

大文件实验将 multipart 暂存和工作目录放在同一文件系统。对照实验为原复制路径预留两份原视频和音频输出的空间，7 GB 测试要求至少 20 GiB 可用空间。

若旧 PowerShell 窗口还没继承已设置的用户变量，可重新打开终端，或用下列命令导入当前进程。

```powershell
foreach ($name in 'DASHSCOPE_API_KEY', 'ASR_ENDPOINT', 'ASR_MODEL') {
    $value = [Environment]::GetEnvironmentVariable($name, 'User')
    if ($value) { [Environment]::SetEnvironmentVariable($name, $value, 'Process') }
}
```

## 接口与排查

`POST /api/transcriptions` 接收一个名为 `file` 的 multipart 文件。成功响应为 `{"text":"识别文本","fileName":"transcript.txt"}`。失败响应包含 `code` 和中文 `message`。浏览器从返回文本创建 UTF-8 Blob。

百炼适配器只在 `finish_reason` 为 `stop` 时返回文稿。已截断的结果报 `ASR_TRUNCATED`，缺失或未知的结束原因报 `ASR_ERROR`。[Qwen3-ASR HTTP API](https://help.aliyun.com/zh/model-studio/qwen-asr-api-reference)

| HTTP | 错误码 | 排查 |
|---|---|---|
| 400 | `INVALID_FILE` | 确认表单只含一个名为 `file` 的非空 MP4 |
| 413 | `FILE_TOO_LARGE` | 检查视频大小与 multipart 请求上限 |
| 422 | `INVALID_MEDIA`、`NO_AUDIO`、`TOO_LONG`、`AUDIO_TOO_LARGE` | 检查 MP4 容器、视频流、音轨、时长和模型输入大小 |
| 422 | `ASR_AUDIO_TOO_LONG` | 视频已上传并提取音轨，提取的音频超过百炼单次识别的 5 分钟上限 |
| 422 | `NO_SPEECH` | 检查音轨中是否有可辨识的语音。云端可能已处理并计费 |
| 503 | `MEDIA_TOOL_UNAVAILABLE`、`ASR_NOT_CONFIGURED` | 检查两个媒体命令、当前进程的密钥及 HTTPS 端点 |
| 503 | `PROCESS_INTERRUPTED` | 检查应用是否正在关闭 |
| 502 | `ASR_AUTH_FAILED`、`ASR_RATE_LIMITED`、`ASR_NETWORK_ERROR`、`ASR_ERROR` | 检查地址对应的地域、授权、配额与网络 |
| 502 | `ASR_TRUNCATED` | 百炼报告达到输出长度上限，网页显示文稿不完整 |
| 504 | `PROCESS_TIMEOUT`、`ASR_TIMEOUT` | 检查本机工具耗时或云端调用状态 |
| 500 | `INTERNAL_ERROR` | 检查临时目录权限与可用磁盘空间 |

日志以请求 ID 关联视频字节数、媒体时长、音频字节数和各阶段耗时。若云端调用超时，核对调用记录后再决定是否手动提交。

## 启用大文件直传

下面的本机启动示例从仓库根目录运行。需要支持 Linux 容器的 Docker 和可写的项目盘。脚本拉取固定摘要的 Silo，启动只对回环地址开放的存储，创建私有桶和仅能管理项目对象前缀的应用凭据。使用已有 S3 兼容桶时可直接配置相同的环境变量。存储须支持带 SHA-256 的 UploadPart、ListParts 回读分片 SHA-256，以及 Create、Complete、Abort、HEAD 和 GET。

```powershell
.\scripts\local-s3.ps1 -Action Start
$store = Get-Content -Raw .work/v0.2/local-s3/private.json | ConvertFrom-Json
$env:PORT = ([uri]$store.Origin).Port
$env:UPLOAD_ENABLED = 'true'
$env:S3_ENDPOINT = $store.Endpoint
$env:S3_REGION = $store.Region
$env:S3_BUCKET = $store.Bucket
$env:S3_ACCESS_KEY = $store.AccessKey
$env:S3_SECRET_KEY = $store.SecretKey
$env:UPLOAD_DB_PATH = Join-Path (Get-Location) '.work/v0.2/app/upload-state'
$env:ASR_MOCK = 'true'
java -jar backend/target/longscript-0.2.0.jar
```

浏览器打开私有配置中记录的页面地址。新建测试存储时默认使用 8080，本次验收使用 8094。

存储 CORS 允许页面的精确源。分片上传使用 PUT 和 `x-amz-checksum-sha256`，响应须向该源暴露 `ETag`。使用 HTTPS 页面时，存储端点也须使用浏览器可访问的 HTTPS 地址，签名主机和端口应与浏览器访问地址一致。浏览器仅看到短期分片签名。私有配置和数据库保存在忽略的 `.work/` 下。当前实现只支持一个 Java 实例管理同一数据库和桶前缀。换浏览器配置或清除 Cookie 会失去会话入口。

| 直传配置 | 默认值 |
|---|---|
| `UPLOAD_ENABLED` | `false`，普通转写可单独启动 |
| `UPLOAD_MAX_BYTES` | `8589934592`，即 8 GiB |
| `UPLOAD_IDLE_TTL` / `UPLOAD_READY_TTL` | `24h` / `24h` |
| `UPLOAD_SIGNATURE_TTL` | `10m` |
| `UPLOAD_CLEANUP_INTERVAL_MS` | `30000` |

`GET /api/config` 发布当前限制。直传控制调用使用 `/api/uploads` 下的创建、查询、分片签名和确认、恢复、完成、删除及转写接口。选错文件时会拒绝继续，先核对源文件 SHA-256。签名过期时重新签发所需分片。收到存储不可用错误时保留当前会话，存储恢复后选择原文件继续。文件最终校验阶段会从存储顺序读取整个对象。显式请求转写时，Java 将视频下载到临时目录供 FFprobe 和 FFmpeg 使用。

### 清理与回退

停止新增会话后，在原浏览器核对进行中和已完成的会话。用页面「取消或删除」清理不再需要的分片和对象，或保留数据库、存储卷与应用配置供恢复。清理超过一次请求时间时，后台会继续尝试。停止 Java，把 `UPLOAD_ENABLED` 设为 `false` 后重启，普通转写仍可用。确认无需活动会话后执行 `.\scripts\local-s3.ps1 -Action Stop`。该命令保留测试卷及私有配置。部署旧 JAR 时保留其原有运行配置。

## 测试与 Benchmark

`backend` 下运行 `.\mvnw.cmd clean verify`。默认测试使用本机 HTTP 替身、媒体进程替身及真实的本机 multipart 请求。浏览器测试使用 Edge 或 Chrome 无头模式、Node.js 22+ 和 Windows PowerShell。服务器运行本身只需要 Java 和媒体工具。

从项目根目录执行以下命令。模拟冒烟默认生成无真人语音的小视频，可通过 `-SamplePath` 改用指定视频。Benchmark 支持可选的 `-ReferencePath`，文件以 UTF-8 保存开头、中间、结尾三句，每句单独一行。脚本会记录去掉标点和空白后的匹配结果，逐句听辨仍可用于确定错漏。

```powershell
.\scripts\smoke.ps1 -Mock
.\scripts\benchmark.ps1 -Mock -SamplePath .\samples\sample.mp4 -SampleId sample-01 -Warmup -Runs 5 -Phase final
# 仅用已授权样本执行。此命令可能产生一次云端识别费用。
.\scripts\benchmark.ps1 -Real -SamplePath .\samples\sample.mp4 -SampleId sample-01 -EstimatedRateCnyPerSecond 0.00022
```

脚本默认使用独立端口，结束后关闭启动的应用和浏览器。使用 `-Port` 改端口，使用 `-BrowserPath` 指定浏览器。Benchmark 表默认追加到 `benchmarks/v0.1.0/raw.csv`，可通过 `-OutputCsv` 指定自己的记录。下载原稿、浏览器配置和运行日志位于已忽略的 `scripts/.work/`。含隐私的参考文本可放在已忽略的 `samples/` 中。

本次实测和验收见 [Benchmark 01](benchmarks/v0.1.0/report.md)。百炼约束及请求字段见 [非实时语音识别指南](https://help.aliyun.com/zh/model-studio/non-realtime-speech-recognition-user-guide) 和 [Qwen3-ASR HTTP API](https://help.aliyun.com/zh/model-studio/qwen-asr-api-reference)。

V0.1.1 的同卷保存对照和整文件重传试验使用 Python 3.10+、psutil、JDK 21 和 FFmpeg。浏览器采样另需 Edge 或 Chrome 及 Node.js 22+。`scripts/pre_v02.py` 固定使用 Mock，`scripts/upload_interruption.py` 只中止本机测试连接。执行命令、运行编号和测量口径见 [前置实验清单](benchmarks/pre-v0.2/manifest.md) 和 [对照报告](benchmarks/pre-v0.2/report.md)。

### Benchmark 02

V0.2.0 最终候选的并发进度、故障复验和 1 GB F/R 实测见[收尾报告](benchmarks/v0.2.0/closeout/close-20261230-115025/report.md)和[复跑清单](benchmarks/v0.2.0/closeout/close-20261230-115025/manifest.md)。

直传验收另需 Python 3.10+、psutil、Node.js 22+ 和 Edge。在独立终端中使用独立测试会话和 8094 页面源。下列命令各跑完再执行下一条，并使用新的 `--session` 名称保留此前数据。

```powershell
.\scripts\local-s3.ps1 -Action Start -SiteOrigin http://127.0.0.1:8094
$jar = 'backend/target/longscript-0.2.0.jar'
$medium = '.work/pre-v0.2/fixtures/sample-1gb.mp4'
$large = '.work/v0.2/fixtures/sample-5gb.mp4'
python scripts/smoke_v02.py --jar $jar --session rerun-smoke-01
python scripts/run_browser_v02.py --jar $jar --session rerun-edge-01 --scenario resume --disconnect --sample $large
python scripts/benchmark_v02.py --jar $jar --session rerun-1gb-01 --matrix medium --sample $medium --sample-id 1gb --cut 900524483
python scripts/benchmark_v02.py --jar $jar --session rerun-5gb-01 --matrix large --sample $large --sample-id 5gb
python scripts/summarize_v02.py --include rerun-1gb-01 rerun-5gb-01 --skip-warmups rerun-1gb-01 --output benchmarks/v0.2.0/rerun-comparison-01.csv
```

脚本固定使用 Mock，测试端点为本机。测试各自新建数据库和工作目录。切换 test/dev 的精确 CORS 源时，请预先创建相应独立容器配置，已有测试卷保持原配置。样本生成、版本、统计口径和实际结果见 [Benchmark 02 清单](benchmarks/v0.2.0/manifest.md) 与 [验收报告](benchmarks/v0.2.0/report.md)。

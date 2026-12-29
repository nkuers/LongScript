# LongScript V0.1.1

在本机网页选择一份普通话 MP4，等待同步转写完成，再下载与预览一致的 UTF-8 TXT。应用在本地提取第一条音轨，真实模式把该音频发送到阿里云百炼的 qwen3-asr-flash。

## 启动

需要 JDK 21、FFmpeg 和 FFprobe。FFmpeg 需要包含 libmp3lame 编码器。Maven Wrapper 固定 Maven 3.9.11，第一次构建需要访问 Maven Central。现有 Maven 也可以运行同一组目标。

在已加载 Windows 用户环境变量的 PowerShell 中执行。将媒体工具路径换成本机路径，工具已在 PATH 中时可省略前两行。

```powershell
$env:FFMPEG_PATH = 'F:/ffmpeg-2026-12-24/bin/ffmpeg.exe'
$env:FFPROBE_PATH = 'F:/ffmpeg-2026-12-24/bin/ffprobe.exe'
Set-Location backend
.\mvnw.cmd clean verify
java -jar .\target\longscript-0.1.1.jar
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

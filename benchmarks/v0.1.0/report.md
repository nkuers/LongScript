# Benchmark 01 · V0.1.0 短视频同步转写

## 环境与复现

- 2026-12-28，Windows 11 26H2（26300），Intel Core i7-12700H。Microsoft OpenJDK 21.0.13.1，Maven 3.9.11，Spring Boot 3.5.16。FFmpeg 和 FFprobe 为 2026-12-24 Git 构建 `2e805fa820`。浏览器为无头 Edge 159.0.4402.78，由 Node.js 24.22.1 采集。
- 工作区没有 Git 仓库。实测运行 JAR 的 SHA-256 为 `b5acae3217bd6e4a97169eb68aa51bd95b2462e1716da63962c6f6d5f0b61441`。原始表用 JAR 哈希的前 16 位标识本次构建。
- 样本 `sample-01` 对应获准使用的 `samples/sample.mp4`。源文件 58,434,868 字节，91.370521 秒，H.264 视频与 AAC 音轨，SHA-256 为 `54c90a9ea2267ef2dca7c74db3e4804504dcb4f61d534d7e67fab011e273eb1c`。可用这份私有样本重复对照。媒体工具独立提取及服务端提取的 MP3 均为 732,189 字节、91.370688 秒，16 kHz 单声道。
- 上传使用 IPv4 本机回环、单并发。真实识别使用百炼华北 2（北京）业务空间的 HTTPS 地址及 `qwen3-asr-flash`。模拟模式走相同本机页面、HTTP 上传和媒体处理，使用显式的本地 ASR 替身。
- 运行命令从项目根目录执行。媒体路径和真实调用所需环境变量见 [README](../../README.md)。测试机的首次标准 Wrapper 下载遇到 Windows TLS 错误，实测使用校验过的 Maven 3.9.11 分发包预填 Wrapper 缓存，并将依赖缓存放在工作区。

```powershell
$env:MAVEN_USER_HOME = Join-Path (Get-Location) 'backend/.work/maven-home'
Push-Location backend
.\mvnw.cmd -B -ntp '-Dmaven.repo.local=.work/repository' clean verify
Pop-Location
.\scripts\smoke.ps1 -Mock
.\scripts\benchmark.ps1 -Mock -SamplePath .\samples\sample.mp4 -SampleId sample-01 -Phase baseline
.\scripts\benchmark.ps1 -Mock -SamplePath .\samples\sample.mp4 -SampleId sample-01 -Warmup -Runs 5 -Phase final
# 获得样本授权并接受可能的费用后执行一次
.\scripts\benchmark.ps1 -Real -SamplePath .\samples\sample.mp4 -SampleId sample-01 -Phase final -EstimatedRateCnyPerSecond 0.00022
```

实测用 `-BrowserPath 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'` 指定浏览器。受限执行环境的 Windows IPC 权限会使 Edge 退出，本次在获准的桌面执行上下文中完成浏览器用例。

## 单次真实结果

| 指标 | 实测 |
|---|---:|
| 浏览器上传 | 606.300 ms |
| HTTP 总耗时 | 4,273.300 ms |
| 服务端落盘与视频探测 | 147.042 ms |
| FFmpeg 提取与 MP3 探测 | 397.534 ms |
| ASR 请求及响应读取 | 3,144.745 ms |
| 浏览器生成 TXT Blob | 0.100 ms |
| 点击开始到下载链接可用 | 4,274.100 ms |
| Java 进程峰值工作集 | 255.621 MiB |
| FFmpeg 子进程峰值工作集 | 未测 |

真实转写成功 1 次，浏览器收到 HTTP 200，服务端记录 1 次百炼 HTTP 200。浏览器三次实际下载均逐字节等于预览的 UTF-8 表示。确认的最长内部阶段是 ASR，请求与响应读取耗时约 3.145 秒。本次只有一次真实调用。

上传时间为浏览器调用 `xhr.send` 至 `xhr.upload.load`，HTTP 时间截止于完整响应的 `xhr.load`，也包含服务端同步处理。落盘从控制器复制 multipart 临时文件开始，容器接收表单和框架预先暂存的时间已计入 HTTP 总时间。三个服务端阶段使用 `System.nanoTime`。页面等待时间始于表单提交处理，止于可见的下载链接可用。TXT 计时受浏览器时钟精度影响。Java 内存是每轮浏览器校验结束后读取的 OS 工作集高水位，窗口从应用进程启动起累计。多个模拟轮次共享同一 Java 进程。

| 费用项目 | 本次记录 |
|---|---|
| 公开原价估算 | 91.370688 秒 × 0.00022 元/秒 ≈ 0.02010 元 |
| 免费额度 | 北京地域公开规则为符合条件的新额度 36,000 秒，有效期 90 天。本账号余量及实扣额度待账单核对 |
| 账单实际扣费 | 未核实。API 响应与 Benchmark 未取得账户账单 |

计价来源为 [百炼模型定价](https://help.aliyun.com/zh/model-studio/qwen3-asr-flash) 和 [阿里云百炼模型价格](https://help.aliyun.com/zh/model-studio/model-pricing)。

### 识别稿抽查

在本机提取三个音频片段，并用独立的本地 Whisper tiny 转写与已下载的百炼稿交叉核对。这一步复用了原稿和原片，云端调用数保持一次。片段及辅助转写保留在已忽略的 `.work/quality/`。

| 位置 | 片段 | 交叉核对 |
|---|---|---|
| 开头 | 00:00–00:16 | 两份稿件有简短共同片段，无法核定整句 |
| 中间 | 00:39–00:56 | 本地转写与百炼稿有多处差异，错漏待逐句听辨 |
| 结尾 | 01:13–01:31 | 两份稿件都识别到同一段较长的原话，末尾措辞存在差异 |

样本没有可用的人工参考原话，逐句质量验收仍待确认。复核可直接使用现有 TXT 与同一份视频。

## 模拟基线

同一份视频首次运行一次。最终测量另外启动应用，预热一次，再连续测量五次。两组环境与 JAR 相同。

| 指标 | 首轮，毫秒 | 最终 5 轮中位数，毫秒 |
|---|---:|---:|
| 浏览器上传 | 625.200 | 508.500 |
| HTTP 总耗时 | 1,252.300 | 1,012.000 |
| 落盘与视频探测 | 144.945 | 132.727 |
| 提取与 MP3 探测 | 520.049 | 408.122 |
| 模拟 ASR | 0.026 | 0.003 |
| TXT Blob | 0.200 | 0.100 |
| 点击到下载可用 | 1,253.400 | 1,014.000 |

六轮计入原始表的模拟运行和一次预热全部通过。最终五轮总等待为 937.8～1,094.6 ms。冷启动进程的峰值工作集为 263.258 MiB，最终五轮进程的累计峰值为 245.480 MiB。最终模拟段中，浏览器上传是耗时最长的测量环节，服务端三个阶段中提取与 MP3 探测最久。模拟 ASR 在本机直接返回测试文本，云调用次数和费用均为零。

首轮模拟行 ID 为 `20261228T080547500Z-a951266a-1`。最终五轮用 `20261228T080554785Z-8ddac899` 前缀关联本机日志与原始数据。早期冒烟遇到无头 Edge 进程因 Windows IPC 权限退出，应用 HTTP 检查已完成。最终改用获准的桌面执行上下文后复测通过。

## 测试证据

JUnit 共 31 项通过，0 失败，0 跳过。可复查 `backend/target/surefire-reports/`。HTTP 和浏览器冒烟的本机证据在 `scripts/.work/smoke-2734b82c75a144b7b0855dd57699e755/` 及其浏览器轮次 `scripts/.work/20261228T080442910Z-bf5d249e/`。

| 编号 | 状态 | 证据 |
|---|---|---|
| T01 | 待完成逐句核对 | 云端 HTTP 200、中文预览及 UTF-8 下载已通过，见真实行和本机原稿 |
| T02 | 通过 | `TranscriptionHttpTest.rejectsMissingEmptyMultipleAndWrongFieldBeforeAsr`；真实 HTTP 冒烟验证缺文件、空文件、多文件均为 400 |
| T03 | 通过 | 真实 FFprobe 识别生成的无音轨 MP4；422 `NO_AUDIO`，无 ASR 阶段 |
| T04 | 通过 | 真实 FFprobe 拒绝伪装的文本 MP4；接口测试另覆盖输入容器不匹配 |
| T05 | 通过 | 真实 HTTP 冒烟触发 32 KiB 文件、40 KiB 请求及 2 秒时长阈值 |
| T06 | 通过 | 本地 HTTP 替身覆盖鉴权、429、无效结构、空文本、读超时与连接中断；真实适配器在缺密钥时返回 503，浏览器显示中文错误、清空下载并恢复操作，证据在 `scripts/.work/t06-no-key/` |
| T07 | 通过 | 真实 HTTP 先后上传两个同名不同内容文件，提取字节数不同；浏览器换文件并遇错时立即清除旧稿和下载链接 |
| T08 | 通过 | 请求目录在成功、提取失败、ASR 失败及超时后为空；进程测试验证超时和中断后子进程退出；真实冒烟核对源样本哈希 |
| T09 | 通过 | 浏览器三次下载逐字节一致，网络跟踪始终只有 1 次转写 POST，真实日志只有 1 次 ASR HTTP 200 |

真实轮次 `20261228T080514300Z-b5d6d689-1`。下载的原始稿保留在工作区的 `scripts/.work/20261228T080514300Z-b5d6d689/round-1/downloads/1/transcript.txt`。原始数字见 [raw.csv](raw.csv)。

## V0.1 审查修复回归

复测构建 `v0.1.0-jar-c9674afb0b7782cb` 的 36 项 JUnit 测试全部通过。T06 新增本机 HTTP 替身用例，验证百炼返回 `finish_reason: length` 时，应用响应 502 `ASR_TRUNCATED`，无文稿返回且仅调用一次上游。

T05 浏览器冒烟以合成视频的实际字节数作为文件上限。超限文件在发送 POST 前被拦截，恰好达到上限的样本转写成功，三次下载内容一致。后端 HTTP 冒烟仍独立验证文件和请求超限都返回 413。本机复测证据位于 `scripts/.work/smoke-f26e55d30f26484b83fd7af90daca752/` 和 `scripts/.work/20261228T082856478Z-b9797dff/`。这次回归使用模拟 ASR 和本机 HTTP 替身，[raw.csv](raw.csv) 记录的是此前的性能基线。

## 10 GiB、2 小时配置下的 7 GB 上传实测

使用构建 `v0.1.0-jar-a2d79f21dbcf68cb`，浏览器从本机向运行于 F 盘的 LongScript 完整上传 `samples/sample_7GB.mp4`。应用文件上限为 10 GiB，multipart 请求上限为 10 GiB + 5 MiB，视频时长上限为 2 小时。摄入样本原始大小为 7,572,580,632 字节，实际时长为 3,519.0435 秒。

| 指标 | 本次实测 |
|---|---:|
| 浏览器上传 | 91.217 秒 |
| 服务端复制与视频探测 | 15.808 秒 |
| FFmpeg 提取与 MP3 探测 | 12.667 秒 |
| HTTP 总耗时 | 119.762 秒 |
| 提取音频 | 28,153,025 字节，3,518.976 秒 |
| 临时文件合计大小的采样峰值 | 14.11 GiB |
| 请求结束后残留临时目录或文件 | 0 |

真实 ASR 适配器在连接上游前返回 422 `ASR_AUDIO_TOO_LONG`。浏览器显示错误并恢复操作。该 MP3 超出百炼同步接口的 5 分钟限制，编码后的体积也超过 10 MB。本次试验使用本机地址配置适配器，百炼调用数和费用均为零。[百炼输入约束](https://help.aliyun.com/zh/model-studio/non-realtime-speech-recognition-user-guide)

另行发送声明长度比请求上限多 1 字节的请求头，应用在接收正文前返回 413 `FILE_TOO_LARGE`。浏览器及服务端证据位于 `scripts/.work/large-limits-20261228T120434761Z/`。这次用单个 7 GB 样本验证同步上传和音频提取，10 GiB 与 2 小时输入边界未做完整传输测试。

本次计时取自浏览器 JSON 和服务端阶段日志。监控脚本在浏览器写出结果后未能确认辅助进程的退出码，未采集本轮 JVM 峰值。36 项 JUnit 测试和小样本 HTTP、Edge 冒烟通过，后者证据位于 `scripts/.work/smoke-4e7544ee13f549c8a6b481a54754f872/`。

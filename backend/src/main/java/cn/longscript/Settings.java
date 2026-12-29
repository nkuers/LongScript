package cn.longscript;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("longscript")
record Settings(
        Duration maxDuration, Path workDirectory, String ffmpeg, String ffprobe,
        Duration probeTimeout, Duration extractTimeout, boolean asrMock, String asrEndpoint,
        String asrModel, Duration asrConnectTimeout, Duration asrResponseTimeout, boolean benchmarkSha256) {
}

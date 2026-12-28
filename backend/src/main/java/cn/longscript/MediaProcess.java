package cn.longscript;

import static cn.longscript.TranscriptionException.ErrorCode.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
class MediaProcess {
    private static final Logger log = LoggerFactory.getLogger(MediaProcess.class);
    private static final int OUTPUT_LIMIT = 64 * 1024;
    private static final int ERROR_LIMIT = 2048;

    byte[] run(List<String> command, Path directory, Duration timeout) {
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile());
            builder.environment().remove("DASHSCOPE_API_KEY");
            process = builder.start();
        } catch (IOException | SecurityException e) {
            throw new TranscriptionException(MEDIA_TOOL_UNAVAILABLE);
        }

        long started = System.nanoTime();
        FutureTask<byte[]> stdout = capture(process.getInputStream(), OUTPUT_LIMIT);
        FutureTask<byte[]> stderr = capture(process.getErrorStream(), ERROR_LIMIT);
        try {
            process.getOutputStream().close();
            if (!process.waitFor(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new TimeoutException();
            }
            byte[] output = stdout.get(remaining(timeout, started), TimeUnit.NANOSECONDS);
            byte[] error = stderr.get(remaining(timeout, started), TimeUnit.NANOSECONDS);
            if (process.exitValue() != 0) {
                log.info("media_process_exit={} captured_stderr_bytes={}", process.exitValue(), error.length);
                throw new TranscriptionException(INVALID_MEDIA);
            }
            return output;
        } catch (TimeoutException e) {
            throw new TranscriptionException(PROCESS_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TranscriptionException(PROCESS_INTERRUPTED);
        } catch (ExecutionException | IOException e) {
            throw new TranscriptionException(INVALID_MEDIA);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.onExit().completeOnTimeout(process, 5, TimeUnit.SECONDS).join();
            }
            stdout.cancel(true);
            stderr.cancel(true);
        }
    }

    private static FutureTask<byte[]> capture(InputStream pipe, int limit) {
        FutureTask<byte[]> task = new FutureTask<>(() -> {
            try (pipe; var captured = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int read;
                while ((read = pipe.read(buffer)) != -1) {
                    captured.write(buffer, 0, Math.min(read, limit - captured.size()));
                }
                return captured.toByteArray();
            }
        });
        Thread.startVirtualThread(task);
        return task;
    }

    private static long remaining(Duration timeout, long started) {
        return Math.max(0, timeout.toNanos() - (System.nanoTime() - started));
    }
}

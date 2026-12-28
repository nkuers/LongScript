package cn.longscript;

import static cn.longscript.DashScopeAsrClientTest.assertError;
import static cn.longscript.TranscriptionException.ErrorCode.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MediaProcessTest {
    @TempDir Path directory;
    private final MediaProcess process = new MediaProcess();

    @Test
    void drainsBothPipesCapsOutputAndRejectsNonzeroExit() throws Exception {
        byte[] output = process.run(command("many"), directory, Duration.ofSeconds(8));
        assertThat(output).hasSize(64 * 1024);
        assertError(INVALID_MEDIA, () -> process.run(command("fail"), directory, Duration.ofSeconds(8)));
    }

    @Test
    void missingExecutableIsDistinguished() {
        assertError(MEDIA_TOOL_UNAVAILABLE,
                () -> process.run(List.of(directory.resolve("missing-tool").toString()), directory, Duration.ofSeconds(2)));
    }

    @Test
    void timeoutKillsStartedProcess() throws Exception {
        assertError(PROCESS_TIMEOUT, () -> process.run(command("wait"), directory, Duration.ofSeconds(2)));
        assertChildStopped();
    }

    @Test
    void interruptKillsChildAndPreservesInterruptFlag() throws Exception {
        FutureTask<Boolean> result = new FutureTask<>(() -> {
            assertError(PROCESS_INTERRUPTED, () -> process.run(command("wait"), directory, Duration.ofSeconds(20)));
            return Thread.currentThread().isInterrupted();
        });
        Thread worker = Thread.startVirtualThread(result);
        Path marker = directory.resolve("pid.txt");
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (!Files.exists(marker) && !result.isDone() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        worker.interrupt();
        assertThat(result.get(6, TimeUnit.SECONDS)).isTrue();
        assertChildStopped();
    }

    private List<String> command(String action) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classes = Path.of(Child.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        return List.of(java, "-cp", classes, Child.class.getName(), action);
    }

    private void assertChildStopped() throws Exception {
        long pid = Long.parseLong(Files.readString(directory.resolve("pid.txt")));
        assertThat(ProcessHandle.of(pid).filter(ProcessHandle::isAlive)).isEmpty();
    }

    public static class Child {
        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "many" -> {
                    System.out.write(new byte[200_000]);
                    System.err.write(new byte[200_000]);
                }
                case "fail" -> System.exit(2);
                case "wait" -> {
                    Files.writeString(Path.of("pid.txt"), Long.toString(ProcessHandle.current().pid()));
                    Thread.sleep(60_000);
                }
                default -> System.exit(3);
            }
        }
    }
}

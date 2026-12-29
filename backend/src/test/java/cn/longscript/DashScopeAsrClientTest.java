package cn.longscript;

import static cn.longscript.TranscriptionException.ErrorCode.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DashScopeAsrClientTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> method = new AtomicReference<>();
    private HttpServer upstream;
    private boolean started;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private Path audio;

    @BeforeEach
    void prepareAudioAndServer() throws IOException {
        audio = Files.write(directory.resolve("audio.mp3"), new byte[]{1, 2, 3});
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(executor);
    }

    @AfterEach
    void release() {
        upstream.stop(0);
        executor.shutdownNow();
        http.close();
    }

    @Test
    void sendsOneCompatiblePostAndPreservesText() throws IOException {
        respond(200, "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"开头\\n中文测试。\"}}]}", 0);
        assertThat(client("fixture-key", Duration.ofSeconds(3)).transcribe(audio, 1)).isEqualTo("开头\n中文测试。");
        var body = json.readTree(requestBody.get());
        assertThat(method.get()).isEqualTo("POST");
        assertThat(authorization.get()).isEqualTo("Bearer fixture-key");
        assertThat(body.path("model").asText()).isEqualTo("qwen3-asr-flash");
        assertThat(body.path("stream").isBoolean()).isTrue();
        assertThat(body.path("stream").booleanValue()).isFalse();
        assertThat(body.path("messages").size()).isOne();
        assertThat(body.at("/messages/0/role").asText()).isEqualTo("user");
        assertThat(body.at("/messages/0/content/0/type").asText()).isEqualTo("input_audio");
        assertThat(body.at("/messages/0/content/0/input_audio/data").asText()).isEqualTo("data:audio/mpeg;base64,AQID");
        assertThat(requests.get()).isOne();
    }

    @ParameterizedTest
    @CsvSource({"401,ASR_AUTH_FAILED", "403,ASR_AUTH_FAILED", "429,ASR_RATE_LIMITED", "500,ASR_ERROR", "504,ASR_TIMEOUT", "302,ASR_ERROR"})
    void safeStatusMappingWithoutRetry(int status, TranscriptionException.ErrorCode expected) {
        respond(status, "private upstream diagnostic", 0);
        assertError(expected, () -> client("fixture-key", Duration.ofSeconds(3)).transcribe(audio, 1));
        assertThat(requests.get()).isOne();
    }

    @Test
    void rejectsTruncatedTextWithoutRetry() {
        respond(200, """
                {"choices":[{"finish_reason":"length","message":{"content":"这是一段尚未完成的文字"}}]}
                """, 0);
        assertError(ASR_TRUNCATED, () -> client("fixture-key", Duration.ofSeconds(3)).transcribe(audio, 1));
        assertThat(requests.get()).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\"finish_reason\":null,", "\"finish_reason\":\"unknown\","})
    void rejectsUnconfirmedCompletion(String finishReasonField) {
        respond(200, """
                {"choices":[{%s"message":{"content":"已经返回了一段文字"}}]}
                """.formatted(finishReasonField), 0);
        assertError(ASR_ERROR, () -> client("fixture-key", Duration.ofSeconds(3)).transcribe(audio, 1));
        assertThat(requests.get()).isOne();
    }

    @Test
    void distinguishesMalformedResponseMissingTextAndEmptySpeech() {
        respond(200, "not JSON", 0);
        assertError(ASR_ERROR, () -> client("fixture-key", Duration.ofSeconds(3)).transcribe(audio, 1));
        upstream.removeContext("/chat/completions");
        respond(200, "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{}}]}", 0);
        assertError(ASR_ERROR, () -> client("fixture-key", Duration.ofSeconds(3)).transcribe(audio, 1));
        upstream.removeContext("/chat/completions");
        respond(200, "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"  \\n\"}}]}", 0);
        assertError(NO_SPEECH, () -> client("fixture-key", Duration.ofSeconds(3)).transcribe(audio, 1));
        assertThat(requests.get()).isEqualTo(3);
    }

    @Test
    void timesOutWhileReadingBodyAndDoesNotRetry() {
        respond(200, "slow body", 3_000);
        assertError(ASR_TIMEOUT, () -> client("fixture-key", Duration.ofMillis(900)).transcribe(audio, 1));
        assertThat(requests.get()).isOne();
    }

    @Test
    void missingKeyAndOversizedAudioNeverReachUpstream() throws IOException {
        respond(200, "", 0);
        assertError(ASR_NOT_CONFIGURED, () -> client(null, Duration.ofSeconds(1)).transcribe(audio, 1));
        var configured = client("fixture-key", Duration.ofSeconds(1));
        assertError(ASR_AUDIO_TOO_LONG, () -> configured.transcribe(audio, 300.01));
        Files.write(audio, new byte[7_500_000]);
        assertError(AUDIO_TOO_LARGE, () -> configured.transcribe(audio, 1));
        Files.write(audio, new byte[0]);
        assertError(INVALID_MEDIA, () -> configured.transcribe(audio, 1));
        assertThat(requests.get()).isZero();
    }

    @Test
    void mapsNetworkFailure() {
        upstream.createContext("/chat/completions", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
            }
        });
        upstream.start();
        assertError(ASR_NETWORK_ERROR, () -> client("fixture-key", Duration.ofSeconds(3)).transcribe(audio, 1));
        assertThat(requests.get()).isOne();
    }

    private DashScopeAsrClient client(String key, Duration timeout) {
        return new DashScopeAsrClient(http, json,
                URI.create("http://127.0.0.1:" + upstream.getAddress().getPort() + "/chat/completions"),
                "qwen3-asr-flash", key, timeout);
    }

    private void respond(int status, String body, long delayMillis) {
        upstream.createContext("/chat/completions", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                method.set(exchange.getRequestMethod());
                requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] payload = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, payload.length);
                Thread.sleep(delayMillis);
                exchange.getResponseBody().write(payload);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        if (!started) {
            upstream.start();
            started = true;
        }
    }

    static void assertError(TranscriptionException.ErrorCode code, ThrowingCallable action) {
        assertThatExceptionOfType(TranscriptionException.class).isThrownBy(action)
                .satisfies(e -> assertThat(e.code).isEqualTo(code));
    }
}

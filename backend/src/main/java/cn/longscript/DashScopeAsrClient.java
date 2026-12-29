package cn.longscript;

import static cn.longscript.TranscriptionException.ErrorCode.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class DashScopeAsrClient implements AsrClient {
    private static final Logger log = LoggerFactory.getLogger(DashScopeAsrClient.class);
    private static final String DATA_PREFIX = "data:audio/mpeg;base64,";
    private static final long DATA_LIMIT = 10_000_000;
    private static final int MAX_AUDIO_SECONDS = 300;

    private final HttpClient http;
    private final ObjectMapper json;
    private final URI endpoint;
    private final String model;
    private final String key;
    private final Duration timeout;

    DashScopeAsrClient(HttpClient http, ObjectMapper json, URI endpoint, String model, String key, Duration timeout) {
        this.http = http;
        this.json = json;
        this.endpoint = endpoint;
        this.model = model;
        this.key = key;
        this.timeout = timeout;
    }

    @Override
    public String transcribe(Path audio, double audioDuration) {
        if (endpoint == null || model.isBlank() || key == null || key.isBlank()) {
            throw new TranscriptionException(ASR_NOT_CONFIGURED);
        }
        if (audioDuration > MAX_AUDIO_SECONDS) {
            throw new TranscriptionException(ASR_AUDIO_TOO_LONG);
        }
        HttpRequest request;
        try {
            long size = Files.size(audio);
            if (size == 0) {
                throw new TranscriptionException(INVALID_MEDIA);
            }
            if (size > DATA_LIMIT || DATA_PREFIX.length() + 4 * ((size + 2) / 3) > DATA_LIMIT) {
                throw new TranscriptionException(AUDIO_TOO_LARGE);
            }
            String data = DATA_PREFIX + Base64.getEncoder().encodeToString(Files.readAllBytes(audio));
            byte[] body = json.writeValueAsBytes(Map.of(
                    "model", model, "stream", false,
                    "messages", List.of(Map.of("role", "user", "content", List.of(
                            Map.of("type", "input_audio", "input_audio", Map.of("data", data)))))));
            request = HttpRequest.newBuilder(endpoint)
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + key.strip())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
        } catch (IllegalArgumentException e) {
            throw new TranscriptionException(ASR_NOT_CONFIGURED);
        } catch (IOException e) {
            throw new TranscriptionException(INTERNAL_ERROR);
        }
        CompletableFuture<HttpResponse<byte[]>> pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            HttpResponse<byte[]> response = pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            int status = response.statusCode();
            log.info("asr_http_status={}", status);
            if (status == 401 || status == 403) {
                throw new TranscriptionException(ASR_AUTH_FAILED);
            }
            if (status == 429) {
                throw new TranscriptionException(ASR_RATE_LIMITED);
            }
            if (status == 408 || status == 504) {
                throw new TranscriptionException(ASR_TIMEOUT);
            }
            if (status != 200) {
                throw new TranscriptionException(ASR_ERROR);
            }
            JsonNode document = json.readTree(response.body());
            if (document == null) {
                throw new TranscriptionException(ASR_ERROR);
            }
            JsonNode choice = document.path("choices").path(0);
            String finishReason = choice.path("finish_reason").asText();
            if ("length".equals(finishReason)) {
                throw new TranscriptionException(ASR_TRUNCATED);
            }
            if (!"stop".equals(finishReason)) {
                throw new TranscriptionException(ASR_ERROR);
            }
            JsonNode content = choice.path("message").path("content");
            if (!content.isTextual()) {
                throw new TranscriptionException(ASR_ERROR);
            }
            if (content.textValue().isBlank()) {
                throw new TranscriptionException(NO_SPEECH);
            }
            return content.textValue();
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new TranscriptionException(ASR_TIMEOUT);
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new TranscriptionException(PROCESS_INTERRUPTED);
        } catch (ExecutionException e) {
            log.info("asr_transport_failure={}", e.getCause().getClass().getSimpleName());
            throw new TranscriptionException(e.getCause() instanceof HttpTimeoutException ? ASR_TIMEOUT : ASR_NETWORK_ERROR);
        } catch (IOException e) {
            throw new TranscriptionException(ASR_ERROR);
        }
    }
}

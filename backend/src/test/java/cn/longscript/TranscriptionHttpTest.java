package cn.longscript;

import static cn.longscript.TranscriptionException.ErrorCode.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.servlet.multipart.max-file-size=1KB",
        "spring.servlet.multipart.max-request-size=1600B",
        "longscript.max-duration=2s"
})
class TranscriptionHttpTest {
    private static final Path WORK = temporaryRoot();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @MockitoBean MediaProcess tools;
    @MockitoBean AsrClient asr;
    private final List<Path> workPaths = new ArrayList<>();
    private final List<String> audioContents = new ArrayList<>();

    @DynamicPropertySource
    static void workDirectory(DynamicPropertyRegistry registry) {
        registry.add("longscript.work-directory", WORK::toString);
    }

    @BeforeEach
    void mediaTools() {
        when(tools.run(any(), any(), any())).thenAnswer(call -> {
            List<String> arguments = call.getArgument(0);
            Path outputOrInput = Path.of(arguments.getLast());
            Path workingDirectory = call.getArgument(1);
            if (outputOrInput.getFileName().toString().equals("input.mp4")) {
                workPaths.add(workingDirectory);
                return switch (Files.readString(outputOrInput)) {
                    case "no-audio" -> probe("1.5", false, "isom");
                    case "long" -> probe("2.25", true, "isom");
                    case "quicktime" -> probe("1.5", true, "qt  ");
                    case "corrupt" -> throw new TranscriptionException(INVALID_MEDIA);
                    case "missing-tool" -> throw new TranscriptionException(MEDIA_TOOL_UNAVAILABLE);
                    default -> probe("1.5", true, "isom");
                };
            }
            if (arguments.contains("-show_entries")) {
                return "1.512\n".getBytes(StandardCharsets.UTF_8);
            }
            String input = Files.readString(workingDirectory.resolve("input.mp4"));
            Files.writeString(outputOrInput, input);
            if (input.equals("extract-failure")) {
                throw new TranscriptionException(INVALID_MEDIA);
            }
            if (input.equals("extract-timeout")) {
                throw new TranscriptionException(PROCESS_TIMEOUT);
            }
            return new byte[0];
        });
        when(asr.transcribe(any(), anyDouble())).thenAnswer(call -> {
            Path audio = call.getArgument(0);
            String content = Files.readString(audio);
            audioContents.add(content);
            return switch (content) {
                case "no-key" -> throw new TranscriptionException(ASR_NOT_CONFIGURED);
                case "rate-limit" -> throw new TranscriptionException(ASR_RATE_LIMITED);
                case "empty-result" -> throw new TranscriptionException(NO_SPEECH);
                case "asr-timeout" -> throw new TranscriptionException(ASR_TIMEOUT);
                case "truncated" -> throw new TranscriptionException(ASR_TRUNCATED);
                case "asr-error" -> throw new TranscriptionException(ASR_ERROR);
                default -> "【模拟】中文\n" + content;
            };
        });
    }

    @AfterEach
    void requestDirectoriesAreCleaned() throws IOException {
        try (var directories = Files.list(WORK)) {
            assertThat(directories.toList()).isEmpty();
        }
    }

    @AfterAll
    static void release() throws IOException {
        HTTP.close();
        Files.delete(WORK);
    }

    @Test
    void servesChinesePageAndMode() throws Exception {
        assertThat(get("/").body()).contains("视频转文字", "开始转写", "下载 TXT");
        assertThat(json.readTree(get("/api/config").body()).path("maxFileBytes").asLong()).isEqualTo(1024);
    }

    @Test
    void rejectsMissingEmptyMultipleAndWrongFieldBeforeAsr() throws Exception {
        assertResponse(post(), 400, "INVALID_FILE");
        assertResponse(post(upload("same.mp4", "")), 400, "INVALID_FILE");
        assertResponse(post(upload("same.mp4", "one"), upload("same.mp4", "two")), 400, "INVALID_FILE");
        assertResponse(post(new Upload("other", "test.mp4", "video/mp4", new byte[]{1})), 400, "INVALID_FILE");
        assertResponse(post(upload("test.avi", "one")), 400, "INVALID_FILE");
        assertResponse(post(new Upload("file", "test.mp4", "text/plain", new byte[]{1})), 400, "INVALID_FILE");
        verifyNoInteractions(asr, tools);
    }

    @ParameterizedTest
    @CsvSource({"no-audio,NO_AUDIO", "corrupt,INVALID_MEDIA", "quicktime,INVALID_MEDIA", "long,TOO_LONG"})
    void rejectsInvalidMediaBeforeAsr(String source, String code) throws Exception {
        assertResponse(post(upload("test.mp4", source)), 422, code);
        verifyNoInteractions(asr);
    }

    @Test
    void frameworkRejectsFileAndRequestSizeLimitsBeforeAsr() throws Exception {
        assertResponse(post(upload("test.mp4", "a".repeat(1300))), 413, "FILE_TOO_LARGE");
        assertResponse(post(upload("test.mp4", "a".repeat(800)), upload("b.mp4", "b".repeat(800))), 413, "FILE_TOO_LARGE");
        verifyNoInteractions(asr, tools);
    }

    @ParameterizedTest
    @CsvSource({"missing-tool,503,MEDIA_TOOL_UNAVAILABLE", "no-key,503,ASR_NOT_CONFIGURED",
            "rate-limit,502,ASR_RATE_LIMITED", "extract-timeout,504,PROCESS_TIMEOUT",
            "asr-timeout,504,ASR_TIMEOUT", "empty-result,422,NO_SPEECH",
            "extract-failure,422,INVALID_MEDIA", "truncated,502,ASR_TRUNCATED", "asr-error,502,ASR_ERROR"})
    void distinguishesFailuresCleansAndAcceptsNextRequest(String source, int status, String code) throws Exception {
        assertResponse(post(upload("test.mp4", source)), status, code);
        assertThat(post(upload("test.mp4", "recovery")).statusCode()).isEqualTo(200);
        assertThat(audioContents.stream().filter(source::equals).count()).isLessThanOrEqualTo(1);
    }

    @Test
    void sameNamesNeverOverwriteAndSourceIsUnaffected() throws Exception {
        Path source = Files.createTempFile("longscript-source-", ".mp4");
        try {
            Files.writeString(source, "first");
            HttpResponse<String> first = post(new Upload("file", "../same.mp4", "video/mp4", Files.readAllBytes(source)));
            HttpResponse<String> second = post(upload("../same.mp4", "second"));
            assertThat(first.statusCode()).isEqualTo(200);
            assertThat(second.statusCode()).isEqualTo(200);
            assertThat(json.readTree(first.body()).path("text").asText()).isEqualTo("【模拟】中文\nfirst");
            assertThat(json.readTree(second.body()).path("text").asText()).isEqualTo("【模拟】中文\nsecond");
            assertThat(json.readTree(first.body()).path("fileName").asText()).isEqualTo("transcript.txt");
            assertThat(first.headers().firstValue("Server-Timing").orElseThrow()).contains("save_probe;", "extract;", "asr;");
            assertThat(first.headers().firstValue("X-Audio-Bytes")).contains("5");
            assertThat(workPaths).doesNotHaveDuplicates().allMatch(path -> !Files.exists(path));
            assertThat(Files.readString(source)).isEqualTo("first");
            assertResponse(post(upload("same.mp4", "corrupt")), 422, "INVALID_MEDIA");
            assertThat(audioContents).containsExactly("first", "second");
        } finally {
            Files.delete(source);
        }
    }

    private void assertResponse(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        var body = json.readTree(response.body());
        assertThat(body.path("code").asText()).isEqualTo(code);
        assertThat(body.path("message").asText()).containsPattern("[\\p{IsHan}]");
        assertThat(body.has("text")).isFalse();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(base(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(Upload... uploads) throws Exception {
        String boundary = "LongScriptTestBoundary";
        var body = new ByteArrayOutputStream();
        for (Upload upload : uploads) {
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + upload.field()
                    + "\"; filename=\"" + upload.name() + "\"\r\nContent-Type: " + upload.type()
                    + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(upload.data());
            body.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(base("/api/transcriptions"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI base(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static Upload upload(String name, String value) {
        return new Upload("file", name, "video/mp4", value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] probe(String duration, boolean audio, String brand) {
        return """
                {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","duration":"%s","tags":{"major_brand":"%s"}},
                 "streams":[{"codec_type":"video","codec_name":"h264"}%s]}
                """.formatted(duration, brand, audio ? ",{\"codec_type\":\"audio\",\"codec_name\":\"aac\"}" : "")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static Path temporaryRoot() {
        try {
            return Files.createTempDirectory("longscript-http-");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    record Upload(String field, String name, String type, byte[] data) {}
}

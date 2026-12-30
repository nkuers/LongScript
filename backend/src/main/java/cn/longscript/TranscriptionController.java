package cn.longscript;

import static cn.longscript.TranscriptionException.ErrorCode.*;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;
import static org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE;

import cn.longscript.upload.UploadService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.web.servlet.MultipartProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

@RestController
class TranscriptionController {
    private static final Logger log = LoggerFactory.getLogger(TranscriptionController.class);
    private static final Set<String> MP4_TYPES = Set.of("video/mp4", "application/mp4", "application/octet-stream");
    private final Settings settings;
    private final MultipartProperties multipart;
    private final TranscriptionService service;
    private final ObjectProvider<UploadService> upload;

    TranscriptionController(Settings settings, MultipartProperties multipart, TranscriptionService service,
                            ObjectProvider<UploadService> upload) {
        this.settings = settings;
        this.multipart = multipart;
        this.service = service;
        this.upload = upload;
    }

    @GetMapping(value = "/api/config", produces = APPLICATION_JSON_VALUE)
    Config config() {
        var enabled = upload.getIfAvailable();
        return new Config(settings.asrMock() ? "mock" : "real", multipart.getMaxFileSize().toBytes(),
                settings.maxDuration().toSeconds(),
                enabled == null ? UploadService.UploadConfig.disabled() : enabled.config());
    }

    @PostMapping(value = "/api/transcriptions", consumes = MULTIPART_FORM_DATA_VALUE, produces = APPLICATION_JSON_VALUE)
    Transcript transcribe(HttpServletRequest request, HttpServletResponse response) {
        TranscriptionService.Measurement measurement = new TranscriptionService.Measurement();
        String result = "INTERNAL_ERROR";
        try {
            String text = service.transcribe(validate(request), measurement);
            result = "OK";
            return new Transcript(text, "transcript.txt");
        } catch (TranscriptionException e) {
            result = e.code.name();
            throw e;
        } finally {
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("X-Request-Id", measurement.id);
            if (!measurement.serverTiming().isEmpty()) {
                response.setHeader("Server-Timing", measurement.serverTiming());
            }
            if (measurement.duration != null) {
                response.setHeader("X-Video-Duration-Seconds", measurement.duration.toString());
            }
            if (measurement.videoSha256 != null) {
                response.setHeader("X-Benchmark-Video-Sha256", measurement.videoSha256);
            }
            if (measurement.audioBytes != null) {
                response.setHeader("X-Audio-Bytes", measurement.audioBytes.toString());
                response.setHeader("X-Audio-Duration-Seconds", measurement.audioDuration.toString());
            }
            log.info("request_id={} mode={} result={} video_bytes={} duration_s={} audio_bytes={} audio_duration_s={} timing={}",
                    measurement.id, config().mode(), result, measurement.videoBytes,
                    measurement.duration, measurement.audioBytes, measurement.audioDuration, measurement.serverTiming());
        }
    }

    private Part validate(HttpServletRequest request) {
        Collection<Part> parts;
        try {
            parts = request.getParts();
        } catch (IllegalStateException e) {
            throw new TranscriptionException(FILE_TOO_LARGE);
        } catch (ServletException | IOException e) {
            throw new TranscriptionException(INVALID_FILE);
        }
        if (parts.size() != 1) {
            throw new TranscriptionException(INVALID_FILE);
        }
        Part file = parts.iterator().next();
        String name = file.getSubmittedFileName();
        String mime = file.getContentType();
        if (!"file".equals(file.getName()) || file.getSize() == 0 || name == null
                || !name.toLowerCase(Locale.ROOT).endsWith(".mp4")
                || (mime != null && !mime.isBlank() && !MP4_TYPES.contains(mime.toLowerCase(Locale.ROOT)))) {
            throw new TranscriptionException(INVALID_FILE);
        }
        if (file.getSize() > multipart.getMaxFileSize().toBytes()) {
            throw new TranscriptionException(FILE_TOO_LARGE);
        }
        return file;
    }

    record Config(String mode, long maxFileBytes, long maxDurationSeconds, UploadService.UploadConfig upload) {}
    record Transcript(String text, String fileName) {}
}

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(TranscriptionException.class)
    ResponseEntity<ErrorBody> transcription(TranscriptionException e) {
        return error(e.code);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ErrorBody> tooLarge() {
        return error(FILE_TOO_LARGE);
    }

    @ExceptionHandler({MultipartException.class, HttpMediaTypeNotSupportedException.class})
    ResponseEntity<ErrorBody> invalidFile() {
        return error(INVALID_FILE);
    }

    private ResponseEntity<ErrorBody> error(TranscriptionException.ErrorCode code) {
        return ResponseEntity.status(code.status).header("Cache-Control", "no-store")
                .body(new ErrorBody(code.name(), code.message));
    }

    record ErrorBody(String code, String message) {}
}

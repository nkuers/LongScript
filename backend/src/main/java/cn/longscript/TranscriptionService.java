package cn.longscript;

import static cn.longscript.TranscriptionException.ErrorCode.INTERNAL_ERROR;

import jakarta.servlet.http.Part;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class TranscriptionService {
    private static final Logger log = LoggerFactory.getLogger(TranscriptionService.class);
    private final Settings settings;
    private final MediaProbe probe;
    private final AudioExtractor extractor;
    private final AsrClient asr;

    TranscriptionService(Settings settings, MediaProbe probe, AudioExtractor extractor, AsrClient asr) {
        this.settings = settings;
        this.probe = probe;
        this.extractor = extractor;
        this.asr = asr;
    }

    String transcribe(Part file, Measurement measurement) {
        return transcribe(video -> save(file, video), measurement, settings.asrMock() && settings.benchmarkSha256());
    }

    public StoredTranscript transcribeStored(Supplier<InputStream> source, long expectedBytes) {
        Measurement measurement = new Measurement();
        String result = "INTERNAL_ERROR";
        try {
            String text = transcribe(video -> saveObject(source, video, expectedBytes), measurement, false);
            result = "OK";
            return new StoredTranscript(text, "transcript.txt", measurement.videoBytes, measurement.save,
                    measurement.videoBytes + measurement.audioBytes);
        } catch (TranscriptionException e) {
            result = e.code.name();
            throw e;
        } finally {
            log.info("request_id={} source=object mode={} result={} video_bytes={} audio_bytes={} timing={}",
                    measurement.id, settings.asrMock() ? "mock" : "real", result, measurement.videoBytes,
                    measurement.audioBytes, measurement.serverTiming());
        }
    }

    private String transcribe(VideoSource source, Measurement measurement, boolean benchmarkSha256) {
        Path directory = null;
        Path video = null;
        Path audio = null;
        long start = System.nanoTime();
        try {
            try {
                directory = Files.createTempDirectory(settings.workDirectory().toAbsolutePath(), "longscript-");
                video = directory.resolve("input.mp4");
                audio = directory.resolve("audio.mp3");
                try {
                    measurement.videoBytes = source.save(video);
                } finally {
                    measurement.save = elapsed(start);
                }
                if (benchmarkSha256) {
                    measurement.videoSha256 = sha256(video);
                }
                long probeStarted = System.nanoTime();
                try {
                    measurement.duration = probe.probe(video);
                } finally {
                    measurement.probe = elapsed(probeStarted);
                }
            } finally {
                measurement.saveProbe = elapsed(start);
            }
            start = System.nanoTime();
            try {
                AudioExtractor.ExtractedAudio extracted = extractor.extract(video, audio);
                measurement.audioBytes = extracted.bytes();
                measurement.audioDuration = extracted.duration();
            } finally {
                measurement.extract = elapsed(start);
            }
            start = System.nanoTime();
            try {
                return asr.transcribe(audio, measurement.audioDuration);
            } finally {
                measurement.asr = elapsed(start);
            }
        } catch (IOException e) {
            log.warn("request_id={} storage_failure={}", measurement.id, e.getClass().getSimpleName());
            throw new TranscriptionException(INTERNAL_ERROR);
        } finally {
            boolean cleaned = delete(audio) & delete(video) & delete(directory);
            if (!cleaned) {
                log.warn("request_id={} request_cleanup_failed", measurement.id);
            }
        }
    }

    static long save(Part file, Path video) throws IOException {
        long expected = file.getSize();
        file.write(video.toAbsolutePath().normalize().toString());
        if (!Files.isRegularFile(video) || Files.size(video) != expected) {
            throw new IOException("Uploaded file length changed during save");
        }
        return expected;
    }

    private static long saveObject(Supplier<InputStream> supplier, Path video, long expected) throws IOException {
        long total = 0;
        try (var source = supplier.get(); var target = Files.newOutputStream(video)) {
            byte[] buffer = new byte[256 * 1024];
            for (int read; (read = source.read(buffer)) != -1; ) {
                total += read;
                if (total > expected) {
                    throw new IOException("Object exceeded its verified length");
                }
                target.write(buffer, 0, read);
            }
        }
        if (total != expected) {
            throw new IOException("Object length changed");
        }
        return total;
    }

    @FunctionalInterface
    private interface VideoSource {
        long save(Path path) throws IOException;
    }

    public record StoredTranscript(String text, String fileName, long downloadBytes, double downloadMs,
                                   long temporaryBytes) {}

    private static String sha256(Path video) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(video), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Missing SHA-256", e);
        }
    }

    private static boolean delete(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                return false;
            }
        }
        return true;
    }

    private static double elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000.0;
    }

    static final class Measurement {
        final String id = UUID.randomUUID().toString();
        Long videoBytes;
        String videoSha256;
        Double duration;
        Long audioBytes;
        Double audioDuration;
        Double saveProbe;
        Double save;
        Double probe;
        Double extract;
        Double asr;

        String serverTiming() {
            var timings = new java.util.ArrayList<String>();
            add(timings, "save_probe", saveProbe);
            add(timings, "save", save);
            add(timings, "probe", probe);
            add(timings, "extract", extract);
            add(timings, "asr", asr);
            return String.join(", ", timings);
        }

        private static void add(java.util.List<String> timings, String stage, Double duration) {
            if (duration != null) {
                timings.add(String.format(Locale.ROOT, "%s;dur=%.3f", stage, duration));
            }
        }
    }
}

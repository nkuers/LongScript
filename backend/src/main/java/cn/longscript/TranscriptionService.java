package cn.longscript;

import static cn.longscript.TranscriptionException.ErrorCode.INTERNAL_ERROR;

import jakarta.servlet.http.Part;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
class TranscriptionService {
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
        Path directory = null;
        Path video = null;
        Path audio = null;
        long start = System.nanoTime();
        try {
            try {
                directory = Files.createTempDirectory(settings.workDirectory().toAbsolutePath(), "longscript-");
                video = directory.resolve("input.mp4");
                audio = directory.resolve("audio.mp3");
                try (var input = file.getInputStream()) {
                    measurement.videoBytes = Files.copy(input, video);
                }
                measurement.duration = probe.probe(video);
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
        Double duration;
        Long audioBytes;
        Double audioDuration;
        Double saveProbe;
        Double extract;
        Double asr;

        String serverTiming() {
            var timings = new java.util.ArrayList<String>();
            add(timings, "save_probe", saveProbe);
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

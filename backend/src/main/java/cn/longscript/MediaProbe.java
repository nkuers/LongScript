package cn.longscript;

import static cn.longscript.TranscriptionException.ErrorCode.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
class MediaProbe {
    private final Settings settings;
    private final MediaProcess process;
    private final ObjectMapper json;

    MediaProbe(Settings settings, MediaProcess process, ObjectMapper json) {
        this.settings = settings;
        this.process = process;
        this.json = json;
    }

    double probe(Path video) {
        byte[] output = process.run(List.of(settings.ffprobe(), "-v", "error", "-protocol_whitelist", "file",
                "-f", "mov", "-show_entries",
                "format=format_name,duration:format_tags=major_brand:stream=codec_type,codec_name:stream_disposition=attached_pic",
                "-of", "json", video.toString()), video.getParent(), settings.probeTimeout());
        try {
            JsonNode media = json.readTree(output);
            JsonNode format = media.path("format");
            String brand = format.path("tags").path("major_brand").asText().strip();
            double duration = format.path("duration").asDouble(Double.NaN);
            if (!List.of(format.path("format_name").asText().split(",")).contains("mp4")
                    || brand.isEmpty() || brand.equals("qt") || brand.startsWith("3g")
                    || !Double.isFinite(duration) || duration <= 0) {
                throw new TranscriptionException(INVALID_MEDIA);
            }
            boolean videoFound = false;
            boolean audioFound = false;
            for (JsonNode stream : media.path("streams")) {
                String codec = stream.path("codec_name").asText();
                String type = stream.path("codec_type").asText();
                videoFound |= "video".equals(type) && !codec.isBlank()
                        && stream.path("disposition").path("attached_pic").asInt() == 0;
                audioFound |= "audio".equals(type);
            }
            if (!videoFound) {
                throw new TranscriptionException(INVALID_MEDIA);
            }
            if (duration > settings.maxDuration().toNanos() / 1_000_000_000.0) {
                throw new TranscriptionException(TOO_LONG);
            }
            if (!audioFound) {
                throw new TranscriptionException(NO_AUDIO);
            }
            return duration;
        } catch (IOException e) {
            throw new TranscriptionException(INVALID_MEDIA);
        }
    }
}

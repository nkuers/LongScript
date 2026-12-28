package cn.longscript;

import static cn.longscript.TranscriptionException.ErrorCode.INVALID_MEDIA;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
class AudioExtractor {
    private final Settings settings;
    private final MediaProcess process;

    AudioExtractor(Settings settings, MediaProcess process) {
        this.settings = settings;
        this.process = process;
    }

    ExtractedAudio extract(Path video, Path audio) throws IOException {
        process.run(List.of(settings.ffmpeg(), "-nostdin", "-v", "error", "-xerror", "-n",
                "-protocol_whitelist", "file", "-f", "mov", "-i", video.toString(), "-map", "0:a:0",
                "-vn", "-ac", "1", "-ar", "16000", "-c:a", "libmp3lame", "-b:a", "64k",
                audio.toString()), video.getParent(), settings.extractTimeout());
        if (!Files.isRegularFile(audio) || Files.size(audio) == 0) {
            throw new TranscriptionException(INVALID_MEDIA);
        }
        byte[] result = process.run(List.of(settings.ffprobe(), "-v", "error", "-protocol_whitelist", "file",
                "-f", "mp3", "-show_entries", "format=duration", "-of", "default=nw=1:nk=1",
                audio.toString()), audio.getParent(), settings.probeTimeout());
        try {
            double duration = Double.parseDouble(new String(result, java.nio.charset.StandardCharsets.US_ASCII).strip());
            if (Double.isFinite(duration) && duration > 0) {
                return new ExtractedAudio(Files.size(audio), duration);
            }
        } catch (NumberFormatException ignored) {
            // An MP3 without a readable duration cannot be sent to the model.
        }
        throw new TranscriptionException(INVALID_MEDIA);
    }

    record ExtractedAudio(long bytes, double duration) {}
}

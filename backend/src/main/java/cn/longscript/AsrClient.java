package cn.longscript;

import java.nio.file.Path;

interface AsrClient {
    String transcribe(Path audio, double audioDuration);
}

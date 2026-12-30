package cn.longscript;

import org.springframework.http.HttpStatus;

public final class TranscriptionException extends RuntimeException {
    enum ErrorCode {
        INVALID_FILE(HttpStatus.BAD_REQUEST, "请选择且仅上传一个非空的 MP4 文件。"),
        FILE_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE, "文件或上传请求超过大小上限。"),
        INVALID_MEDIA(HttpStatus.UNPROCESSABLE_ENTITY, "文件损坏、不是有效的 MP4 视频，或无法读取音轨。"),
        NO_AUDIO(HttpStatus.UNPROCESSABLE_ENTITY, "视频没有音轨。"),
        TOO_LONG(HttpStatus.UNPROCESSABLE_ENTITY, "视频超过允许的时长。"),
        ASR_AUDIO_TOO_LONG(HttpStatus.UNPROCESSABLE_ENTITY, "已提取音频，但语音识别服务单次最多接收 5 分钟音频。"),
        AUDIO_TOO_LARGE(HttpStatus.UNPROCESSABLE_ENTITY, "提取的音频超过语音识别服务的输入限制。"),
        NO_SPEECH(HttpStatus.UNPROCESSABLE_ENTITY, "音轨中未识别到有效语音。本次请求可能已调用云端识别。"),
        MEDIA_TOOL_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "无法启动媒体工具，请检查 FFmpeg 和 FFprobe。"),
        ASR_NOT_CONFIGURED(HttpStatus.SERVICE_UNAVAILABLE, "语音识别配置缺失或无效，请检查服务端环境变量。"),
        ASR_AUTH_FAILED(HttpStatus.BAD_GATEWAY, "语音识别鉴权失败，请检查 API Key、地域和模型权限。"),
        ASR_RATE_LIMITED(HttpStatus.BAD_GATEWAY, "语音识别服务触发了限流，请稍后手动重试。"),
        ASR_NETWORK_ERROR(HttpStatus.BAD_GATEWAY, "无法完成与语音识别服务的网络通信，请检查网络。"),
        ASR_TRUNCATED(HttpStatus.BAD_GATEWAY, "语音识别结果达到输出长度上限，文稿不完整。"),
        ASR_ERROR(HttpStatus.BAD_GATEWAY, "语音识别服务返回错误或无法读取的结果。"),
        ASR_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "等待语音识别服务超时，请确认服务状态后再提交。"),
        PROCESS_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "媒体处理超时。"),
        PROCESS_INTERRUPTED(HttpStatus.SERVICE_UNAVAILABLE, "转写处理被中断。"),
        INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "转写处理失败，请检查服务端状态。");

        final HttpStatus status;
        final String message;

        ErrorCode(HttpStatus status, String message) {
            this.status = status;
            this.message = message;
        }
    }

    final ErrorCode code;

    TranscriptionException(ErrorCode code) {
        super(code.name());
        this.code = code;
    }

    public HttpStatus status() {
        return code.status;
    }

    public String code() {
        return code.name();
    }

    public String clientMessage() {
        return code.message;
    }
}

package cn.longscript;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
class AsrConfiguration {
    @Bean
    @ConditionalOnProperty(name = "longscript.asr-mock", havingValue = "false", matchIfMissing = true)
    AsrClient dashScopeClient(Settings settings, ObjectMapper json, Environment environment) {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(settings.asrConnectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new DashScopeAsrClient(http, json, httpsEndpoint(settings.asrEndpoint()), settings.asrModel(),
                environment.getProperty("DASHSCOPE_API_KEY"), settings.asrResponseTimeout());
    }

    @Bean
    @ConditionalOnProperty(name = "longscript.asr-mock", havingValue = "true")
    AsrClient simulatedClient() {
        return (audio, duration) -> "【模拟转写】这是一段测试文字。";
    }

    private static URI httpsEndpoint(String value) {
        try {
            URI uri = URI.create(value);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && !uri.getPath().isBlank() && uri.getUserInfo() == null && uri.getFragment() == null) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // Report invalid configuration through the transcription API.
        }
        return null;
    }
}

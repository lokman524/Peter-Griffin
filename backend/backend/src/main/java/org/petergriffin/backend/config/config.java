package org.petergriffin.backend.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

@Configuration
public class config {

    /**
     * The HTTP client is time-bounded so a dead TTS service fails the request
     * instead of hanging it. Both values are injected with defaults (no user
     * input); a test can shorten them through the same properties.
     *
     * <p>Connect 5 s covers container DNS and connection refusal; read 300 s
     * covers one worst-case CPU-fallback batch: `ReelService.createReel` posts
     * all lines in a single `/synthesize_batch` request and CPU XTTS costs
     * ~10 s per line (about 17 lines fit in 300 s). Raise
     * `app.api.voice-read-timeout-ms` (`VOICE_READ_TIMEOUT_MS`) for longer
     * GPU-less batches.
     */
    @Bean
    public RestTemplate restTemplate(
            RestTemplateBuilder builder,
            @Value("${app.api.voice-connect-timeout-ms:5000}") long connectTimeoutMs,
            @Value("${app.api.voice-read-timeout-ms:300000}") long readTimeoutMs) {
        return builder
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .readTimeout(Duration.ofMillis(readTimeoutMs))
                .build();
    }

}

package org.petergriffin.backend.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    /**
     * Dev-only CORS: the Vite dev server origin is allowed to call the API
     * directly. The origin is listed explicitly and never as {@code *}, which
     * keeps the negative preflight in AC 9 honest. Production traffic goes
     * through the nginx single origin, so it needs no CORS at all.
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOrigins("http://localhost:5173")
                .allowedMethods("GET", "POST", "OPTIONS")
                .allowedHeaders("Content-Type")
                .maxAge(3600);
    }

}

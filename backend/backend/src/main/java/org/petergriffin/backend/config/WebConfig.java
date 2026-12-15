package org.petergriffin.backend.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    /**
     * Dev/local CORS: two local origins are allowed to call the API — the Vite
     * dev server on {@code http://localhost:5173} and the nginx single-origin
     * stack on {@code http://localhost:3000} (the browser still sends
     * {@code Origin: http://localhost:3000} through the proxy). Each origin is
     * listed explicitly and never as {@code *}, so the negative preflight in
     * AC 9 still rejects unknown origins. Production is served same-origin and
     * needs no CORS at all.
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOrigins("http://localhost:5173", "http://localhost:3000")
                .allowedMethods("GET", "POST", "OPTIONS")
                .allowedHeaders("Content-Type")
                .maxAge(3600);
    }

}

package com.learning.configs;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.util.StringUtils;

@Configuration
public class McpOAuth2SecurityConfig {

    private static final String[] MCP_ENDPOINTS = {"/mcp", "/mcp/**", "/sse", "/sse/**", "/mcp/message", "/mcp/message/**"};

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ObjectProvider<JwtDecoder> jwtDecoderProvider,
            @Value("${app.security.oauth2.enabled:false}") boolean oauth2Enabled,
            @Value("${app.security.oauth2.required-scope:mcp.read}") String requiredScope,
            @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri:}") String issuerUri) throws Exception {

        JwtDecoder jwtDecoder = jwtDecoderProvider.getIfAvailable();
        if (oauth2Enabled && jwtDecoder == null) {
            throw new IllegalStateException("OAuth2 is enabled but no JwtDecoder is configured. " +
                    "Set spring.security.oauth2.resourceserver.jwt.issuer-uri or " +
                    "spring.security.oauth2.resourceserver.jwt.jwk-set-uri.");
        }

        http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(authorize -> {
                    authorize.requestMatchers(HttpMethod.OPTIONS, "/**").permitAll();
                    authorize.requestMatchers("/.well-known/agent-card.json").permitAll();
                    if (oauth2Enabled) {
                        authorize.requestMatchers(MCP_ENDPOINTS).hasAuthority("SCOPE_" + requiredScope);
                    } else {
                        authorize.requestMatchers(MCP_ENDPOINTS).permitAll();
                    }
                    authorize.anyRequest().permitAll();
                });

        if (oauth2Enabled) {
            JwtDecoder configuredJwtDecoder = jwtDecoder;
            http.oauth2ResourceServer(oauth2 -> oauth2
                    .jwt(jwt -> jwt.decoder(configuredJwtDecoder))
                    .protectedResourceMetadata(metadata -> metadata
                            .protectedResourceMetadataCustomizer(builder -> {
                                builder.scope(requiredScope);
                                if (StringUtils.hasText(issuerUri)) {
                                    builder.authorizationServer(issuerUri);
                                }
                            })));
        }

        return http.build();
    }
}

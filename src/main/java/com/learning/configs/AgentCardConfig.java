package com.learning.configs;

import java.util.List;

import io.a2a.spec.AgentCapabilities;
import io.a2a.spec.AgentCard;
import io.a2a.spec.AgentSkill;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AgentCardConfig {

    @Bean
    public AgentCard agentCard(@Value("${server.port:8080}") int port,
                               @Value("${server.servlet.context-path:}") String contextPath,
                               @Value("${app.agent.url:}") String configuredUrl) {
        String url = configuredUrl.isBlank() ? "http://localhost:" + port + contextPath : configuredUrl;

        AgentSkill paymentSkill = new AgentSkill.Builder()
                .id("create_payment")
                .name("Create Payment")
                .description("Creates and confirms a payment intent for a given amount, currency and payment method.")
                .tags(List.of("payment", "stripe", "payment-intent"))
                .examples(List.of(
                        "Charge 5.00 GBP using pm_card_visa for flight booking fligh-booking-id-123"))
                .inputModes(List.of("text"))
                .outputModes(List.of("text"))
                .build();

        return new AgentCard.Builder()
                .name("Payment Agent")
                .description("Agent that processes payments through Stripe.")
                .url(url)
                .version("0.0.1")
                .protocolVersion("0.3.0")
                .preferredTransport("JSONRPC")
                .capabilities(new AgentCapabilities.Builder()
                        .streaming(false)
                        .pushNotifications(false)
                        .stateTransitionHistory(false)
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("application/json"))
                .skills(List.of(paymentSkill))
                .build();
    }
}

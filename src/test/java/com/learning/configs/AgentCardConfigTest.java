package com.learning.configs;

import io.a2a.spec.AgentCard;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentCardConfigTest {

    private final AgentCardConfig config = new AgentCardConfig();

    @Test
    void buildsCardWithDerivedUrl() {
        AgentCard card = config.agentCard(8086, "/payment-agent/a2a/", "");

        assertThat(card.url()).isEqualTo("http://localhost:8086/payment-agent/a2a/");
        assertThat(card.name()).isEqualTo("Payment Agent");
        assertThat(card.version()).isEqualTo("0.0.1");
        assertThat(card.protocolVersion()).isEqualTo("0.3.0");
        assertThat(card.preferredTransport()).isEqualTo("JSONRPC");
        assertThat(card.capabilities().streaming()).isFalse();
        assertThat(card.capabilities().pushNotifications()).isFalse();
        assertThat(card.capabilities().stateTransitionHistory()).isFalse();
        assertThat(card.skills()).hasSize(1);
        assertThat(card.skills().get(0).id()).isEqualTo("create_payment");
        assertThat(card.skills().get(0).name()).isEqualTo("Create Payment");
        assertThat(card.skills().get(0).tags()).containsExactly("payment", "stripe", "payment-intent");
    }

    @Test
    void usesConfiguredUrlWhenProvided() {
        AgentCard card = config.agentCard(8086, "/ctx", "https://agent.example.com");

        assertThat(card.url()).isEqualTo("https://agent.example.com");
    }
}

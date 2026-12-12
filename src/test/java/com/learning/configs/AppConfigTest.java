package com.learning.configs;

import com.learning.services.PaymentTools;
import io.a2a.server.agentexecution.AgentExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientBuilderCustomizer;
import org.springframework.ai.embedding.EmbeddingModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AppConfigTest {

    private final AppConfig config = new AppConfig();

    @Test
    void createsEmbeddingModel() {
        EmbeddingModel model = config.embeddingModelOpenAi("sk-test", "text-embedding-3-small");

        assertThat(model).isNotNull();
    }

    @Test
    void chatClientUsesBuilder() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        ChatClient chatClient = mock(ChatClient.class);
        when(builder.build()).thenReturn(chatClient);

        assertThat(config.chatClient(builder)).isSameAs(chatClient);
        verify(builder).build();
    }

    @Test
    void paymentToolsCustomizerAppliesSystemPromptAndTools() {
        PaymentTools paymentTools = mock(PaymentTools.class);
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.defaultSystem(anyString())).thenReturn(builder);

        ChatClientBuilderCustomizer customizer = config.addPaymentTools(paymentTools);
        customizer.customize(builder);

        verify(builder).defaultSystem(anyString());
        verify(builder).defaultTools(paymentTools);
    }

    @Test
    void createsAgentExecutor() {
        AgentExecutor executor = config.agentExecutor(mock(ChatClient.class));

        assertThat(executor).isNotNull();
    }
}

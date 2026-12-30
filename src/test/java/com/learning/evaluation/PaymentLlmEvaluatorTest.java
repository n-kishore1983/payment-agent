package com.learning.evaluation;

import com.learning.domain.PaymentResponse;
import com.learning.services.PaymentTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.FactCheckingEvaluator;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Live LLM evaluation tests using Spring AI evaluators against the configured OpenAI model.
 * Enabled automatically when {@code OPENAI_API_KEY} is set in the environment.
 */
@SpringBootTest(properties = "app.security.oauth2.enabled=false")
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
class PaymentLlmEvaluatorTest {

    private static final String PAYMENT_ID = "pi_3UOOmsD1tHVvFxVf0Gj1kp7E";
    private static final String USER_QUERY =
            "Look up payment details for payment intent " + PAYMENT_ID;

    private static final PaymentResponse FIXTURE_RESPONSE = PaymentResponse.builder()
            .paymentIId(PAYMENT_ID)
            .bookingId("flight-booking-id-123")
            .amount("500")
            .currency("gbp")
            .route("DFW-ORD")
            .passengerCount(2)
            .message("Payment " + PAYMENT_ID + " is for booking flight-booking-id-123 on route DFW-ORD for 2 passengers, amount 500 gbp.")
            .build();

    private static final String PAYMENT_CONTEXT_JSON =
            JsonMapper.builder().build().writeValueAsString(FIXTURE_RESPONSE);

    @MockitoBean
    private VectorStore vectorStore;

    @MockitoBean
    private PaymentTools paymentTools;

    @Autowired
    private ChatClient chatClient;

    @Autowired
    private ChatModel chatModel;

    @Test
    void paymentLookupResponseIsRelevantAndFactuallyGrounded() {
        when(paymentTools.getPaymentDetails(PAYMENT_ID)).thenReturn(FIXTURE_RESPONSE);

        String response = chatClient.prompt()
                .user(USER_QUERY)
                .call()
                .content();

        assertThat(response).isNotBlank();
        verify(paymentTools, atLeastOnce()).getPaymentDetails(PAYMENT_ID);

        EvaluationRequest evaluationRequest = new EvaluationRequest(
                USER_QUERY,
                List.of(new Document(PAYMENT_CONTEXT_JSON)),
                response);

        RelevancyEvaluator relevancyEvaluator = new RelevancyEvaluator(ChatClient.builder(chatModel));
        EvaluationResponse relevancyResult = relevancyEvaluator.evaluate(evaluationRequest);
        assertThat(relevancyResult.isPass())
                .as("Expected LLM response to be relevant to query '%s', response was: %s", USER_QUERY, response)
                .isTrue();
        assertThat(relevancyResult.getScore()).isEqualTo(1.0f);

        FactCheckingEvaluator factCheckingEvaluator = FactCheckingEvaluator.builder(ChatClient.builder(chatModel)).build();
        EvaluationResponse factCheckResult = factCheckingEvaluator.evaluate(evaluationRequest);
        assertThat(factCheckResult.isPass())
                .as("Expected LLM response to be factually grounded in payment details, response was: %s", response)
                .isTrue();
    }

    @Test
    void relevancyEvaluatorRejectsOffTopicResponse() {
        RelevancyEvaluator relevancyEvaluator = new RelevancyEvaluator(ChatClient.builder(chatModel));

        EvaluationRequest request = new EvaluationRequest(
                USER_QUERY,
                List.of(new Document(PAYMENT_CONTEXT_JSON)),
                "Mount Everest is the highest mountain above sea level on Earth.");

        EvaluationResponse result = relevancyEvaluator.evaluate(request);

        assertThat(result.isPass()).isFalse();
        assertThat(result.getScore()).isEqualTo(0.0f);
    }

    @Test
    void factCheckingEvaluatorRejectsHallucinatedPaymentDetails() {
        FactCheckingEvaluator factCheckingEvaluator = FactCheckingEvaluator.builder(ChatClient.builder(chatModel)).build();

        EvaluationRequest request = new EvaluationRequest(
                USER_QUERY,
                List.of(new Document(PAYMENT_CONTEXT_JSON)),
                "Payment " + PAYMENT_ID + " was refunded for 9999 EUR on route JFK-CDG for 5 passengers.");

        EvaluationResponse result = factCheckingEvaluator.evaluate(request);

        assertThat(result.isPass()).isFalse();
    }
}

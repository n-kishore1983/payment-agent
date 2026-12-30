package com.learning.evaluation;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.FactCheckingEvaluator;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentResponseEvaluatorTest {

    private static final String USER_QUERY =
            "Look up payment details for payment intent pi_3UOOmsD1tHVvFxVf0Gj1kp7E";

    private static final String PAYMENT_CONTEXT_JSON = """
            {
              "paymentIId": "pi_3UOOmsD1tHVvFxVf0Gj1kp7E",
              "bookingId": "flight-booking-id-123",
              "amount": "500",
              "currency": "gbp",
              "route": "DFW-ORD",
              "passengerCount": 2,
              "message": "Payment pi_3UOOmsD1tHVvFxVf0Gj1kp7E is for booking flight-booking-id-123 on route DFW-ORD for 2 passengers, amount 500 gbp."
            }
            """;

    @Test
    void relevancyEvaluatorPassesForRelevantPaymentResponse() {
        ChatModel judgeModel = stubJudgeModel("YES");
        RelevancyEvaluator evaluator = new RelevancyEvaluator(ChatClient.builder(judgeModel));

        String llmResponse = """
                Payment details for pi_3UOOmsD1tHVvFxVf0Gj1kp7E:
                - Booking ID: flight-booking-id-123
                - Route: DFW-ORD
                - Passengers: 2
                - Amount: 500 GBP (smallest unit)
                """;

        EvaluationRequest request = new EvaluationRequest(
                USER_QUERY,
                List.of(new Document(PAYMENT_CONTEXT_JSON)),
                llmResponse);

        EvaluationResponse result = evaluator.evaluate(request);

        assertThat(result.isPass()).isTrue();
        assertThat(result.getScore()).isEqualTo(1.0f);

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(judgeModel).call(promptCaptor.capture());
        assertThat(promptCaptor.getValue().getContents())
                .contains(USER_QUERY)
                .contains("flight-booking-id-123")
                .contains("DFW-ORD");
    }

    @Test
    void relevancyEvaluatorFailsForIrrelevantResponse() {
        ChatModel judgeModel = stubJudgeModel("NO");
        RelevancyEvaluator evaluator = new RelevancyEvaluator(ChatClient.builder(judgeModel));

        EvaluationRequest request = new EvaluationRequest(
                USER_QUERY,
                List.of(new Document(PAYMENT_CONTEXT_JSON)),
                "The weather in London is expected to be sunny this weekend.");

        EvaluationResponse result = evaluator.evaluate(request);

        assertThat(result.isPass()).isFalse();
        assertThat(result.getScore()).isEqualTo(0.0f);
    }

    @Test
    void relevancyEvaluatorSupportsCustomPaymentPromptTemplate() {
        ChatModel judgeModel = stubJudgeModel("YES");
        PromptTemplate customTemplate = new PromptTemplate("""
                Verify that the payment response answers the user query using only the provided payment data.
                Respond YES or NO.
                Query: {query}
                Response: {response}
                Context: {context}
                """);

        RelevancyEvaluator evaluator = RelevancyEvaluator.builder()
                .chatClientBuilder(ChatClient.builder(judgeModel))
                .promptTemplate(customTemplate)
                .build();

        EvaluationRequest request = new EvaluationRequest(
                USER_QUERY,
                List.of(new Document(PAYMENT_CONTEXT_JSON)),
                "Payment pi_3UOOmsD1tHVvFxVf0Gj1kp7E covers booking flight-booking-id-123 (DFW-ORD, 2 passengers) for 500 gbp.");

        EvaluationResponse result = evaluator.evaluate(request);

        assertThat(result.isPass()).isTrue();
        assertThat(result.getScore()).isEqualTo(1.0f);

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(judgeModel).call(promptCaptor.capture());
        assertThat(promptCaptor.getValue().getContents())
                .contains("Verify that the payment response answers the user query");
    }

    @Test
    void factCheckingEvaluatorPassesForGroundedPaymentClaims() {
        ChatModel judgeModel = stubJudgeModel("yes");
        FactCheckingEvaluator evaluator = FactCheckingEvaluator.builder(ChatClient.builder(judgeModel)).build();

        String groundedResponse = "Payment pi_3UOOmsD1tHVvFxVf0Gj1kp7E is for booking flight-booking-id-123 "
                + "on route DFW-ORD for 2 passengers with amount 500 gbp.";

        EvaluationRequest request = new EvaluationRequest(
                USER_QUERY,
                List.of(new Document(PAYMENT_CONTEXT_JSON)),
                groundedResponse);

        EvaluationResponse result = evaluator.evaluate(request);

        assertThat(result.isPass()).isTrue();

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(judgeModel).call(promptCaptor.capture());
        assertThat(promptCaptor.getValue().getContents())
                .contains("pi_3UOOmsD1tHVvFxVf0Gj1kp7E")
                .contains("\"amount\": \"500\"");
    }

    @Test
    void factCheckingEvaluatorFailsForHallucinatedPaymentDetails() {
        ChatModel judgeModel = stubJudgeModel("no");
        FactCheckingEvaluator evaluator = FactCheckingEvaluator.builder(ChatClient.builder(judgeModel)).build();

        String hallucinatedResponse = "Payment pi_3UOOmsD1tHVvFxVf0Gj1kp7E was refunded for 9999 EUR on route JFK-CDG.";

        EvaluationRequest request = new EvaluationRequest(
                USER_QUERY,
                List.of(new Document(PAYMENT_CONTEXT_JSON)),
                hallucinatedResponse);

        EvaluationResponse result = evaluator.evaluate(request);

        assertThat(result.isPass()).isFalse();
    }

    private static ChatModel stubJudgeModel(String verdict) {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.getOptions()).thenReturn(ChatOptions.builder().build());
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(verdict)))));
        return chatModel;
    }
}

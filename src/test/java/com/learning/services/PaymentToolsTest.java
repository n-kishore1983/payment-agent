package com.learning.services;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.learning.domain.PaymentResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PaymentToolsTest {

    private static final String STRIPE_JSON = """
            {"id":"pi_123","amount":500,"currency":"gbp","status":"succeeded",
             "metadata":{"flight_booking_id":"BK1","route":"JFK-LHR","pax_count":"2"}}
            """;

    private MockRestServiceServer mockServer;
    private VectorStore vectorStore;
    private PaymentTools paymentTools;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        RestClient.Builder builder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(builder).build();
        paymentTools = new PaymentTools(builder.baseUrl("https://api.stripe.com").build(), vectorStore);
    }

    @Test
    void createPaymentSuccessStoresDocument() {
        mockServer.expect(once(), requestTo("https://api.stripe.com/v1/payment_intents"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("amount=500")))
                .andExpect(content().string(containsString("currency=gbp")))
                .andExpect(content().string(containsString("payment_method=pm_card_visa")))
                .andExpect(content().string(containsString("confirm=true")))
                .andRespond(withSuccess(STRIPE_JSON, MediaType.APPLICATION_JSON));

        String result = paymentTools.createPayment(500, "gbp", "pm_card_visa",
                Map.of("flight_booking_id", "BK1", "route", "JFK-LHR", "pax_count", "2"));

        assertThat(result).isEqualTo(STRIPE_JSON);
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        Document doc = captor.getValue().get(0);
        assertThat(doc.getMetadata())
                .containsEntry("payment_intent_id", "pi_123")
                .containsEntry("amount", 500L)
                .containsEntry("currency", "gbp")
                .containsEntry("status", "succeeded")
                .containsEntry("route", "JFK-LHR")
                .containsEntry("flight_booking_id", "BK1");
        mockServer.verify();
    }

    @Test
    void createPaymentSuccessWithNullMetadata() {
        mockServer.expect(once(), requestTo("https://api.stripe.com/v1/payment_intents"))
                .andRespond(withSuccess(STRIPE_JSON, MediaType.APPLICATION_JSON));

        String result = paymentTools.createPayment(500, "gbp", "pm_card_visa", null);

        assertThat(result).isEqualTo(STRIPE_JSON);
        verify(vectorStore).add(any());
    }

    @Test
    void createPaymentResponseWithoutIdIsNotStored() {
        mockServer.expect(once(), requestTo("https://api.stripe.com/v1/payment_intents"))
                .andRespond(withSuccess("{\"amount\":1,\"currency\":\"gbp\",\"status\":\"succeeded\"}",
                        MediaType.APPLICATION_JSON));

        paymentTools.createPayment(1, "gbp", "pm_card_visa", null);

        verify(vectorStore, never()).add(any());
    }

    @Test
    void createPaymentInvalidJsonResponseDoesNotFail() {
        mockServer.expect(once(), requestTo("https://api.stripe.com/v1/payment_intents"))
                .andRespond(withSuccess("not json", MediaType.TEXT_PLAIN));

        String result = paymentTools.createPayment(1, "gbp", "pm_card_visa", null);

        assertThat(result).isEqualTo("not json");
        verify(vectorStore, never()).add(any());
    }

    @Test
    void createPaymentStripeErrorReturnsErrorMessage() {
        mockServer.expect(once(), requestTo("https://api.stripe.com/v1/payment_intents"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).body("{\"error\":\"card_declined\"}"));

        String result = paymentTools.createPayment(500, "gbp", "pm_card_visa", null);

        assertThat(result).isEqualTo("Stripe error 400: {\"error\":\"card_declined\"}");
        verify(vectorStore, never()).add(any());
    }

    @Test
    void getPaymentDetailsReturnsMessageWhenNotFound() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

        PaymentResponse response = paymentTools.getPaymentDetails("pi_missing");

        assertThat(response.paymentIId()).isEqualTo("pi_missing");
        assertThat(response.message()).isEqualTo("No payment found for id pi_missing.");
    }

    @Test
    void getPaymentDetailsDescribesTripPayment() {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("route", "JFK-LHR");
        metadata.put("pax_count", 2);
        metadata.put("flight_booking_id", "BK1");
        metadata.put("amount", 12345L);
        metadata.put("currency", "gbp");
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(new Document("pi_1", "content", metadata)));

        PaymentResponse response = paymentTools.getPaymentDetails("pi_1");

        assertThat(response.route()).isEqualTo("JFK-LHR");
        assertThat(response.passengerCount()).isEqualTo(2);
        assertThat(response.bookingId()).isEqualTo("BK1");
        assertThat(response.amount()).isEqualTo("123.45");
        assertThat(response.currency()).isEqualTo("GBP");
        assertThat(response.paymentIId()).isNull();
        assertThat(response.message()).isNull();
    }

    @Test
    void getPaymentDetailsWithoutRouteSetsPaymentId() {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("amount", 500);
        metadata.put("currency", "usd");
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(new Document("pi_x", "content", metadata)));

        PaymentResponse response = paymentTools.getPaymentDetails("pi_x");

        assertThat(response.paymentIId()).isEqualTo("pi_x");
        assertThat(response.route()).isNull();
        assertThat(response.amount()).isEqualTo("5.00");
        assertThat(response.currency()).isEqualTo("USD");
    }

    @Test
    void getPaymentDetailsHandlesNonNumericValues() {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("route", "SFO");
        metadata.put("pax_count", "not-a-number");
        metadata.put("amount", "unknown-amount");
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(new Document("pi_2", "content", metadata)));

        PaymentResponse response = paymentTools.getPaymentDetails("pi_2");

        assertThat(response.route()).isEqualTo("SFO");
        assertThat(response.passengerCount()).isZero();
        assertThat(response.amount()).isEqualTo("unknown");
        assertThat(response.currency()).isEmpty();
    }
}

package com.learning.services;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.learning.domain.PaymentResponse;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import org.springframework.ai.chroma.vectorstore.ChromaApi.GetEmbeddingResponse;
import org.springframework.ai.chroma.vectorstore.ChromaApi.GetEmbeddingsRequest;
import org.springframework.ai.document.Document;
import org.springframework.ai.mcp.annotation.provider.tool.SyncMcpToolProvider;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.chroma.autoconfigure.ChromaVectorStoreProperties;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
            {"id":"pi_123","created":1704067200,"amount":500,"currency":"gbp","status":"succeeded",
             "metadata":{"flight_booking_id":"BK1","route":"JFK-LHR","pax_count":"2"}}
            """;

    private MockRestServiceServer mockServer;
    private VectorStore vectorStore;
    private ChromaApi chromaApi;
    private PaymentTools paymentTools;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        chromaApi = mock(ChromaApi.class);
        RestClient.Builder builder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(builder).build();
        paymentTools = new PaymentTools(builder.baseUrl("https://api.stripe.com").build(), vectorStore,
                chromaApi, new ChromaVectorStoreProperties());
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
                .containsEntry("created", 1704067200L)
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

    @Test
    void searchPaymentsUsesInclusiveUtcDatesAndReturnsPaginatedDetails() {
        stubSearch(new GetEmbeddingResponse(List.of("pi_123", "pi_456"), null, null, List.of(
                Map.of("payment_intent_id", "pi_123", "created", "1704067200", "amount", "500",
                        "currency", "gbp", "status", "succeeded", "route", "JFK-LHR"),
                Map.of("amount", "600"))));

        PaymentTools.PaymentSearchResult result = paymentTools.searchPayments("2024-01-01", "2024-01-02",
                Map.of("route", "JFK-LHR"), "gbp", "succeeded", 1, "10");

        assertThat(result.payments()).containsExactly(new PaymentTools.PaymentSearchDetails(
                "pi_123", 1704067200L, 500L, "gbp", "succeeded", Map.of("route", "JFK-LHR")));
        assertThat(result.hasMore()).isTrue();
        assertThat(result.nextPage()).isEqualTo("11");
        ArgumentCaptor<GetEmbeddingsRequest> request = ArgumentCaptor.forClass(GetEmbeddingsRequest.class);
        verify(chromaApi).getEmbeddings(any(), any(), eq("collection-id"), request.capture());
        assertThat(request.getValue().offset()).isEqualTo(10);
        assertThat(request.getValue().limit()).isEqualTo(2);
        assertThat(request.getValue().where()).isEqualTo(Map.of("$and", List.of(
                Map.of("created", Map.of("$gte", 1704067200L)),
                Map.of("created", Map.of("$lt", 1704240000L)),
                Map.of("route", Map.of("$eq", "JFK-LHR")),
                Map.of("currency", Map.of("$eq", "gbp")),
                Map.of("status", Map.of("$eq", "succeeded")))));
        mockServer.verify();
    }

    @Test
    void searchPaymentsTreatsMetadataAsDataAndHandlesEmptyResults() {
        stubSearch(new GetEmbeddingResponse(List.of(), null, null, List.of()));

        PaymentTools.PaymentSearchResult result = paymentTools.searchPayments(null, null,
                Map.of("a\"b", "x\\y\" AND status:evil"), null, null, null, null);

        assertThat(result.payments()).isEmpty();
        assertThat(result.hasMore()).isFalse();
        assertThat(result.nextPage()).isNull();
        ArgumentCaptor<GetEmbeddingsRequest> request = ArgumentCaptor.forClass(GetEmbeddingsRequest.class);
        verify(chromaApi).getEmbeddings(any(), any(), eq("collection-id"), request.capture());
        assertThat(request.getValue().where()).isEqualTo(Map.of("a\"b", Map.of("$eq", "x\\y\" AND status:evil")));
        mockServer.verify();
    }

    @Test
    void searchPaymentsRejectsInvalidInputs() {
        assertThatThrownBy(() -> paymentTools.searchPayments(null, null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("search criterion");
        assertThatThrownBy(() -> paymentTools.searchPayments("2024-02-30", null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("startDate");
        assertThatThrownBy(() -> paymentTools.searchPayments("2024-02-02", "2024-02-01", null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("startDate");
        assertThatThrownBy(() -> paymentTools.searchPayments(null, null, Map.of("route", ""), null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("metadata value");
        assertThatThrownBy(() -> paymentTools.searchPayments(null, null, null, "usd", null, 101, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("limit");
        assertThatThrownBy(() -> paymentTools.searchPayments(null, null, null, "usd", null, null, " "))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("page");
        assertThatThrownBy(() -> paymentTools.searchPayments(null, null, null, "usd", null, 2, "2147483647"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("page");
    }

    @Test
    void searchPaymentsPropagatesChromaErrors() {
        when(chromaApi.getCollection(any(), any(), any())).thenThrow(new IllegalStateException("Chroma unavailable"));

        assertThatThrownBy(() -> paymentTools.searchPayments(null, null, null, "usd", null, null, null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Chroma unavailable");
    }

    @Test
    void searchPaymentsRejectsInvalidResponse() {
        stubSearch(new GetEmbeddingResponse(List.of("pi_1"), null, null, List.of()));

        assertThatThrownBy(() -> paymentTools.searchPayments(null, null, null, "usd", null, null, null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("invalid search response");
    }

    @Test
    void searchPaymentsRejectsInvalidPaymentDetails() {
        stubSearch(new GetEmbeddingResponse(List.of("pi_123"), null, null, List.of(Map.of("amount", "invalid"))));

        assertThatThrownBy(() -> paymentTools.searchPayments(null, null, null, "usd", null, null, null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("invalid payment amount");
    }

    @Test
    void searchPaymentsIsCallableThroughMcpWithStructuredOutput() {
        var tool = new SyncMcpToolProvider(List.of(paymentTools)).getToolSpecifications().stream()
                .filter(specification -> specification.tool().name().equals("searchPayments"))
                .findFirst().orElseThrow();
        assertThat(tool.tool().outputSchema()).isNotNull();
        stubSearch(new GetEmbeddingResponse(List.of("pi_123"), null, null, List.of(
                Map.of("created", "1704067200", "amount", "500", "currency", "gbp",
                        "status", "succeeded", "route", "JFK-LHR"))));

        var result = tool.callHandler().apply(null, new CallToolRequest("searchPayments",
                Map.of("startDate", "2024-01-01", "metadata", Map.of("route", "JFK-LHR"))));

        assertThat(result.isError()).isNotEqualTo(true);
        assertThat(result.structuredContent().toString()).contains("pi_123", "JFK-LHR");
        mockServer.verify();
    }

    @Test
    void searchPaymentsReportsInvalidMcpRequestAsToolError() {
        var tool = new SyncMcpToolProvider(List.of(paymentTools)).getToolSpecifications().stream()
                .filter(specification -> specification.tool().name().equals("searchPayments"))
                .findFirst().orElseThrow();

        var result = tool.callHandler().apply(null, new CallToolRequest("searchPayments",
                Map.of("startDate", "2024-02-30")));

        assertThat(result.isError()).isTrue();
        assertThat(result.content().toString()).contains("startDate");
    }

    @Test
    void searchPaymentsSupportsLegacyRecordsWithoutDates() {
        stubSearch(new GetEmbeddingResponse(List.of("pi_old"), null, null, List.of(
                Map.of("amount", "100", "currency", "usd", "route", "LAX-JFK"))));
        var result = paymentTools.searchPayments(null, null, Map.of("route", "LAX-JFK"),
                null, null, null, null);
        assertThat(result.payments()).containsExactly(new PaymentTools.PaymentSearchDetails(
                "pi_old", null, 100L, "usd", null, Map.of("route", "LAX-JFK")));
    }

    @Test
    void searchPaymentsSeparatesReservedCustomMetadata() {
        stubSearch(new GetEmbeddingResponse(List.of("pi_1"), null, null, List.of(
                Map.of("created", "1704067200", "amount", "500", "status", "succeeded",
                        "stripe_metadata:status", "custom", "stripe_metadata:stripe_metadata:key", "value"))));
        var result = paymentTools.searchPayments(null, null, Map.of("status", "custom"),
                null, "succeeded", null, null);
        assertThat(result.payments()).containsExactly(new PaymentTools.PaymentSearchDetails(
                "pi_1", 1704067200L, 500L, null, "succeeded",
                Map.of("status", "custom", "stripe_metadata:key", "value")));
        ArgumentCaptor<GetEmbeddingsRequest> request = ArgumentCaptor.forClass(GetEmbeddingsRequest.class);
        verify(chromaApi).getEmbeddings(any(), any(), eq("collection-id"), request.capture());
        assertThat(request.getValue().where()).isEqualTo(Map.of("$and", List.of(
                Map.of("stripe_metadata:status", Map.of("$eq", "custom")),
                Map.of("status", Map.of("$eq", "succeeded")))));
    }

    @Test
    void createPaymentProtectsReservedMetadataFields() {
        mockServer.expect(once(), requestTo("https://api.stripe.com/v1/payment_intents"))
                .andRespond(withSuccess("""
                        {"id":"pi_1","created":1704067200,"amount":500,"currency":"gbp","status":"succeeded",
                         "metadata":{"created":"custom","status":"custom","route":"JFK-LHR"}}
                        """, MediaType.APPLICATION_JSON));
        paymentTools.createPayment(500, "gbp", "pm_card_visa", null);
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        assertThat(captor.getValue().get(0).getMetadata()).containsEntry("created", 1704067200L)
                .containsEntry("status", "succeeded").containsEntry("stripe_metadata:created", "custom")
                .containsEntry("stripe_metadata:status", "custom").containsEntry("route", "JFK-LHR");
    }

    @Test
    void searchPaymentsUsesChromaGetApiWithNumericMetadata() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer chromaServer = MockRestServiceServer.bindTo(builder).build();
        ChromaApi realApi = ChromaApi.builder().baseUrl("http://chroma:8000").restClientBuilder(builder).build();
        ChromaVectorStoreProperties properties = new ChromaVectorStoreProperties();
        properties.setCollectionName("payment-documents");
        PaymentTools tools = new PaymentTools(RestClient.create(), vectorStore, realApi, properties);
        chromaServer.expect(once(), request -> assertThat(request.getURI().getPath())
                        .endsWith("/collections/payment-documents"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"id\":\"collection-id\",\"name\":\"payment-documents\"}",
                        MediaType.APPLICATION_JSON));
        chromaServer.expect(once(), request -> assertThat(request.getURI().getPath())
                        .endsWith("/collections/collection-id/get"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"where":{"$and":[{"created":{"$gte":1704067200}},{"route":{"$eq":"JFK-LHR"}}]},
                        "limit":11,"offset":0,"include":["metadatas"]}
                        """))
                .andRespond(withSuccess("""
                        {"ids":["pi_123"],"metadatas":[{"payment_intent_id":"pi_123","created":1704067200,
                        "amount":500,"currency":"gbp","status":"succeeded","route":"JFK-LHR"}]}
                        """, MediaType.APPLICATION_JSON));

        var result = tools.searchPayments("2024-01-01", null, Map.of("route", "JFK-LHR"),
                null, null, null, null);
        assertThat(result.payments()).containsExactly(new PaymentTools.PaymentSearchDetails(
                "pi_123", 1704067200L, 500L, "gbp", "succeeded", Map.of("route", "JFK-LHR")));
        chromaServer.verify();
    }

    private void stubSearch(GetEmbeddingResponse response) {
        when(chromaApi.getCollection(any(), any(), any()))
                .thenReturn(new ChromaApi.Collection("collection-id", "payments", null));
        when(chromaApi.getEmbeddings(any(), any(), eq("collection-id"), any())).thenReturn(response);
    }
}

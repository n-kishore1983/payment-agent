package com.learning.services;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.learning.domain.PaymentResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import org.springframework.ai.chroma.vectorstore.ChromaApi.GetEmbeddingResponse;
import org.springframework.ai.chroma.vectorstore.ChromaApi.GetEmbeddingsRequest;
import org.springframework.ai.chroma.vectorstore.ChromaApi.QueryRequest.Include;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.chroma.autoconfigure.ChromaVectorStoreProperties;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
public class PaymentTools {

    private static final Logger log = LoggerFactory.getLogger(PaymentTools.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String METADATA_PREFIX = "stripe_metadata:";
    private static final Set<String> PAYMENT_FIELDS = Set.of("payment_intent_id", "amount", "currency", "status", "created");

    private final RestClient restClient;
    private final VectorStore vectorStore;
    private final ChromaApi chromaApi;
    private final ChromaVectorStoreProperties chromaProperties;

    @Autowired
    public PaymentTools(
            @Value("${app.stripe.base-url:https://api.stripe.com}") String baseUrl,
            @Value("${app.stripe.api-key:}") String apiKey,
            VectorStore vectorStore, ChromaApi chromaApi, ChromaVectorStoreProperties chromaProperties) {
        this(RestClient.builder()
                .baseUrl(baseUrl)
                .defaultHeaders(h -> h.setBasicAuth(apiKey, ""))
                .build(), vectorStore, chromaApi, chromaProperties);
    }

    PaymentTools(RestClient restClient, VectorStore vectorStore, ChromaApi chromaApi,
                 ChromaVectorStoreProperties chromaProperties) {
        this.restClient = restClient;
        this.vectorStore = vectorStore;
        this.chromaApi = chromaApi;
        this.chromaProperties = chromaProperties;
    }

    private <T> T timed(String toolName, Supplier<T> toolCall) {
        long startNanos = System.nanoTime();
        try {
            return toolCall.get();
        } finally {
            log.info("Tool '{}' elapsed time: {} ms", toolName,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        }
    }

    @Tool(description = "Create and confirm a payment intent for a payment. Returns the Stripe JSON response.")
    @McpTool(name = "createPayment", description = "Create and confirm a payment intent for a payment. Returns the Stripe JSON response.")
    public String createPayment(
            @ToolParam(description = "Amount in the smallest currency unit, e.g. 500 for 5.00")
            @McpToolParam(description = "Amount in the smallest currency unit, e.g. 500 for 5.00") long amount,
            @ToolParam(description = "Three-letter ISO currency code, e.g. gbp")
            @McpToolParam(description = "Three-letter ISO currency code, e.g. gbp") String currency,
            @ToolParam(description = "Stripe payment method id, e.g. pm_card_visa")
            @McpToolParam(description = "Stripe payment method id, e.g. pm_card_visa") String paymentMethod,
            @ToolParam(description = "Optional metadata key/value pairs, e.g. flight_booking_id, pax_count, route", required = false)
            @McpToolParam(description = "Optional metadata key/value pairs, e.g. flight_booking_id, pax_count, route", required = false)
            Map<String, String> metadata) {
        return timed("createPayment", () -> doCreatePayment(amount, currency, paymentMethod, metadata));
    }

    private String doCreatePayment(long amount, String currency, String paymentMethod,
                                   Map<String, String> metadata) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("amount", String.valueOf(amount));
        form.add("currency", currency);
        form.add("payment_method", paymentMethod);
        form.add("confirm", "true");
        form.add("automatic_payment_methods[enabled]", "true");
        form.add("automatic_payment_methods[allow_redirects]", "never");
        if (metadata != null) {
            metadata.forEach((k, v) -> form.add("metadata[" + k + "]", v));
        }

        try {
            String response = restClient.post()
                    .uri("/v1/payment_intents")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .body(String.class);
            storePayment(response);
            log.info("Payment intent created: {}", response);
            return response;
        } catch (RestClientResponseException e) {
            log.error("Stripe error {}: {}", e.getStatusCode().value(), e.getResponseBodyAsString());
            return "Stripe error " + e.getStatusCode().value() + ": " + e.getResponseBodyAsString();
        }
    }

    @Tool(description = "Look up a previously created payment by its payment intent id (pi_...) and describe what the payment is for.")
    @McpTool(name = "getPaymentDetails", description = "Look up a previously created payment by its payment intent id (pi_...) and describe what the payment is for.")
    public PaymentResponse getPaymentDetails(
            @ToolParam(description = "Stripe payment intent id, e.g. pi_3UOOmsD1tHVvFxVf0Gj1kp7E")
            @McpToolParam(description = "Stripe payment intent id, e.g. pi_3UOOmsD1tHVvFxVf0Gj1kp7E") String paymentId) {
        return timed("getPaymentDetails", () -> doGetPaymentDetails(paymentId));
    }

    private PaymentResponse doGetPaymentDetails(String paymentId) {
        List<Document> docs = vectorStore.similaritySearch(SearchRequest.builder()
                .query(paymentId)
                .topK(1)
                .filterExpression(new FilterExpressionBuilder().eq("payment_intent_id", paymentId).build())
                .build());
        if (docs.isEmpty()) {
            return PaymentResponse.builder()
                    .paymentIId(paymentId)
                    .message("No payment found for id " + paymentId + ".")
                    .build();
        }
        return describe(paymentId, docs.get(0).getMetadata());
    }

    @Tool(description = "Search payments stored in Chroma by inclusive UTC creation dates, metadata, currency and status. Returns one page of payment details.")
    @McpTool(name = "searchPayments", description = "Search payments stored in Chroma by inclusive UTC creation dates, metadata, currency and status. Returns one page of payment details.", generateOutputSchema = true)
    public PaymentSearchResult searchPayments(
            @ToolParam(description = "Optional inclusive start date in UTC, YYYY-MM-DD", required = false)
            @McpToolParam(description = "Optional inclusive start date in UTC, YYYY-MM-DD", required = false) String startDate,
            @ToolParam(description = "Optional inclusive end date in UTC, YYYY-MM-DD", required = false)
            @McpToolParam(description = "Optional inclusive end date in UTC, YYYY-MM-DD", required = false) String endDate,
            @ToolParam(description = "Optional metadata key/value pairs; all must match", required = false)
            @McpToolParam(description = "Optional metadata key/value pairs; all must match", required = false) Map<String, String> metadata,
            @ToolParam(description = "Optional three-letter currency code", required = false)
            @McpToolParam(description = "Optional three-letter currency code", required = false) String currency,
            @ToolParam(description = "Optional PaymentIntent status, e.g. succeeded", required = false)
            @McpToolParam(description = "Optional PaymentIntent status, e.g. succeeded", required = false) String status,
            @ToolParam(description = "Optional page size from 1 to 100; defaults to 10", required = false)
            @McpToolParam(description = "Optional page size from 1 to 100; defaults to 10", required = false) Integer limit,
            @ToolParam(description = "Optional nextPage offset from a previous search with the same filters and limit", required = false)
            @McpToolParam(description = "Optional nextPage offset from a previous search with the same filters and limit", required = false) String page) {
        return timed("searchPayments", () -> doSearchPayments(startDate, endDate, metadata, currency, status, limit, page));
    }

    private PaymentSearchResult doSearchPayments(String startDate, String endDate, Map<String, String> metadata,
                                                String currency, String status, Integer limit, String page) {
        LocalDate start = parseSearchDate(startDate, "startDate");
        LocalDate end = parseSearchDate(endDate, "endDate");
        if (start != null && end != null && start.isAfter(end)) {
            throw new IllegalArgumentException("startDate must not be after endDate");
        }
        if (limit != null && (limit < 1 || limit > 100)) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }
        int pageSize = limit == null ? 10 : limit;
        int offset = parseOffset(page, pageSize);
        List<Map<String, Object>> clauses = new ArrayList<>();
        if (start != null) {
            clauses.add(Map.of("created", Map.of("$gte", start.atStartOfDay().toEpochSecond(ZoneOffset.UTC))));
        }
        if (end != null) {
            clauses.add(Map.of("created", Map.of("$lt", end.plusDays(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC))));
        }
        if (metadata != null) {
            metadata.forEach((key, value) -> {
                requireSearchValue(key, "metadata key");
                requireSearchValue(value, "metadata value");
                clauses.add(Map.of(metadataStorageKey(key), Map.of("$eq", value)));
            });
        }
        if (currency != null) {
            requireSearchValue(currency, "currency");
            clauses.add(Map.of("currency", Map.of("$eq", currency)));
        }
        if (status != null) {
            requireSearchValue(status, "status");
            clauses.add(Map.of("status", Map.of("$eq", status)));
        }
        if (clauses.isEmpty()) {
            throw new IllegalArgumentException("Provide at least one search criterion");
        }
        Map<String, Object> where = clauses.size() == 1 ? clauses.get(0) : Map.of("$and", clauses);
        String tenant = chromaProperties.getTenantName();
        String database = chromaProperties.getDatabaseName();
        var collection = chromaApi.getCollection(tenant, database, chromaProperties.getCollectionName());
        if (collection == null || collection.id() == null) {
            throw new IllegalStateException("Chroma payment collection not found");
        }
        GetEmbeddingResponse response = chromaApi.getEmbeddings(tenant, database, collection.id(),
                new GetEmbeddingsRequest(null, where, pageSize + 1, offset, List.of(Include.METADATAS)));
        if (response == null || response.ids() == null || response.metadata() == null
                || response.ids().size() != response.metadata().size()) {
            throw new IllegalStateException("Chroma returned an invalid search response");
        }
        List<PaymentSearchDetails> payments = new ArrayList<>();
        int count = Math.min(pageSize, response.ids().size());
        for (int i = 0; i < count; i++) {
            Map<String, String> stored = response.metadata().get(i);
            if (stored == null || response.ids().get(i) == null) {
                throw new IllegalStateException("Chroma returned invalid payment details");
            }
            Map<String, String> paymentMetadata = new HashMap<>();
            stored.forEach((key, value) -> {
                if (!PAYMENT_FIELDS.contains(key) && !key.startsWith(METADATA_PREFIX)) {
                    paymentMetadata.put(key, value);
                }
            });
            stored.forEach((key, value) -> {
                if (key.startsWith(METADATA_PREFIX)) {
                    paymentMetadata.put(key.substring(METADATA_PREFIX.length()), value);
                }
            });
            payments.add(new PaymentSearchDetails(response.ids().get(i), storedLong(stored, "created"),
                    storedLong(stored, "amount"), stored.get("currency"), stored.get("status"), paymentMetadata));
        }
        boolean hasMore = response.ids().size() > pageSize;
        return new PaymentSearchResult(payments, hasMore, hasMore ? String.valueOf(offset + pageSize) : null);
    }

    private LocalDate parseSearchDate(String value, String name) {
        if (value == null) {
            return null;
        }
        try {
            LocalDate date = LocalDate.parse(value);
            if (date.getYear() < 1 || date.getYear() > 9999) {
                throw new IllegalArgumentException(name + " must be a date in YYYY-MM-DD format");
            }
            return date;
        } catch (DateTimeException e) {
            throw new IllegalArgumentException(name + " must be a date in YYYY-MM-DD format", e);
        }
    }

    private void requireSearchValue(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    private int parseOffset(String page, int pageSize) {
        if (page == null) {
            return 0;
        }
        try {
            int offset = Integer.parseInt(page);
            if (offset < 0 || offset > Integer.MAX_VALUE - pageSize) {
                throw new IllegalArgumentException("page must be a non-negative offset");
            }
            return offset;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("page must be a non-negative offset", e);
        }
    }

    private Long storedLong(Map<String, String> stored, String key) {
        String value = stored.get(key);
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Chroma returned invalid payment " + key, e);
        }
    }

    private String metadataStorageKey(String key) {
        return PAYMENT_FIELDS.contains(key) || key.startsWith(METADATA_PREFIX) ? METADATA_PREFIX + key : key;
    }

    public record PaymentSearchDetails(String id, Long created, Long amount, String currency, String status,
                                       Map<String, String> metadata) {}

    public record PaymentSearchResult(List<PaymentSearchDetails> payments, boolean hasMore, String nextPage) {}

    private PaymentResponse describe(String paymentId, Map<String, Object> m) {
        Object route = m.get("route");
        Object pax = m.get("pax_count");
        Object booking = m.get("flight_booking_id");
        PaymentResponse.PaymentResponseBuilder builder = PaymentResponse.builder();
        StringBuilder sb = new StringBuilder("The payment");
        if (route != null) {
            String[] parts = route.toString().split("-", 2);
            sb.append(" is for booking a trip");
            if (parts.length == 2) {
                builder.route(route.toString());
            } else {
                builder.route(route.toString());
            }
            if (pax != null) {
                builder.passengerCount(pax instanceof Number n ? n.intValue() : 0);
            }
        } else {
            builder.paymentIId(paymentId);
        }
        if (booking != null) {
            sb.append(" (booking ").append(booking).append(")");
            builder.bookingId(booking.toString());
        }
        builder.amount(formatAmount(m.get("amount")));
        builder.currency(String.valueOf(m.getOrDefault("currency", "")).toUpperCase());
        return builder.build();
    }

    private String formatAmount(Object amount) {
        if (amount instanceof Number n) {
            return String.format("%.2f", n.longValue() / 100.0);
        }
        return "unknown";
    }

    private void storePayment(String response) {
        try {
            JsonNode root = MAPPER.readTree(response);
            String id = root.path("id").asString("");
            if (id.isBlank()) {
                return;
            }
            Map<String, Object> docMetadata = new HashMap<>();
            docMetadata.put("payment_intent_id", id);
            docMetadata.put("amount", root.path("amount").asLong());
            docMetadata.put("currency", root.path("currency").asString(""));
            docMetadata.put("status", root.path("status").asString(""));
            if (root.path("created").isIntegralNumber()) {
                docMetadata.put("created", root.path("created").asLong());
            }

            StringBuilder content = new StringBuilder("Payment intent ").append(id)
                    .append(" of ").append(root.path("amount").asLong()).append(' ')
                    .append(root.path("currency").asString("")).append(" has status ")
                    .append(root.path("status").asString("")).append('.');
            root.path("metadata").properties().forEach(e -> {
                docMetadata.put(metadataStorageKey(e.getKey()), e.getValue().asString(""));
                content.append(' ').append(e.getKey()).append('=').append(e.getValue().asString(""));
            });

            vectorStore.add(List.of(new Document(id, content.toString(), docMetadata)));
        } catch (Exception e) {
            log.warn("Failed to store payment in vector store", e);
        }
    }
}

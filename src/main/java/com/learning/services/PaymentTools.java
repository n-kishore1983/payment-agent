package com.learning.services;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.learning.domain.PaymentResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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

    private final RestClient restClient;
    private final VectorStore vectorStore;

    @Autowired
    public PaymentTools(
            @Value("${app.stripe.base-url:https://api.stripe.com}") String baseUrl,
            @Value("${app.stripe.api-key:}") String apiKey,
            VectorStore vectorStore) {
        this(RestClient.builder()
                .baseUrl(baseUrl)
                .defaultHeaders(h -> h.setBasicAuth(apiKey, ""))
                .build(), vectorStore);
    }

    PaymentTools(RestClient restClient, VectorStore vectorStore) {
        this.restClient = restClient;
        this.vectorStore = vectorStore;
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
    public String createPayment(
            @ToolParam(description = "Amount in the smallest currency unit, e.g. 500 for 5.00") long amount,
            @ToolParam(description = "Three-letter ISO currency code, e.g. gbp") String currency,
            @ToolParam(description = "Stripe payment method id, e.g. pm_card_visa") String paymentMethod,
            @ToolParam(description = "Optional metadata key/value pairs, e.g. flight_booking_id, pax_count, route", required = false)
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
    public PaymentResponse getPaymentDetails(
            @ToolParam(description = "Stripe payment intent id, e.g. pi_3UOOmsD1tHVvFxVf0Gj1kp7E") String paymentId) {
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

            StringBuilder content = new StringBuilder("Payment intent ").append(id)
                    .append(" of ").append(root.path("amount").asLong()).append(' ')
                    .append(root.path("currency").asString("")).append(" has status ")
                    .append(root.path("status").asString("")).append('.');
            root.path("metadata").properties().forEach(e -> {
                docMetadata.put(e.getKey(), e.getValue().asString(""));
                content.append(' ').append(e.getKey()).append('=').append(e.getValue().asString(""));
            });

            vectorStore.add(List.of(new Document(id, content.toString(), docMetadata)));
        } catch (Exception e) {
            log.warn("Failed to store payment in vector store", e);
        }
    }
}

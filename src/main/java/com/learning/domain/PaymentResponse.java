package com.learning.domain;

import lombok.Builder;

@Builder
public record PaymentResponse(String paymentIId, String bookingId, String amount, String currency, String route, int passengerCount, String message) {
}

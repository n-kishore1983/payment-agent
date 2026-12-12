package com.learning.domain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentResponseTest {

    @Test
    void builderPopulatesAllFields() {
        PaymentResponse response = PaymentResponse.builder()
                .paymentIId("pi_1")
                .bookingId("BK1")
                .amount("5.00")
                .currency("GBP")
                .route("JFK-LHR")
                .passengerCount(2)
                .message("ok")
                .build();

        assertThat(response.paymentIId()).isEqualTo("pi_1");
        assertThat(response.bookingId()).isEqualTo("BK1");
        assertThat(response.amount()).isEqualTo("5.00");
        assertThat(response.currency()).isEqualTo("GBP");
        assertThat(response.route()).isEqualTo("JFK-LHR");
        assertThat(response.passengerCount()).isEqualTo(2);
        assertThat(response.message()).isEqualTo("ok");
    }

    @Test
    void equalityAndHashCode() {
        PaymentResponse a = PaymentResponse.builder().paymentIId("pi_1").build();
        PaymentResponse b = PaymentResponse.builder().paymentIId("pi_1").build();
        PaymentResponse c = PaymentResponse.builder().paymentIId("pi_2").build();

        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(c);
        assertThat(a.toString()).contains("pi_1");
    }
}

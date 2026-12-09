package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.payment.testsupport.PaymentStack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

class RefundPolicyIT {

    private static final String PATH = "/internal/v1/refund-policies/active";
    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() {
        app = PaymentStack.start();
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @Test
    void theActivePolicyIsTheSeededSlabTable() throws Exception {
        var reply = PaymentStack.call(app, "GET", PATH, PaymentStack.token("seatflow-booking", "service"), null, null);
        assertThat(reply.status()).isEqualTo(200);
        JsonNode body = new ObjectMapper().readTree(reply.body());
        assertThat(body.get("policyId").asText()).isEqualTo("00000000-0000-4000-8000-000000000001");
        assertThat(body.get("version").asInt()).isEqualTo(1);
        JsonNode slabs = body.get("slabs");
        assertThat(slabs).hasSize(3);
        assertThat(slabs.get(0).toString()).isEqualTo("{\"minSeconds\":172800,\"inclusive\":false,\"percent\":90}");
        assertThat(slabs.get(1).toString()).isEqualTo("{\"minSeconds\":43200,\"inclusive\":true,\"percent\":75}");
        assertThat(slabs.get(2).toString()).isEqualTo("{\"minSeconds\":14400,\"inclusive\":true,\"percent\":50}");
    }

    @Test
    void onlyTheBookingClientWithTheServiceRoleMayRead() throws Exception {
        assertThat(PaymentStack.call(app, "GET", PATH, PaymentStack.token("seatflow-notification", "service"), null,
                null).status()).isEqualTo(403);
        assertThat(PaymentStack.call(app, "GET", PATH, PaymentStack.token("seatflow-web", "customer"), null, null)
                .status()).isEqualTo(403);
        assertThat(PaymentStack.call(app, "GET", PATH, PaymentStack.token("seatflow-booking"), null, null).status())
                .isEqualTo(403);
        assertThat(PaymentStack.call(app, "GET", PATH, "garbage", null, null).status()).isEqualTo(401);
    }
}

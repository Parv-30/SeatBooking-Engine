package dev.seatflow.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Card data and contact PII never enter an event (project-rules.md invariant 11). */
class SensitiveKeysTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String VALUE = "4111111111111111";

    private static java.util.Optional<String> find(String json) throws Exception {
        return SensitiveKeys.find(JSON.readTree(json));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "cardNumber", "card_number", "CardNumber", "CARD-NUMBER", "pan", "PAN", "Pan", "cvv", "CVV", "cvc",
        "Cvc", "cardToken", "card_token", "contactEmail", "contact_name"
    })
    void isFoundAtAnyDepthAndInAnyCase(String key) throws Exception {
        String leaf = "{\"" + key + "\":\"" + VALUE + "\"}";
        assertThat(find(leaf)).contains(key);
        assertThat(find("{\"a\":{\"b\":" + leaf + "}}")).contains(key);
        assertThat(find("{\"a\":[1,[{\"ok\":1}," + leaf + "]]}")).contains(key);
        assertThat(find("{\"" + key + "\":null}")).contains(key);
    }

    @Test
    void ordinaryKeysAndValuesPass() throws Exception {
        assertThat(find("{\"company\":\"pan\",\"panel\":1,\"cardType\":\"x\",\"seats\":[\"A1\"],"
                + "\"note\":\"cvv\"}")).isEmpty();
    }
}

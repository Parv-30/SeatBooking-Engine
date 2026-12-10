package dev.seatflow.platform.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.Order;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Which database failures answer {@code 503 DB_UNAVAILABLE}, and which do not. */
class ApiExceptionHandlerTest {

    private static final Map<String, Supplier<RuntimeException>> FAILURES = Map.of(
            "no-transaction", () -> new CannotCreateTransactionException("secret detail"),
            "no-connection", () -> new DataAccessResourceFailureException("secret detail"),
            "recoverable", () -> new RecoverableDataAccessException("secret detail"),
            "lock", () -> new CannotAcquireLockException("secret detail"),
            "timeout", () -> new QueryTimeoutException("secret detail"),
            "commit", () -> new TransactionSystemException("secret detail"),
            "duplicate", () -> new DuplicateKeyException("secret detail"),
            "optimistic", () -> new OptimisticLockingFailureException("secret detail"));

    @RestController
    static class Failing {
        @GetMapping("/fail/{kind}")
        String fail(@PathVariable("kind") String kind) {
            throw FAILURES.get(kind).get();
        }
    }

    /** A service's own advice, which ranks before the platform's. */
    @RestControllerAdvice
    @Order(0)
    static class Conflicts {
        @ExceptionHandler(OptimisticLockingFailureException.class)
        ResponseEntity<ErrorBody> conflict() {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(new ErrorBody("VERSION_CONFLICT", "Conflict"));
        }
    }

    private static MockHttpServletResponse call(MockMvc mvc, String kind) throws Exception {
        return mvc.perform(get("/fail/" + kind)).andReturn().getResponse();
    }

    private final MockMvc platformOnly = MockMvcBuilders.standaloneSetup(new Failing())
            .setControllerAdvice(new ApiExceptionHandler()).build();

    @Test
    void anUnavailableOrBusyDatabaseIs503WithoutAnyExceptionText() throws Exception {
        for (String kind : new String[] {"no-transaction", "no-connection", "recoverable", "lock", "timeout", "commit"}) {
            MockHttpServletResponse response = call(platformOnly, kind);
            assertThat(response.getStatus()).as(kind).isEqualTo(503);
            assertThat(response.getContentAsString()).as(kind).contains("\"DB_UNAVAILABLE\"").doesNotContain("secret");
        }
    }

    @Test
    void aConstraintViolationAndALostVersionRaceAreNotAnOutage() throws Exception {
        for (String kind : new String[] {"duplicate", "optimistic"}) {
            MockHttpServletResponse response = call(platformOnly, kind);
            assertThat(response.getStatus()).as(kind).isEqualTo(500);
            assertThat(response.getContentAsString()).as(kind).doesNotContain("DB_UNAVAILABLE", "secret");
        }
    }

    @Test
    void aServiceThatAnswers409ForAVersionRaceStillDoes() throws Exception {
        MockMvc withService = MockMvcBuilders.standaloneSetup(new Failing())
                .setControllerAdvice(new ApiExceptionHandler(), new Conflicts()).build();

        MockHttpServletResponse response = call(withService, "optimistic");

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getContentAsString()).contains("VERSION_CONFLICT");
    }
}

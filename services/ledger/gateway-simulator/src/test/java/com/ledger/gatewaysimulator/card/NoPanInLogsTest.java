package com.ledger.gatewaysimulator.card;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Invariant 11: no card number or CVC in any log line, response or table. Everything logs at TRACE
 * (root), so framework debug and error paths are covered; only the categories that application.yml
 * pins stay quieter, and the raw-socket requests below show why they must.
 */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "sim.public-port=0", "sim.legacy.enabled=false",
        "logging.level.root=TRACE",
        "logging.level.com.ledger=TRACE",
        "logging.level.org.springframework.web=TRACE",
})
class NoPanInLogsTest extends CardTestSupport {

    private static final String PAN = "4111111111111111";
    /** Four digits and unusual, so that a hit is a leak and not a port or a fraction of a second. */
    private static final String CVC = "9137";
    /** The PAN or its first twelve digits, however the digits are spaced. */
    private static final Pattern PAN_PATTERN = Pattern.compile("4(?:[ -]?1){11}");
    private static final Pattern CVC_PATTERN = Pattern.compile(
            "(?<![0-9A-Za-z.])" + CVC + "(?![0-9A-Za-z])|(?i:cvc)[^0-9A-Za-z]{1,6}123(?![0-9])");

    @Autowired
    ConnectorConfig connectors;
    @Autowired
    TokenRateLimiter limiter;
    @Autowired
    JdbcTemplate jdbc;
    @LocalServerPort
    int internal;

    private final List<String> responses = new ArrayList<>();

    /** Logger levels belong to the JVM, not to this context: later test classes must not run at TRACE. */
    @AfterAll
    static void quietAgain() {
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).setLevel(Level.INFO);
        ((Logger) LoggerFactory.getLogger("com.ledger")).setLevel(null);
        ((Logger) LoggerFactory.getLogger("org.springframework.web")).setLevel(null);
    }

    @Test
    void neverWritesTheCardNumberOrCvc(CapturedOutput output) throws Exception {
        StringBuffer events = new StringBuffer();
        AppenderBase<ILoggingEvent> appender = capture(events);
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        root.addAppender(appender);
        try {
            exercise();
        } finally {
            root.detachAppender(appender);
            appender.stop();
        }

        // The capture works and the framework really was verbose.
        assertThat(root.getEffectiveLevel()).isEqualTo(Level.TRACE);
        assertThat(events.toString())
                .contains("canary-before").contains("canary-after")
                .contains("o.s.web.servlet.DispatcherServlet")
                .contains("POST \"/v1/card-tokens\"")
                .contains("BadSqlGrammarException");

        assertClean("log events", events.toString());
        assertClean("console", output.getAll());
        assertClean("responses", String.join("\n", responses));
        List<String> tables = jdbc.queryForList(
                "SELECT quote_ident(table_name) FROM information_schema.tables WHERE table_schema = 'public'",
                String.class);
        assertThat(tables).contains("sim_card_token");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM sim_card_token", Long.class)).isPositive();
        for (String table : tables) {
            assertClean("table " + table, String.join("\n",
                    jdbc.queryForList("SELECT row_to_json(t)::text FROM " + table + " t", String.class)));
        }
    }

    private void exercise() throws Exception {
        org.slf4j.Logger canary = LoggerFactory.getLogger("com.ledger.gatewaysimulator.canary");
        canary.trace("canary-before");
        int port = connectors.publicPort();
        String valid = card(PAN, 12, 2030, CVC);
        limiter.reset();

        expect(201, tokenize(port, valid));
        expect(201, tokenize(port, card(PAN, 12, 2030, "123")));
        // Invalid cards.
        expect(422, tokenize(port, card("4111111111111112", 12, 2030, CVC)));
        expect(422, tokenize(port, card(PAN, 1, 2020, CVC)));
        limiter.reset();
        // Malformed JSON that a parser would quote back in its error message.
        expect(422, tokenize(port, "{\"number\":" + PAN + "x,\"cvc\":\"" + CVC + "\"}"));
        expect(422, tokenize(port, "{\"number\":\"" + PAN + "\",\"cvc\":" + CVC + "x}"));
        expect(422, tokenize(port,
                "{\"number\":\"" + PAN + "\",\"expiryMonth\":\"" + PAN + "\",\"cvc\":\"" + CVC + "\"}"));
        expect(422, tokenize(port, "{\"" + PAN + "\":\"" + CVC + "\"}"));
        expect(422, tokenize(port, PAN + " " + CVC));
        expect(422, tokenize(port, valid + "}"));
        limiter.reset();
        expect(413, tokenize(port, valid + " ".repeat(3000)));
        expect(401, send(port, "POST", "/v1/card-tokens", valid,
                "Content-Type", "application/json", "Authorization", "Bearer " + PAN));
        // Content types whose bodies the framework would parse, store or report by itself.
        for (String type : new String[]{"application/x-www-form-urlencoded", "multipart/form-data; boundary=b",
                "text/plain"}) {
            expect(422, send(port, "POST", "/v1/card-tokens", "number=" + PAN + "%zz&cvc=" + CVC + "%",
                    "Content-Type", type, "Authorization", "Bearer " + KEY));
        }
        // Card data in a URL is the caller's fault; it still must not be logged.
        expect(422, send(port, "POST", "/v1/card-tokens?number=" + PAN + "&cvc=" + CVC, valid,
                "Content-Type", "application/json", "Authorization", "Bearer " + KEY));
        expect(404, send(port, "POST", "/v1/cards/" + PAN, valid, "Content-Type", "application/json"));
        // The internal connector.
        expect(401, send(internal, "POST", "/v1/card-tokens", valid, "Content-Type", "application/json"));
        limiter.reset();
        expect(201, send(internal, "POST", "/v1/card-tokens", valid, "Content-Type", "application/json",
                "Authorization", "Bearer " + KEY, "X-Sim-Service-Key", SERVICE_KEY));
        // Rate limited.
        limiter.reset();
        for (int i = 0; i < 12; i++) {
            responses.add(tokenize(port, valid).body());
        }
        assertThat(responses.get(responses.size() - 1)).contains("RATE_LIMITED");
        limiter.reset();
        // A server error while handling a valid card.
        jdbc.execute("ALTER TABLE sim_card_token RENAME TO sim_card_token_gone");
        try {
            expect(500, tokenize(port, valid));
        } finally {
            jdbc.execute("ALTER TABLE sim_card_token_gone RENAME TO sim_card_token");
        }
        // Requests that Tomcat itself rejects or half-reads, before any application code runs.
        String head = "Host: x\r\nContent-Type: application/json\r\nAuthorization: Bearer " + KEY + "\r\n";
        raw(port, "POST /v1/card-tokens?number=" + PAN + "{&cvc=" + CVC + " HTTP/1.1\r\n" + head + "\r\n");
        raw(port, "POST /v1/card-tokens HTTP/1.1\r\n" + head + "number " + PAN + " " + CVC + "\r\n\r\n");
        // A Content-Length that is too short: the rest of the body is read as the next request.
        raw(port, "POST /v1/card-tokens HTTP/1.1\r\n" + head + "Content-Length: 2\r\n\r\n{}" + valid + "\r\n\r\n");
        raw(port, "POST /v1/card-tokens HTTP/1.1\r\n" + head + "Transfer-Encoding: chunked\r\n\r\n"
                + PAN + "-" + CVC + "\r\n\r\n");
        raw(port, PAN + "{" + CVC + " / HTTP/1.1\r\nHost: x\r\n\r\n");
        canary.trace("canary-after");
    }

    private void expect(int status, HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(status);
        responses.add(response.body());
    }

    private void raw(int port, String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(2000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            socket.shutdownOutput();
            try {
                responses.add(new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1));
            } catch (SocketTimeoutException e) {
                // Kept open by the server; whatever it logged is already captured.
            }
        }
    }

    private static void assertClean(String where, String text) {
        assertThat(leaks(text)).as("card data in %s", where).isEmpty();
    }

    /** The offending lines, so that a failure says which logger leaked. */
    private static List<String> leaks(String text) {
        return text.lines()
                .filter(line -> PAN_PATTERN.matcher(line).find() || CVC_PATTERN.matcher(line).find())
                .map(line -> line.length() > 300 ? line.substring(0, 300) : line)
                .distinct().limit(10).toList();
    }

    /** Message, logger, MDC and the whole exception chain of every event. */
    private static AppenderBase<ILoggingEvent> capture(StringBuffer into) {
        AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                into.append(event.getLoggerName().replace("org.springframework.", "o.s.")).append(' ')
                        .append(event.getFormattedMessage()).append(' ')
                        .append(event.getMDCPropertyMap()).append('\n');
                for (IThrowableProxy t = event.getThrowableProxy(); t != null; t = t.getCause()) {
                    into.append(t.getClassName()).append(": ").append(t.getMessage()).append('\n');
                    for (IThrowableProxy suppressed : t.getSuppressed()) {
                        into.append(suppressed.getClassName()).append(": ")
                                .append(suppressed.getMessage()).append('\n');
                    }
                }
            }
        };
        appender.setContext((LoggerContext) LoggerFactory.getILoggerFactory());
        appender.start();
        return appender;
    }
}

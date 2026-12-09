package dev.seatflow.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Payment and refund status change only through the machines: SQL that writes status lives in *Store
 * classes, in methods that take a {@link Decision} and read it.
 *
 * <p><b>This is a tripwire, not a guarantee.</b> It scans source text for the usual ways of writing a
 * status (SQL {@code SET ... status}, setters, {@code withStatus}, {@code @Modifying}, concatenated SQL,
 * persistence classes outside a Store) and catches careless bypasses; a determined or exotic one (reflection,
 * generated SQL, a Store method that reads the decision but applies it wrongly) passes. The real guards are
 * the Store integration tests and the CHECK constraints on the status columns.
 */
class NoDirectStatusWriteArchTest {

    private static final Path MAIN = Path.of("src/main/java");
    /** uppercase SET, then status within the same statement: also {@code SET p.status}, {@code SET (status, x)},
     *  {@code SET a = 1, status = 'X'} and text split by string concatenation. */
    private static final Pattern STATUS_SQL = Pattern.compile("\\bSET\\b[^;]{0,300}?\\bstatus\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CONCATENATED_SET = Pattern.compile("\\bSET\\s*\"\\s*\\+|\"\\s*\\+\\s*\"\\s*SET\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SETTER = Pattern.compile(
            "\\.\\s*(?:set|with)Status\\s*\\(|\\bstatus\\s*=\\s*[A-Z]\\w*Status\\.");
    private static final Pattern PERSISTENCE = Pattern.compile(
            "@Modifying|\\bJdbcTemplate\\b|\\bNamedParameterJdbcTemplate\\b|\\bJdbcClient\\b|\\bEntityManager\\b");
    private static final Pattern METHOD = Pattern.compile(
            "(?s)\\b(\\w+)\\s*\\(([^()]*)\\)\\s*(?:throws[^{;]*)?\\{");
    private static final Pattern DECISION_PARAM = Pattern.compile("\\bDecision\\s+(\\w+)");

    /** Returns the violations of one source file. */
    static List<String> violations(String fileName, String source) {
        List<String> found = new ArrayList<>();
        boolean store = fileName.endsWith("Store.java");
        if (SETTER.matcher(source).find()) {
            found.add(fileName + ": direct status assignment");
        }
        if (CONCATENATED_SET.matcher(source).find()) {
            found.add(fileName + ": SQL assembled by concatenation");
        }
        if (!store && PERSISTENCE.matcher(source).find()) {
            found.add(fileName + ": persistence API outside a *Store class");
        }
        Matcher write = STATUS_SQL.matcher(source);
        while (write.find()) {
            if (!store) {
                found.add(fileName + ": status SQL outside a *Store class at offset " + write.start());
                continue;
            }
            String params = null;
            int bodyStart = -1;
            Matcher method = METHOD.matcher(source.substring(0, write.start()));
            while (method.find()) {
                params = method.group(2);
                bodyStart = method.end();
            }
            Matcher decision = params == null ? null : DECISION_PARAM.matcher(params);
            if (decision == null || !decision.find()) {
                found.add(fileName + ": status-writing method does not take a Decision at offset " + write.start());
                continue;
            }
            String body = source.substring(bodyStart, bodyEnd(source, bodyStart));
            if (!Pattern.compile("\\b" + decision.group(1) + "\\s*\\.\\s*(?:action|id)\\s*\\(").matcher(body).find()) {
                found.add(fileName + ": status-writing method ignores its Decision at offset " + write.start());
            }
        }
        return found;
    }

    /** Index of the brace closing the body that starts at {@code start} (just after its opening brace). */
    private static int bodyEnd(String source, int start) {
        int depth = 1;
        for (int i = start; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i;
            }
        }
        return source.length();
    }

    @Test
    void mainSourcesNeverWriteStatusOutsideAStoreDecisionMethod() throws IOException {
        assertThat(MAIN).isDirectory();
        List<String> all = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                all.addAll(violations(file.getFileName().toString(), Files.readString(file)));
            }
        }
        assertThat(all).isEmpty();
    }

    private static String wrap(String statement) {
        return "class X { void f(Object o) { " + statement + " } }";
    }

    @Test
    void theScannerCatchesTheBypassSpellings() {
        List<String> bypasses = List.of(
                "jdbc.update(\"UPDATE payment SET status = ? WHERE id = ?\");",
                "jdbc.update(\"UPDATE payment SET retry_count = 1, status = ?\");",
                "jdbc.update(\"UPDATE payment p SET p.status = ?\");",
                "jdbc.update(\"UPDATE payment SET (status, retry_count) = (?, ?)\");",
                "jdbc.update(\"UPDATE payment SET note = 'a' || 'b', status = 'FAILED'\");",
                "jdbc.update(\"UPDATE payment SET \" + \"status = ?\");",
                "String sql = \"UPDATE payment SET \" + column + \" = ?\";",
                "p.setStatus(PaymentStatus.FAILED);",
                "payment = payment.withStatus(PaymentStatus.FAILED);",
                "status = PaymentStatus.FAILED;");
        for (String statement : bypasses) {
            assertThat(violations("PaymentService.java", wrap(statement))).as(statement).isNotEmpty();
        }
        assertThat(violations("PaymentRepo.java", "interface R { @Modifying @Query(\"x\") int f(); }")).isNotEmpty();
        assertThat(violations("PaymentService.java", "import org.springframework.jdbc.core.JdbcTemplate; class X { }"))
                .isNotEmpty();
    }

    @Test
    void aStoreMustTakeAndReadADecision() {
        String sql = "jdbc.update(\"UPDATE payment SET status = ?\");";
        assertThat(violations("PaymentStore.java", "class S { void raw(String s) { " + sql + " } }")).isNotEmpty();
        assertThat(violations("PaymentStore.java",
                "class S { void apply(Decision decision, int id) { " + sql + " } }"))
                .as("takes a Decision but ignores it").isNotEmpty();
        assertThat(violations("PaymentStore.java",
                "class S { void apply(Decision decision, int id) { if (decision.action() == MOVE) { " + sql
                        + " } } }")).isEmpty();
    }

    @Test
    void unrelatedSqlIsFine() {
        assertThat(violations("PaymentService.java",
                wrap("jdbc.update(\"UPDATE payment SET retry_count = 1 WHERE id = ?\");")))
                .isEmpty();
    }
}

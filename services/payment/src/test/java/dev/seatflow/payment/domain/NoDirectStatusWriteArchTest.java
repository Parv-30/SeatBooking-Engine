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

/** Payment and refund status change only through the machines: SQL that writes status lives in *Store
 *  classes, in methods that take a {@link Decision}; nothing else assigns a status. */
class NoDirectStatusWriteArchTest {

    private static final Path MAIN = Path.of("src/main/java");
    private static final Pattern STATUS_WRITE = Pattern.compile(
            "(?is)\\bSET\\s+(?:[^;\"]*?,\\s*)?status\\s*=|\\bSET\\s+status\\b|,\\s*status\\s*=\\s*[?:]");
    private static final Pattern STATUS_SETTER = Pattern.compile("\\.\\s*setStatus\\s*\\(|\\bstatus\\s*=\\s*[A-Z]\\w*Status\\.");
    private static final Pattern METHOD = Pattern.compile(
            "(?s)\\b(\\w+)\\s*\\(([^()]*)\\)\\s*(?:throws[^{;]*)?\\{");

    /** Returns the violations of one source file. */
    static List<String> violations(String fileName, String source) {
        List<String> found = new ArrayList<>();
        boolean store = fileName.endsWith("Store.java");
        Matcher setter = STATUS_SETTER.matcher(source);
        while (setter.find()) {
            found.add(fileName + ": direct status assignment near offset " + setter.start());
        }
        Matcher write = STATUS_WRITE.matcher(source);
        while (write.find()) {
            if (!store) {
                found.add(fileName + ": status SQL outside a *Store class at offset " + write.start());
                continue;
            }
            String params = null;
            Matcher method = METHOD.matcher(source.substring(0, write.start()));
            while (method.find()) {
                params = method.group(2);
            }
            if (params == null || !Pattern.compile("\\bDecision\\s+\\w+").matcher(params).find()) {
                found.add(fileName + ": status-writing method does not take a Decision at offset " + write.start());
            }
        }
        return found;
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

    @Test
    void theScannerCatchesWhatItShould() {
        String sql = "class X { void f() { jdbc.update(\"UPDATE payment SET status = ? WHERE id = ?\"); } }";
        assertThat(violations("PaymentService.java", sql)).isNotEmpty();
        assertThat(violations("PaymentService.java",
                "class X { void f() { jdbc.update(\"UPDATE payment SET retry_count = 1, status = ?\"); } }"))
                .isNotEmpty();
        assertThat(violations("X.java", "class X { void f(Payment p) { p.setStatus(PaymentStatus.FAILED); } }"))
                .isNotEmpty();
        assertThat(violations("PaymentStore.java",
                "class S { void raw(String s) { jdbc.update(\"UPDATE payment SET status = ?\"); } }")).isNotEmpty();
        assertThat(violations("PaymentStore.java",
                "class S { void apply(Decision decision, int id) { jdbc.update(\"UPDATE payment SET status = ?\"); } }"))
                .isEmpty();
        assertThat(violations("PaymentService.java",
                "class X { void f() { jdbc.update(\"UPDATE payment SET retry_count = 1\"); } }")).isEmpty();
    }
}

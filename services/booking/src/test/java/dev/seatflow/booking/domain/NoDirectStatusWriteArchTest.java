package dev.seatflow.booking.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Booking status changes only through the machine: the SQL that writes {@code booking.status} lives in
 * {@code BookingStore}, in a method that takes a {@link Code} and reads it. Writes to other tables' status columns
 * (saga_state, ticket) may live in any *Store class.
 *
 * <p><b>This is a tripwire, not a guarantee.</b> It scans source text for the usual ways of writing a status (SQL
 * {@code SET ... status}, setters, {@code withStatus}, {@code @Modifying}, concatenated SQL, persistence classes
 * outside a Store, an insert into booking outside BookingStore) and catches careless bypasses; a determined or
 * exotic one (reflection, generated SQL, a Store method that reads the code but applies it wrongly) passes. The
 * real guards are the Store integration tests, the machine's own source-state check in {@code move}, and the CHECK
 * constraints on the status columns.
 */
class NoDirectStatusWriteArchTest {

    private static final Path MAIN = Path.of("src/main/java");
    private static final String BOOKING_STORE = "BookingStore.java";
    /** UPDATE of the booking table (optionally schema-qualified or quoted, with an alias), then SET ... status in the same statement. */
    private static final Pattern BOOKING_STATUS_SQL = Pattern.compile(
            "\\bUPDATE\\s+(?:ONLY\\s+)?(?:\"?\\w+\"?\\s*\\.\\s*)?\"?booking\"?(?![\\w])[^;]{0,200}?\\bSET\\b[^;]{0,300}?\\bstatus\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    /** any table: SET, then status within the same statement (SET p.status, SET (status, x), SET a = 1, status = ...). */
    private static final Pattern ANY_STATUS_SQL = Pattern.compile("\\bSET\\b[^;]{0,300}?\\bstatus\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern BOOKING_INSERT = Pattern.compile(
            "\\bINSERT\\s+INTO\\s+(?:\"?\\w+\"?\\s*\\.\\s*)?\"?booking\"?(?![\\w])", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONCATENATED_SET = Pattern.compile("\\bSET\\s*\"\\s*\\+|\"\\s*\\+\\s*\"\\s*SET\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SETTER = Pattern.compile(
            "\\.\\s*(?:set|with)Status\\s*\\(|\\bstatus\\s*=\\s*[A-Z]\\w*Status\\.");
    private static final Pattern PERSISTENCE = Pattern.compile(
            "@Modifying|\\bJdbcTemplate\\b|\\bNamedParameterJdbcTemplate\\b|\\bJdbcClient\\b|\\bEntityManager\\b");
    private static final Pattern METHOD = Pattern.compile(
            "(?s)\\b(\\w+)\\s*\\(([^()]*)\\)\\s*(?:throws[^{;]*)?\\{");
    private static final Set<String> NOT_METHODS = Set.of("if", "for", "while", "switch", "catch", "try", "synchronized");
    /** A MOVE must come from BookingMachine.decide: no one else calls the factory or constructor (also blocks reflection-free forging). */
    private static final Pattern CODE_FORGERY = Pattern.compile(
            "\\bCode\\s*\\.\\s*move\\s*\\(|\\bnew\\s+Code\\s*\\(|\\bCode\\s*\\.\\s*of\\s*\\(");
    private static final Pattern CODE_PARAM = Pattern.compile("\\bCode\\s+(\\w+)");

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
        if (!fileName.equals("BookingMachine.java") && !fileName.equals("Code.java")
                && CODE_FORGERY.matcher(source).find()) {
            found.add(fileName + ": makes a Code itself instead of taking it from BookingMachine.decide");
        }
        if (!fileName.equals(BOOKING_STORE) && BOOKING_INSERT.matcher(source).find()) {
            found.add(fileName + ": insert into booking outside BookingStore");
        }
        if (!store) {
            if (ANY_STATUS_SQL.matcher(source).find()) {
                found.add(fileName + ": status SQL outside a *Store class");
            }
            return found;
        }
        Matcher write = BOOKING_STATUS_SQL.matcher(source);
        while (write.find()) {
            if (!fileName.equals(BOOKING_STORE)) {
                found.add(fileName + ": booking status SQL outside BookingStore at offset " + write.start());
                continue;
            }
            String params = null;
            int bodyStart = -1;
            Matcher method = METHOD.matcher(source.substring(0, write.start()));
            while (method.find()) {
                if (!NOT_METHODS.contains(method.group(1))) {
                    params = method.group(2);
                    bodyStart = method.end();
                }
            }
            Matcher code = params == null ? null : CODE_PARAM.matcher(params);
            if (code == null || !code.find()) {
                found.add(fileName + ": status-writing method does not take a Code at offset " + write.start());
                continue;
            }
            String body = source.substring(bodyStart, bodyEnd(source, bodyStart));
            // read directly (code.kind()) or handed to a helper that checks it (checkedTarget(booking, code))
            if (!Pattern.compile("\\b" + code.group(1) + "\\b").matcher(body).find()) {
                found.add(fileName + ": status-writing method ignores its Code at offset " + write.start());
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
    void mainSourcesNeverWriteBookingStatusOutsideTheStoreMoveMethod() throws IOException {
        assertThat(MAIN).isDirectory();
        List<String> all = new ArrayList<>();
        int scanned = 0;
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                all.addAll(violations(file.getFileName().toString(), Files.readString(file)));
                scanned++;
            }
        }
        assertThat(scanned).isGreaterThan(5);
        assertThat(all).isEmpty();
    }

    @Test
    void theRealStoreIsRecognisedAsTheWriter() throws IOException {
        String source = Files.readString(MAIN.resolve("dev/seatflow/booking/store/BookingStore.java"));
        assertThat(BOOKING_STATUS_SQL.matcher(source).find()).as("the scanner sees the real status write").isTrue();
    }

    private static String wrap(String statement) {
        return "class X { void f(Object o) { " + statement + " } }";
    }

    @Test
    void theScannerCatchesTheBypassSpellings() {
        List<String> bypasses = List.of(
                "jdbc.update(\"UPDATE booking SET status = ? WHERE booking_id = ?\");",
                "jdbc.update(\"UPDATE booking SET version = 1, status = ?\");",
                "jdbc.update(\"UPDATE booking b SET b.status = ?\");",
                "jdbc.update(\"UPDATE public.booking SET (status, version) = (?, ?)\");",
                "jdbc.update(\"UPDATE booking.booking SET note = 'a' || 'b', status = 'EXPIRED'\");",
                "jdbc.update(\"UPDATE \\\"booking\\\" SET status = ?\");",
                "jdbc.update(\"UPDATE ONLY booking SET status = ?\");",
                "jdbc.update(\"UPDATE booking SET \" + \"status = ?\");",
                "String sql = \"UPDATE booking SET \" + column + \" = ?\";",
                "b.setStatus(BookingStatus.CONFIRMED);",
                "booking = booking.withStatus(BookingStatus.CONFIRMED);",
                "status = BookingStatus.CONFIRMED;",
                "jdbc.update(\"INSERT INTO booking (booking_id, status) VALUES (?, 'CONFIRMED')\");");
        for (String statement : bypasses) {
            assertThat(violations("BookingService.java", wrap(statement))).as(statement).isNotEmpty();
        }
        for (String forged : List.of("Code c = Code.move(14);", "Code c = new Code(Kind.MOVE, 14);", "Code c = Code.of(Kind.STALE);")) {
            assertThat(violations("BookingService.java", wrap(forged))).as(forged).isNotEmpty();
        }
        assertThat(violations("BookingMachine.java", wrap("Code c = Code.move(14);"))).isEmpty();
        assertThat(violations("BookingRepo.java", "interface R { @Modifying @Query(\"x\") int f(); }")).isNotEmpty();
        assertThat(violations("BookingService.java", "import org.springframework.jdbc.core.JdbcTemplate; class X { }"))
                .isNotEmpty();
        assertThat(violations("BookingService.java", wrap("jdbc.update(\"UPDATE saga_state SET status = ?\");")))
                .as("any status SQL outside a Store").isNotEmpty();
    }

    @Test
    void onlyBookingStoreMayWriteBookingStatusAndOnlyInAMethodThatTakesAndReadsACode() {
        String sql = "jdbc.update(\"UPDATE booking SET status = ?\");";
        assertThat(violations("SagaStore.java", "class S { void f(Code code) { if (code.isMove()) { " + sql + " } } }"))
                .as("another Store").isNotEmpty();
        assertThat(violations("BookingStore.java", "class S { void raw(String s) { " + sql + " } }")).isNotEmpty();
        assertThat(violations("BookingStore.java", "class S { void apply(Code code, int id) { " + sql + " } }"))
                .as("takes a Code but ignores it").isNotEmpty();
        assertThat(violations("BookingStore.java",
                "class S { void apply(Code code, int id) { if (code.isMove()) { " + sql + " } } }")).isEmpty();
        assertThat(violations("BookingStore.java",
                "class S { void apply(Code code, int id) { if (id > 0) { x(); } " + sql + " code.kind(); } }")).isEmpty();
        assertThat(violations("BookingStore.java",
                "class S { void apply(Code code, int id) { if (id > 0) { x(); } " + sql + " } }"))
                .as("never reads the code").isNotEmpty();
        assertThat(violations("BookingStore.java",
                "class S { boolean apply(Booking b, Code code, int id) { int to = check(b, code); " + sql + " } }"))
                .as("handing the code to a checking helper counts as reading it").isEmpty();
    }

    @Test
    void unrelatedSqlIsFine() {
        assertThat(violations("BookingService.java",
                wrap("jdbc.update(\"UPDATE booking SET retry_count = 1 WHERE id = ?\");"))).isEmpty();
        assertThat(violations("BookingStore.java", "class S { void f() { jdbc.update(\"UPDATE booking SET status_reason = ?\"); } }"))
                .isEmpty();
        assertThat(violations("SagaStore.java", "class S { void f() { jdbc.update(\"UPDATE saga_state SET status = ?\"); } }"))
                .isEmpty();
        assertThat(violations("BookingStore.java", "class S { void f() { jdbc.update(\"UPDATE booking_seat SET status = ?\"); } }"))
                .isEmpty();
    }
}

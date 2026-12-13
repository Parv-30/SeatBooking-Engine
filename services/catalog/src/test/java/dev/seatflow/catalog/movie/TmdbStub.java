package dev.seatflow.catalog.movie;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** A local stand-in for api.themoviedb.org; no test reaches the real one. */
final class TmdbStub implements AutoCloseable {

    record Reply(int status, String body) {}

    static final String ONE_FILM = "{\"results\":[{\"id\":7,\"title\":\"Stub Film\",\"overview\":\"o\","
            + "\"original_language\":\"hi\",\"poster_path\":\"/p.jpg\",\"release_date\":\"2026-11-01\","
            + "\"adult\":false}]}";
    static final String DETAIL = "{\"runtime\":121,\"genres\":[{\"id\":18,\"name\":\"Drama\"}]}";

    /** One "Authorization URI" line per request. */
    final List<String> seen = new CopyOnWriteArrayList<>();
    private final HttpServer server;

    /** The function gets the request path and says what to answer. */
    TmdbStub(Function<String, Reply> replies) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            seen.add(exchange.getRequestHeaders().getFirst("Authorization") + " " + exchange.getRequestURI());
            Reply reply = replies.apply(exchange.getRequestURI().getPath());
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            if (reply.status() / 100 == 3) {
                exchange.getResponseHeaders().add("Location", "/elsewhere");
            }
            exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    static TmdbStub with(int status, String list) throws IOException {
        return new TmdbStub(path -> new Reply(status, path.endsWith("now_playing") ? list : DETAIL));
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

package demo.graphai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

/**
 * Small REST layer over the same Retrieval and Dataset code the CLI uses, using only the JDK's built-in HTTP server.
 * Requests run one at a time (one connection, one local model).
 *
 *   GET  /health
 *   POST /load[?reset=true]   (load the CSVs, create the vector index, embed the recipes)
 *   POST /search {"question": "..."}                  step 1: vector hits only   (question optional)
 *   POST /expand {"recipeIds": [...], "question": "..."}   step 2: graph facts and extra recipes for those seeds
 *   POST /ask    {"mode": "plain|vector|graph|all", "question": "..."}   (question optional)
 * /search, /expand and /ask return the same readable text the `ask` command prints; /health and /load return JSON.
 */
public final class Server {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final GraphStore store;
    private final OllamaClient ollama;
    private final Config cfg;
    private final Retrieval retrieval;

    public Server(GraphStore store, OllamaClient ollama, Config cfg) {
        this.store = store;
        this.ollama = ollama;
        this.cfg = cfg;
        this.retrieval = new Retrieval(store, ollama);
    }

    /** Start listening on localhost and block until the JVM is stopped (Ctrl-C). */
    public void run() throws IOException, InterruptedException {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", cfg.port()), 0);
        http.createContext("/health", ex -> handle(ex, "GET", this::health));
        http.createContext("/load", ex -> handle(ex, "POST", this::load));
        http.createContext("/search", ex -> handle(ex, "POST", this::search));
        http.createContext("/expand", ex -> handle(ex, "POST", this::expand));
        http.createContext("/ask", ex -> handle(ex, "POST", this::ask));
        http.setExecutor(Executors.newSingleThreadExecutor()); // one request at a time: one store connection, one local model

        CountDownLatch done = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutting down...");
            http.stop(0);
            store.close();
            done.countDown();
        }));
        http.start();
        System.out.println("Listening on http://127.0.0.1:" + cfg.port() + "  (GET /health, POST /load, /search, /expand, /ask). Ctrl-C to stop.");
        done.await();
    }

    // ---- Handlers -------------------------------------------------------------------------------------

    private interface Handler {
        Object handle(HttpExchange ex) throws Exception;
    }

    private Object health(HttpExchange ex) {
        store.verifyConnectivity();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("database", store.describe());
        out.put("chatModel", cfg.chatModel());
        out.put("embedModel", cfg.embedModel());
        return out;
    }

    private Object load(HttpExchange ex) {
        String query = ex.getRequestURI().getQuery();
        boolean reset = query != null && query.contains("reset=true");
        Dataset.load(store, ollama, cfg, reset);
        return Map.of("status", "loaded", "reset", reset);
    }

    private Object search(HttpExchange ex) throws IOException {
        String question = question(readBody(ex));
        return retrieval.searchReport(question);
    }

    private Object expand(HttpExchange ex) throws IOException {
        JsonNode body = readBody(ex);
        JsonNode ids = body.path("recipeIds");
        if (!ids.isArray() || ids.isEmpty()) {
            throw new IllegalArgumentException("Send recipeIds as a JSON array, e.g. recipeIds:='[\"recipe_00_001\"]'");
        }
        List<String> recipeIds = new ArrayList<>();
        ids.forEach(n -> recipeIds.add(n.asText()));
        return retrieval.expandReport(recipeIds, question(body));
    }

    private static JsonNode readBody(HttpExchange ex) throws IOException {
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        return raw.isBlank() ? JSON.createObjectNode() : JSON.readTree(raw);
    }

    private Object ask(HttpExchange ex) throws IOException {
        JsonNode body = readBody(ex);
        String mode = body.path("mode").asText("graph");
        return retrieval.ask(mode, question(body));
    }

    private static String question(JsonNode body) {
        String question = body.path("question").asText(Main.DEFAULT_QUESTION);
        return question.isBlank() ? Main.DEFAULT_QUESTION : question;
    }

    // ---- Plumbing -------------------------------------------------------------------------------------

    private static void handle(HttpExchange ex, String method, Handler handler) throws IOException {
        int status = 200;
        Object payload;
        try {
            if (!ex.getRequestMethod().equals(method)) {
                status = 405;
                payload = Map.of("error", "Use " + method + " for " + ex.getRequestURI().getPath());
            } else {
                System.out.println(method + " " + ex.getRequestURI());
                payload = handler.handle(ex);
            }
        } catch (IllegalArgumentException e) {
            status = 400;
            payload = Map.of("error", String.valueOf(e.getMessage()));
        } catch (Exception e) {
            status = 500;
            System.err.println("Request failed: " + e);
            payload = Map.of("error", String.valueOf(e.getMessage()));
        }
        // Retrieval steps return a readable text report (the same text the terminal shows); the rest return JSON.
        boolean text = payload instanceof String;
        byte[] bytes = text ? ((String) payload).getBytes(StandardCharsets.UTF_8)
                : JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(payload);
        ex.getResponseHeaders().set("Content-Type", (text ? "text/plain" : "application/json") + "; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (var out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}

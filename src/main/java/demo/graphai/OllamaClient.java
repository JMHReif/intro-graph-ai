package demo.graphai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Minimal client for a local Ollama server: embeddings and chat. */
public final class OllamaClient {

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final String baseUrl;
    private final String embedModel;
    private final int embedDims;
    private final String chatModel;

    public OllamaClient(Config cfg) {
        this.baseUrl = cfg.ollamaUrl().replaceAll("/+$", "");
        this.embedModel = cfg.embedModel();
        this.embedDims = cfg.embedDims();
        this.chatModel = cfg.chatModel();
    }

    /** Embed one piece of text. Fails loudly if the model's dimensions do not match EMBED_DIMS. */
    public List<Double> embed(String text) {
        ObjectNode body = json.createObjectNode();
        body.put("model", embedModel);
        body.put("input", text);
        JsonNode resp = post("/api/embed", body, Duration.ofMinutes(2));
        JsonNode vec = resp.path("embeddings").path(0);
        if (!vec.isArray() || vec.isEmpty()) {
            throw new IllegalStateException("Ollama returned no embedding: " + resp);
        }
        List<Double> out = new ArrayList<>(vec.size());
        for (JsonNode n : vec) out.add(n.asDouble());
        if (out.size() != embedDims) {
            throw new IllegalStateException("Model " + embedModel + " returned " + out.size()
                    + " dimensions but EMBED_DIMS is " + embedDims + ". Update EMBED_DIMS (and reload with --reset).");
        }
        return out;
    }

    /** One system + user turn, no streaming, temperature 0 so demo runs are repeatable. */
    public String chat(String system, String user) {
        ObjectNode body = json.createObjectNode();
        body.put("model", chatModel);
        body.put("stream", false);
        body.put("think", false);       // skip the reasoning trace thinking models (qwen3) generate first; much faster
        body.put("keep_alive", "30m");  // keep the model in memory between demo steps (default unloads after 5 minutes)
        body.putObject("options").put("temperature", 0).put("num_ctx", 8192);  // room for several recipes in the prompt
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", user);
        JsonNode resp = post("/api/chat", body, Duration.ofMinutes(5));
        String content = resp.path("message").path("content").asText("");
        if (content.isBlank()) throw new IllegalStateException("Ollama returned no chat content: " + resp);
        return content.strip();
    }

    private JsonNode post(String path, ObjectNode body, Duration timeout) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                throw new IllegalStateException("Ollama " + path + " returned HTTP " + resp.statusCode() + ": " + resp.body()
                        + "\nIs the model pulled? Try: ollama pull " + (path.contains("embed") ? embedModel : chatModel));
            }
            return json.readTree(resp.body());
        } catch (IOException e) {
            throw new IllegalStateException("Could not reach Ollama at " + baseUrl + ". Is it running? (" + e.getMessage() + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling Ollama", e);
        }
    }
}

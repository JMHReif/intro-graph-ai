package demo.graphai;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Settings from environment variables, falling back to a local .env file. */
public record Config(
        String neo4jUri,
        String neo4jUsername,
        String neo4jPassword,
        String neo4jDatabase,
        String ollamaUrl,
        String embedModel,
        int embedDims,
        String chatModel,
        int port,
        String dataDir) {

    public static Config load() {
        // Environment variables win over the .env file.
        Map<String, String> file = readDotEnv(Path.of(".env"));
        return new Config(
                get("NEO4J_URI", file, "bolt://localhost:7687"),
                get("NEO4J_USERNAME", file, "relate"),
                get("NEO4J_PASSWORD", file, ""),
                get("NEO4J_DATABASE", file, "default"),
                get("OLLAMA_URL", file, "http://localhost:11434"),
                get("EMBED_MODEL", file, "nomic-embed-text"),
                Integer.parseInt(get("EMBED_DIMS", file, "768")),
                get("CHAT_MODEL", file, "qwen3:14b"),
                Integer.parseInt(get("PORT", file, "8080")),
                get("DATA_DIR", file, "import"));
    }

    private static String get(String key, Map<String, String> file, String fallback) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) v = file.get(key);
        return (v == null || v.isBlank()) ? fallback : v;
    }

    static Map<String, String> readDotEnv(Path path) {
        Map<String, String> out = new HashMap<>();
        if (!Files.isRegularFile(path)) return out;
        try {
            List<String> lines = Files.readAllLines(path);
            for (String raw : lines) {
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).strip();
                String v = line.substring(eq + 1).strip();
                if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'")))) {
                    v = v.substring(1, v.length() - 1);
                }
                out.put(k, v);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not read " + path, e);
        }
        return out;
    }
}

package demo.graphai;

import java.util.Arrays;

/**
 * Commands:
 *   serve                         start the REST server (see Server)
 *   check                         verify the graph database and the Ollama models
 *   load [--reset]                load the CSVs in DATA_DIR (default import/), create the vector index, embed the recipes
 *   ask <plain|vector|graph|all> ["question"]
 */
public final class Main {

    static final String DEFAULT_QUESTION =
            "I have leftover buttermilk. What recipes can I make or what can I use instead?";

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
            return;
        }
        Config cfg = Config.load();
        OllamaClient ollama = new OllamaClient(cfg);

        if (args[0].equals("serve")) {
            // The server owns the store for the life of the process; its shutdown hook closes it.
            new Server(GraphStore.open(cfg), ollama, cfg).run();
            return;
        }

        try (GraphStore store = GraphStore.open(cfg)) {
            switch (args[0]) {
                case "check" -> check(store, ollama, cfg);
                case "load" -> Dataset.load(store, ollama, cfg, Arrays.asList(args).contains("--reset"));
                case "ask" -> ask(store, ollama, args);
                default -> usage();
            }
        }
    }

    private static void check(GraphStore store, OllamaClient ollama, Config cfg) {
        store.verifyConnectivity();
        System.out.println("Graph database: OK (" + store.describe() + ")");
        int dims = ollama.embed("hello").size();
        System.out.println("Embeddings: OK (" + cfg.embedModel() + ", " + dims + " dimensions)");
        System.out.println("Chat: " + ollama.chat("Reply with one word.", "Say ready."));
    }

    private static void ask(GraphStore store, OllamaClient ollama, String[] args) {
        if (args.length < 2) {
            usage();
            return;
        }
        String mode = args[1];
        String question = args.length > 2
                ? String.join(" ", Arrays.copyOfRange(args, 2, args.length))
                : DEFAULT_QUESTION;
        new Retrieval(store, ollama).ask(mode, question);   // prints as it goes
    }

    private static void usage() {
        System.out.println("""
                Usage:
                  serve
                  check
                  load [--reset]
                  ask <plain|vector|graph|all> ["question"]
                """);
    }
}

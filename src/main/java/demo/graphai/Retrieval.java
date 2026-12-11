package demo.graphai;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The three ways the demo answers a baking question: plain LLM, vector RAG, and graph-aware RAG. */
public final class Retrieval {

    public record Doc(String id, String title, String text, double score) {}

    /** One answer plus what was retrieved to produce it (empty for plain; graph fields only for graph). */
    public record Result(String mode, String question, List<Doc> retrieved, List<String> graphFacts,
                         List<Doc> addedViaGraph, String answer) {}

    /** What the graph adds on top of the seed recipes. */
    public record Expansion(List<String> graphFacts, List<Doc> addedViaGraph) {}

    private static final int TOP_K = 3;
    private static final int MAX_EXTRA_DOCS = 5;
    private static final int MAX_TITLES_IN_FACT = 15;
    private static final int DIRECTIONS_CHARS = 600;

    private static final String PLAIN_SYSTEM = "You are a helpful baking assistant.";

    private static final String GROUNDED_SYSTEM =
            "You are a baking assistant for a collection of recipes. Answer using only the context provided. "
                    + "Name recipes by title, and use the graph facts (substitutions, which recipes use an ingredient) when they are given. "
                    + "If the context does not contain the answer, say so.";

    private final GraphStore store;
    private final OllamaClient ollama;

    // Everything the retrieval steps report goes to the terminal and into this transcript, which the report methods
    // below return as text. One request at a time (the server runs a single thread), so one shared buffer is enough.
    private final StringBuilder transcript = new StringBuilder();

    public Retrieval(GraphStore store, OllamaClient ollama) {
        this.store = store;
        this.ollama = ollama;
    }

    private void say(String line) {
        System.out.println(line);
        transcript.append(line).append('\n');
    }

    // ---- Readable reports: what the terminal shows is also what the REST endpoints return ------------

    /** Answer the question in one mode (or "all" for plain, vector and graph) and return the full readable report. */
    public String ask(String mode, String question) {
        List<String> modes = mode.equals("all") ? List.of("plain", "vector", "graph") : List.of(mode);
        for (String m : modes) {
            if (!List.of("plain", "vector", "graph").contains(m)) {
                throw new IllegalArgumentException("Unknown mode '" + m + "'. Use plain, vector, graph or all.");
            }
        }
        transcript.setLength(0);
        say("Question: " + question + "\n");
        for (String m : modes) {
            say("=== " + m.toUpperCase() + " " + "=".repeat(60));
            Result result = switch (m) {
                case "plain" -> answerPlain(question);
                case "vector" -> answerVector(question);
                default -> answerGraph(question);
            };
            say("\nAnswer:\n" + result.answer() + "\n");
        }
        return transcript.toString();
    }

    /** Step 1 as a readable report: the vector hits for the question. */
    public String searchReport(String question) {
        transcript.setLength(0);
        say("Question: " + question + "\n");
        List<Doc> hits = search(question);
        say("Vector search returned:");
        for (Doc d : hits) say(String.format("  %.3f  [%s] %s", d.score(), d.id(), d.title()));
        return transcript.toString();
    }

    /** Step 2 as a readable report: what the graph adds around the given recipes. */
    public String expandReport(List<String> seedIds, String question) {
        transcript.setLength(0);
        say("Question: " + question + "\n");
        expand(seedIds, question);
        return transcript.toString();
    }

    // ---- Mode 1: no retrieval -------------------------------------------------------------------------

    public Result answerPlain(String question) {
        say("(no retrieval: the model only knows what it was trained on)");
        return new Result("plain", question, List.of(), List.of(), List.of(), ollama.chat(PLAIN_SYSTEM, question));
    }

    // ---- Mode 2: vector search only -------------------------------------------------------------------

    public Result answerVector(String question) {
        List<Doc> docs = vectorSearch(question, TOP_K);
        say("Vector search returned:");
        for (Doc d : docs) say(String.format("  %.3f  [%s] %s", d.score(), d.id(), d.title()));

        StringBuilder ctx = new StringBuilder("Recipes:\n");
        for (Doc d : docs) ctx.append(formatDoc(d));
        String answer = ollama.chat(GROUNDED_SYSTEM, ctx + "\nQuestion: " + question);
        return new Result("vector", question, docs, List.of(), List.of(), answer);
    }

    // ---- Mode 3: vector search seeds, graph expansion adds the connections ----------------------------

    public Result answerGraph(String question) {
        List<Doc> seeds = search(question);
        say("Vector search seeds:");
        for (Doc d : seeds) say(String.format("  %.3f  [%s] %s", d.score(), d.id(), d.title()));

        Expansion expansion = expand(seeds.stream().map(Doc::id).toList(), question);

        StringBuilder ctx = new StringBuilder("Recipes:\n");
        for (Doc d : seeds) ctx.append(formatDoc(d));
        for (Doc d : expansion.addedViaGraph()) ctx.append(formatDoc(d));
        ctx.append("\nGraph facts:\n");
        for (String line : expansion.graphFacts()) ctx.append("- ").append(line).append('\n');
        String answer = ollama.chat(GROUNDED_SYSTEM, ctx + "\nQuestion: " + question);
        return new Result("graph", question, seeds, expansion.graphFacts(), expansion.addedViaGraph(), answer);
    }

    // ---- The two retrieval steps on their own (also exposed as /search and /expand) --------------------

    /** Step 1: embed the question and return the most similar recipes. */
    public List<Doc> search(String question) {
        return vectorSearch(question, TOP_K);
    }

    /**
     * Step 2: from the seed recipes and the question, follow the graph. Ingredients named in the question bring their
     * substitutes and every recipe that uses them (any variant of the ingredient counts); with no ingredient named,
     * recipes that share rare ingredients with the seeds are added instead.
     */
    public Expansion expand(List<String> seedIds, String question) {
        List<String> facts = new ArrayList<>();
        Set<String> excluded = new HashSet<>(seedIds);
        List<Doc> extras = new ArrayList<>();

        say("Graph expansion:");
        for (Map<String, Object> r : store.read(SEED_FACTS_QUERY, Map.of("ids", seedIds))) {
            String line = String.format("%s: category %s, difficulty %s, techniques: %s.", r.get("title"),
                    orNone(r.get("category")), orNone(r.get("difficulty")), listOrNone(r.get("techniques")));
            facts.add(line);
            say("  " + line);
        }

        List<String> mentioned = mentionedIngredients(question);
        if (mentioned.isEmpty()) {
            for (Map<String, Object> r : store.read(RELATED_QUERY, Map.of("ids", seedIds))) {
                String id = (String) r.get("id");
                if (extras.size() >= MAX_EXTRA_DOCS || !excluded.add(id)) continue;
                extras.add(toDoc(r, 0));
                String line = String.format("%s shares these less common ingredients with the matches: %s.",
                        r.get("title"), listOrNone(r.get("shared")));
                facts.add(line);
                say("  " + line);
            }
        }

        for (String ingredient : mentioned) {
            for (Map<String, Object> r : store.read(SUBSTITUTES_QUERY, Map.of("name", ingredient))) {
                String line = String.format("Instead of %s you can use %s (%s). %s", ingredient, r.get("substitute"),
                        orNone(r.get("ratio")), r.get("note") == null ? "" : r.get("note")).strip();
                facts.add(line);
                say("  " + line);
            }
            List<Map<String, Object>> users = store.read(USERS_QUERY, Map.of("name", ingredient));
            List<String> titles = users.stream().map(r -> (String) r.get("title")).toList();
            String line = String.format("%d recipes in the collection use %s (including variants of it): %s%s.",
                    titles.size(), ingredient,
                    String.join("; ", titles.subList(0, Math.min(titles.size(), MAX_TITLES_IN_FACT))),
                    titles.size() > MAX_TITLES_IN_FACT ? "; and more" : "");
            facts.add(line);
            say("  " + line);
            for (Map<String, Object> r : users) {
                String id = (String) r.get("id");
                if (extras.size() >= MAX_EXTRA_DOCS || !excluded.add(id)) continue;
                extras.add(toDoc(r, 0));
            }
        }

        say("Recipes added through the graph:");
        for (Doc d : extras) say(String.format("  [%s] %s", d.id(), d.title()));
        return new Expansion(facts, extras);
    }

    // ---- Ingredients named in the question -------------------------------------------------------------

    /** Ingredient names that appear in the question as whole words (plurals count); a name inside a longer match (milk in buttermilk) is dropped. */
    List<String> mentionedIngredients(String question) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> r : store.read(MENTIONED_QUERY, Map.of("q", normalize(question)))) {
            names.add((String) r.get("name"));
        }
        List<String> kept = new ArrayList<>();
        for (String n : names) {
            boolean inside = names.stream().anyMatch(o -> !o.equals(n) && o.toLowerCase(Locale.ROOT).contains(n.toLowerCase(Locale.ROOT)));
            if (!inside) kept.add(n);
        }
        return kept;
    }

    /** Lower case, punctuation turned into spaces, one space at each end, so whole words can be matched. */
    private static String normalize(String question) {
        return " " + question.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", " ") + " ";
    }

    // ---- Vector search ---------------------------------------------------------------------------------

    /** The Cypher SEARCH clause; the CYPHER 25 prefix selects the Cypher version that supports it. */
    private static final String SEARCH_QUERY =
            "CYPHER 25 MATCH (r:Recipe) "
                    + "SEARCH r IN (VECTOR INDEX " + Dataset.INDEX_NAME + " FOR $q LIMIT %d) SCORE AS score "
                    + "RETURN r.id AS id, r.title AS title, r.summary AS summary, r.ingredients AS ingredients, "
                    + "r.directions AS directions, r.difficulty AS difficulty, r.time AS time, score ORDER BY score DESC";

    List<Doc> vectorSearch(String question, int k) {
        List<Doc> out = new ArrayList<>();
        for (Map<String, Object> r : store.read(String.format(SEARCH_QUERY, k), Map.of("q", ollama.embed(question)))) {
            out.add(toDoc(r, ((Number) r.get("score")).doubleValue()));
        }
        return out;
    }

    // ---- Cypher ---------------------------------------------------------------------------------------

    private static final String RECIPE_FIELDS =
            "r.id AS id, r.title AS title, r.summary AS summary, r.ingredients AS ingredients, "
                    + "r.directions AS directions, r.difficulty AS difficulty, r.time AS time";

    private static final String SEED_FACTS_QUERY = """
            UNWIND $ids AS id
            MATCH (r:Recipe {id: id})
            OPTIONAL MATCH (r)-[:IN_CATEGORY]->(c:Category)
            OPTIONAL MATCH (r)-[:USES_TECHNIQUE]->(t:Technique)
            RETURN r.title AS title, c.name AS category, r.difficulty AS difficulty,
                   collect(DISTINCT t.name) AS techniques
            """;

    private static final String MENTIONED_QUERY = """
            MATCH (i:Ingredient)
            WITH i, ' ' + toLower(i.name) AS w
            WHERE size(i.name) >= 3 AND ($q CONTAINS w + ' ' OR $q CONTAINS w + 's ' OR $q CONTAINS w + 'es ')
            RETURN i.name AS name
            """;

    private static final String SUBSTITUTES_QUERY = """
            MATCH (:Ingredient {name: $name})-[s:HAS_SUBSTITUTE]->(sub:Ingredient)
            RETURN sub.name AS substitute, s.ratio AS ratio, s.note AS note
            """;

    private static final String USERS_QUERY = """
            MATCH (r:Recipe)-[:USES]->(:Ingredient)-[:VARIANT_OF*0..1]->(:Ingredient {name: $name})
            WITH DISTINCT r
            RETURN %s
            ORDER BY r.title
            """.formatted(RECIPE_FIELDS);

    private static final String RELATED_QUERY = """
            MATCH (s:Recipe)-[:USES]->(i:Ingredient)<-[:USES]-(r:Recipe)
            WHERE s.id IN $ids AND NOT r.id IN $ids AND COUNT { (i)<-[:USES]-() } < 25
            WITH r, collect(DISTINCT i.name) AS shared
            ORDER BY size(shared) DESC, r.title
            LIMIT 3
            RETURN %s, shared[0..5] AS shared
            """.formatted(RECIPE_FIELDS);

    // ---- Formatting -----------------------------------------------------------------------------------

    private static Doc toDoc(Map<String, Object> r, double score) {
        StringBuilder text = new StringBuilder();
        if (r.get("summary") != null) text.append(r.get("summary")).append('\n');
        text.append("Difficulty: ").append(orNone(r.get("difficulty")));
        if (r.get("time") != null) text.append("; time: ").append(r.get("time"));
        text.append('\n');
        if (r.get("ingredients") != null) text.append("Ingredients: ").append(r.get("ingredients")).append('\n');
        String directions = r.get("directions") == null ? "" : r.get("directions").toString();
        if (!directions.isEmpty()) {
            text.append("Directions: ").append(directions.length() > DIRECTIONS_CHARS
                    ? directions.substring(0, DIRECTIONS_CHARS) + "..." : directions).append('\n');
        }
        return new Doc((String) r.get("id"), (String) r.get("title"), text.toString(), score);
    }

    private static String formatDoc(Doc d) {
        return "[" + d.id() + "] " + d.title() + "\n" + d.text() + "\n";
    }

    private static String orNone(Object o) {
        return o == null ? "unknown" : o.toString();
    }

    @SuppressWarnings("unchecked")
    private static String listOrNone(Object o) {
        if (!(o instanceof List<?> list) || list.isEmpty()) return "none";
        return String.join(", ", ((List<Object>) list).stream().map(Object::toString).toList());
    }
}

package demo.graphai;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Loads the baking graph from the CSV files in import/ (one file per node or relationship type), then adds embeddings.
 * The CSVs are the single source of the data. scripts/prepare_baking_data.py writes most of them from the Wikibooks
 * Cookbook dump; 3b_substitutions.csv is hand-written.
 *
 * <pre>
 * (Recipe)-[:IN_CATEGORY]->(Category)
 * (Recipe)-[:USES {quantity, unit, raw}]->(Ingredient)
 * (Recipe)-[:USES_TECHNIQUE]->(Technique)
 * (Ingredient)-[:VARIANT_OF]->(Ingredient)           all-purpose flour -> flour
 * (Ingredient)-[:HAS_SUBSTITUTE {ratio, note}]->(Ingredient)
 * </pre>
 */
public final class Dataset {

    static final String INDEX_NAME = "recipe_embeddings";

    /** Max characters of a recipe sent to the embedding model. */
    private static final int EMBED_CHARS = 2000;

    private record NodeSpec(String file, String label, String key, Set<String> numeric) {}

    /** createMissing: MERGE both ends instead of MATCH, so the file can name ingredients no recipe uses. */
    private record RelSpec(String file, String type, String fromLabel, String fromKey, String fromColumn,
                           String toLabel, String toKey, String toColumn, Set<String> numeric, boolean createMissing) {}

    private static final List<NodeSpec> NODES = List.of(
            new NodeSpec("1a_categories.csv", "Category", "name", Set.of()),
            new NodeSpec("1b_techniques.csv", "Technique", "name", Set.of()),
            new NodeSpec("1c_ingredients.csv", "Ingredient", "name", Set.of()),
            new NodeSpec("2a_recipes.csv", "Recipe", "id", Set.of("difficulty", "totalMinutes")));

    private static final List<RelSpec> RELATIONSHIPS = List.of(
            new RelSpec("2b_in_category.csv", "IN_CATEGORY", "Recipe", "id", "recipeId", "Category", "name", "categoryName",
                    Set.of(), false),
            new RelSpec("2c_uses.csv", "USES", "Recipe", "id", "recipeId", "Ingredient", "name", "ingredientName",
                    Set.of("quantity"), false),
            new RelSpec("2d_uses_technique.csv", "USES_TECHNIQUE", "Recipe", "id", "recipeId", "Technique", "name", "techniqueName",
                    Set.of(), false),
            new RelSpec("3a_variant_of.csv", "VARIANT_OF", "Ingredient", "name", "ingredientName", "Ingredient", "name", "familyName",
                    Set.of(), false),
            new RelSpec("3b_substitutions.csv", "HAS_SUBSTITUTE", "Ingredient", "name", "ingredient", "Ingredient", "name", "substitute",
                    Set.of(), true));

    private Dataset() {}

    /** Load every CSV into the graph, then create the vector index and embed the recipes. */
    public static void load(GraphStore store, OllamaClient ollama, Config cfg, boolean reset) {
        Path dir = Path.of(cfg.dataDir());
        if (reset) {
            System.out.println("Resetting: deleting all nodes and the vector index...");
            store.write("MATCH (n) DETACH DELETE n");
            store.write("DROP INDEX " + INDEX_NAME + " IF EXISTS");
        }

        for (NodeSpec n : NODES) {
            store.write("CREATE CONSTRAINT " + n.label().toLowerCase() + "_" + n.key() + " IF NOT EXISTS FOR (n:" + n.label()
                    + ") REQUIRE n." + n.key() + " IS UNIQUE");
        }

        for (NodeSpec n : NODES) {
            List<Map<String, String>> csv = readCsv(dir.resolve(n.file()));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, String> row : csv) {
                if (row.getOrDefault(n.key(), "").isBlank()) continue;        // no key, cannot MERGE
                rows.add(typed(row, n.numeric(), Set.of()));
            }
            store.write("UNWIND $rows AS row MERGE (n:" + n.label() + " {" + n.key() + ": row." + n.key() + "}) SET n += row",
                    Map.of("rows", rows));
            System.out.printf("  %-22s %5d %s nodes%n", n.file(), rows.size(), n.label());
        }

        for (RelSpec r : RELATIONSHIPS) {
            List<Map<String, String>> csv = readCsv(dir.resolve(r.file()));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, String> row : csv) {
                String from = row.getOrDefault(r.fromColumn(), "").trim();
                String to = row.getOrDefault(r.toColumn(), "").trim();
                if (from.isEmpty() || to.isEmpty()) continue;
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("from", from);
                entry.put("to", to);
                entry.put("props", typed(row, r.numeric(), Set.of(r.fromColumn(), r.toColumn())));
                rows.add(entry);
            }
            String verb = r.createMissing() ? "MERGE" : "MATCH";
            store.write("UNWIND $rows AS row "
                            + verb + " (a:" + r.fromLabel() + " {" + r.fromKey() + ": row.from}) "
                            + verb + " (b:" + r.toLabel() + " {" + r.toKey() + ": row.to}) "
                            + "MERGE (a)-[rel:" + r.type() + "]->(b) SET rel += row.props",
                    Map.of("rows", rows));
            long inGraph = ((Number) store.read("MATCH ()-[r:" + r.type() + "]->() RETURN count(r) AS c").get(0).get("c")).longValue();
            System.out.printf("  %-22s %5d rows -> %5d %s relationships in the graph%n", r.file(), rows.size(), inGraph, r.type());
        }

        embedRecipes(store, ollama, cfg);

        Map<String, Object> counts = store.read(
                "MATCH (n) WITH count(n) AS nodes OPTIONAL MATCH ()-[r]->() RETURN nodes, count(r) AS relationships").get(0);
        System.out.println("Loaded: " + counts.get("nodes") + " nodes, " + counts.get("relationships") + " relationships.");
    }

    /**
     * Create the vector index and embed every Recipe node (title, summary, ingredients and directions). Safe to run again:
     * the index is created only if missing and each recipe's embedding is overwritten. Also use it on its own after
     * loading the data another way. If you change the embedding model, drop the index first
     * (DROP INDEX recipe_embeddings IF EXISTS).
     */
    static void embedRecipes(GraphStore store, OllamaClient ollama, Config cfg) {
        store.write("CREATE VECTOR INDEX " + INDEX_NAME + " IF NOT EXISTS FOR (r:Recipe) ON (r.embedding) "
                + "OPTIONS {indexConfig: {`vector.dimensions`: " + cfg.embedDims()
                + ", `vector.similarity_function`: 'cosine'}}");

        List<Map<String, Object>> recipes = store.read(
                "MATCH (r:Recipe) RETURN r.id AS id, r.title AS title, r.summary AS summary, "
                        + "r.ingredients AS ingredients, r.directions AS directions ORDER BY id");
        if (recipes.isEmpty()) {
            throw new IllegalStateException("No Recipe nodes found. Run `load` or import the CSVs first (see README).");
        }
        System.out.println("Embedding " + recipes.size() + " recipes with " + cfg.embedModel() + "...");
        int done = 0;
        boolean useProcedure = true;
        for (Map<String, Object> recipe : recipes) {
            List<Double> vector = ollama.embed(embeddingText(recipe));
            Map<String, Object> params = Map.of("id", recipe.get("id"), "embedding", vector);
            if (useProcedure) {
                try {
                    store.write("MATCH (r:Recipe {id: $id}) CALL db.create.setNodeVectorProperty(r, 'embedding', $embedding)", params);
                } catch (RuntimeException e) {
                    // Some servers (for example Relate) may not have this procedure: store the list directly instead.
                    System.out.println("  db.create.setNodeVectorProperty failed (" + firstLine(e) + "); using SET r.embedding instead.");
                    useProcedure = false;
                }
            }
            if (!useProcedure) {
                store.write("MATCH (r:Recipe {id: $id}) SET r.embedding = $embedding", params);
            }
            if (++done % 50 == 0) System.out.println("  " + done + " / " + recipes.size());
        }
        try {
            store.read("CALL db.awaitIndexes(300)");
        } catch (RuntimeException e) {
            System.out.println("  db.awaitIndexes not available (" + firstLine(e) + "); continuing.");
        }
        System.out.println("Done: " + recipes.size() + " recipes embedded and indexed.");
    }

    /** What the embedding model sees for one recipe: the title, what it is, what goes in it, how it is made. */
    static String embeddingText(Map<String, Object> recipe) {
        StringBuilder sb = new StringBuilder();
        sb.append(str(recipe.get("title"))).append(". ").append(str(recipe.get("summary")));
        String ingredients = str(recipe.get("ingredients"));
        if (!ingredients.isEmpty()) sb.append(" Ingredients: ").append(ingredients).append('.');
        String directions = str(recipe.get("directions"));
        if (!directions.isEmpty()) sb.append(" Directions: ").append(directions);
        return sb.length() > EMBED_CHARS ? sb.substring(0, EMBED_CHARS) : sb.toString();
    }

    private static String firstLine(Throwable e) {
        String m = String.valueOf(e.getMessage());
        int nl = m.indexOf('\n');
        return nl > 0 ? m.substring(0, nl) : m;
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    /** CSV strings to typed Cypher parameters: blanks are left out, numeric columns become Long or Double. */
    private static Map<String, Object> typed(Map<String, String> row, Set<String> numeric, Set<String> exclude) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : row.entrySet()) {
            String column = e.getKey();
            String value = e.getValue() == null ? "" : e.getValue().trim();
            if (value.isEmpty() || exclude.contains(column)) continue;
            if (numeric.contains(column)) {
                try {
                    out.put(column, value.matches("-?\\d+") ? (Object) Long.parseLong(value) : (Object) Double.parseDouble(value));
                } catch (NumberFormatException ex) {
                    // not a number: leave the property unset rather than store text in a numeric property
                }
            } else {
                out.put(column, value);
            }
        }
        return out;
    }

    // ---- CSV reading (quoted fields, escaped quotes, CRLF or LF) ------------------------------------------

    static List<Map<String, String>> readCsv(Path path) {
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read " + path
                    + ". Run from the project folder, set DATA_DIR, or run scripts/prepare_baking_data.py first.", e);
        }
        if (text.startsWith("﻿")) text = text.substring(1);
        List<List<String>> table = parse(text);
        if (table.isEmpty()) throw new IllegalStateException(path + " is empty");
        List<String> header = table.get(0);
        List<Map<String, String>> out = new ArrayList<>();
        for (List<String> row : table.subList(1, table.size())) {
            Map<String, String> m = new LinkedHashMap<>();
            for (int i = 0; i < header.size(); i++) m.put(header.get(i), i < row.size() ? row.get(i) : "");
            out.add(m);
        }
        return out;
    }

    static List<List<String>> parse(String s) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') i++;
                row.add(field.toString());
                field.setLength(0);
                if (!(row.size() == 1 && row.get(0).isEmpty())) rows.add(row);
                row = new ArrayList<>();
            } else {
                field.append(c);
            }
        }
        if (field.length() > 0 || !row.isEmpty()) {
            row.add(field.toString());
            rows.add(row);
        }
        return rows;
    }
}

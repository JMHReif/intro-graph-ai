# intro-graph-ai

## 1. Overview

An intro-to-graphs demo for the AI era, in two halves that share one dataset: baking recipes.

1. **Fundamentals.** The connected structure, the data model and Cypher, using recipes, ingredients, techniques and substitutions.
2. **Graphs for AI.** A small Java app (JDK HTTP server, a local Relate database over Bolt, local Ollama models, no AI framework) that compares a plain model, vector search and graph-aware retrieval (GraphRAG).

**Why recipes.** Everyone understands them, they have real free text (for retrieval) and real structure (ingredients, techniques, categories, substitutions), and "I have leftover buttermilk, what can I make or use instead?" is a graph question that similarity search alone answers badly.

## 2. Data model

```
(Recipe)-[:IN_CATEGORY]->(Category)
(Recipe)-[:USES {quantity, unit, raw}]->(Ingredient)
(Recipe)-[:USES_TECHNIQUE]->(Technique)
(Ingredient)-[:VARIANT_OF]->(Ingredient)                 all-purpose flour -> flour
(Ingredient)-[:HAS_SUBSTITUTE {ratio, note}]->(Ingredient)
```

| Label | Key | Properties |
|---|---|---|
| `Recipe` | `id` | `title`, `url`, `difficulty` (1 to 4), `servings`, `time`, `totalMinutes`, `summary`, `ingredients`, `directions`, `embedding` |
| `Category` | `name` | Cake, Cookie, Bread, Pie, ... |
| `Ingredient` | `name` | normalized lowercase singular (`egg`, `all-purpose flour`) |
| `Technique` | `name` | creaming, kneading, folding, ... |

The recipes come from the Wikibooks Cookbook. Ingredients and techniques are extracted from the recipe text by `scripts/prepare_baking_data.py`, so they are approximate (`VARIANT_OF` comes from a keyword list, techniques from keyword matches). `HAS_SUBSTITUTE` is hand-written in `import/3b_substitutions.csv`. The CSVs in `import/` are the only source of the data.

## 3. Setup

Do these once.

1. **Prerequisites:** Java 17+, Maven, Python 3.8+ (data prep only), [Ollama](https://ollama.com) and [HTTPie](https://httpie.io).
2. **Pull the models.**
   ```bash
   ollama pull nomic-embed-text      # embeddings (768 dimensions)
   ollama pull qwen3:14b             # chat; set CHAT_MODEL=qwen3:8b in .env for a faster one
   ```
3. **Install and start Relate.** [Relate](https://relatedb.ai) runs as its own process; the app and Neo4j Browser both connect to it over Bolt. The Neo4j Java driver rejects servers whose Bolt name does not start with `Neo4j/`, so the script starts it with `--bolt-identity Neo4j/<driver version>` (taken from `pom.xml`).
   ```bash
   ./scripts/relate-up.sh --install      # first time only: installs the relate CLI, then starts it
   ./scripts/relate-up.sh                # start; also: status, down
   ```
   The script copies the user and password from `relate-data.auth-token` into `.env` only when `NEO4J_PASSWORD` is missing or empty there, so a password you set yourself is kept. `.env.example` lists every setting; environment variables take priority over `.env`. Logs go to `.relate.log`.
4. **Prepare the data (one time).** Skip this if `import/` already holds the CSVs. It downloads the Wikibooks dump (about 17 MB, cached in `.cache/`), keeps the baking categories and writes the CSVs.
   ```bash
   python3 scripts/prepare_baking_data.py --fetch-titles    # writes import/*.csv
   ```
   `--fetch-titles` reads each recipe's page for its real title and URL (without it, titles are inferred). Other options: `--list-categories`, `--categories "cake,cookie"`, `--limit 50`, `--input path/to/recipes_parsed.json`. It never overwrites `import/3b_substitutions.csv`.
5. **Build, check and load.** `exec:java` does not compile, so run `mvn -q compile` after any code change. `check` confirms the database, the embedding model and the chat model. `load --reset` wipes the database, loads the CSVs, then creates the vector index and embeds each recipe (safe to repeat). Expect about 330 recipes, 860 ingredients, 15 techniques, 12 categories and 4,960 relationships.
   ```bash
   mvn -q compile
   mvn -q exec:java -Dexec.args="check"
   mvn -q exec:java -Dexec.args="load --reset"
   ```

**Troubleshooting.** `Server does not identify as a genuine Neo4j instance`: Relate was not started with `--bolt-identity`; use `relate-up.sh`. `The client is unauthorized`: the user or password in `.env` does not match `relate-data.auth-token`, or exported `NEO4J_*` variables are overriding the file. Old behavior after an update: run `mvn -q clean compile`.

## 4. Demo steps

### Run order (spin up, present, spin down)

Use a separate terminal for the app server.

1. **Start Ollama** (skip if the Ollama app is running) and check the models:
   ```bash
   ollama serve                 # leave it running
   ollama list                  # nomic-embed-text and qwen3:14b should be listed
   ```
2. **Start Relate:**
   ```bash
   ./scripts/relate-up.sh
   ```
3. **Part 1.** Open Neo4j Browser on `bolt://localhost:7687` (user and password from `.env`) and run `walkthrough.cypher` one statement at a time.
4. **Part 2.** Start the server in its own terminal, then run the demo from another. The first request is slow while Ollama loads the models, so send one `plain` request before you go live.
   ```bash
   mvn -q compile exec:java -Dexec.args="serve"

   http -b POST :8080/ask mode=plain
   http -b POST :8080/ask mode=vector
   http -b POST :8080/ask mode=graph
   ```
5. **Spin down.** Ctrl-C the server, then stop Relate. Stop Ollama too if you started it with `ollama serve` (Ctrl-C) or quit the app. The data stays in `relate-data/`.
   ```bash
   ./scripts/relate-up.sh down
   ```

### Part 1: Fundamentals (`walkthrough.cypher`)

The comments are the talking points. The anchor recipe is "Coffee Cake".

| Steps | Shows |
|---|---|
| 0 to 1 | What is loaded, and the data model |
| 2 to 4 | One node, one hop to its ingredients (amounts live on `USES`), and the same thing as a picture |
| 5 to 6 | Two hops (recipes sharing ingredients), then variable-length paths: `VARIANT_OF*0..1` makes "all-purpose flour" count as flour (72 recipes say "flour", 262 use some kind of it) |
| 7 to 8 | Knowledge the graph carries: substitutions for "I am out of eggs", combined with recipes |
| 9 to 10 | Bridge to AI: the vector index, and what the graph adds around one vector hit |

### Part 2: Graphs for AI

The same question answered three ways. The default is *"I have leftover buttermilk. What recipes can I make or what can I use instead?"*

| Mode | What it does | What to expect |
|---|---|---|
| `plain` | The model alone, no retrieval | A long, generic answer with nothing about this collection |
| `vector` | Embeds the question, takes the 3 most similar recipes, answers from them | The top 3 were Milk Toast II, Irish Soda Bread and a jam pastry: only one uses buttermilk, so it names one recipe and misses the other 10 |
| `graph` | The same 3 recipes as seeds, then follows the graph (`expand`) | Adds the `HAS_SUBSTITUTE` facts and every recipe that uses buttermilk (11), plus the milk substitute and its note |

`expand` takes the ingredient names that appear in the question as whole words, then asks the graph for their substitutes and for every recipe that uses them, counting variants (`USES` and `VARIANT_OF*0..1`). It also adds the category, difficulty and techniques of each seed. If the question names no ingredient, it adds recipes that share less common ingredients with the seeds. The Cypher is in `Retrieval.java`.

## 5. Reference

### Commands

Run as `mvn -q compile exec:java -Dexec.args="<command>"`.

| Command | What it does |
|---|---|
| `check` | Verifies the database, the embedding model and the chat model |
| `load [--reset]` | Loads the CSVs in `DATA_DIR`, creates the vector index `recipe_embeddings`, embeds every `Recipe` |
| `ask <plain\|vector\|graph\|all> ["question"]` | Prints the same readable text as the endpoints below, without the server |
| `serve` | Starts the REST server on `127.0.0.1:PORT` (default 8080) |

### Endpoints

Use `http -b POST :8080/<path>`. Add `question="..."` to any request to ask something else. `/search`, `/expand` and `/ask` return readable text (the question, then only that step's output); `/health` and `/load` return JSON.

| Endpoint | Returns |
|---|---|
| `GET /health` | Database address and model names |
| `POST /load?reset=true` | Reloads the CSVs, the index and the embeddings |
| `POST /search` | Step 1 on its own: the vector hits |
| `POST /expand recipeIds:='["recipe_08_107"]'` | Step 2 on its own: what the graph adds around those recipes (use ids from `/search`) |
| `POST /ask mode=plain\|vector\|graph\|all` | The chosen mode's output ending in "Answer:" (`all` returns all three) |

### Files

| Path | Purpose |
|---|---|
| `scripts/prepare_baking_data.py` | Wikibooks dump to the CSVs in `import/` |
| `scripts/relate-up.sh` | Start, stop or check the Relate server; writes the connection to `.env` |
| `walkthrough.cypher` | The Part 1 Cypher walkthrough |
| `import/` | The CSVs (the single source of the data) |
| `src/main/java/demo/graphai/` | `Dataset` (CSV loader and embeddings), `Retrieval` (the three modes, vector search and graph expansion), `Server` (REST), `GraphStore` (Neo4j Java driver over Bolt), `OllamaClient`, `Config`, `Main` |

### Data source and license

The recipes come from the [Wikibooks Cookbook](https://en.wikibooks.org/wiki/Cookbook:Table_of_Contents), as scraped by [gossminn/wikibooks-cookbook](https://huggingface.co/datasets/gossminn/wikibooks-cookbook), and are licensed [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). The CSVs in `import/` are derived from that text, so if you publish them, credit Wikibooks and its contributors (the `url` column links each recipe to its page) and share them under the same license. `3b_substitutions.csv` is original to this project.

## 6. Resources

- [Relate](https://relatedb.ai)
- [Cypher manual](https://neo4j.com/docs/cypher-manual/current/) and [vector indexes](https://neo4j.com/docs/cypher-manual/current/indexes/semantic-indexes/vector-indexes/)
- [Neo4j Java driver](https://neo4j.com/docs/java-manual/current/)
- [Ollama](https://ollama.com), [nomic-embed-text](https://ollama.com/library/nomic-embed-text)

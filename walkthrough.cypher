// Cypher walkthrough: baking recipes as a graph.
// Run one statement at a time in Neo4j Browser (connect to bolt://localhost:7687).
// Comments are the talking points. Statements are separated by semicolons.
// The anchor recipe is "Coffee Cake"; every title is from the Wikibooks Cookbook, so swap in any recipe you like.


// ============================================================================================
// PART 1: THE CONNECTED STRUCTURE AND THE DATA MODEL
// ============================================================================================

// STEP 0. What did we load? Nodes are the things, relationships are how they connect.
// (Counts depend on your data: about 330 recipes, 860 ingredients, 15 techniques, 12 categories.)
MATCH (n)
RETURN labels(n)[0] AS label, count(*) AS nodes
ORDER BY nodes DESC;

MATCH ()-[r]->()
RETURN type(r) AS relationship, count(*) AS total
ORDER BY total DESC;


// STEP 1. The data model, read straight from the data: which labels connect through which relationship.
// This is the "whiteboard picture" that is also the database. No tables, no join tables.
CALL db.schema.visualization();


// STEP 2. One node. A node has a label and properties; the embedding is left out because it is 768 numbers.
// (Properties of a relationship come later: quantity and unit live on USES.)
MATCH (r:Recipe {title: 'Coffee Cake'})
RETURN r;


// STEP 3. One hop: what goes into it? Following a relationship is the whole query. The amounts are properties of the USES relationship.
MATCH (r:Recipe {title: 'Coffee Cake'})-[u:USES]->(i:Ingredient)
RETURN i.name AS ingredient, u.quantity AS quantity, u.unit AS unit, u.raw AS asWritten
ORDER BY ingredient;


// STEP 4. The same thing as a picture: switch to the graph view in Browser and drag a few nodes.
MATCH p = (r:Recipe {title: 'Coffee Cake'})-[rel]->(other)
RETURN p;


// ============================================================================================
// PART 2: ASKING QUESTIONS WITH PATTERNS
// ============================================================================================

// STEP 5. Two hops: which recipes share ingredients with Coffee Cake? The pattern reads like the sentence:
// recipe -> uses -> ingredient <- uses <- another recipe. Ties on the count fall back to the title.
MATCH (r:Recipe {title: 'Coffee Cake'})-[:USES]->(i:Ingredient)<-[:USES]-(other:Recipe)
WHERE r <> other
RETURN other.title AS recipe, count(i) AS sharedIngredients, collect(i.name) AS ingredients
ORDER BY sharedIngredients DESC, recipe
LIMIT 10;


// STEP 6. Variable-length paths: the graph knows that "all-purpose flour" is a kind of flour.
// First the plain question, counting only recipes whose ingredient is literally named "flour"...
MATCH (r:Recipe)-[:USES]->(:Ingredient {name: 'flour'})
RETURN count(DISTINCT r) AS recipesUsingTheWordFlour;

// ...then follow VARIANT_OF zero or one steps, so every kind of flour counts.
// *0..1 means "the ingredient itself, or its parent". Same question, a much better answer.
MATCH (r:Recipe)-[:USES]->(:Ingredient)-[:VARIANT_OF*0..1]->(:Ingredient {name: 'flour'})
RETURN count(DISTINCT r) AS recipesUsingAnyFlour;

// Which names are hiding under "flour"?
MATCH (i:Ingredient)-[:VARIANT_OF]->(:Ingredient {name: 'flour'})
RETURN i.name AS kindOfFlour
ORDER BY size(i.name), i.name
LIMIT 15;


// ============================================================================================
// PART 3: KNOWLEDGE THE GRAPH CARRIES
// ============================================================================================

// STEP 7. "I am out of eggs." Substitutions are relationships between ingredients, with a ratio and a note on each.
MATCH (:Ingredient {name: 'egg'})-[s:HAS_SUBSTITUTE]->(sub:Ingredient)
RETURN sub.name AS tryInstead, s.ratio AS amount, s.note AS note;

// Now combine it with recipes: easy cakes that use egg, with what could replace it.
// The recipe may list "ea standard egg" or "egg yolk"; VARIANT_OF*0..1 maps those back to "egg".
MATCH (r:Recipe)-[:IN_CATEGORY]->(:Category {name: 'Cake'}),
      (r)-[:USES]->(:Ingredient)-[:VARIANT_OF*0..1]->(egg:Ingredient {name: 'egg'}),
      (egg)-[s:HAS_SUBSTITUTE]->(sub:Ingredient)
WHERE r.difficulty <= 2
RETURN r.title AS recipe, r.difficulty AS difficulty, collect(DISTINCT sub.name + ' (' + s.ratio + ')') AS eggSubstitutes
ORDER BY recipe
LIMIT 10;


// STEP 8. A chain of three: for one recipe, every ingredient and anything that could stand in for it.
MATCH (:Recipe {title: 'Almond Cake'})-[:USES]->(i:Ingredient)
OPTIONAL MATCH (i)-[:VARIANT_OF*0..1]->(base:Ingredient)-[s:HAS_SUBSTITUTE]->(sub:Ingredient)
RETURN i.name AS ingredient, collect(DISTINCT sub.name + ' (' + s.ratio + ')') AS substitutes
ORDER BY ingredient;


// ============================================================================================
// PART 4: BRIDGE TO AI
// ============================================================================================
// Everything above started from a title we typed. In the AI half, the starting point comes from the model:
// embed the question, find the recipes whose text is most similar (vector search), then use the graph to add
// what similarity cannot see: what shares ingredients, what techniques are needed, what can replace what.

// STEP 9. The vector index the loader created (optional; SHOW INDEXES may not be available on every server).
SHOW INDEXES YIELD name, type, state, labelsOrTypes, properties
WHERE type = 'VECTOR'
RETURN name, state, labelsOrTypes, properties;

// STEP 10. What the graph adds to one "vector hit". Pretend Coffee Cake was the top hit for a user's question.
// First its category and techniques, then other recipes that share its distinctive ingredients.
MATCH (seed:Recipe {title: 'Coffee Cake'})
OPTIONAL MATCH (seed)-[:IN_CATEGORY]->(c:Category)
OPTIONAL MATCH (seed)-[:USES_TECHNIQUE]->(t:Technique)
RETURN seed.title AS recipe, collect(DISTINCT c.name) AS category, collect(DISTINCT t.name) AS techniques;

MATCH (seed:Recipe {title: 'Coffee Cake'})-[:USES]->(i:Ingredient)<-[:USES]-(similar:Recipe)
WHERE similar <> seed AND COUNT { (i)<-[:USES]-() } <= 40
RETURN similar.title AS alsoConsider, count(i) AS sharedIngredients
ORDER BY sharedIngredients DESC
LIMIT 5;

// STEP 11. Verify GraphRAG search demo with recipes and ingredient "buttermilk"
MATCH (i:Ingredient)<-[rel:USES]-(r:Recipe)
WHERE i.name CONTAINS "buttermilk"
RETURN r.title, i.name LIMIT 50;

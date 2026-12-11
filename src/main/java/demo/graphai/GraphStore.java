package demo.graphai;

import java.util.List;
import java.util.Map;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.SessionConfig;

/**
 * The one place the app talks to the database: the Neo4j Java driver over Bolt, connected to Relate
 * (started with scripts/relate-up.sh). Everything else in the demo runs Cypher through read() and write().
 */
public final class GraphStore implements AutoCloseable {

    private final Driver driver;
    private final SessionConfig sessionConfig;
    private final String uri;

    private GraphStore(Config cfg) {
        this.uri = cfg.neo4jUri();
        this.driver = GraphDatabase.driver(uri, AuthTokens.basic(cfg.neo4jUsername(), cfg.neo4jPassword()));
        // NEO4J_DATABASE=default leaves the database unnamed, so the server picks its own default database.
        this.sessionConfig = cfg.neo4jDatabase().equalsIgnoreCase("default")
                ? SessionConfig.defaultConfig()
                : SessionConfig.forDatabase(cfg.neo4jDatabase());
    }

    public static GraphStore open(Config cfg) {
        return new GraphStore(cfg);
    }

    /** Run a read query and return rows as plain maps. */
    public List<Map<String, Object>> read(String cypher, Map<String, Object> params) {
        try (var session = driver.session(sessionConfig)) {
            return session.executeRead(tx -> tx.run(cypher, params).list(Record::asMap));
        }
    }

    public List<Map<String, Object>> read(String cypher) {
        return read(cypher, Map.of());
    }

    /** Run a write statement. */
    public void write(String cypher, Map<String, Object> params) {
        try (var session = driver.session(sessionConfig)) {
            session.executeWrite(tx -> {
                tx.run(cypher, params).consume();
                return null;
            });
        }
    }

    public void write(String cypher) {
        write(cypher, Map.of());
    }

    /** Throw if the database cannot be reached. */
    public void verifyConnectivity() {
        driver.verifyConnectivity();
    }

    /** The Bolt address, for messages. */
    public String describe() {
        return uri;
    }

    @Override
    public void close() {
        driver.close();
    }
}

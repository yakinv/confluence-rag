package org.example.confluencerag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.example.confluencerag.config.ConfluenceRagConfig;
import org.example.confluencerag.confluence.FakeConfluence;
import org.example.confluencerag.storage.SqliteStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

    @TempDir
    Path tempDir;

    private Map<String, String> syncEnvironment(String baseUrl) {
        Map<String, String> environment = new HashMap<>();
        environment.put(ConfluenceRagConfig.ENV_BASE_URL, baseUrl);
        environment.put(ConfluenceRagConfig.ENV_TOKEN, "test-token");
        environment.put(ConfluenceRagConfig.ENV_SPACE_KEY, "SPC");
        environment.put(ConfluenceRagConfig.ENV_DB_PATH, tempDir.resolve("index.db").toString());
        environment.put(ConfluenceRagConfig.ENV_MODEL_DIR, tempDir.resolve("no-model").toString());
        return environment;
    }

    @Test
    void successfulHelpAndSearchReturnZero() throws Exception {
        assertEquals(0, Main.run(new String[]{"help"}, Map.of()));

        String dbPath = tempDir.resolve("search.db").toString();
        try (SqliteStore ignored = new SqliteStore(dbPath)) {
            assertEquals(0, Main.run(new String[]{"search", "missing"},
                    Map.of(ConfluenceRagConfig.ENV_DB_PATH, dbPath)));
        }
    }

    @Test
    void configurationErrorReturnsNonzeroRegardlessOfMessageText() {
        assertNotEquals(0, Main.run(new String[]{"sync"}, Map.of()));
    }

    @Test
    void connectionErrorReturnsNonzero() {
        assertNotEquals(0, Main.run(new String[]{"sync"}, syncEnvironment("http://127.0.0.1:1")));
    }

    @Test
    void syncWithFailedPageReturnsNonzero() throws Exception {
        try (FakeConfluence confluence = new FakeConfluence()) {
            confluence.enqueueList("""
                    {"results":[{"id":"1","title":"Page","version":{"number":1},"space":{"key":"SPC"}}]}
                    """);
            confluence.setStatus("1", 500);
            assertNotEquals(0, Main.run(new String[]{"sync"}, syncEnvironment(confluence.baseUrl())));
        }
    }

    @Test
    void syncWithIncompletePageListReturnsNonzero() throws Exception {
        try (FakeConfluence confluence = new FakeConfluence()) {
            confluence.setListError(500);
            assertNotEquals(0, Main.run(new String[]{"sync"}, syncEnvironment(confluence.baseUrl())));
        }
    }

    @Test
    void missingDatabaseReturnsNonzeroForSearchCommand() {
        assertNotEquals(0, Main.run(new String[]{"search", "query"},
                Map.of(ConfluenceRagConfig.ENV_DB_PATH, tempDir.resolve("missing.db").toString())));
    }
}

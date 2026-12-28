package org.example.confluencerag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.example.confluencerag.chunk.Chunk;
import org.example.confluencerag.config.ConfluenceRagConfig;
import org.example.confluencerag.confluence.FakeConfluence;
import org.example.confluencerag.confluence.PageContent;
import org.example.confluencerag.storage.SqliteStore;
import org.example.confluencerag.storage.VectorStore;
import org.junit.jupiter.api.Assumptions;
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
    void syncWithoutModelReopensHybridIndexAndCleansUpdatedAndDeletedVectors() throws Exception {
        String dll = ConfluenceRagConfig.DEFAULT_SQLITE_VEC_DLL;
        Assumptions.assumeTrue(Files.isRegularFile(Path.of(dll)));
        try (FakeConfluence confluence = new FakeConfluence()) {
            Map<String, String> env = syncEnvironment(confluence.baseUrl());
            String db = env.get(ConfluenceRagConfig.ENV_DB_PATH);
            try (SqliteStore store = new SqliteStore(db, dll)) {
                VectorStore vectors = new VectorStore(store.getConnection(), 384);
                vectors.createSchema();
                for (long id : List.of(1L, 2L)) {
                    store.upsertPage(new PageContent(id, "Page", "SPC", "url", 1, "old"),
                            List.of(new Chunk("", "old", 1)));
                    vectors.upsertVector(store.getChunkIdsForPage(id).getFirst(), new float[384]);
                }
                assertEquals(2, vectors.count());
            }
            env.put(ConfluenceRagConfig.ENV_SQLITE_VEC_DLL, tempDir.resolve("missing.dll").toString());
            assertNotEquals(0, Main.run(new String[]{"sync"}, env));
            assertEquals(0, confluence.listRequests());

            env.put(ConfluenceRagConfig.ENV_SQLITE_VEC_DLL, dll);
            confluence.enqueueList("""
                    {"results":[{"id":"1","title":"Page","version":{"number":2},"space":{"key":"SPC"}}]}
                    """);
            confluence.setContent("1", """
                    {"id":"1","title":"Page","version":{"number":2},"space":{"key":"SPC"},
                     "body":{"storage":{"value":"<p>updated</p>"}}}
                    """);
            assertEquals(0, Main.run(new String[]{"sync"}, env));
            try (SqliteStore store = new SqliteStore(db, dll)) {
                assertEquals(1, store.existingPages().size());
                assertEquals(1, store.search("updated", 10).size());
                assertEquals(0, new VectorStore(store.getConnection(), 384).count());
            }
        }
    }

    @Test
    void freshFullTextSyncNeedsNeitherModelNorExtension() throws Exception {
        try (FakeConfluence confluence = new FakeConfluence()) {
            Map<String, String> env = syncEnvironment(confluence.baseUrl());
            env.put(ConfluenceRagConfig.ENV_SQLITE_VEC_DLL, tempDir.resolve("missing.dll").toString());
            assertEquals(0, Main.run(new String[]{"sync"}, env));
            assertEquals(1, confluence.listRequests());
        }
    }

    private String failedSyncStderr(String url, String space, String token) throws Exception {
        ProcessBuilder command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Main.class.getName(), "sync");
        command.environment().putAll(syncEnvironment(url));
        command.environment().remove(ConfluenceRagConfig.ENV_ROOT_PAGES);
        command.environment().put(ConfluenceRagConfig.ENV_SPACE_KEY, space);
        command.environment().put(ConfluenceRagConfig.ENV_TOKEN, token);
        Path stderr = tempDir.resolve("stderr.txt");
        Path stdout = tempDir.resolve("stdout.txt");
        Process process = command.redirectError(stderr.toFile()).redirectOutput(stdout.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS));
            assertEquals(1, process.exitValue());
        } finally {
            process.destroyForcibly();
        }
        String errors = Files.readString(stderr);
        String output = errors + Files.readString(stdout);
        for (String marker : List.of("MARK", "Authorization", "Bearer", "http://", "spaceKey=",
                "expand=", "?key=", "ConnectException", "IllegalArgumentException", "invalid header")) {
            assertFalse(output.contains(marker), marker);
        }
        return errors;
    }

    @Test
    void cliRedactsHttpPaginationAndNetworkErrors() throws Exception {
        String url;
        try (FakeConfluence fake = new FakeConfluence()) {
            url = fake.baseUrl();
            fake.enqueueList("""
                    {"results":[],"_links":{"next":"/rest/api/content?key=QUERY_MARK"}}
                    """);
            fake.enqueueListStatus(200);
            fake.enqueueListStatus(403);
            String errors = failedSyncStderr(url, "SPACE_MARK", "TOKEN_MARK");
            assertTrue(errors.contains("GET /rest/api/content HTTP 403"));
            assertEquals("Bearer TOKEN_MARK", fake.lastAuth());
            assertEquals(2, fake.listRequests());
            assertTrue(failedSyncStderr(url, "SPACE_MARK", "TOKEN_MARK\nBAD_MARK")
                    .contains("GET /rest/api/content"));
        }
        assertTrue(failedSyncStderr(url, "SPACE_MARK", "TOKEN_MARK").contains("GET /rest/api/content"));
    }

    @Test
    void cliRejectsMissingBodyAndRedactsParserDiagnostics() throws Exception {
        try (FakeConfluence fake = new FakeConfluence()) {
            fake.enqueueList("""
                    {"results":[{"id":"1","title":"BODY_MARK","space":{"key":"SPC"},"version":{"number":1}},
                                {"id":"2","title":"B","space":{"key":"SPC"},"version":{"number":1}}]}
                    """);
            fake.setContent("1", """
                    {"id":"1","title":"BODY_MARK","space":{"key":"SPC"},"version":{"number":1}}
                    """);
            fake.setContent("2", """
                    {"id":"2","title":"B","space":{"key":"SPC"},"version":{"number":1},
                     "body":{"storage":{"value":"<XML_MARK>"}}}
                    """);
            String errors = failedSyncStderr(fake.baseUrl(), "SPC", "TOKEN_MARK");
            assertTrue(errors.contains("GET /rest/api/content/{id} HTTP 200"));
            assertTrue(errors.contains("body.storage.value"));
            assertEquals(2, fake.contentRequests());
        }
    }

    @Test
    void staleContentFailsSyncButNextPageIsIndexed() throws Exception {
        try (FakeConfluence fake = new FakeConfluence()) {
            Map<String, String> env = syncEnvironment(fake.baseUrl());
            String db = env.get(ConfluenceRagConfig.ENV_DB_PATH);
            try (SqliteStore store = new SqliteStore(db)) {
                store.upsertPage(new PageContent(1, "Page", "SPC", "url", 2, "original"),
                        List.of(new Chunk("", "original", 1)));
            }
            fake.enqueueList("""
                    {"results":[{"id":"1","title":"Page","version":{"number":3},"space":{"key":"SPC"}},
                                {"id":"2","title":"Next","version":{"number":1},"space":{"key":"SPC"}}]}
                    """);
            fake.setContent("1", """
                    {"id":"1","title":"Page","version":{"number":2},"space":{"key":"OTHER"},
                     "body":{"storage":{"value":"<p>stale</p>"}}}
                    """);
            fake.setContent("2", """
                    {"id":"2","title":"Next","version":{"number":1},"space":{"key":"SPC"},
                     "body":{"storage":{"value":"<p>following</p>"}}}
                    """);
            assertEquals(1, Main.run(new String[]{"sync"}, env));
            try (SqliteStore store = new SqliteStore(db)) {
                assertEquals(1, store.search("original", 10).size());
                assertEquals(1, store.search("following", 10).size());
            }
        }
    }

    @Test
    void vectorAndHybridSearchIgnoreSyncSettings() throws Exception {
        Path model = Path.of(ConfluenceRagConfig.DEFAULT_MODEL_DIR);
        Assumptions.assumeTrue(Files.isRegularFile(model.resolve("model_int8.onnx"))
                && Files.isRegularFile(model.resolve("tokenizer.json"))
                && Files.isRegularFile(Path.of(ConfluenceRagConfig.DEFAULT_SQLITE_VEC_DLL)));
        String db = Files.createFile(tempDir.resolve("local.db")).toString();
        Map<String, String> env = Map.of(ConfluenceRagConfig.ENV_DB_PATH, db,
                ConfluenceRagConfig.ENV_ROOT_PAGES, "1,");
        assertEquals(0, Main.run(new String[]{"vector-search", "query"}, env));
        assertEquals(0, Main.run(new String[]{"hybrid-search", "query"}, env));
    }

    @Test
    void cliFailsIfMovedPageCannotBeDeleted() throws Exception {
        try (FakeConfluence fake = new FakeConfluence()) {
            Map<String, String> env = syncEnvironment(fake.baseUrl());
            String db = env.get(ConfluenceRagConfig.ENV_DB_PATH);
            try (SqliteStore store = new SqliteStore(db);
                 var st = store.getConnection().createStatement()) {
                store.upsertPage(new PageContent(1, "Page", "SPC", "url", 1, "original"),
                        List.of(new Chunk("", "original", 1)));
                st.execute("CREATE TRIGGER stop_delete BEFORE DELETE ON pages "
                        + "BEGIN SELECT RAISE(ABORT, 'delete failed'); END");
            }
            fake.enqueueList("""
                    {"results":[{"id":"1","title":"Page","version":{"number":2},"space":{"key":"SPC"}}]}
                    """);
            fake.setContent("1", """
                    {"id":"1","title":"Page","version":{"number":2},"space":{"key":"OTHER"},
                     "body":{"storage":{"value":"<p>foreign</p>"}}}
                    """);
            assertEquals(1, Main.run(new String[]{"sync"}, env));
            assertEquals(1, fake.contentRequests());
            try (SqliteStore store = new SqliteStore(db)) {
                assertEquals(1, store.search("original", 10).size());
                assertTrue(store.search("foreign", 10).isEmpty());
            }
        }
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

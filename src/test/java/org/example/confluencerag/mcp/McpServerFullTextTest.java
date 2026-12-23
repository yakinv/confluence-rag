package org.example.confluencerag.mcp;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.example.confluencerag.config.ConfluenceRagConfig;
import org.example.confluencerag.storage.SqliteStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Тесты MCP-сервера в режиме полнотекстового поиска (без моделей embeddings).
 *
 * <p>Эти тесты не требуют локальных моделей: проверяют, что сервер работает
 * и использует FTS5, когда модель и sqlite-vec отсутствуют.
 */
class McpServerFullTextTest {

    @TempDir
    Path tempDir;

    private ConfluenceRagConfig config(String dbPath, String modelDir, String dllPath) {
        Map<String, String> env = new HashMap<>();
        env.put("CONFLUENCE_BASE_URL", "http://localhost");
        env.put("CONFLUENCE_TOKEN", "test-token");
        env.put("CONFLUENCE_DOCUMENTATION_SPACE_KEY", "SPC");
        env.put("CONFLUENCE_RAG_DB_PATH", dbPath);
        env.put("CONFLUENCE_RAG_MODEL_DIR", modelDir);
        env.put("CONFLUENCE_RAG_SQLITE_VEC_DLL", dllPath);
        return new ConfluenceRagConfig(env);
    }

    @Test
    void startWithoutModelsFallsBackToFullText() throws Exception {
        // Создаём БД без sqlite-vec (режим только FTS5) и заполняем данными
        String ftsDbPath = tempDir.resolve("fts.db").toString();
        try (SqliteStore ftsStore = new SqliteStore(ftsDbPath)) {
            java.sql.Connection conn = ftsStore.getConnection();
            java.sql.Statement st = conn.createStatement();
            try {
                st.execute("INSERT INTO pages VALUES (1, 'TEST', 'Страница 1', 'http://test/1', 1, '2024-01-01')");
                st.execute("INSERT INTO chunks VALUES (1, 1, 0, NULL, 'интеграция с Confluence', 10)");
                st.execute("INSERT INTO chunks_fts(rowid, page_title, heading_path, text) VALUES (1, 'Страница 1', NULL, 'интеграция с Confluence')");
            } finally {
                st.close();
            }
        }

        // Конфигурация: БД есть, модели нет
        ConfluenceRagConfig config = config(
                ftsDbPath,
                tempDir.resolve("no-model").toString(),
                tempDir.resolve("no-dll").toString());

        McpServerRunner.SearchComponents components = McpServerRunner.createSearchComponents(config);
        try {
            assertFalse(components.hybridAvailable(), "Без моделей должен быть только FTS5");
            assertNull(components.hybridSearch(), "Гибридный поиск не должен быть создан");
            assertNotNull(components.store(), "Хранилище должно быть создано");

            // Поиск через FTS5
            Map<String, Object> args = Map.of("query", "интеграция", "limit", 5);
            CallToolResult result = McpServerRunner.handleSearch(
                    components.store(), components.hybridSearch(), components.hybridAvailable(), args);

            assertNotNull(result);
            assertFalse(result.isError(), "Поиск не должен вернуть ошибку");
            String text = ((TextContent) result.content().get(0)).text();
            assertTrue(text.contains("Страница 1"), "FTS5 должен найти тестовую страницу");
        } finally {
            components.store().close();
        }
    }

    @Test
    void startWithoutDatabaseStillFails() {
        ConfluenceRagConfig config = config(
                tempDir.resolve("missing.db").toString(),
                tempDir.resolve("no-model").toString(),
                tempDir.resolve("no-dll").toString());

        assertThrows(IllegalStateException.class, () -> McpServerRunner.createSearchComponents(config));
    }
}

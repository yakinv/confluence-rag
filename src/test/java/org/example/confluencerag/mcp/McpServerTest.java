package org.example.confluencerag.mcp;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.example.confluencerag.storage.SqliteStore;
import org.example.confluencerag.Main;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Тесты MCP-сервера через реального MCP-клиента (STDIO-транспорт).
 *
 * <p>Клиент запускает сервер в отдельном процессе ({@link TestServerLauncher})
 * так же, как это делают реальные MCP-клиенты. Тесты не требуют локальных
 * моделей: сервер работает в режиме полнотекстового поиска (FTS5).
 */
class McpServerTest {

    @TempDir
    Path tempDir;

    private String dbPath;
    private StdioClientTransport transport;
    private McpSyncClient client;

    @BeforeEach
    void setUp() throws Exception {
        dbPath = tempDir.resolve("test.db").toString();
        try (SqliteStore store = new SqliteStore(dbPath)) {
            java.sql.Connection conn = store.getConnection();
            java.sql.Statement st = conn.createStatement();
            try {
                st.execute("INSERT INTO pages VALUES (1, 'TEST', 'Страница 1', 'http://test/1', 1, '2024-01-01')");
                st.execute("INSERT INTO chunks VALUES (1, 1, 0, NULL, 'интеграция с Confluence', 10)");
                st.execute("INSERT INTO chunks_fts(rowid, page_title, heading_path, text) VALUES (1, 'Страница 1', NULL, 'интеграция с Confluence')");
            } finally {
                st.close();
            }
        }
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            try {
                client.closeGracefully();
            } catch (Exception ignored) {
                // процесс может уже быть завершён
            }
            client = null;
        }
        if (transport != null) {
            // Ждём завершения процесса сервера, чтобы освободить файлы БД
            // (иначе очистка @TempDir на Windows не удалит занятые файлы).
            Thread waiter = new Thread(transport::awaitForExit, "mcp-test-server-waiter");
            waiter.setDaemon(true);
            waiter.start();
            try {
                waiter.join(15000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            transport = null;
        }
    }

    /** Переменные окружения сервера: только локальные пути, без подключения к Confluence. */
    private Map<String, String> localEnv(String db) {
        Map<String, String> env = new HashMap<>();
        env.put("CONFLUENCE_RAG_DB_PATH", db);
        env.put("CONFLUENCE_RAG_MODEL_DIR", tempDir.resolve("no-model").toString());
        env.put("CONFLUENCE_RAG_SQLITE_VEC_DLL", tempDir.resolve("no-dll").toString());
        return env;
    }

    private McpSyncClient startServer(Map<String, String> env) {
        return startServer(env, TestServerLauncher.class);
    }

    private McpSyncClient startServer(Map<String, String> env, Class<?> entryPoint) {
        String javaExe = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        String[] args = entryPoint == Main.class
                ? new String[]{"-cp", System.getProperty("java.class.path"), entryPoint.getName(), "mcp"}
                : new String[]{"-cp", System.getProperty("java.class.path"), entryPoint.getName()};
        ServerParameters params = ServerParameters.builder(javaExe)
                .args(args)
                .env(env)
                .build();
        transport = new StdioClientTransport(params, McpJsonDefaults.getMapper());
        McpSyncClient c = McpClient.sync(transport)
                .clientInfo(new McpSchema.Implementation("mcp-server-test", "1.0"))
                .requestTimeout(Duration.ofSeconds(30))
                .initializationTimeout(Duration.ofSeconds(30))
                .build();
        c.initialize();
        return c;
    }

    private CallToolResult call(Map<String, Object> args) {
        return client.callTool(new McpSchema.CallToolRequest("search_documentation", args));
    }

    private static String textOf(CallToolResult result) {
        assertTrue(result.content() != null && !result.content().isEmpty(), "content не должен быть пустым");
        return ((TextContent) result.content().get(0)).text();
    }

    @Test
    void initializeAndListTools() {
        client = startServer(localEnv(dbPath));

        List<Tool> tools = client.listTools().tools();
        assertEquals(1, tools.size(), "Ожидается один инструмент");

        Tool tool = tools.get(0);
        assertEquals("search_documentation", tool.name());
        assertNotNull(tool.description());

        // Аннотации инструмента
        assertNotNull(tool.annotations(), "Аннотации должны быть объявлены");
        assertEquals("Search Confluence RAG documentation", tool.annotations().title());
        assertEquals(Boolean.TRUE, tool.annotations().readOnlyHint());
        assertEquals(Boolean.FALSE, tool.annotations().destructiveHint());
        assertEquals(Boolean.TRUE, tool.annotations().idempotentHint());

        // Input schema
        @SuppressWarnings("unchecked")
        Map<String, Object> schema = (Map<String, Object>) tool.inputSchema();
        assertEquals("object", schema.get("type"));
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) schema.get("required");
        assertTrue(required.contains("query"), "query должен быть обязательным");
    }

    @Test
    void searchFindsDocument() {
        client = startServer(localEnv(dbPath));

        CallToolResult result = call(Map.of("query", "интеграция", "limit", 5));
        assertFalse(result.isError(), "Поиск не должен вернуть ошибку");
        assertTrue(textOf(result).contains("Страница 1"), "FTS5 должен найти тестовую страницу");
    }

    @Test
    void emptyQueryReturnsError() {
        client = startServer(localEnv(dbPath));

        CallToolResult result = call(Map.of("query", ""));
        assertTrue(result.isError(), "Пустой query должен вернуть ошибку");
    }

    @Test
    void wrongTypeQueryReturnsError() {
        client = startServer(localEnv(dbPath));

        CallToolResult result = call(Map.of("query", 123));
        assertTrue(result.isError(), "query неправильного типа должен вернуть ошибку");
    }

    @Test
    void negativeLimitReturnsError() {
        client = startServer(localEnv(dbPath));

        CallToolResult result = call(Map.of("query", "интеграция", "limit", -5));
        assertTrue(result.isError(), "Отрицательный limit должен вернуть ошибку");
    }

    @Test
    void unknownToolReturnsError() {
        client = startServer(localEnv(dbPath));

        assertThrows(Exception.class, () ->
                client.callTool(new McpSchema.CallToolRequest("no_such_tool", Map.of())),
                "Неизвестный инструмент должен вернуть ошибку");
    }

    @Test
    void startsWithoutConfluenceEnvironment() {
        // Ключевой сценарий: MCP-клиент запускает сервер без переменных подключения
        // к Confluence — initialize и tools/list должны работать.
        Map<String, String> env = new HashMap<>();
        env.put("CONFLUENCE_RAG_DB_PATH", dbPath);
        env.put("CONFLUENCE_RAG_MODEL_DIR", tempDir.resolve("no-model").toString());
        env.put("CONFLUENCE_RAG_SQLITE_VEC_DLL", tempDir.resolve("no-dll").toString());
        // CONFLUENCE_BASE_URL / CONFLUENCE_TOKEN / CONFLUENCE_DOCUMENTATION_SPACE_KEY не заданы

        client = startServer(env);

        List<Tool> tools = client.listTools().tools();
        assertEquals(1, tools.size(), "Инструмент должен быть доступен без конфигурации Confluence");
        assertEquals("search_documentation", tools.get(0).name());

        CallToolResult result = call(Map.of("query", "интеграция"));
        assertFalse(result.isError(), "Поиск должен работать без конфигурации Confluence");
    }

    @Test
    void mainEntryPointIgnoresInvalidSyncRoots() {
        Map<String, String> env = localEnv(dbPath);
        env.put("CONFLUENCE_RAG_ROOT_PAGES", "1,");
        client = startServer(env, Main.class);
        assertEquals("search_documentation", client.listTools().tools().getFirst().name());
        assertFalse(call(Map.of("query", "интеграция")).isError());
    }

    @Test
    void mainEntryPointStartsMcpWithoutStdoutDiagnostics() {
        client = startServer(localEnv(dbPath), Main.class);

        List<Tool> tools = client.listTools().tools();
        assertEquals(1, tools.size(), "MCP STDIO stdout содержит корректный протокол");
        assertEquals("search_documentation", tools.get(0).name());
    }

    @Test
    void startsWithoutDatabaseSearchReturnsError() {
        // Отсутствие БД не блокирует запуск: initialize и tools/list работают,
        // ошибка возвращается при вызове инструмента.
        Map<String, String> env = localEnv(tempDir.resolve("missing.db").toString());

        client = startServer(env);

        List<Tool> tools = client.listTools().tools();
        assertEquals(1, tools.size(), "Инструмент должен быть зарегистрирован без БД");

        CallToolResult result = call(Map.of("query", "интеграция"));
        assertTrue(result.isError(), "Поиск без БД должен вернуть ошибку");
    }

    // --- Валидация limit: граничные случаи (SDK DefaultJsonSchemaValidator) ---

    @Test
    void limitAsStringReturnsError() {
        client = startServer(localEnv(dbPath));
        CallToolResult result = call(Map.of("query", "интеграция", "limit", "5"));
        assertTrue(result.isError(), "limit строкой должен вернуть ошибку");
    }

    @Test
    void limitAsDecimalReturnsError() {
        client = startServer(localEnv(dbPath));
        CallToolResult result = call(Map.of("query", "интеграция", "limit", 5.5));
        assertTrue(result.isError(), "limit дробным числом должен вернуть ошибку");
    }

    @Test
    void limitAboveMaxReturnsError() {
        client = startServer(localEnv(dbPath));
        CallToolResult result = call(Map.of("query", "интеграция", "limit", 21));
        assertTrue(result.isError(), "limit > 20 должен вернуть ошибку");
    }

    @Test
    void limitZeroReturnsError() {
        client = startServer(localEnv(dbPath));
        CallToolResult result = call(Map.of("query", "интеграция", "limit", 0));
        assertTrue(result.isError(), "limit = 0 должен вернуть ошибку");
    }

    @Test
    void limitOneAccepted() {
        client = startServer(localEnv(dbPath));
        CallToolResult result = call(Map.of("query", "интеграция", "limit", 1));
        assertFalse(result.isError(), "limit = 1 должен быть принят");
    }

    @Test
    void limitTwentyAccepted() {
        client = startServer(localEnv(dbPath));
        CallToolResult result = call(Map.of("query", "интеграция", "limit", 20));
        assertFalse(result.isError(), "limit = 20 должен быть принят");
    }

    @Test
    void limitNullReturnsError() {
        client = startServer(localEnv(dbPath));
        Map<String, Object> args = new HashMap<>();
        args.put("query", "интеграция");
        args.put("limit", null);
        CallToolResult result = call(args);
        assertTrue(result.isError(), "limit = null должен вернуть ошибку");
    }

    @Test
    void unknownPropertyReturnsError() {
        client = startServer(localEnv(dbPath));
        Map<String, Object> args = new HashMap<>();
        args.put("query", "интеграция");
        args.put("unknownProp", "value");
        CallToolResult result = call(args);
        assertTrue(result.isError(), "Неизвестное свойство должно вернуть ошибку");
    }

    @Test
    void missingQueryReturnsError() {
        client = startServer(localEnv(dbPath));
        CallToolResult result = call(Map.of("limit", 5));
        assertTrue(result.isError(), "Отсутствие query должно вернуть ошибку");
    }
}

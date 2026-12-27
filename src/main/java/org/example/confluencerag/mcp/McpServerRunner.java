package org.example.confluencerag.mcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;
import org.example.confluencerag.config.ConfluenceRagConfig;
import org.example.confluencerag.embed.EmbeddingService;
import org.example.confluencerag.search.HybridSearchService;
import org.example.confluencerag.storage.SearchResult;
import org.example.confluencerag.storage.SqliteStore;
import org.example.confluencerag.storage.VectorStore;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * MCP STDIO-сервер для поиска в локальном RAG-индексе Confluence.
 *
 * <p>Сервер принимает MCP-запросы через stdin и отправляет ответы через stdout.
 * Диагностические сообщения выводятся только в stderr.
 *
 * <p>Валидация аргументов инструментов выполняется стандартным механизмом MCP SDK
 * ({@code DefaultJsonSchemaValidator} на базе Jackson 3 и networknt JSON Schema Validator):
 * некорректные аргументы отклоняются до вызова обработчика.
 */
public final class McpServerRunner {

    private static final int MAX_LIMIT = 20;
    private static final int DEFAULT_LIMIT = 10;

    private final McpSyncServer server;
    private final SqliteStore store;
    private final EmbeddingService embeddingService;

    private McpServerRunner(McpSyncServer server, SqliteStore store, EmbeddingService embeddingService) {
        this.server = server;
        this.store = store;
        this.embeddingService = embeddingService;
    }

    /**
     * Создаёт и запускает MCP-сервер.
     *
     * @param config конфигурация приложения
     * @return запущенный сервер
     */
    public static McpServerRunner start(ConfluenceRagConfig config) {
        System.err.println("Инициализация MCP-сервера...");

        // Создаём компоненты поиска (гибридный режим, если есть модели, иначе только FTS5)
        SearchComponents components = createSearchComponents(config);
        SqliteStore store = components.store();
        HybridSearchService hybridSearch = components.hybridSearch();
        EmbeddingService embeddingService = components.embeddingService();
        boolean hybridAvailable = components.hybridAvailable();

        // Транспорт использует стандартный JSON-маппер SDK (Jackson 3).
        StdioServerTransportProvider transportProvider =
                new StdioServerTransportProvider(McpJsonDefaults.getMapper());

        // Input schema: query — обязательная непустая строка; limit — опциональное
        // целое число 1..20; неизвестные свойства отклоняются.
        // Валидация выполняется SDK (DefaultJsonSchemaValidator) до вызова обработчика.
        String inputSchemaJson = """
                {
                  "type": "object",
                  "properties": {
                    "query": {
                      "type": "string",
                      "minLength": 1,
                      "description": "Поисковый вопрос"
                    },
                    "limit": {
                      "type": "integer",
                      "minimum": 1,
                      "maximum": 20,
                      "description": "Количество результатов (по умолчанию 10, максимум 20)"
                    }
                  },
                  "required": ["query"],
                  "additionalProperties": false
                }
                """;

        JsonMapper mapper = JsonMapper.shared();
        Map<String, Object> inputSchema;
        try {
            inputSchema = mapper.readValue(inputSchemaJson, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse input schema", e);
        }

        Tool searchTool = Tool.builder("search_documentation", inputSchema)
                .description("Поиск информации в локальном RAG-индексе Confluence")
                .annotations(ToolAnnotations.builder()
                        .title("Search Confluence RAG documentation")
                        .readOnlyHint(true)
                        .destructiveHint(false)
                        .idempotentHint(true)
                        .openWorldHint(true)
                        .build())
                .build();

        McpSyncServer server = McpServer.sync(transportProvider)
                .serverInfo("confluence-rag", "0.1.0")
                .capabilities(ServerCapabilities.builder()
                        .tools(true)
                        .build())
                .toolCall(searchTool, (exchange, request) -> {
                    try {
                        return handleSearch(store, hybridSearch, hybridAvailable, request.arguments());
                    } catch (Exception e) {
                        System.err.println("Ошибка при поиске: " + e.getMessage());
                        return CallToolResult.builder()
                                .content(List.of(new TextContent("Ошибка: " + e.getMessage())))
                                .isError(true)
                                .build();
                    }
                })
                .build();

        System.err.println("MCP-сервер запущен. Ожидание запросов...");

        return new McpServerRunner(server, store, embeddingService);
    }

    /**
     * Создаёт компоненты поиска.
     *
     * <p>Три состояния:
     * <ul>
     *   <li><b>Гибридный поиск</b> — модели и DLL загружены успешно (FTS5 + векторный).</li>
     *   <li><b>FTS5 (модели отсутствуют)</b> — файлы моделей не найдены; обычный
     *       полнотекстовый поиск, без предупреждений об ошибке.</li>
     *   <li><b>FTS5 (ошибка модели)</b> — файлы моделей есть, но загрузка упала;
     *       полнотекстовый поиск с явным предупреждением и диагностикой в stderr.</li>
     * </ul>
     *
     * <p>Критические ошибки хранилища (SQLite, sqlite-vec, повреждение БД) не маскируются
     * как fallback модели: сервер возвращается с {@code store == null}, и ошибка
     * возвращается при вызове {@code search_documentation}.
     *
     * <p>Отсутствие базы данных не блокирует запуск сервера: {@code initialize} и
     * {@code tools/list} остаются доступными, а ошибка возвращается при вызове
     * {@code search_documentation}.
     */
    static SearchComponents createSearchComponents(ConfluenceRagConfig config) {
        Path dbPath = Path.of(config.getDbPath());
        if (!dbPath.toFile().exists()) {
            System.err.println("База данных не найдена: " + dbPath);
            System.err.println("Поиск будет недоступен до выполнения: java -jar confluence-rag.jar sync");
            return new SearchComponents(null, null, null, false);
        }

        Path modelPath = Path.of(config.getModelDir(), "model_int8.onnx");
        Path tokenizerPath = Path.of(config.getModelDir(), "tokenizer.json");
        Path dllPath = Path.of(config.getSqliteVecDll());

        boolean modelFilesPresent = modelPath.toFile().exists() && tokenizerPath.toFile().exists();
        boolean dllPresent = dllPath.toFile().exists();
        boolean hybridPossible = modelFilesPresent && dllPresent;

        if (hybridPossible) {
            // Шаг 1: загрузка модели. Ошибка здесь — это ошибка модели (FTS5 fallback).
            EmbeddingService embeddingService;
            try {
                embeddingService = EmbeddingService.load(modelPath, tokenizerPath);
            } catch (Exception e) {
                System.err.println("ПРЕДУПРЕЖДЕНИЕ: не удалось загрузить модель embeddings: "
                        + compactError(e));
                System.err.println("MCP-сервер работает в режиме полнотекстового поиска (FTS5).");
                return openFtsStore(config);
            }

            // Шаг 2: настройка векторного хранилища. Ошибка здесь — это ошибка хранилища.
            SqliteStore hybridStore = null;
            try {
                hybridStore = new SqliteStore(config.getDbPath(), config.getSqliteVecDll());
                int dimension = embeddingService.getEmbeddingDimension();
                hybridStore.createVectorSchema(dimension);
                VectorStore vectorStore = new VectorStore(hybridStore.getConnection(), dimension);
                HybridSearchService hybridSearch = new HybridSearchService(hybridStore, vectorStore, embeddingService);
                System.err.println("MCP-сервер работает в режиме гибридного поиска (FTS5 + векторный).");
                return new SearchComponents(hybridStore, hybridSearch, embeddingService, true);
            } catch (Exception e) {
                System.err.println("Критическая ошибка хранилища при настройке векторного поиска: "
                        + compactError(e));
                closeQuietly(embeddingService);
                closeQuietly(hybridStore);
                return new SearchComponents(null, null, null, false);
            }
        }

        // Гибридный поиск невозможен (модели или DLL отсутствуют) — обычный FTS5.
        System.err.println("MCP-сервер работает в режиме полнотекстового поиска (FTS5).");
        if (!modelFilesPresent) {
            System.err.println("Модели embeddings не найдены — векторный поиск недоступен.");
        }
        return openFtsStore(config);
    }

    /** Открывает FTS5-хранилище; при ошибке хранилища возвращает {@code store == null}. */
    private static SearchComponents openFtsStore(ConfluenceRagConfig config) {
        try {
            SqliteStore store = new SqliteStore(config.getDbPath());
            return new SearchComponents(store, null, null, false);
        } catch (Exception e) {
            System.err.println("Критическая ошибка хранилища: не удалось открыть базу данных: "
                    + compactError(e));
            return new SearchComponents(null, null, null, false);
        }
    }

    /** Возвращает краткую причину ошибки без многострочного stack trace. */
    private static String compactError(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return root.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // не критично при закрытии
            }
        }
    }

    /** Компоненты поиска: хранилище, гибридный поиск (если доступен) и режим. */
    record SearchComponents(SqliteStore store, HybridSearchService hybridSearch,
                            EmbeddingService embeddingService, boolean hybridAvailable) {}

    static CallToolResult handleSearch(SqliteStore store, HybridSearchService hybridSearch,
                                       boolean hybridAvailable, Map<String, Object> args) {
        if (store == null) {
            return CallToolResult.builder()
                    .content(List.of(new TextContent("Ошибка: база данных не найдена. Сначала выполните sync.")))
                    .isError(true)
                    .build();
        }

        // Валидация аргументов выполняется SDK (DefaultJsonSchemaValidator) до вызова
        // обработчика. Ниже — защитные проверки на случай отключённой валидации.
        Object queryValue = args.get("query");
        if (!(queryValue instanceof String query) || query.isBlank()) {
            return CallToolResult.builder()
                    .content(List.of(new TextContent("Ошибка: query должен быть непустой строкой")))
                    .isError(true)
                    .build();
        }

        int limit = DEFAULT_LIMIT;
        if (args.containsKey("limit")) {
            Object limitObj = args.get("limit");
            if (!(limitObj instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) {
                return CallToolResult.builder()
                        .content(List.of(new TextContent("Ошибка: limit должен быть целым числом от 1 до 20")))
                        .isError(true)
                        .build();
            }
            limit = n.intValue();
            if (limit < 1 || limit > MAX_LIMIT) {
                return CallToolResult.builder()
                        .content(List.of(new TextContent("Ошибка: limit должен быть целым числом от 1 до 20")))
                        .isError(true)
                        .build();
            }
        }

        if (hybridAvailable) {
            return searchHybrid(hybridSearch, query, limit);
        }
        return searchFullText(store, query, limit);
    }

    private static CallToolResult searchHybrid(HybridSearchService hybridSearch, String query, int limit) {
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search(query, limit);

        if (results.isEmpty()) {
            return CallToolResult.builder()
                    .content(List.of(new TextContent("Ничего не найдено по запросу: " + query)))
                    .isError(false)
                    .build();
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Найдено ").append(results.size()).append(" результатов:\n\n");

        for (int i = 0; i < results.size(); i++) {
            HybridSearchService.HybridSearchResult r = results.get(i);
            sb.append("[").append(i + 1).append("] ").append(r.title()).append("\n");
            sb.append("    URL: ").append(r.url()).append("\n");
            sb.append("    Page ID: ").append(r.pageId()).append("\n");
            sb.append("    Version: ").append(r.version()).append("\n");
            if (r.headingPath() != null && !r.headingPath().isBlank()) {
                sb.append("    Heading: ").append(r.headingPath()).append("\n");
            }
            sb.append("    RRF Score: ").append(String.format("%.6f", r.rrfScore())).append("\n");
            sb.append("    Text: ").append(r.text()).append("\n\n");
        }

        return CallToolResult.builder()
                .content(List.of(new TextContent(sb.toString())))
                .isError(false)
                .build();
    }

    private static CallToolResult searchFullText(SqliteStore store, String query, int limit) {
        List<SearchResult> results = store.search(query, limit);

        if (results.isEmpty()) {
            return CallToolResult.builder()
                    .content(List.of(new TextContent("Ничего не найдено по запросу: " + query)))
                    .isError(false)
                    .build();
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Найдено ").append(results.size()).append(" результатов (полнотекстовый поиск):\n\n");

        for (int i = 0; i < results.size(); i++) {
            SearchResult r = results.get(i);
            sb.append("[").append(i + 1).append("] ").append(r.title()).append("\n");
            sb.append("    URL: ").append(r.url()).append("\n");
            sb.append("    Page ID: ").append(r.pageId()).append("\n");
            sb.append("    Version: ").append(r.version()).append("\n");
            if (r.headingPath() != null && !r.headingPath().isBlank()) {
                sb.append("    Heading: ").append(r.headingPath()).append("\n");
            }
            sb.append("    BM25 rank: ").append(String.format("%.4f", r.rank())).append("\n");
            sb.append("    Text: ").append(r.text()).append("\n\n");
        }

        return CallToolResult.builder()
                .content(List.of(new TextContent(sb.toString())))
                .isError(false)
                .build();
    }

    /**
     * Закрывает сервер и освобождает ресурсы.
     */
    public void close() {
        System.err.println("Закрытие MCP-сервера...");
        server.close();
        closeQuietly(embeddingService);
        closeQuietly(store);
        System.err.println("MCP-сервер закрыт.");
    }

    /**
     * Ожидает завершения (блокирует текущий поток).
     */
    public void awaitTermination() {
        try {
            // Блокируем поток до завершения процесса
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

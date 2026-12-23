package org.example.confluencerag.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * MCP STDIO-сервер для поиска в локальном RAG-индексе Confluence.
 *
 * <p>Сервер принимает MCP-запросы через stdin и отправляет ответы через stdout.
 * Диагностические сообщения выводятся только в stderr.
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

        // Создаём MCP-сервер с кастомным JSON mapper на основе Jackson 2.x
        StdioServerTransportProvider transportProvider =
                new StdioServerTransportProvider(new Jackson2McpJsonMapper());

        // Определяем input schema для инструмента
        String inputSchemaJson = """
                {
                  "type": "object",
                  "properties": {
                    "query": {
                      "type": "string",
                      "description": "Поисковый вопрос"
                    },
                    "limit": {
                      "type": "integer",
                      "description": "Количество результатов (по умолчанию 10, максимум 20)"
                    }
                  },
                  "required": ["query"]
                }
                """;
        
        ObjectMapper mapper = new ObjectMapper();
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
     * <p>Если доступны модель embeddings и sqlite-vec — гибридный поиск (FTS5 + векторный).
     * Если нет — только полнотекстовый поиск (FTS5). База данных обязательна.
     */
    static SearchComponents createSearchComponents(ConfluenceRagConfig config) {
        Path dbPath = Path.of(config.getDbPath());
        if (!dbPath.toFile().exists()) {
            System.err.println("Ошибка: база данных не найдена: " + dbPath);
            System.err.println("Сначала выполните: java -jar confluence-rag.jar sync");
            throw new IllegalStateException("Database not found: " + dbPath);
        }

        Path modelPath = Path.of(config.getModelDir(), "model_int8.onnx");
        Path tokenizerPath = Path.of(config.getModelDir(), "tokenizer.json");
        Path dllPath = Path.of(config.getSqliteVecDll());

        boolean hybridAvailable = modelPath.toFile().exists()
                && tokenizerPath.toFile().exists()
                && dllPath.toFile().exists();

        if (hybridAvailable) {
            SqliteStore store = new SqliteStore(config.getDbPath(), config.getSqliteVecDll());
            int dimension = 384; // multilingual-e5-small имеет размерность 384
            store.createVectorSchema(dimension);
            VectorStore vectorStore = new VectorStore(store.getConnection(), dimension);
            EmbeddingService embeddingService;
            try {
                embeddingService = EmbeddingService.load(modelPath, tokenizerPath);
            } catch (Exception e) {
                System.err.println("Ошибка загрузки модели: " + e.getMessage());
                throw new IllegalStateException("Failed to load embedding model", e);
            }
            HybridSearchService hybridSearch = new HybridSearchService(store, vectorStore, embeddingService);
            return new SearchComponents(store, hybridSearch, embeddingService, true);
        }

        System.err.println("Модели embeddings не найдены — MCP-сервер работает в режиме полнотекстового поиска (FTS5).");
        SqliteStore store = new SqliteStore(config.getDbPath());
        return new SearchComponents(store, null, null, false);
    }

    /** Компоненты поиска: хранилище, гибридный поиск (если доступен) и режим. */
    record SearchComponents(SqliteStore store, HybridSearchService hybridSearch,
                            EmbeddingService embeddingService, boolean hybridAvailable) {}

    static CallToolResult handleSearch(SqliteStore store, HybridSearchService hybridSearch,
                                       boolean hybridAvailable, Map<String, Object> args) {
        // Валидация параметров
        String query = (String) args.get("query");
        if (query == null || query.isBlank()) {
            return CallToolResult.builder()
                    .content(List.of(new TextContent("Ошибка: query не может быть пустым")))
                    .isError(true)
                    .build();
        }

        int limit = DEFAULT_LIMIT;
        if (args.containsKey("limit")) {
            Object limitObj = args.get("limit");
            if (limitObj instanceof Number) {
                limit = ((Number) limitObj).intValue();
            }
            if (limit <= 0) {
                return CallToolResult.builder()
                        .content(List.of(new TextContent("Ошибка: limit должен быть положительным")))
                        .isError(true)
                        .build();
            }
            if (limit > MAX_LIMIT) {
                limit = MAX_LIMIT;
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
        if (embeddingService != null) {
            embeddingService.close();
        }
        store.close();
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

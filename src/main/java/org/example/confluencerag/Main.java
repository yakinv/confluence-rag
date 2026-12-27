package org.example.confluencerag;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.example.confluencerag.chunk.ApproximateTokenCounter;
import org.example.confluencerag.chunk.Chunker;
import org.example.confluencerag.config.ConfluenceRagConfig;
import org.example.confluencerag.confluence.ConfluenceClient;
import org.example.confluencerag.embed.EmbeddingService;
import org.example.confluencerag.parse.Parser;
import org.example.confluencerag.mcp.McpServerRunner;
import org.example.confluencerag.search.HybridSearchService;
import org.example.confluencerag.storage.SearchResult;
import org.example.confluencerag.storage.SqliteStore;
import org.example.confluencerag.storage.VectorStore;
import org.example.confluencerag.sync.SyncReport;
import org.example.confluencerag.sync.Synchronizer;

/**
 * Точка входа CLI.
 *
 * <p>Поддерживаемые команды:
 * <ul>
 *   <li>{@code sync} — синхронизация индекса с Confluence (нужна полная конфигурация);</li>
 *   <li>{@code search "запрос" [limit]} — поиск по локальному индексу (нужен только путь к БД).</li>
 * </ul>
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        useUtf8Output();
        int exitCode = run(args, System.getenv());
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    static int run(String[] args, Map<String, String> environment) {
        if (args.length == 0) {
            printUsage();
            return 2;
        }
        String command = args[0];
        try {
            return switch (command) {
                case "sync" -> runSync(environment);
                case "search" -> runSearch(args, environment);
                case "vector-search" -> runVectorSearch(args, environment);
                case "hybrid-search" -> runHybridSearch(args, environment);
                case "mcp" -> runMcpServer(environment);
                case "help", "--help", "-h" -> {
                    printUsage();
                    yield 0;
                }
                default -> {
                    System.err.println("Неизвестная команда: " + command);
                    printUsage();
                    yield 2;
                }
            };
        } catch (Exception e) {
            System.err.println("Ошибка выполнения команды: " + e.getMessage());
            return 1;
        }
    }

    private static int runSync(Map<String, String> environment) {
        ConfluenceRagConfig config = new ConfluenceRagConfig(environment);

        // Загружаем модель embeddings
        EmbeddingService embeddingService = null;

        try {
            Path modelPath = Path.of(config.getModelDir(), "model_int8.onnx");
            Path tokenizerPath = Path.of(config.getModelDir(), "tokenizer.json");
            if (Files.exists(modelPath) && Files.exists(tokenizerPath)) {
                embeddingService = EmbeddingService.load(modelPath, tokenizerPath);
            }
        } catch (Exception e) {
            System.err.println("Предупреждение: не удалось загрузить модель embeddings: " + e.getMessage());
            System.err.println("Синхронизация будет выполнена без векторного поиска.");
            embeddingService = null;
        }

        // Определяем, нужен ли sqlite-vec
        String dllPath = embeddingService != null ? config.getSqliteVecDll() : null;
        
        try (ConfluenceClient client = new ConfluenceClient(config.getBaseUrl(), config.getToken());
             SqliteStore store = new SqliteStore(config.getDbPath(), dllPath);
             EmbeddingService emb = embeddingService) {
            
            // Создаём VectorStore, если нужен
            VectorStore vectorStore = null;
            if (embeddingService != null) {
                store.createVectorSchema(embeddingService.getEmbeddingDimension());
                vectorStore = new VectorStore(store.getConnection(), embeddingService.getEmbeddingDimension());
            }
            
            Synchronizer synchronizer = new Synchronizer(
                    client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                    embeddingService, vectorStore);
            SyncReport report = synchronizer.sync(config.getSpaceKey(), config.getRootPageIds());
            if (!report.listComplete()) {
                System.err.println("Синхронизация не завершена: " + report.error());
                return 1;
            }
            System.out.println("Синхронизация завершена:");
            System.out.println("  список получен полностью: " + report.listComplete());
            System.out.println("  добавлено: " + report.added());
            System.out.println("  обновлено: " + report.updated());
            System.out.println("  без изменений: " + report.unchanged());
            System.out.println("  удалено: " + report.removed());
            System.out.println("  ошибок: " + report.failed());
            if (vectorStore != null) {
                System.out.println("  векторов в хранилище: " + vectorStore.count());
            }
            return report.failed() == 0 ? 0 : 1;
        }
    }

    private static int runSearch(String[] args, Map<String, String> environment) {
        if (args.length < 2) {
            System.err.println("Укажите поисковый запрос: search \"запрос\" [limit]");
            return 2;
        }
        String query = args[1];
        int limit = 10;
        if (args.length >= 3) {
            try {
                limit = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                System.err.println("Некорректный limit: " + args[2]);
                return 2;
            }
        }

        String dbPath = environment.get(ConfluenceRagConfig.ENV_DB_PATH);
        if (dbPath == null || dbPath.isBlank()) {
            dbPath = ConfluenceRagConfig.DEFAULT_DB_PATH;
        }
        if (!new java.io.File(dbPath).isFile()) {
            System.err.println("База данных не найдена: " + dbPath + " (выполните сначала sync)");
            return 1;
        }

        try (SqliteStore store = new SqliteStore(dbPath)) {
            List<SearchResult> results = store.search(query, limit);
            if (results.isEmpty()) {
                System.out.println("Ничего не найдено по запросу: " + query);
                return 0;
            }
            for (SearchResult r : results) {
                System.out.println("[" + r.position() + "] " + r.title() + " — " + r.url());
                System.out.println("    " + r.text());
            }
        }
        return 0;
    }

    private static int runVectorSearch(String[] args, Map<String, String> environment) {
        if (args.length < 2) {
            System.err.println("Укажите поисковый запрос: vector-search \"запрос\" [limit]");
            return 2;
        }
        String query = args[1];
        int limit = 10;
        if (args.length >= 3) {
            try {
                limit = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                System.err.println("Некорректный limit: " + args[2]);
                return 2;
            }
        }

        ConfluenceRagConfig config = new ConfluenceRagConfig(environment);
        String dbPath = config.getDbPath();
        
        if (!new java.io.File(dbPath).isFile()) {
            System.err.println("База данных не найдена: " + dbPath + " (выполните сначала sync)");
            return 1;
        }

        try {
            Path modelPath = Path.of(config.getModelDir(), "model_int8.onnx");
            Path tokenizerPath = Path.of(config.getModelDir(), "tokenizer.json");
            
            try (EmbeddingService embeddingService = EmbeddingService.load(modelPath, tokenizerPath);
                 SqliteStore store = new SqliteStore(dbPath, config.getSqliteVecDll())) {
                
                store.createVectorSchema(embeddingService.getEmbeddingDimension());
                VectorStore vectorStore = new VectorStore(store.getConnection(), embeddingService.getEmbeddingDimension());
                
                float[] queryEmbedding = embeddingService.embedQuery(query);
                List<VectorStore.VectorSearchResult> results = vectorStore.search(queryEmbedding, limit);
                
                if (results.isEmpty()) {
                    System.out.println("Ничего не найдено по запросу: " + query);
                    return 0;
                }
                
                for (VectorStore.VectorSearchResult r : results) {
                    System.out.printf("[%d] %s — %s (distance: %.4f)%n", 
                            r.position(), r.title(), r.url(), r.distance());
                    System.out.println("    " + r.text());
                }
            }
            return 0;
        } catch (Exception e) {
            System.err.println("Ошибка векторного поиска: " + e.getMessage());
            return 1;
        }
    }

    private static int runHybridSearch(String[] args, Map<String, String> environment) {
        if (args.length < 2) {
            System.err.println("Укажите поисковый запрос: hybrid-search \"запрос\" [limit]");
            return 2;
        }
        String query = args[1];
        int limit = 10;
        if (args.length >= 3) {
            try {
                limit = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                System.err.println("Некорректный limit: " + args[2]);
                return 2;
            }
        }

        ConfluenceRagConfig config = new ConfluenceRagConfig(environment);
        String dbPath = config.getDbPath();
        
        if (!new java.io.File(dbPath).isFile()) {
            System.err.println("База данных не найдена: " + dbPath + " (выполните сначала sync)");
            return 1;
        }

        try {
            Path modelPath = Path.of(config.getModelDir(), "model_int8.onnx");
            Path tokenizerPath = Path.of(config.getModelDir(), "tokenizer.json");
            
            try (EmbeddingService embeddingService = EmbeddingService.load(modelPath, tokenizerPath);
                 SqliteStore store = new SqliteStore(dbPath, config.getSqliteVecDll())) {
                
                store.createVectorSchema(embeddingService.getEmbeddingDimension());
                VectorStore vectorStore = new VectorStore(store.getConnection(), embeddingService.getEmbeddingDimension());
                
                HybridSearchService hybridSearch = new HybridSearchService(store, vectorStore, embeddingService);
                List<HybridSearchService.HybridSearchResult> results = hybridSearch.search(query, limit);
                
                if (results.isEmpty()) {
                    System.out.println("Ничего не найдено по запросу: " + query);
                    return 0;
                }
                
                for (int i = 0; i < results.size(); i++) {
                    HybridSearchService.HybridSearchResult r = results.get(i);
                    System.out.printf("[%d] %s — %s (RRF: %.6f)%n", 
                            i + 1, r.title(), r.url(), r.rrfScore());
                    if (r.ftsScore() != null) {
                        System.out.printf("    FTS score: %.4f%n", r.ftsScore());
                    }
                    if (r.vectorDistance() != null) {
                        System.out.printf("    Vector distance: %.4f%n", r.vectorDistance());
                    }
                    System.out.println("    " + r.text());
                }
            }
            return 0;
        } catch (Exception e) {
            System.err.println("Ошибка гибридного поиска: " + e.getMessage());
            return 1;
        }
    }

    private static int runMcpServer(Map<String, String> environment) {
        // Переменные подключения к Confluence не обязательны: они нужны только для sync.
        // Сервер должен запускаться и отвечать на initialize/tools/list без них.
        ConfluenceRagConfig config = ConfluenceRagConfig.forLocalSearch(environment);
        
        try {
            McpServerRunner server = McpServerRunner.start(config);
            
            // Регистрируем shutdown hook для корректного завершения
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.err.println("Получен сигнал завершения...");
                server.close();
            }));
            
            // Ожидаем завершения
            server.awaitTermination();
            return 0;
        } catch (Exception e) {
            System.err.println("Ошибка запуска MCP-сервера: " + e.getMessage());
            return 1;
        }
    }

    private static void printUsage() {
        System.out.println("Использование:");
        System.out.println("  java -jar confluence-rag.jar sync");
        System.out.println("  java -jar confluence-rag.jar search \"запрос\" [limit]");
        System.out.println("  java -jar confluence-rag.jar vector-search \"запрос\" [limit]");
        System.out.println("  java -jar confluence-rag.jar hybrid-search \"запрос\" [limit]");
        System.out.println("  java -jar confluence-rag.jar mcp");
        System.out.println();
        System.out.println("MCP-сервер:");
        System.out.println("  Запускает MCP STDIO-сервер для поиска в локальном RAG-индексе.");
        System.out.println("  Инструмент: search_documentation(query, limit)");
    }

    /**
     * Гарантирует корректный вывод кириллицы независимо от кодировки консоли:
     * переключает потоки вывода на UTF-8.
     */
    private static void useUtf8Output() {
        try {
            System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // не критично: остаёмся на потоках по умолчанию
        }
    }
}

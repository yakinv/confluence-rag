package org.example.confluencerag;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.example.confluencerag.chunk.ApproximateTokenCounter;
import org.example.confluencerag.chunk.Chunker;
import org.example.confluencerag.config.ConfluenceRagConfig;
import org.example.confluencerag.confluence.ConfluenceClient;
import org.example.confluencerag.parse.Parser;
import org.example.confluencerag.storage.SearchResult;
import org.example.confluencerag.storage.SqliteStore;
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
        if (args.length == 0) {
            printUsage();
            return;
        }
        String command = args[0];
        switch (command) {
            case "sync" -> runSync();
            case "search" -> runSearch(args);
            case "help", "--help", "-h" -> printUsage();
            default -> {
                System.err.println("Неизвестная команда: " + command);
                printUsage();
            }
        }
    }

    private static void runSync() {
        ConfluenceRagConfig config = ConfluenceRagConfig.fromEnvironment();
        try (ConfluenceClient client = new ConfluenceClient(config.getBaseUrl(), config.getToken());
             SqliteStore store = new SqliteStore(config.getDbPath())) {
            Synchronizer synchronizer =
                    new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()));
            SyncReport report = synchronizer.sync(config.getSpaceKey());
            System.out.println("Синхронизация завершена:");
            System.out.println("  список получен полностью: " + report.listComplete());
            System.out.println("  добавлено: " + report.added());
            System.out.println("  обновлено: " + report.updated());
            System.out.println("  без изменений: " + report.unchanged());
            System.out.println("  удалено: " + report.removed());
            System.out.println("  ошибок: " + report.failed());
        }
    }

    private static void runSearch(String[] args) {
        if (args.length < 2) {
            System.err.println("Укажите поисковый запрос: search \"запрос\" [limit]");
            return;
        }
        String query = args[1];
        int limit = 10;
        if (args.length >= 3) {
            try {
                limit = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                System.err.println("Некорректный limit: " + args[2]);
                return;
            }
        }

        String dbPath = System.getenv(ConfluenceRagConfig.ENV_DB_PATH);
        if (dbPath == null || dbPath.isBlank()) {
            dbPath = ConfluenceRagConfig.DEFAULT_DB_PATH;
        }
        if (!new java.io.File(dbPath).isFile()) {
            System.err.println("База данных не найдена: " + dbPath + " (выполните сначала sync)");
            return;
        }

        try (SqliteStore store = new SqliteStore(dbPath)) {
            List<SearchResult> results = store.search(query, limit);
            if (results.isEmpty()) {
                System.out.println("Ничего не найдено по запросу: " + query);
                return;
            }
            for (SearchResult r : results) {
                System.out.println("[" + r.position() + "] " + r.title() + " — " + r.url());
                System.out.println("    " + r.text());
            }
        }
    }

    private static void printUsage() {
        System.out.println("Использование:");
        System.out.println("  java -jar confluence-rag.jar sync");
        System.out.println("  java -jar confluence-rag.jar search \"запрос\" [limit]");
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

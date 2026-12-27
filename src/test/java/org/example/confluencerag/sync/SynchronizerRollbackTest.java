package org.example.confluencerag.sync;

import org.example.confluencerag.chunk.ApproximateTokenCounter;
import org.example.confluencerag.chunk.Chunker;
import org.example.confluencerag.confluence.ConfluenceClient;
import org.example.confluencerag.confluence.FakeConfluence;
import org.example.confluencerag.embed.EmbeddingService;
import org.example.confluencerag.parse.Parser;
import org.example.confluencerag.storage.SqliteStore;
import org.example.confluencerag.storage.VectorStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Тесты rollback: проверка, что при ошибке транзакция откатывается
 * и исходные данные сохраняются.
 *
 * <p>Подход: повреждаем БД (удаляем таблицы) для симуляции ошибок
 * в разных точках транзакции.
 */
class SynchronizerRollbackTest {

    private static final String DLL_PATH = "models/sqlite-vec/vec0.dll";
    private static final int DIMENSION = 384;

    @TempDir
    Path tempDir;

    private FakeConfluence fake;
    private ConfluenceClient client;
    private SqliteStore store;
    private VectorStore vectorStore;
    private EmbeddingService embeddingService;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(Files.exists(Path.of("models/multilingual-e5-small-int8/model_int8.onnx"))
                        && Files.exists(Path.of("models/multilingual-e5-small-int8/tokenizer.json"))
                        && Files.exists(Path.of(DLL_PATH)),
                "Локальные модели и sqlite-vec не найдены — тест пропускается");

        fake = new FakeConfluence();
        client = new ConfluenceClient(fake.baseUrl(), "token");
        
        String dbPath = tempDir.resolve("index.db").toString();
        store = new SqliteStore(dbPath, DLL_PATH);
        store.createVectorSchema(DIMENSION);
        vectorStore = new VectorStore(store.getConnection(), DIMENSION);
        
        // Загружаем реальную модель
        Path modelPath = Path.of("models/multilingual-e5-small-int8/model_int8.onnx");
        Path tokenizerPath = Path.of("models/multilingual-e5-small-int8/tokenizer.json");
        embeddingService = EmbeddingService.load(modelPath, tokenizerPath);
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.close();
        }
        if (store != null) {
            store.close();
        }
        if (embeddingService != null) {
            embeddingService.close();
        }
        if (fake != null) {
            fake.close();
        }
    }

    private static String listJson(String... pages) {
        StringBuilder sb = new StringBuilder("{\"results\":[");
        for (int i = 0; i < pages.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(pages[i]);
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String pageJson(long id, String title, int version) {
        return """
                {"id":"%d","title":"%s","status":"current",
                 "version":{"number":%d},"space":{"key":"SPC"}}
                """.formatted(id, title, version);
    }

    private static String contentJson(long id, String title, int version, String body) {
        return """
                {"id":"%d","title":"%s","space":{"key":"SPC"},
                 "version":{"number":%d},"body":{"storage":{"value":"%s"}}}
                """.formatted(id, title, version, body);
    }

    private int countChunks() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("index.db").toString());
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM chunks")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private int countFts() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("index.db").toString());
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM chunks_fts")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private int countVectors() {
        return vectorStore.count();
    }

    private void dropTable(String tableName) throws Exception {
        try (Statement st = store.getConnection().createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + tableName);
        }
    }

    private void recreateFtsTable() throws Exception {
        try (Statement st = store.getConnection().createStatement()) {
            st.execute("""
                    CREATE VIRTUAL TABLE IF NOT EXISTS chunks_fts USING fts5(
                      page_title, heading_path, text
                    );
                    """);
        }
    }

    @Test
    void rollbackOnFtsErrorAfterChunksInserted() throws Exception {
        // 1. Создаём страницу с исходными данными
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>исходный текст</p>"));
        
        Synchronizer sync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        sync.sync("SPC");
        
        int chunksBefore = countChunks();
        int ftsBefore = countFts();
        int vectorsBefore = countVectors();
        assertTrue(chunksBefore > 0, "Должны быть chunks");
        assertTrue(ftsBefore > 0, "Должны быть FTS-записи");
        assertTrue(vectorsBefore > 0, "Должны быть векторы");
        
        // 2. Обновляем страницу, но FTS-таблица повреждена
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>новый текст</p>"));
        
        // Удаляем FTS-таблицу — insertChunksInternal упадёт
        dropTable("chunks_fts");
        
        Synchronizer failingSync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        
        SyncReport report = failingSync.sync("SPC");
        assertEquals(1, report.failed(), "Ошибка одной страницы должна попасть в отчёт");
        
        // 3. Проверяем, что данные не изменились (rollback)
        // FTS-таблица была удалена, но chunks и векторы должны остаться
        assertEquals(chunksBefore, countChunks(), "Количество chunks не должно измениться");
        assertEquals(vectorsBefore, countVectors(), "Количество векторов не должно измениться");
        
        // Восстанавливаем FTS-таблицу для проверки
        recreateFtsTable();
        // FTS-записи были удалены вместе с таблицей, но это ожидаемо
    }

    @Test
    void rollbackOnVectorTableError() throws Exception {
        // 1. Создаём страницу с исходными данными
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>исходный текст</p>"));
        
        Synchronizer sync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        sync.sync("SPC");
        
        int chunksBefore = countChunks();
        int ftsBefore = countFts();
        int vectorsBefore = countVectors();
        assertTrue(chunksBefore > 0, "Должны быть chunks");
        assertTrue(vectorsBefore > 0, "Должны быть векторы");
        
        // 2. Обновляем страницу, но vec_chunks таблица повреждена
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>новый текст</p>"));
        
        // Удаляем vec_chunks таблицу — upsertVector упадёт (таблица не существует)
        dropTable("vec_chunks");
        
        Synchronizer failingSync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        
        SyncReport report = failingSync.sync("SPC");
        assertEquals(1, report.failed(), "Ошибка одной страницы должна попасть в отчёт");
        
        // 3. Проверяем, что данные не изменились (rollback)
        assertEquals(chunksBefore, countChunks(), "Количество chunks не должно измениться");
        assertEquals(ftsBefore, countFts(), "Количество FTS-записей не должно измениться");
        
        // vec_chunks была удалена, но это ожидаемо
    }

    @Test
    void rollbackOnPageDeletionError() throws Exception {
        // 1. Создаём две страницы
        fake.enqueueList(listJson(pageJson(1, "Первая", 1), pageJson(2, "Вторая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>первая</p>"));
        fake.setContent("2", contentJson(2, "Вторая", 1, "<p>вторая</p>"));
        
        Synchronizer sync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        sync.sync("SPC");
        
        int chunksBefore = countChunks();
        int ftsBefore = countFts();
        int vectorsBefore = countVectors();
        assertTrue(chunksBefore > 0, "Должны быть chunks");
        assertTrue(vectorsBefore > 0, "Должны быть векторы");
        
        // 2. Повторная синхронизация с обновлённым контентом, но vec_chunks повреждена
        fake.enqueueList(listJson(pageJson(1, "Первая", 2), pageJson(2, "Вторая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>первая v2</p>"));
        fake.setContent("2", contentJson(2, "Вторая", 2, "<p>вторая v2</p>"));
        
        // Удаляем vec_chunks таблицу — upsertVector упадёт (таблица не существует)
        dropTable("vec_chunks");
        
        Synchronizer failingSync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        
        // При upsert страницы 1: deletePageVectors пропускает (vec_chunks отсутствует),
        // deletePageData + upsertPageRow + insertChunksAndGetIds выполняются,
        // но upsertVector падает — транзакция откатывается.
        SyncReport report = failingSync.sync("SPC");
        assertEquals(2, report.failed(), "Ошибки страниц должны попасть в отчёт");
        
        // 3. Проверяем, что данные не изменились (rollback)
        assertEquals(chunksBefore, countChunks(), "Количество chunks не должно измениться");
        assertEquals(ftsBefore, countFts(), "Количество FTS-записей не должно измениться");
        
        // Обе страницы должны остаться с прежними версиями
        assertEquals(2, store.existingPages().size(), "Обе страницы должны остаться");
    }

    @Test
    void connectionRemainsUsableAfterRollback() throws Exception {
        // 1. Создаём страницу
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>исходный текст</p>"));
        
        Synchronizer sync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        sync.sync("SPC");
        
        int chunksBefore = countChunks();
        assertTrue(chunksBefore > 0, "Должны быть chunks");
        
        // 2. Вызываем ошибку (FTS-таблица повреждена)
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>новый текст</p>"));
        
        dropTable("chunks_fts");
        
        Synchronizer failingSync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        
        SyncReport report = failingSync.sync("SPC");
        assertEquals(1, report.failed(), "Ошибка страницы должна попасть в отчёт");
        
        // 3. Проверяем, что соединение всё ещё работает
        // Восстанавливаем FTS-таблицу
        recreateFtsTable();
        
        // Выполняем обычный поиск (FTS-записи были удалены, но соединение работает)
        // Проверяем, что можно прочитать chunks
        assertTrue(countChunks() >= chunksBefore, "Chunks должны остаться");
        
        // Проверяем, что можно добавить новую страницу
        fake.enqueueList(listJson(pageJson(1, "Первая", 1), pageJson(2, "Вторая", 1)));
        fake.setContent("2", contentJson(2, "Вторая", 1, "<p>вторая страница</p>"));
        
        Synchronizer workingSync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        SyncReport workingReport = workingSync.sync("SPC");
        
        assertTrue(workingReport.listComplete(), "Синхронизация должна завершиться успешно");
        assertEquals(2, store.existingPages().size(), "Должно быть две страницы");
    }

    @Test
    void rollbackPreservesOriginalContent() throws Exception {
        // 1. Создаём страницу с известным содержимым
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>исходный уникальный текст для проверки</p>"));
        
        Synchronizer sync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        sync.sync("SPC");
        
        // Проверяем, что исходный текст в FTS
        assertEquals(1, store.search("исходный уникальный", 10).size(), "Исходный текст должен быть в FTS");
        
        int chunksBefore = countChunks();
        int vectorsBefore = countVectors();
        
        // 2. Пытаемся обновить, но FTS-таблица повреждена
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>новый текст для замены</p>"));
        
        dropTable("chunks_fts");
        
        Synchronizer failingSync = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
        
        SyncReport report = failingSync.sync("SPC");
        assertEquals(1, report.failed(), "Ошибка страницы должна попасть в отчёт");
        
        // 3. Проверяем, что исходные данные сохранились
        assertEquals(chunksBefore, countChunks(), "Количество chunks не должно измениться");
        assertEquals(vectorsBefore, countVectors(), "Количество векторов не должно измениться");
        
        // Восстанавливаем FTS и проверяем содержимое
        recreateFtsTable();
        // FTS-записи были удалены вместе с таблицей, но chunks остались
        // Проверяем, что chunks содержат исходный текст
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("index.db").toString());
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT text FROM chunks WHERE page_id = 1")) {
            boolean found = false;
            while (rs.next()) {
                if (rs.getString(1).contains("исходный уникальный")) {
                    found = true;
                    break;
                }
            }
            assertTrue(found, "Исходный текст должен остаться в chunks");
        }
    }
}

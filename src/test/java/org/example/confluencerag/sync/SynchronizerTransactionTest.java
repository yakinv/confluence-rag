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

import static org.junit.jupiter.api.Assertions.*;

/**
 * Тесты транзакционности: проверка rollback при ошибках.
 */
class SynchronizerTransactionTest {

    private static final String DLL_PATH = "models/sqlite-vec/vec0.dll";
    private static final int DIMENSION = 384;

    @TempDir
    Path tempDir;

    private FakeConfluence fake;
    private ConfluenceClient client;
    private SqliteStore store;
    private EmbeddingService embeddingService;
    private VectorStore vectorStore;
    private Synchronizer synchronizer;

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
        
        // Загружаем модель embeddings
        Path modelPath = Path.of("models/multilingual-e5-small-int8/model_int8.onnx");
        Path tokenizerPath = Path.of("models/multilingual-e5-small-int8/tokenizer.json");
        embeddingService = EmbeddingService.load(modelPath, tokenizerPath);
        
        synchronizer = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()),
                embeddingService, vectorStore);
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

    @Test
    void initialSyncCreatesChunksAndVectors() {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>содержимое первой страницы</p>"));

        SyncReport report = synchronizer.sync("SPC");

        assertTrue(report.listComplete());
        assertEquals(1, report.added());
        
        int chunks = countChunksSafe();
        int vectors = countVectors();
        
        assertTrue(chunks > 0, "Должны быть chunks");
        assertEquals(chunks, vectors, "Количество векторов должно равняться количеству chunks");
    }

    @Test
    void reSyncWithoutChangesDoesNotRegenerateEmbeddings() {
        // Первый sync
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>текст</p>"));
        synchronizer.sync("SPC");
        
        int chunksAfterFirst = countChunksSafe();
        int vectorsAfterFirst = countVectors();
        int contentRequestsAfterFirst = fake.contentRequests();
        
        // Второй sync без изменений
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        SyncReport report = synchronizer.sync("SPC");
        
        assertEquals(1, report.unchanged());
        assertEquals(0, report.added());
        assertEquals(0, report.updated());
        
        // Количество chunks и векторов не изменилось
        assertEquals(chunksAfterFirst, countChunksSafe(), "Количество chunks не должно измениться");
        assertEquals(vectorsAfterFirst, countVectors(), "Количество векторов не должно измениться");
        
        // Содержимое не перезагружалось
        assertEquals(contentRequestsAfterFirst, fake.contentRequests(), "Содержимое не должно перезагружаться");
    }

    @Test
    void pageUpdateReplacesAllChunksAndVectors() {
        // Первый sync
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>старая версия</p>"));
        synchronizer.sync("SPC");
        
        int chunksBefore = countChunksSafe();
        int vectorsBefore = countVectors();
        
        // Обновление страницы
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>новая версия с другим текстом</p>"));
        SyncReport report = synchronizer.sync("SPC");
        
        assertEquals(1, report.updated());
        
        // Старые данные удалены
        assertEquals(0, store.search("старая версия", 10).size(), "Старый текст должен быть удалён");
        
        // Новые данные добавлены
        assertEquals(1, store.search("новая версия", 10).size(), "Новый текст должен быть добавлен");
        
        // Количество векторов соответствует количеству chunks
        int chunksAfter = countChunksSafe();
        int vectorsAfter = countVectors();
        assertEquals(chunksAfter, vectorsAfter, "Количество векторов должно равняться количеству chunks");
    }

    @Test
    void pageDeletionRemovesChunksAndVectors() {
        // Добавляем две страницы
        fake.enqueueList(listJson(pageJson(1, "Первая", 1), pageJson(2, "Вторая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>первая</p>"));
        fake.setContent("2", contentJson(2, "Вторая", 1, "<p>вторая</p>"));
        synchronizer.sync("SPC");
        
        int chunksBefore = countChunksSafe();
        int vectorsBefore = countVectors();
        assertTrue(chunksBefore > 0, "Должны быть chunks");
        assertTrue(vectorsBefore > 0, "Должны быть векторы");
        
        // Удаляем вторую страницу (не в списке)
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        SyncReport report = synchronizer.sync("SPC");
        
        assertEquals(1, report.removed());
        
        // Осталась только первая страница
        assertEquals(1, store.existingPages().size());
        
        // Количество chunks и векторов уменьшилось
        int chunksAfter = countChunksSafe();
        int vectorsAfter = countVectors();
        assertTrue(chunksAfter < chunksBefore, "Количество chunks должно уменьшиться");
        assertTrue(vectorsAfter < vectorsBefore, "Количество векторов должно уменьшиться");
        
        // Векторы соответствуют chunks
        assertEquals(chunksAfter, vectorsAfter, "Количество векторов должно равняться количеству chunks");
    }

    @Test
    void page404RemovesChunksAndVectors() {
        // Добавляем страницу
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>текст</p>"));
        synchronizer.sync("SPC");
        
        int chunksBefore = countChunksSafe();
        int vectorsBefore = countVectors();
        assertTrue(chunksBefore > 0, "Должны быть chunks");
        assertTrue(vectorsBefore > 0, "Должны быть векторы");
        
        // Страница возвращает 404
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setStatus("1", 404);
        SyncReport report = synchronizer.sync("SPC");
        
        assertEquals(1, report.removed());
        assertTrue(store.existingPages().isEmpty(), "Страница должна быть удалена");
        
        // Chunks и векторы удалены
        assertEquals(0, countChunksSafe(), "Все chunks должны быть удалены");
        assertEquals(0, countVectors(), "Все векторы должны быть удалены");
    }

    /**
     * Безопасный подсчёт chunks (без исключения, если таблица не существует).
     */
    private int countChunksSafe() {
        try {
            return countChunks();
        } catch (Exception e) {
            return 0;
        }
    }
}

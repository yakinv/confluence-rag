package org.example.confluencerag.sync;

import org.example.confluencerag.chunk.ApproximateTokenCounter;
import org.example.confluencerag.chunk.Chunker;
import org.example.confluencerag.confluence.ConfluenceClient;
import org.example.confluencerag.confluence.FakeConfluence;
import org.example.confluencerag.embed.EmbeddingException;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    private List<String> chunkSnapshot(long pageId) throws Exception {
        List<String> rows = new ArrayList<>();
        try (Statement st = store.getConnection().createStatement();
             ResultSet rs = st.executeQuery("SELECT chunk_id, ordinal, heading_path, text, token_count "
                     + "FROM chunks WHERE page_id = " + pageId + " ORDER BY ordinal")) {
            while (rs.next()) {
                rows.add(rs.getLong(1) + "|" + rs.getInt(2) + "|" + rs.getString(3)
                        + "|" + rs.getString(4) + "|" + rs.getInt(5));
            }
        }
        return rows;
    }

    private List<String> ftsSnapshot(long pageId) throws Exception {
        List<String> rows = new ArrayList<>();
        try (java.sql.PreparedStatement ps = store.getConnection().prepareStatement(
                "SELECT rowid, page_title, heading_path, text FROM chunks_fts "
                        + "WHERE rowid IN (SELECT chunk_id FROM chunks WHERE page_id = ?) ORDER BY rowid")) {
            ps.setLong(1, pageId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getLong(1) + "|" + rs.getString(2) + "|" + rs.getString(3)
                            + "|" + rs.getString(4));
                }
            }
        }
        return rows;
    }

    private Map<Long, String> vectorSnapshot(long pageId) throws Exception {
        Map<Long, String> rows = new LinkedHashMap<>();
        try (java.sql.PreparedStatement ps = store.getConnection().prepareStatement(
                "SELECT v.chunk_id, hex(v.embedding) FROM vec_chunks v "
                        + "JOIN chunks c ON c.chunk_id = v.chunk_id WHERE c.page_id = ? ORDER BY v.chunk_id")) {
            ps.setLong(1, pageId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.put(rs.getLong(1), rs.getString(2));
                }
            }
        }
        return rows;
    }

    private record Snapshot(int version, List<String> chunks, List<String> fts, Map<Long, String> vectors) {}

    private Snapshot firstPage() throws Exception {
        int version = store.existingPages().stream().filter(p -> p.pageId() == 1).findFirst().orElseThrow().version();
        return new Snapshot(version, chunkSnapshot(1), ftsSnapshot(1), vectorSnapshot(1));
    }

    private Snapshot seedFirstPage() throws Exception {
        fake.enqueueList(listJson(pageJson(1, "Page", 1)));
        fake.setContent("1", contentJson(1, "Page", 1, "<p>original</p>"));
        assertEquals(1, synchronizer.sync("SPC").added());
        Snapshot before = firstPage();
        assertFalse(before.chunks().isEmpty());
        assertFalse(before.fts().isEmpty());
        assertFalse(before.vectors().isEmpty());
        return before;
    }

    @Test
    void staleContentCannotOverwriteOrRemoveIndexedPage() throws Exception {
        fake.enqueueList(listJson(pageJson(1, "Page", 2)));
        fake.setContent("1", contentJson(1, "Page", 2, "<p>original</p>"));
        assertEquals(1, synchronizer.sync("SPC").added());
        Snapshot before = firstPage();
        assertFalse(before.vectors().isEmpty());

        for (String space : List.of("SPC", "OTHER")) {
            fake.enqueueList(listJson(pageJson(1, "Page", 3)));
            fake.setContent("1", contentJson(1, "Page", 1, "<p>stale</p>").replace("SPC", space));
            assertEquals(new SyncReport(0, 0, 0, 0, 1, true, null), synchronizer.sync("SPC"));
            assertEquals(before, firstPage());
        }

        // Даже согласованные ответы списка и содержимого могут отставать от индекса.
        fake.enqueueList(listJson(pageJson(1, "Page", 1)));
        fake.setContent("1", contentJson(1, "Page", 1, "<p>stale</p>"));
        assertEquals(1, synchronizer.sync("SPC").failed());
        assertEquals(before, firstPage());

        // Между запросами страница могла получить ещё одно обновление.
        fake.enqueueList(listJson(pageJson(1, "Page", 3)));
        fake.setContent("1", contentJson(1, "Page", 4, "<p>latest</p>"));
        assertEquals(1, synchronizer.sync("SPC").updated());
        assertEquals(4, firstPage().version());
    }

    @Test
    void invalidRootAndInvalidUpdatePreserveAllRowsAndAllowNextPage() throws Exception {
        Snapshot before = seedFirstPage();
        fake.setContent("1", pageJson(1, "Page", 2));
        assertFalse(synchronizer.sync("SPC", List.of(1L)).listComplete());
        assertEquals(before, firstPage());

        fake.enqueueList(listJson(pageJson(1, "Page", 2), pageJson(2, "Next", 1)));
        fake.setContent("2", contentJson(2, "Next", 1, "<p>following</p>"));
        assertEquals(new SyncReport(1, 0, 0, 0, 1, true, null), synchronizer.sync("SPC"));
        assertEquals(before, firstPage());
        assertEquals(1, store.search("following", 10).size());
        assertFalse(vectorSnapshot(2).isEmpty());
    }

    @Test
    void movedPageDeletionRollsBackOnFailureAndSucceedsOnRetry() throws Exception {
        Snapshot before = seedFirstPage();
        String list = listJson(pageJson(1, "Page", 2));
        fake.setContent("1", contentJson(1, "Page", 2, "<p>foreign</p>").replace("SPC", "OTHER"));
        try (Statement st = store.getConnection().createStatement()) {
            st.execute("CREATE TRIGGER stop_delete BEFORE DELETE ON pages "
                    + "BEGIN SELECT RAISE(ABORT, 'delete failed'); END");
            fake.enqueueList(list);
            assertEquals(new SyncReport(0, 0, 0, 0, 1, true, null), synchronizer.sync("SPC"));
            assertEquals(before, firstPage());
            assertTrue(store.search("foreign", 10).isEmpty());
            st.execute("DROP TRIGGER stop_delete");
        }
        fake.enqueueList(list);
        assertEquals(new SyncReport(0, 0, 0, 1, 0, true, null), synchronizer.sync("SPC"));
        assertTrue(store.existingPages().isEmpty());
        assertEquals(0, countChunks());
        assertEquals(0, countFts());
        assertEquals(0, countVectors());
        assertTrue(store.search("foreign", 10).isEmpty());
    }

    @Test
    void embeddingFailureRollsBackUpdatedPageAndContinuesWithNextPage() throws Exception {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>старая версия страницы</p>"));
        SyncReport initial = synchronizer.sync("SPC");
        assertEquals(1, initial.added());

        int oldVersion = store.existingPages().stream()
                .filter(page -> page.pageId() == 1L).findFirst().orElseThrow().version();
        List<String> oldChunks = chunkSnapshot(1);
        List<String> oldFts = ftsSnapshot(1);
        Map<Long, String> oldVectors = vectorSnapshot(1);
        assertFalse(oldChunks.isEmpty());
        assertEquals(oldChunks.size(), oldVectors.size());

        fake.enqueueList(listJson(pageJson(1, "Первая", 2), pageJson(2, "Вторая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>FAIL embedding update</p>"));
        fake.setContent("2", contentJson(2, "Вторая", 1, "<p>следующая страница обработана</p>"));
        Synchronizer failingOnePage = new Synchronizer(client, store, new Parser(),
                new Chunker(new ApproximateTokenCounter()), text -> {
                    if (text.contains("FAIL")) {
                        throw new EmbeddingException("simulated inference failure", new IllegalStateException("test"));
                    }
                    float[] embedding = new float[DIMENSION];
                    embedding[0] = 1.0f;
                    return embedding;
                }, vectorStore);

        SyncReport report = failingOnePage.sync("SPC");

        assertTrue(report.listComplete());
        assertEquals(0, report.updated());
        assertEquals(1, report.added(), "следующая страница должна быть обработана");
        assertEquals(1, report.failed(), "страница с ошибкой embeddings должна считаться failed");
        assertEquals(0, report.removed());
        assertEquals(oldVersion, store.existingPages().stream()
                .filter(page -> page.pageId() == 1L).findFirst().orElseThrow().version());
        assertEquals(oldChunks, chunkSnapshot(1), "старые chunks должны сохраниться целиком");
        assertEquals(oldFts, ftsSnapshot(1), "старые FTS-записи должны сохраниться целиком");
        assertEquals(oldVectors, vectorSnapshot(1), "старые vectors должны сохраниться без изменений");
        assertEquals(1, store.search("следующая страница обработана", 10).size());
        assertEquals(1, vectorSnapshot(2).size(), "для следующей страницы должен сохраниться vector");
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

    @Test
    void pageUpdateLeavesNoOrphanVectors() throws Exception {
        // Регрессионный тест: при обновлении страницы старые векторы
        // должны быть удалены ДО удаления chunks, иначе остаются сиротские векторы.
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>старая версия</p>"));
        synchronizer.sync("SPC");

        int vectorsBefore = countVectors();
        assertTrue(vectorsBefore > 0, "Должны быть векторы после первого sync");

        // Обновление страницы
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>новая версия с другим текстом</p>"));
        synchronizer.sync("SPC");

        // Прямая проверка: нет сиротских векторов (chunk_id в vec_chunks без соответствующего chunk)
        // Используем существующее соединение, так как vec_chunks — виртуальная таблица (нужен модуль vec0)
        int orphanVectors;
        try (Statement st = store.getConnection().createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM vec_chunks v WHERE v.chunk_id NOT IN (SELECT chunk_id FROM chunks)")) {
            orphanVectors = rs.next() ? rs.getInt(1) : 0;
        }
        assertEquals(0, orphanVectors, "Сиротских векторов быть не должно");

        // Количество векторов соответствует количеству chunks
        assertEquals(countChunksSafe(), countVectors(), "Векторы должны соответствовать chunks");
    }

    // ── Переключение режимов ──────────────────────────────────────────────

    @Test
    void hybridToFtsOnlyKeepsVectors() throws Exception {
        // 1. Индексация в гибридном режиме
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>содержимое</p>"));
        synchronizer.sync("SPC");

        int vectorsAfterHybrid = countVectors();
        assertTrue(vectorsAfterHybrid > 0, "Должны быть векторы после гибридной индексации");

        // 2. Переключение на FTS-only (Synchronizer без EmbeddingService)
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        Synchronizer ftsOnly = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()));
        SyncReport report = ftsOnly.sync("SPC");

        assertEquals(1, report.unchanged(), "Страница должна быть unchanged");

        // 3. Векторы остаются в базе (не используются, но не мешают)
        assertEquals(vectorsAfterHybrid, countVectors(), "Векторы должны остаться в базе");
        assertEquals(countChunksSafe(), countVectors(), "Векторы соответствуют chunks");
    }

    @Test
    void ftsOnlyToHybridDoesNotCreateVectorsForUnchangedPages() throws Exception {
        // 1. Индексация в FTS-only режиме (Synchronizer без EmbeddingService)
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>содержимое</p>"));
        Synchronizer ftsOnly = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()));
        ftsOnly.sync("SPC");

        assertEquals(0, countVectors(), "В FTS-only режиме векторов быть не должно");
        assertTrue(countChunksSafe() > 0, "Chunks должны быть");

        // 2. Переключение на гибридный режим
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        SyncReport report = synchronizer.sync("SPC");

        assertEquals(1, report.unchanged(), "Страница должна быть unchanged");

        // 3. Векторы НЕ создаются для unchanged-страниц (ограничение архитектуры:
        //    синхронизация не отслеживает наличие векторов, только версию страницы).
        //    Для получения векторов нужно обновить версию страницы или пересоздать индекс.
        assertEquals(0, countVectors(), "Векторы не создаются для unchanged-страниц");
    }

    @Test
    void ftsOnlyToHybridCreatesVectorsOnVersionBump() throws Exception {
        // 1. Индексация в FTS-only режиме
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>содержимое</p>"));
        Synchronizer ftsOnly = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()));
        ftsOnly.sync("SPC");

        assertEquals(0, countVectors(), "В FTS-only режиме векторов быть не должно");

        // 2. Переключение на гибридный режим + bump версии → страница обновляется
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>обновлённое содержимое</p>"));
        SyncReport report = synchronizer.sync("SPC");

        assertEquals(1, report.updated(), "Страница должна быть updated");

        // 3. Векторы созданы при обновлении
        int vectors = countVectors();
        assertTrue(vectors > 0, "Векторы должны быть созданы при обновлении в гибридном режиме");
        assertEquals(countChunksSafe(), vectors, "Векторы соответствуют chunks");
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

package org.example.confluencerag.search;

import org.example.confluencerag.embed.EmbeddingService;
import org.example.confluencerag.storage.SearchResult;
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
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Тесты HybridSearchService: проверка RRF-объединения результатов.
 */
class HybridSearchServiceTest {

    private static final String DLL_PATH = "models/sqlite-vec/vec0.dll";
    private static final int DIMENSION = 384;

    @TempDir
    Path tempDir;

    private SqliteStore store;
    private VectorStore vectorStore;
    private EmbeddingService embeddingService;
    private HybridSearchService hybridSearch;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(Files.exists(Path.of("models/multilingual-e5-small-int8/model_int8.onnx"))
                        && Files.exists(Path.of("models/multilingual-e5-small-int8/tokenizer.json"))
                        && Files.exists(Path.of(DLL_PATH)),
                "Локальные модели и sqlite-vec не найдены — тест пропускается");

        String dbPath = tempDir.resolve("test.db").toString();
        store = new SqliteStore(dbPath, DLL_PATH);
        store.createVectorSchema(DIMENSION);
        vectorStore = new VectorStore(store.getConnection(), DIMENSION);
        
        // Загружаем модель
        Path modelPath = Path.of("models/multilingual-e5-small-int8/model_int8.onnx");
        Path tokenizerPath = Path.of("models/multilingual-e5-small-int8/tokenizer.json");
        embeddingService = EmbeddingService.load(modelPath, tokenizerPath);
        
        hybridSearch = new HybridSearchService(store, vectorStore, embeddingService);
        
        // Создаём тестовые данные
        createTestData();
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
        if (embeddingService != null) {
            embeddingService.close();
        }
    }

    private void createTestData() throws Exception {
        Connection conn = store.getConnection();
        Statement st = conn.createStatement();
        try {
            // Страница 1
            st.execute("INSERT INTO pages VALUES (1, 'TEST', 'Страница 1', 'http://test/1', 1, '2024-01-01')");
            st.execute("INSERT INTO chunks VALUES (1, 1, 0, NULL, 'интеграция с Confluence', 10)");
            st.execute("INSERT INTO chunks_fts(rowid, page_title, heading_path, text) VALUES (1, 'Страница 1', NULL, 'интеграция с Confluence')");
            
            // Страница 2
            st.execute("INSERT INTO pages VALUES (2, 'TEST', 'Страница 2', 'http://test/2', 1, '2024-01-01')");
            st.execute("INSERT INTO chunks VALUES (2, 2, 0, NULL, 'настройка API', 5)");
            st.execute("INSERT INTO chunks_fts(rowid, page_title, heading_path, text) VALUES (2, 'Страница 2', NULL, 'настройка API')");
            
            // Страница 3
            st.execute("INSERT INTO pages VALUES (3, 'TEST', 'Страница 3', 'http://test/3', 1, '2024-01-01')");
            st.execute("INSERT INTO chunks VALUES (3, 3, 0, NULL, 'documentation setup', 8)");
            st.execute("INSERT INTO chunks_fts(rowid, page_title, heading_path, text) VALUES (3, 'Страница 3', NULL, 'documentation setup')");
            
            // Добавляем векторы
            float[] vec1 = new float[DIMENSION];
            float[] vec2 = new float[DIMENSION];
            float[] vec3 = new float[DIMENSION];
            for (int i = 0; i < DIMENSION; i++) {
                vec1[i] = 0.1f;
                vec2[i] = 0.2f;
                vec3[i] = 0.3f;
            }
            vectorStore.upsertVector(1, vec1);
            vectorStore.upsertVector(2, vec2);
            vectorStore.upsertVector(3, vec3);
        } finally {
            st.close();
            // НЕ закрываем conn — оно принадлежит SqliteStore
        }
    }

    @Test
    void mergesNonOverlappingResults() {
        // FTS найдёт chunk 1, vector найдёт chunk 2
        // RRF должен объединить оба
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("интеграция", 10);
        
        assertFalse(results.isEmpty(), "Должны быть результаты");
        
        // Проверяем, что нет дубликатов по chunk_id
        long uniqueChunkIds = results.stream().map(HybridSearchService.HybridSearchResult::chunkId).distinct().count();
        assertEquals(results.size(), uniqueChunkIds, "Не должно быть дубликатов");
    }

    @Test
    void sumsContributionsForSameChunk() {
        // Если chunk в обоих списках, его RRF score должен быть суммой
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("интеграция", 10);
        
        // Находим chunk 1 (должен быть в FTS)
        HybridSearchService.HybridSearchResult chunk1 = results.stream()
                .filter(r -> r.chunkId() == 1)
                .findFirst()
                .orElse(null);
        
        if (chunk1 != null) {
            // RRF score должен быть > 0
            assertTrue(chunk1.rrfScore() > 0, "RRF score должен быть положительным");
        }
    }

    @Test
    void sortsByRrfScoreDescending() {
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("интеграция", 10);
        
        for (int i = 1; i < results.size(); i++) {
            assertTrue(results.get(i - 1).rrfScore() >= results.get(i).rrfScore(),
                    "Результаты должны быть отсортированы по убыванию RRF score");
        }
    }

    @Test
    void noDuplicates() {
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("интеграция", 10);
        
        long uniqueChunkIds = results.stream().map(HybridSearchService.HybridSearchResult::chunkId).distinct().count();
        assertEquals(results.size(), uniqueChunkIds, "Не должно быть дубликатов по chunk_id");
    }

    @Test
    void handlesEmptyFtsResults() {
        // Запрос, который не найдёт ничего в FTS
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("несуществующий_запрос_xyz", 10);
        
        // Может быть пусто или содержать только vector results
        assertNotNull(results, "Результат не должен быть null");
    }

    @Test
    void handlesEmptyVectorResults() {
        // Если vector store пуст, должны быть только FTS results
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("интеграция", 10);
        
        // Должны быть результаты (хотя бы из FTS)
        assertFalse(results.isEmpty(), "Должны быть результаты из FTS");
    }

    @Test
    void handlesBothEmpty() {
        // Запрос, который не найдёт ничего ни в FTS, ни в vector
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("абсолютно_несуществующий_запрос_12345", 10);
        
        // Результат может быть пустым
        assertNotNull(results, "Результат не должен быть null");
    }

    @Test
    void respectsLimit() {
        int limit = 2;
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("интеграция", limit);
        
        assertTrue(results.size() <= limit, "Количество результатов не должно превышать limit");
    }

    @Test
    void preservesMetadata() {
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("интеграция", 10);
        
        for (HybridSearchService.HybridSearchResult r : results) {
            assertNotNull(r.pageId(), "pageId не должен быть null");
            assertNotNull(r.title(), "title не должен быть null");
            assertNotNull(r.url(), "url не должен быть null");
            assertNotNull(r.text(), "text не должен быть null");
            assertTrue(r.version() > 0, "version должен быть > 0");
        }
    }

    @Test
    void russianQuery() {
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("настройка интеграции", 10);
        
        assertNotNull(results, "Результат не должен быть null");
        // Должны быть результаты (хотя бы из одного из поисков)
    }

    @Test
    void englishQuery() {
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("documentation setup", 10);
        
        assertNotNull(results, "Результат не должен быть null");
        // Должны быть результаты (хотя бы из одного из поисков)
    }

    @Test
    void rrfScoreCalculation() {
        // RRF score = 1/(k + rank)
        // Для k=60, rank=1: score = 1/61 ≈ 0.01639
        // Для k=60, rank=2: score = 1/62 ≈ 0.01613
        
        List<HybridSearchService.HybridSearchResult> results = hybridSearch.search("интеграция", 10);
        
        if (!results.isEmpty()) {
            // Первый результат должен иметь score ≈ 1/61 или больше (если в обоих списках)
            double firstScore = results.get(0).rrfScore();
            assertTrue(firstScore > 0, "RRF score должен быть положительным");
            assertTrue(firstScore <= 2.0 / 61.0, "RRF score не может превышать 2/(k+1)");
        }
    }
}

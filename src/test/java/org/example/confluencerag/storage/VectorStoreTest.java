package org.example.confluencerag.storage;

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
 * Тесты для VectorStore (sqlite-vec).
 * Требует наличия DLL sqlite-vec в models/sqlite-vec/vec0.dll.
 */
class VectorStoreTest {

    private static final String DLL_PATH = "models/sqlite-vec/vec0.dll";
    private static final int DIMENSION = 384;

    @TempDir
    static Path tempDir;

    private String dbPath;

    @BeforeEach
    void setup() {
        Assumptions.assumeTrue(Files.exists(Path.of(DLL_PATH)),
                "DLL sqlite-vec не найдена — тест пропускается");

        // Используем уникальную БД для каждого теста
        dbPath = tempDir.resolve("test-vec-" + System.nanoTime() + ".db").toString();
        // Создаём необходимые таблицы для JOIN в KNN-поиске
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS pages (
                      page_id INTEGER PRIMARY KEY,
                      space_key TEXT NOT NULL,
                      title TEXT NOT NULL,
                      url TEXT NOT NULL,
                      version INTEGER NOT NULL,
                      indexed_at TEXT NOT NULL
                    );
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chunks (
                      chunk_id INTEGER PRIMARY KEY,
                      page_id INTEGER NOT NULL,
                      ordinal INTEGER NOT NULL,
                      heading_path TEXT,
                      text TEXT NOT NULL,
                      token_count INTEGER NOT NULL
                    );
                    """);
            // Добавляем тестовую страницу и chunks
            st.execute("INSERT OR REPLACE INTO pages VALUES (1, 'TEST', 'Test Page', 'http://test/1', 1, '2024-01-01')");
            for (int i = 1; i <= 5; i++) {
                st.execute("INSERT OR REPLACE INTO chunks VALUES (" + i + ", 1, " + (i-1) + ", NULL, 'Chunk " + i + "', 10)");
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private Connection openConnection() throws Exception {
        String url = "jdbc:sqlite:" + dbPath + "?enable_load_extension=true";
        Connection conn = DriverManager.getConnection(url);
        try (Statement st = conn.createStatement()) {
            String safePath = DLL_PATH.replace("\\", "/").replace("'", "''");
            st.execute("SELECT load_extension('" + safePath + "')");
        }
        return conn;
    }

    @Test
    void shouldCreateVectorTable() throws Exception {
        try (Connection conn = openConnection()) {
            VectorStore store = new VectorStore(conn, DIMENSION);
            store.createSchema();
            assertEquals(0, store.count(), "Новое хранилище должно быть пустым");
        }
    }

    @Test
    void shouldInsertAndRetrieveVector() throws Exception {
        try (Connection conn = openConnection()) {
            VectorStore store = new VectorStore(conn, DIMENSION);
            store.createSchema();
            
            float[] vector = generateTestVector(1);
            store.upsertVector(1, vector);
            
            assertEquals(1, store.count(), "Должен быть 1 вектор");
        }
    }

    @Test
    void shouldUpdateVector() throws Exception {
        try (Connection conn = openConnection()) {
            VectorStore store = new VectorStore(conn, DIMENSION);
            store.createSchema();
            
            float[] vector1 = generateTestVector(1);
            float[] vector2 = generateTestVector(2);
            
            store.upsertVector(1, vector1);
            store.upsertVector(1, vector2);  // Обновление
            
            assertEquals(1, store.count(), "Должен остаться 1 вектор");
        }
    }

    @Test
    void shouldDeleteVector() throws Exception {
        try (Connection conn = openConnection()) {
            VectorStore store = new VectorStore(conn, DIMENSION);
            store.createSchema();
            
            store.upsertVector(1, generateTestVector(1));
            store.upsertVector(2, generateTestVector(2));
            
            assertEquals(2, store.count());
            
            store.deleteVector(1);
            assertEquals(1, store.count(), "Должен остаться 1 вектор");
        }
    }

    @Test
    void shouldDeleteMultipleVectors() throws Exception {
        try (Connection conn = openConnection()) {
            VectorStore store = new VectorStore(conn, DIMENSION);
            store.createSchema();
            
            for (int i = 1; i <= 5; i++) {
                store.upsertVector(i, generateTestVector(i));
            }
            assertEquals(5, store.count());
            
            store.deleteVectors(List.of(1L, 3L, 5L));
            assertEquals(2, store.count(), "Должно остаться 2 вектора");
        }
    }

    @Test
    void shouldPerformKnnSearch() throws Exception {
        try (Connection conn = openConnection()) {
            VectorStore store = new VectorStore(conn, DIMENSION);
            store.createSchema();
            
            // Добавляем 5 векторов
            for (int i = 1; i <= 5; i++) {
                store.upsertVector(i, generateTestVector(i));
            }
            
            // Ищем по вектору, похожему на вектор 1
            float[] query = generateTestVector(1);
            List<VectorStore.VectorSearchResult> results = store.search(query, 3);
            
            assertFalse(results.isEmpty(), "Должны быть результаты");
            assertTrue(results.size() <= 3, "Не более 3 результатов");
            
            // Первый результат должен быть chunk_id=1 (самый близкий)
            assertEquals(1, results.get(0).chunkId(), "Самый близкий вектор — chunk 1");
        }
    }

    @Test
    void shouldReturnDistance() throws Exception {
        try (Connection conn = openConnection()) {
            VectorStore store = new VectorStore(conn, DIMENSION);
            store.createSchema();
            
            float[] vector = generateTestVector(1);
            store.upsertVector(1, vector);
            
            List<VectorStore.VectorSearchResult> results = store.search(vector, 1);
            
            assertFalse(results.isEmpty());
            assertTrue(results.get(0).distance() >= 0, "Distance должен быть >= 0");
            // Для идентичного вектора distance должен быть близок к 0
            assertTrue(results.get(0).distance() < 0.01, "Distance для идентичного вектора близок к 0");
        }
    }

    @Test
    void shouldValidateDimension() throws Exception {
        try (Connection conn = openConnection()) {
            VectorStore store = new VectorStore(conn, DIMENSION);
            store.createSchema();
            
            float[] wrongDimension = new float[100];  // Не 384
            assertThrows(IllegalArgumentException.class, () -> store.upsertVector(1, wrongDimension));
        }
    }

    @Test
    void shouldPreserveDataAfterReopen() throws Exception {
        // Добавляем векторы
        try (Connection conn = openConnection()) {
            VectorStore store = new VectorStore(conn, DIMENSION);
            store.createSchema();
            for (int i = 1; i <= 3; i++) {
                store.upsertVector(i, generateTestVector(i));
            }
        }
        
        // Повторно открываем и проверяем
        try (Connection conn = openConnection()) {
            VectorStore store = new VectorStore(conn, DIMENSION);
            assertEquals(3, store.count(), "Данные должны сохраниться");
        }
    }

    /**
     * Генерирует детерминированный тестовый вектор.
     */
    private float[] generateTestVector(int seed) {
        float[] vector = new float[DIMENSION];
        java.util.Random rand = new java.util.Random(seed);
        for (int i = 0; i < DIMENSION; i++) {
            vector[i] = (float) (rand.nextDouble() * 2 - 1);
        }
        // L2 нормализация
        float norm = 0f;
        for (float v : vector) norm += v * v;
        norm = (float) Math.sqrt(norm);
        for (int i = 0; i < DIMENSION; i++) vector[i] /= norm;
        return vector;
    }
}

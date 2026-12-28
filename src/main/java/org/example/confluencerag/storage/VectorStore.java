package org.example.confluencerag.storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Векторное хранилище на базе sqlite-vec.
 *
 * <p>Хранит embeddings для chunks в виртуальной таблице {@code vec_chunks}.
 * Каждый вектор связан с {@code chunk_id} из таблицы {@code chunks}.
 *
 * <p>Работает с переданным {@link Connection} — не создаёт собственное соединение.
 * Транзакции управляются вызывающим кодом (обычно {@link SqliteStore}).
 */
public final class VectorStore {

    private final Connection conn;
    private final int dimension;

    /**
     * Создаёт векторное хранилище на основе переданного соединения.
     *
     * @param conn существующее JDBC-соединение (должно быть открыто)
     * @param dimension размерность векторов (384 для multilingual-e5-small)
     */
    public VectorStore(Connection conn, int dimension) {
        Objects.requireNonNull(conn, "conn");
        this.conn = conn;
        this.dimension = dimension;
    }

    /**
     * Создаёт виртуальную таблицу vec_chunks (если не существует).
     */
    public void createSchema() {
        String sql = String.format("""
                CREATE VIRTUAL TABLE IF NOT EXISTS vec_chunks USING vec0(
                    chunk_id INTEGER PRIMARY KEY,
                    embedding float[%d]
                );
                """, dimension);
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            throw new StorageException("Не удалось создать таблицу vec_chunks", e);
        }
    }

    /**
     * Добавляет или обновляет вектор для chunk.
     *
     * @param chunkId идентификатор chunk
     * @param embedding float32-вектор
     */
    public void upsertVector(long chunkId, float[] embedding) {
        Objects.requireNonNull(embedding, "embedding");
        if (embedding.length != dimension) {
            throw new IllegalArgumentException("Expected dimension " + dimension + ", got " + embedding.length);
        }
        try {
            // Сначала удаляем старый (если есть)
            try (PreparedStatement del = conn.prepareStatement("DELETE FROM vec_chunks WHERE chunk_id = ?")) {
                del.setLong(1, chunkId);
                del.executeUpdate();
            }
            // Вставляем новый
            String json = toJsonArray(embedding);
            try (PreparedStatement ins = conn.prepareStatement(
                    "INSERT INTO vec_chunks(chunk_id, embedding) VALUES (?, ?)")) {
                ins.setLong(1, chunkId);
                ins.setString(2, json);
                ins.executeUpdate();
            }
        } catch (SQLException e) {
            throw new StorageException("Не удалось сохранить вектор для chunk " + chunkId, e);
        }
    }

    /**
     * Удаляет вектор для chunk.
     */
    public void deleteVector(long chunkId) {
        try (PreparedStatement del = conn.prepareStatement("DELETE FROM vec_chunks WHERE chunk_id = ?")) {
            del.setLong(1, chunkId);
            del.executeUpdate();
        } catch (SQLException e) {
            throw new StorageException("Не удалось удалить вектор для chunk " + chunkId, e);
        }
    }

    /**
     * Удаляет все векторы для набора chunks.
     */
    public void deleteVectors(List<Long> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return;
        }
        try (PreparedStatement del = conn.prepareStatement("DELETE FROM vec_chunks WHERE chunk_id = ?")) {
            for (long id : chunkIds) {
                del.setLong(1, id);
                del.executeUpdate();
            }
        } catch (SQLException e) {
            throw new StorageException("Не удалось удалить векторы", e);
        }
    }

    /**
     * Удаляет все векторы для страницы.
     *
     * <p>Важно: метод ищет {@code chunk_id} через таблицу {@code chunks}, поэтому
     * его нужно вызывать <b>до</b> удаления chunks страницы — иначе старые векторы
     * останутся «бесхозными».
     */
    public void deleteVectorsForPage(long pageId) {
        try (PreparedStatement del = conn.prepareStatement(
                "DELETE FROM vec_chunks WHERE chunk_id IN (SELECT chunk_id FROM chunks WHERE page_id = ?)")) {
            del.setLong(1, pageId);
            del.executeUpdate();
        } catch (SQLException e) {
            throw new StorageException("Не удалось удалить векторы для страницы " + pageId, e);
        }
    }

    /**
     * Проверяет, существует ли таблица {@code vec_chunks}.
     *
     * <p>В режиме без sqlite-vec (FTS5) таблица может отсутствовать — тогда
     * операции с векторами выполнять не нужно.
     */
    public boolean hasVectorTable() {
        return hasVectorTable(conn);
    }

    static boolean hasVectorTable(Connection conn) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'vec_chunks'")) {
            return rs.next();
        } catch (SQLException e) {
            throw new StorageException("Не удалось проверить наличие vec_chunks", e);
        }
    }

    /**
     * Удаляет все векторы для страницы, если таблица {@code vec_chunks} существует.
     * В режиме без sqlite-vec таблица может отсутствовать — тогда метод ничего не делает.
     *
     * <p>Важно: нужно вызывать <b>до</b> удаления chunks страницы.
     */
    public void deleteVectorsForPageIfPresent(long pageId) {
        if (hasVectorTable()) {
            deleteVectorsForPage(pageId);
        }
    }

    /**
     * KNN-поиск ближайших векторов.
     *
     * @param queryEmbedding embedding запроса
     * @param limit количество результатов
     * @return список результатов поиска
     */
    public List<VectorSearchResult> search(float[] queryEmbedding, int limit) {
        Objects.requireNonNull(queryEmbedding, "queryEmbedding");
        if (queryEmbedding.length != dimension) {
            throw new IllegalArgumentException("Expected dimension " + dimension + ", got " + queryEmbedding.length);
        }
        if (limit <= 0) {
            limit = 10;
        }
        String json = toJsonArray(queryEmbedding);
        String sql = """
                SELECT v.chunk_id, p.page_id, v.distance,
                       c.text, c.heading_path,
                       p.title, p.url, p.version
                FROM vec_chunks v
                JOIN chunks c ON c.chunk_id = v.chunk_id
                JOIN pages p ON p.page_id = c.page_id
                WHERE v.embedding MATCH ? AND v.k = ?
                ORDER BY v.distance
                """;
        List<VectorSearchResult> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, json);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                int pos = 0;
                while (rs.next()) {
                    pos++;
                    out.add(new VectorSearchResult(
                            rs.getLong(1), rs.getLong(2), rs.getDouble(3),
                            rs.getString(4), rs.getString(5),
                            rs.getString(6), rs.getString(7), rs.getInt(8), pos));
                }
            }
        } catch (SQLException e) {
            throw new StorageException("Ошибка векторного поиска", e);
        }
        return out;
    }

    /**
     * Возвращает количество векторов в хранилище.
     */
    public int count() {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM vec_chunks")) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            throw new StorageException("Не удалось получить количество векторов", e);
        }
    }

    /**
     * Результат векторного поиска.
     */
    public record VectorSearchResult(
            long chunkId,
            long pageId,
            double distance,
            String text,
            String headingPath,
            String title,
            String url,
            int version,
            int position
    ) {}

    private String toJsonArray(float[] vector) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(String.format(java.util.Locale.US, "%.6f", vector[i]));
        }
        sb.append("]");
        return sb.toString();
    }
}

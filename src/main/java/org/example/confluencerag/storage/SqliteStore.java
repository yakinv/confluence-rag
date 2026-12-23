package org.example.confluencerag.storage;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.example.confluencerag.chunk.Chunk;
import org.example.confluencerag.confluence.PageContent;

/**
 * Локальное SQLite-хранилище индекса: страницы, фрагменты и FTS5-индекс.
 *
 * <p>Единственный локальный файл данных — сама база. Каждая страница обновляется
 * в собственной транзакции: при ошибке транзакция откатывается и сохраняется
 * прежний индекс страницы.
 */
public final class SqliteStore implements AutoCloseable {

    private final Connection conn;

    public SqliteStore(String dbPath) {
        Objects.requireNonNull(dbPath, "dbPath");
        try {
            this.conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
            createSchema();
        } catch (SQLException e) {
            throw new StorageException("Не удалось открыть/создать SQLite-базу: " + dbPath, e);
        }
    }

    private void createSchema() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = ON;");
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
                      page_id INTEGER NOT NULL REFERENCES pages(page_id) ON DELETE CASCADE,
                      ordinal INTEGER NOT NULL,
                      heading_path TEXT,
                      text TEXT NOT NULL,
                      token_count INTEGER NOT NULL
                    );
                    """);
            st.execute("""
                    CREATE VIRTUAL TABLE IF NOT EXISTS chunks_fts USING fts5(
                      page_title, heading_path, text
                    );
                    """);
        }
    }

    /**
     * Сохраняет страницу и заменяет её фрагменты новыми в одной транзакции.
     * При ошибке транзакция откатывается — прежний индекс страницы сохраняется.
     */
    public void upsertPage(PageContent page, List<Chunk> chunks) {
        Objects.requireNonNull(page, "page");
        Objects.requireNonNull(chunks, "chunks");
        try {
            conn.setAutoCommit(false);
        } catch (SQLException e) {
            throw new StorageException("Не удалось начать транзакцию", e);
        }
        try {
            deletePageData(page.id());
            upsertPageRow(page);
            insertChunks(page, chunks);
            conn.commit();
        } catch (SQLException e) {
            rollbackQuietly();
            throw new StorageException("Не удалось сохранить страницу " + page.id(), e);
        } finally {
            restoreAutoCommit();
        }
    }

    /** Удаляет страницу вместе с её фрагментами и FTS-записями. */
    public void deletePage(long pageId) {
        try {
            conn.setAutoCommit(false);
        } catch (SQLException e) {
            throw new StorageException("Не удалось начать транзакцию", e);
        }
        try {
            deletePageData(pageId);
            try (PreparedStatement delPage = conn.prepareStatement("DELETE FROM pages WHERE page_id = ?")) {
                delPage.setLong(1, pageId);
                delPage.executeUpdate();
            }
            conn.commit();
        } catch (SQLException e) {
            rollbackQuietly();
            throw new StorageException("Не удалось удалить страницу " + pageId, e);
        } finally {
            restoreAutoCommit();
        }
    }

    /** Возвращает страницы, уже сохранённые в индексе (для сравнения с Confluence). */
    public List<PageMeta> existingPages() {
        List<PageMeta> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT page_id, version FROM pages");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new PageMeta(rs.getLong(1), rs.getInt(2)));
            }
        } catch (SQLException e) {
            throw new StorageException("Не удалось прочитать страницы из индекса", e);
        }
        return out;
    }

    /** Полнотекстовый поиск по FTS5; результаты упорядочены по релевантности. */
    public List<SearchResult> search(String query, int limit) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        if (limit <= 0) {
            limit = 10;
        }
        String fts = toFtsQuery(query);
        if (fts.isEmpty()) {
            return List.of();
        }
        String sql = """
                SELECT p.page_id, p.title, p.url, p.version, c.heading_path, c.text,
                       bm25(chunks_fts) AS rank
                FROM chunks_fts f
                JOIN chunks c ON c.chunk_id = f.rowid
                JOIN pages p ON p.page_id = c.page_id
                WHERE chunks_fts MATCH ?
                ORDER BY rank ASC
                LIMIT ?
                """;
        List<SearchResult> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fts);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                int pos = 0;
                while (rs.next()) {
                    pos++;
                    out.add(new SearchResult(
                            rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                            rs.getString(5), rs.getString(6), rs.getDouble(7), pos));
                }
            }
        } catch (SQLException e) {
            throw new StorageException("Ошибка полнотекстового поиска", e);
        }
        return out;
    }

    // --- внутренняя реализация ---

    private void deletePageData(long pageId) throws SQLException {
        try (PreparedStatement delFts = conn.prepareStatement(
                "DELETE FROM chunks_fts WHERE rowid IN (SELECT chunk_id FROM chunks WHERE page_id = ?)")) {
            delFts.setLong(1, pageId);
            delFts.executeUpdate();
        }
        try (PreparedStatement delChunks = conn.prepareStatement("DELETE FROM chunks WHERE page_id = ?")) {
            delChunks.setLong(1, pageId);
            delChunks.executeUpdate();
        }
    }

    private void upsertPageRow(PageContent page) throws SQLException {
        String now = Instant.now().toString();
        try (PreparedStatement up = conn.prepareStatement(
                "INSERT INTO pages(page_id, space_key, title, url, version, indexed_at) VALUES (?,?,?,?,?,?) "
                        + "ON CONFLICT(page_id) DO UPDATE SET space_key=excluded.space_key, "
                        + "title=excluded.title, url=excluded.url, version=excluded.version, "
                        + "indexed_at=excluded.indexed_at")) {
            up.setLong(1, page.id());
            up.setString(2, page.spaceKey());
            up.setString(3, page.title());
            up.setString(4, page.url());
            up.setInt(5, page.version());
            up.setString(6, now);
            up.executeUpdate();
        }
    }

    private void insertChunks(PageContent page, List<Chunk> chunks) throws SQLException {
        try (PreparedStatement insChunk = conn.prepareStatement(
                "INSERT INTO chunks(page_id, ordinal, heading_path, text, token_count) VALUES (?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS);
             PreparedStatement insFts = conn.prepareStatement(
                     "INSERT INTO chunks_fts(rowid, page_title, heading_path, text) VALUES (?,?,?,?)")) {
            int ordinal = 0;
            for (Chunk c : chunks) {
                insChunk.setLong(1, page.id());
                insChunk.setInt(2, ordinal++);
                insChunk.setString(3, c.headingPath());
                insChunk.setString(4, c.text());
                insChunk.setInt(5, c.tokenCount());
                insChunk.executeUpdate();
                try (ResultSet keys = insChunk.getGeneratedKeys()) {
                    long chunkId = keys.next() ? keys.getLong(1) : -1L;
                    insFts.setLong(1, chunkId);
                    insFts.setString(2, page.title());
                    insFts.setString(3, c.headingPath());
                    insFts.setString(4, c.text());
                    insFts.executeUpdate();
                }
            }
        }
    }

    /**
     * Преобразует пользовательский запрос в безопасное FTS5-выражение: каждое слово —
     * префиксная фраза (AND между словами), чтобы «токен» находил «токена».
     */
    private String toFtsQuery(String query) {
        String[] parts = query.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append('"').append(p.replace("\"", "\"\"")).append("\"*");
        }
        return sb.toString();
    }

    private void rollbackQuietly() {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // откат уже не критичен
        }
    }

    private void restoreAutoCommit() {
        try {
            conn.setAutoCommit(true);
        } catch (SQLException ignored) {
            // соединение может быть уже закрыто
        }
    }

    @Override
    public void close() {
        try {
            conn.close();
        } catch (SQLException e) {
            throw new StorageException("Не удалось закрыть SQLite-базу", e);
        }
    }
}

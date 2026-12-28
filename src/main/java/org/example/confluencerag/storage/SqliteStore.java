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

    private static final int CURRENT_SCHEMA_VERSION = 1;

    private final Connection conn;
    private boolean unusable;
    private boolean transactionActive;

    public SqliteStore(String dbPath) {
        this(dbPath, null);
    }

    /**
     * Открывает SQLite-базу с поддержкой sqlite-vec.
     *
     * @param dbPath путь к базе
     * @param sqliteVecDll путь к DLL sqlite-vec (или null, если не нужен)
     */
    public SqliteStore(String dbPath, String sqliteVecDll) {
        this(dbPath, sqliteVecDll, false);
    }

    /** Без модели расширение требуется только для очистки уже существующих векторов. */
    public static SqliteStore openForSync(String dbPath, String sqliteVecDll, boolean generateVectors) {
        return new SqliteStore(dbPath, Objects.requireNonNull(sqliteVecDll), !generateVectors);
    }

    private SqliteStore(String dbPath, String sqliteVecDll, boolean cleanupOnly) {
        Objects.requireNonNull(dbPath, "dbPath");
        String url = "jdbc:sqlite:" + dbPath + (sqliteVecDll == null ? "" : "?enable_load_extension=true");
        try {
            this.conn = DriverManager.getConnection(url);
        } catch (SQLException e) {
            throw new StorageException("Не удалось открыть SQLite-базу: " + dbPath, e);
        }
        try {
            if (sqliteVecDll != null && (!cleanupOnly || VectorStore.hasVectorTable(conn))) {
                loadSqliteVec(sqliteVecDll);
            }
            createSchema();
        } catch (SQLException | RuntimeException e) {
            try {
                conn.close();
            } catch (SQLException closeError) {
                e.addSuppressed(closeError);
            }
            if (e instanceof RuntimeException runtime) throw runtime;
            throw new StorageException("Не удалось создать SQLite-схему: " + dbPath, e);
        }
    }

    /** JDBC injection seam for transaction failure tests. */
    SqliteStore(Connection connection) {
        this.conn = Objects.requireNonNull(connection, "connection");
        try {
            createSchema();
        } catch (SQLException e) {
            throw new StorageException("Не удалось создать SQLite-схему", e);
        }
    }

    private void loadSqliteVec(String dllPath) throws SQLException {
        try (Statement st = conn.createStatement()) {
            String safePath = dllPath.replace("\\", "/").replace("'", "''");
            st.execute("SELECT load_extension('" + safePath + "')");
        } catch (SQLException e) {
            throw new StorageException("Не удалось загрузить sqlite-vec: " + dllPath, e);
        }
        // Проверяем версию
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT vec_version()")) {
            if (rs.next()) {
                String version = rs.getString(1);
                if (!version.startsWith("v0.1.9")) {
                    throw new StorageException("Неожиданная версия sqlite-vec: " + version);
                }
            }
        }
    }

    private void createSchema() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = ON;");
            st.execute("PRAGMA busy_timeout = 5000;");
            st.execute("PRAGMA journal_mode = WAL;");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS schema_version (
                      version INTEGER NOT NULL
                    );
                    """);
            try (ResultSet rs = st.executeQuery("SELECT version FROM schema_version LIMIT 1")) {
                if (!rs.next()) {
                    st.executeUpdate("INSERT INTO schema_version(version) VALUES (" + CURRENT_SCHEMA_VERSION + ")");
                } else if (rs.getInt(1) > CURRENT_SCHEMA_VERSION) {
                    throw new SQLException("Неподдерживаемая версия схемы SQLite: " + rs.getInt(1));
                }
            }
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
     * Возвращает JDBC-соединение (для VectorStore).
     */
    public Connection getConnection() {
        ensureUsable();
        return conn;
    }

    /** Returns whether this store can still safely serve operations. */
    public boolean isUsable() {
        return !unusable;
    }

    /**
     * Создаёт таблицу vec_chunks (если не существует).
     *
     * @param dimension размерность векторов
     */
    public void createVectorSchema(int dimension) {
        ensureUsable();
        VectorStore vectorStore = new VectorStore(conn, dimension);
        vectorStore.createSchema();
    }

    /**
     * Начинает транзакцию (для внешнего управления).
     */
    public void beginTransaction() {
        ensureUsable();
        try {
            conn.setAutoCommit(false);
            transactionActive = true;
        } catch (SQLException e) {
            poisonConnection(e);
            throw new StorageException("Не удалось начать транзакцию", e);
        }
    }

    /**
     * Коммитит текущую транзакцию.
     */
    public void commitTransaction() {
        ensureUsable();
        try {
            conn.commit();
        } catch (SQLException e) {
            finishFailedTransaction(e);
            throw new StorageException("Не удалось завершить транзакцию", e);
        }
        transactionActive = false;
        restoreAutoCommitOrThrow("Не удалось восстановить режим соединения после commit");
    }

    /**
     * Откатывает текущую транзакцию.
     */
    public void rollbackTransaction() {
        if (!transactionActive) return;
        ensureUsable();
        SQLException failure = null;
        try {
            conn.rollback();
        } catch (SQLException e) {
            failure = e;
        }
        if (failure != null) {
            poisonConnection(failure);
            throw new StorageException("Не удалось безопасно завершить rollback", failure);
        }
        transactionActive = false;
        try {
            conn.setAutoCommit(true);
        } catch (SQLException e) {
            poisonConnection(e);
            throw new StorageException("Не удалось безопасно завершить rollback", e);
        }
    }

    /**
     * Удаляет данные страницы (chunks и FTS), но не саму страницу.
     */
    public void deletePageData(long pageId) {
        ensureUsable();
        try {
            deletePageDataInternal(pageId);
        } catch (SQLException e) {
            throw new StorageException("Не удалось удалить данные страницы " + pageId, e);
        }
    }

    /**
     * Сохраняет строку страницы.
     */
    public void upsertPageRow(PageContent page) {
        ensureUsable();
        try {
            upsertPageRowInternal(page);
        } catch (SQLException e) {
            throw new StorageException("Не удалось сохранить страницу " + page.id(), e);
        }
    }

    /**
     * Вставляет chunks и возвращает их ID.
     */
    public List<Long> insertChunksAndGetIds(PageContent page, List<Chunk> chunks) {
        ensureUsable();
        try {
            return insertChunksInternal(page, chunks);
        } catch (SQLException e) {
            throw new StorageException("Не удалось вставить chunks для страницы " + page.id(), e);
        }
    }

    /**
     * Возвращает ID chunks для страницы.
     */
    public List<Long> getChunkIdsForPage(long pageId) {
        ensureUsable();
        List<Long> ids = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT chunk_id FROM chunks WHERE page_id = ? ORDER BY ordinal")) {
            ps.setLong(1, pageId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
            }
        } catch (SQLException e) {
            throw new StorageException("Не удалось получить chunk IDs для страницы " + pageId, e);
        }
        return ids;
    }

    /**
     * Удаляет строку страницы.
     */
    public void deletePageRow(long pageId) {
        ensureUsable();
        try (PreparedStatement delPage = conn.prepareStatement("DELETE FROM pages WHERE page_id = ?")) {
            delPage.setLong(1, pageId);
            delPage.executeUpdate();
        } catch (SQLException e) {
            throw new StorageException("Не удалось удалить страницу " + pageId, e);
        }
    }

    /**
     * Сохраняет страницу и заменяет её фрагменты новыми в одной транзакции.
     * При ошибке транзакция откатывается — прежний индекс страницы сохраняется.
     */
    public void upsertPage(PageContent page, List<Chunk> chunks) {
        Objects.requireNonNull(page, "page");
        Objects.requireNonNull(chunks, "chunks");
        ensureUsable();
        try {
            conn.setAutoCommit(false);
            transactionActive = true;
        } catch (SQLException e) {
            poisonConnection(e);
            throw new StorageException("Не удалось начать транзакцию", e);
        }
        try {
            deletePageDataInternal(page.id());
            upsertPageRowInternal(page);
            insertChunksInternal(page, chunks);
            conn.commit();
            transactionActive = false;
        } catch (SQLException e) {
            finishFailedTransaction(e);
            throw new StorageException("Не удалось сохранить страницу " + page.id(), e);
        }
        restoreAutoCommitOrThrow("Страница сохранена, но не удалось восстановить режим соединения");
    }

    /** Удаляет страницу вместе с её фрагментами и FTS-записями. */
    public void deletePage(long pageId) {
        ensureUsable();
        try {
            conn.setAutoCommit(false);
            transactionActive = true;
        } catch (SQLException e) {
            poisonConnection(e);
            throw new StorageException("Не удалось начать транзакцию", e);
        }
        try {
            deletePageDataInternal(pageId);
            try (PreparedStatement delPage = conn.prepareStatement("DELETE FROM pages WHERE page_id = ?")) {
                delPage.setLong(1, pageId);
                delPage.executeUpdate();
            }
            conn.commit();
            transactionActive = false;
        } catch (SQLException e) {
            finishFailedTransaction(e);
            throw new StorageException("Не удалось удалить страницу " + pageId, e);
        }
        restoreAutoCommitOrThrow("Страница удалена, но не удалось восстановить режим соединения");
    }

    /** Возвращает страницы, уже сохранённые в индексе (для сравнения с Confluence). */
    public List<PageMeta> existingPages() {
        ensureUsable();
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
        ensureUsable();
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
                SELECT c.chunk_id, p.page_id, p.title, p.url, p.version, c.heading_path, c.text,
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
                            rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getInt(5),
                            rs.getString(6), rs.getString(7), rs.getDouble(8), pos));
                }
            }
        } catch (SQLException e) {
            throw new StorageException("Ошибка полнотекстового поиска", e);
        }
        return out;
    }

    // --- внутренняя реализация ---

    private void deletePageDataInternal(long pageId) throws SQLException {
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

    private void upsertPageRowInternal(PageContent page) throws SQLException {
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

    private List<Long> insertChunksInternal(PageContent page, List<Chunk> chunks) throws SQLException {
        List<Long> chunkIds = new ArrayList<>();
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
                    chunkIds.add(chunkId);
                    insFts.setLong(1, chunkId);
                    insFts.setString(2, page.title());
                    insFts.setString(3, c.headingPath());
                    insFts.setString(4, c.text());
                    insFts.executeUpdate();
                }
            }
        }
        return chunkIds;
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

    private void finishFailedTransaction(SQLException original) {
        boolean rollbackSucceeded = true;
        try {
            conn.rollback();
        } catch (SQLException rollbackFailure) {
            original.addSuppressed(rollbackFailure);
            poisonConnection(original);
            rollbackSucceeded = false;
        }
        // setAutoCommit(true) may commit an active transaction. Never call it
        // after a failed rollback; the connection has already been retired.
        if (!rollbackSucceeded) return;
        transactionActive = false;
        try {
            conn.setAutoCommit(true);
        } catch (SQLException restoreFailure) {
            original.addSuppressed(restoreFailure);
            poisonConnection(original);
        }
    }

    private void restoreAutoCommitOrThrow(String message) {
        try {
            conn.setAutoCommit(true);
        } catch (SQLException e) {
            poisonConnection(e);
            throw new StorageException(message, e);
        }
    }

    private void ensureUsable() {
        if (unusable) {
            throw new StorageException("SQLite-соединение непригодно после ошибки транзакции");
        }
    }

    private void poisonConnection(Throwable original) {
        unusable = true;
        transactionActive = false;
        try {
            conn.close();
        } catch (SQLException closeFailure) {
            original.addSuppressed(closeFailure);
        }
    }

    @Override
    public void close() {
        if (unusable) return;
        unusable = true;
        transactionActive = false;
        try {
            conn.close();
        } catch (SQLException e) {
            throw new StorageException("Не удалось закрыть SQLite-базу", e);
        }
    }
}

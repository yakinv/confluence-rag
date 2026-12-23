package org.example.confluencerag.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.example.confluencerag.chunk.Chunk;
import org.example.confluencerag.confluence.PageContent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqliteStoreTest {

    @TempDir
    Path tempDir;

    private SqliteStore store;

    @BeforeEach
    void setUp() {
        store = new SqliteStore(tempDir.resolve("index.db").toString());
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private PageContent page(long id, String title, String body) {
        return new PageContent(id, title, "SPC", "http://c/pages/" + id, 1, body);
    }

    @Test
    void createsExpectedSchema() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("index.db"));
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type IN ('table','view') ORDER BY name")) {
            StringBuilder names = new StringBuilder();
            while (rs.next()) {
                names.append(rs.getString(1)).append(' ');
            }
            String all = names.toString();
            assertTrue(all.contains("pages"), "таблица pages");
            assertTrue(all.contains("chunks"), "таблица chunks");
            assertTrue(all.contains("chunks_fts"), "таблица chunks_fts");
        }
    }

    @Test
    void fts5IsAvailable() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("index.db"));
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT sql FROM sqlite_master WHERE name='chunks_fts'")) {
            assertTrue(rs.next(), "chunks_fts существует");
            assertTrue(rs.getString(1).toLowerCase().contains("fts5"), "chunks_fts — FTS5-таблица");
        }
    }

    @Test
    void savesPageAndChunks() {
        store.upsertPage(page(1, "Страница", ""), List.of(
                new Chunk("Раздел", "уникальный текст альфа", 3),
                new Chunk("Раздел", "второй фрагмент бета", 3)));

        List<PageMeta> pages = store.existingPages();
        assertEquals(1, pages.size());
        assertEquals(1L, pages.get(0).pageId());
        assertEquals(1, pages.get(0).version());
    }

    @Test
    void searchesViaFts5() {
        store.upsertPage(page(1, "Настройка Confluence", ""), List.of(
                new Chunk("Раздел", "настройка токена доступа", 4)));

        List<SearchResult> results = store.search("токен", 10);
        assertEquals(1, results.size());
        assertEquals(1L, results.get(0).pageId());
        assertEquals("Настройка Confluence", results.get(0).title());
        assertEquals(1, results.get(0).position());
    }

    @Test
    void searchMatchesPageTitleToo() {
        store.upsertPage(page(7, "УникальныйЗаголовок", ""), List.of(
                new Chunk("", "обычный текст без совпадений", 4)));

        List<SearchResult> results = store.search("УникальныйЗаголовок", 10);
        assertEquals(1, results.size());
        assertEquals(7L, results.get(0).pageId());
    }

    @Test
    void replacesPageChunksOnUpsert() {
        store.upsertPage(page(1, "Страница", ""), List.of(
                new Chunk("Раздел", "старый текст гамма", 3)));
        store.upsertPage(page(1, "Страница v2", ""), List.of(
                new Chunk("Раздел", "новый текст дельта", 3)));

        assertEquals(0, store.search("старый текст гамма", 10).size());
        assertEquals(1, store.search("новый текст дельта", 10).size());
        assertEquals(1, store.existingPages().size());
    }

    @Test
    void deletesPageWithItsChunks() {
        store.upsertPage(page(1, "Страница", ""), List.of(
                new Chunk("Раздел", "текст для удаления", 3)));

        store.deletePage(1L);

        assertTrue(store.existingPages().isEmpty());
        assertEquals(0, store.search("текст для удаления", 10).size());
    }

    @Test
    void rollsBackAndKeepsOldIndexOnFailure() {
        store.upsertPage(page(1, "Страница", ""), List.of(
                new Chunk("Раздел", "сохранённый текст зета", 3)));

        // null в NOT NULL-колонке text → ошибка в транзакции → откат.
        assertThrows(StorageException.class, () -> store.upsertPage(
                page(1, "Страница", ""), List.of(new Chunk("Раздел", null, 1))));

        // Прежний индекс сохранён.
        assertEquals(1, store.search("сохранённый текст зета", 10).size());
        assertEquals(1, store.existingPages().size());
    }

    @Test
    void emptyQueryReturnsNoResults() {
        store.upsertPage(page(1, "Страница", ""), List.of(
                new Chunk("Раздел", "любой текст", 2)));
        assertTrue(store.search("   ", 10).isEmpty());
        assertTrue(store.search(null, 10).isEmpty());
    }

    @Test
    void specialCharactersInQueryDoNotCrash() {
        store.upsertPage(page(1, "Страница", ""), List.of(
                new Chunk("Раздел", "текст с AND и NEAR и кавычки", 6)));

        // Специальные символы не должны приводить к падению.
        List<SearchResult> r1 = store.search("AND", 10);
        List<SearchResult> r2 = store.search("NEAR", 10);
        List<SearchResult> r3 = store.search("\"кавычки\"", 10);
        List<SearchResult> r4 = store.search("AND NEAR", 10);
        // Все запросы выполняются без ошибок.
        assertTrue(r1 != null, "AND не падает");
        assertTrue(r2 != null, "NEAR не падает");
        assertTrue(r3 != null, "кавычки не падают");
        assertTrue(r4 != null, "AND NEAR не падают");
    }

    @Test
    void deletionAndUpdateDoNotLeaveOrphanedFtsRecords() {
        // Добавляем страницу с чанками.
        store.upsertPage(page(1, "Страница", ""), List.of(
                new Chunk("Раздел", "текст альфа", 3),
                new Chunk("Раздел", "текст бета", 3)));

        // Обновляем страницу — старые FTS-записи должны быть удалены.
        store.upsertPage(page(1, "Страница v2", ""), List.of(
                new Chunk("Раздел", "новый текст гамма", 3)));

        // Проверяем, что старые FTS-записи удалены.
        assertEquals(0, store.search("текст альфа", 10).size(), "старые FTS-записи удалены");
        assertEquals(0, store.search("текст бета", 10).size(), "старые FTS-записи удалены");
        assertEquals(1, store.search("новый текст гамма", 10).size(), "новые FTS-записи сохранены");

        // Удаляем страницу — все FTS-записи должны быть удалены.
        store.deletePage(1L);
        assertEquals(0, store.search("новый текст гамма", 10).size(), "FTS-записи удалены вместе со страницей");
    }
}

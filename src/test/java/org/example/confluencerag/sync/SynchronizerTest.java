package org.example.confluencerag.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.example.confluencerag.chunk.ApproximateTokenCounter;
import org.example.confluencerag.chunk.Chunker;
import org.example.confluencerag.confluence.ConfluenceClient;
import org.example.confluencerag.confluence.FakeConfluence;
import org.example.confluencerag.parse.Parser;
import org.example.confluencerag.storage.SqliteStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SynchronizerTest {

    @TempDir
    Path tempDir;

    private FakeConfluence fake;
    private ConfluenceClient client;
    private SqliteStore store;
    private Synchronizer synchronizer;

    @BeforeEach
    void setUp() throws Exception {
        fake = new FakeConfluence();
        client = new ConfluenceClient(fake.baseUrl(), "token");
        store = new SqliteStore(tempDir.resolve("index.db").toString());
        synchronizer = new Synchronizer(client, store, new Parser(), new Chunker(new ApproximateTokenCounter()));
    }

    @AfterEach
    void tearDown() {
        client.close();
        store.close();
        fake.close();
    }

    private static String listJson(String... pages) {
        StringBuilder sb = new StringBuilder("{\"results\":[");
        for (int i = 0; i < pages.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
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

    private void seedExistingPage() {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>сохранённый текст</p>"));
        assertTrue(synchronizer.sync("SPC").listComplete());
    }

    private void assertFailedListPreservesExistingPage(SyncReport report) {
        assertFalse(report.listComplete());
        assertNotNull(report.error());
        assertFalse(report.error().isBlank());
        assertEquals(1, store.existingPages().size());
        assertEquals(1, store.search("сохранённый текст", 10).size());
    }

    @Test
    void initialIndexingAddsAllPages() {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1), pageJson(2, "Вторая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>содержимое первой</p>"));
        fake.setContent("2", contentJson(2, "Вторая", 1, "<p>содержимое второй</p>"));

        SyncReport report = synchronizer.sync("SPC");

        assertTrue(report.listComplete());
        assertEquals(2, report.added());
        assertEquals(0, report.updated());
        assertEquals(2, store.existingPages().size());
        assertEquals(1, store.search("содержимое первой", 10).size());
    }

    @Test
    void reRunWithoutChangesDoesNotReload() {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>текст</p>"));
        synchronizer.sync("SPC");
        int contentAfterFirst = fake.contentRequests();

        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        SyncReport report = synchronizer.sync("SPC");

        assertEquals(1, report.unchanged());
        assertEquals(0, report.added());
        assertEquals(0, report.updated());
        assertEquals(contentAfterFirst, fake.contentRequests(), "неизменённая страница не должна перезагружаться");
    }

    @Test
    void updatesChangedPage() {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>старая версия</p>"));
        synchronizer.sync("SPC");

        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>новая версия</p>"));
        SyncReport report = synchronizer.sync("SPC");

        assertEquals(1, report.updated());
        assertEquals(0, store.search("старая версия", 10).size());
        assertEquals(1, store.search("новая версия", 10).size());
        assertEquals(2, store.existingPages().get(0).version());
    }

    @Test
    void excludesPageThatReturns404() {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>текст</p>"));
        synchronizer.sync("SPC");

        // Страница в списке, но содержимое уже недоступно (404).
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setStatus("1", 404);
        SyncReport report = synchronizer.sync("SPC");

        assertEquals(1, report.removed());
        assertTrue(store.existingPages().isEmpty());
    }

    @Test
    void deletesPageMissingFromFullList() {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1), pageJson(2, "Вторая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>первая</p>"));
        fake.setContent("2", contentJson(2, "Вторая", 1, "<p>вторая</p>"));
        synchronizer.sync("SPC");
        assertEquals(2, store.existingPages().size());

        // Теперь в списке только первая — вторая удалена.
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        SyncReport report = synchronizer.sync("SPC");

        assertEquals(1, report.removed());
        assertEquals(1, store.existingPages().size());
        assertEquals(0, store.search("вторая", 10).size());
    }

    @Test
    void refusesDeletionWhenListNotObtained() {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>текст</p>"));
        synchronizer.sync("SPC");
        assertEquals(1, store.existingPages().size());

        // Список не получен (ошибка HTTP) — ничего не удаляем.
        fake.setListError(500);
        SyncReport report = synchronizer.sync("SPC");

        assertFalse(report.listComplete());
        assertEquals(1, store.existingPages().size(), "при неполученном списке индекс не должен меняться");
        assertEquals(1, store.search("текст", 10).size());
    }

    @Test
    void malformedResponseWithoutResultsDoesNotDeleteExistingPages() {
        seedExistingPage();
        fake.enqueueList("{\"_links\":{}}");

        assertFailedListPreservesExistingPage(synchronizer.sync("SPC"));
    }

    @Test
    void nonArrayResultsDoesNotDeleteExistingPages() {
        seedExistingPage();
        fake.enqueueList("{\"results\":{\"id\":\"1\"}}");

        assertFailedListPreservesExistingPage(synchronizer.sync("SPC"));
    }

    @Test
    void malformedPageInResultsDoesNotDeleteExistingPages() {
        seedExistingPage();
        fake.enqueueList("{\"results\":[{\"id\":\"1\",\"title\":\"Первая\",\"version\":{\"number\":1}}]}");

        assertFailedListPreservesExistingPage(synchronizer.sync("SPC"));
    }

    @Test
    void malformedNextLinkDoesNotDeleteExistingPages() {
        seedExistingPage();
        fake.enqueueList("{\"results\":[],\"_links\":{\"next\":17}}");

        assertFailedListPreservesExistingPage(synchronizer.sync("SPC"));
    }

    @Test
    void failureOnLaterPaginationPageDoesNotDeleteExistingPages() {
        seedExistingPage();
        int requestsBeforeFailure = fake.listRequests();
        fake.enqueueListStatus(200);
        fake.enqueueList("{\"results\":[],\"_links\":{\"next\":\"/rest/api/content?start=200\"}}");
        fake.enqueueListStatus(500);

        assertFailedListPreservesExistingPage(synchronizer.sync("SPC"));
        assertEquals(requestsBeforeFailure + 2, fake.listRequests());
    }

    @Test
    void validEmptyListStillDeletesPagesThatAreActuallyAbsent() {
        seedExistingPage();
        fake.enqueueList("{\"results\":[]}");

        SyncReport report = synchronizer.sync("SPC");

        assertTrue(report.listComplete());
        assertEquals(1, report.removed());
        assertTrue(store.existingPages().isEmpty());
    }

    @Test
    void keepsOldIndexOnLoadError() {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>рабочий текст</p>"));
        synchronizer.sync("SPC");

        // Изменилась версия, но загрузка завершилась ошибкой.
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setStatus("1", 500);
        SyncReport report = synchronizer.sync("SPC");

        assertEquals(1, report.failed());
        assertEquals(1, store.existingPages().size(), "страница должна остаться в индексе");
        assertEquals(1, store.search("рабочий текст", 10).size(), "прежний индекс сохранён");
    }

    @Test
    void keepsOldIndexOnParseError() {
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>рабочий текст</p>"));
        synchronizer.sync("SPC");

        // Изменилась версия, но содержимое — некорректный XML.
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "<p>незакрытый абзац"));
        SyncReport report = synchronizer.sync("SPC");

        assertEquals(1, report.failed());
        assertEquals(1, store.existingPages().size());
        assertEquals(1, store.search("рабочий текст", 10).size(), "прежний индекс сохранён при ошибке разбора");
    }

    @Test
    void duplicateIdInListIsProcessedOnce() {
        // Один и тот же ID дважды в списке — обрабатывается один раз.
        fake.enqueueList(listJson(pageJson(1, "Первая", 1), pageJson(1, "Первая", 1)));
        fake.setContent("1", contentJson(1, "Первая", 1, "<p>текст</p>"));

        SyncReport report = synchronizer.sync("SPC");

        assertTrue(report.listComplete());
        assertEquals(1, report.added(), "страница добавлена один раз");
        assertEquals(1, store.existingPages().size(), "одна страница в индексе");
        assertEquals(1, fake.contentRequests(), "содержимое загружено один раз");
    }

    @Test
    void indexesOnlyRootAndDescendants() {
        fake.setContent("1", contentJson(1, "Корень", 1, "<p>корень</p>"));
        fake.enqueueChildren("1", listJson(pageJson(2, "Дочка", 1), pageJson(3, "Дочка 2", 1)));
        fake.setContent("2", contentJson(2, "Дочка", 1, "<p>первая дочка</p>"));
        fake.setContent("3", contentJson(3, "Дочка 2", 1, "<p>вторая дочка</p>"));

        SyncReport report = synchronizer.sync("SPC", List.of(1L));

        assertTrue(report.listComplete());
        assertEquals(3, report.added());
        assertEquals(3, store.existingPages().size());
        assertEquals(0, fake.listRequests(), "список всего пространства запрашиваться не должен");
    }

    @Test
    void deletesPagesOutsideRootsOnNextSync() {
        fake.setContent("1", contentJson(1, "Корень", 1, "<p>корень</p>"));
        fake.enqueueChildren("1", listJson(pageJson(2, "Дочка", 1), pageJson(3, "Дочка 2", 1)));
        fake.setContent("2", contentJson(2, "Дочка", 1, "<p>первая дочка</p>"));
        fake.setContent("3", contentJson(3, "Дочка 2", 1, "<p>вторая дочка</p>"));
        synchronizer.sync("SPC", List.of(1L));
        assertEquals(3, store.existingPages().size());

        // Теперь у корня только одна дочка — вторая удалена из индекса.
        fake.enqueueChildren("1", listJson(pageJson(2, "Дочка", 1)));
        SyncReport report = synchronizer.sync("SPC", List.of(1L));

        assertEquals(1, report.removed());
        assertEquals(2, store.existingPages().size());
        assertEquals(0, store.search("вторая дочка", 10).size());
    }

    @Test
    void rejectsRootFromOtherSpace() {
        fake.setContent("1", """
                {"id":"1","title":"Корень","space":{"key":"OTHER"},
                 "version":{"number":1},"body":{"storage":{"value":"<p>текст</p>"}}}
                """);

        SyncReport report = synchronizer.sync("SPC", List.of(1L));

        assertFalse(report.listComplete());
        assertTrue(report.error().contains("пространства"));
        assertFalse(report.error().contains("Корень"));
        assertTrue(store.existingPages().isEmpty(), "индекс не должен меняться");
    }

    @Test
    void rejectsMissingRoot() {
        fake.setStatus("42", 404);

        SyncReport report = synchronizer.sync("SPC", List.of(42L));

        assertFalse(report.listComplete());
        assertTrue(report.error().contains("404"));
        assertTrue(store.existingPages().isEmpty(), "индекс не должен меняться");
    }

    @Test
    void invalidContentPreservesIndexedVersionAndText() {
        seedExistingPage();
        String valid = contentJson(1, "Первая", 2, "new");
        for (String invalid : List.of(pageJson(1, "Первая", 2),
                valid.replace("\"new\"", "null"), valid.replace("\"new\"", "42"),
                contentJson(2, "Другая", 2, "new"), contentJson(1, "", 2, "new"),
                contentJson(1, "Первая", 0, "new"), valid.replace("SPC", ""))) {
            fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
            fake.setContent("1", invalid);
            assertEquals(1, synchronizer.sync("SPC").failed(), invalid);
            assertEquals(1, store.existingPages().getFirst().version());
            assertEquals(1, store.search("сохранённый текст", 10).size());
        }
    }

    @Test
    void explicitEmptyContentClearsOldText() {
        seedExistingPage();
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, ""));
        assertEquals(1, synchronizer.sync("SPC").updated());
        assertEquals(2, store.existingPages().getFirst().version());
        assertTrue(store.search("сохранённый текст", 10).isEmpty());
    }

    @Test
    void rejectsForeignPageBeforeAnyChangeOrVersionComparison() {
        seedExistingPage();
        fake.enqueueList(listJson(pageJson(2, "Вторая", 1), pageJson(1, "Первая", 1).replace("SPC", "OTHER")));
        SyncReport report = synchronizer.sync("SPC");
        assertFailedListPreservesExistingPage(report);
        assertEquals(0, report.unchanged());
        assertEquals(0, report.removed());
        assertEquals(1, fake.contentRequests());
    }

    @Test
    void rejectsInvalidRootAndForeignChildBeforeTraversingItsSubtree() {
        seedExistingPage();
        fake.setContent("2", pageJson(2, "Root", 1));
        assertFailedListPreservesExistingPage(synchronizer.sync("SPC", List.of(2L)));
        assertTrue(fake.childQueries().isEmpty());
        fake.setContent("2", contentJson(2, "Root", 1, ""));
        fake.enqueueChildren("2", listJson(pageJson(3, "Child", 1).replace("SPC", "OTHER")));
        assertFailedListPreservesExistingPage(synchronizer.sync("SPC", List.of(2L)));
        assertEquals(1, fake.childQueries().size());
    }

    @Test
    void reportOmitsSensitivePaginationDetails() {
        fake.enqueueList("""
                {"results":[],"_links":{"next":"/rest/api/content?key=QUERY_MARK"}}
                """);
        fake.enqueueListStatus(200);
        fake.enqueueListStatus(500);
        SyncReport report = synchronizer.sync("SPC");
        assertFalse(report.listComplete());
        assertTrue(report.error().contains("GET /rest/api/content HTTP 500"));
        assertFalse(report.error().contains("QUERY_MARK"));
        assertFalse(report.error().contains(fake.baseUrl()));
    }

    @Test
    void removesPageMovedBetweenListingAndDownload() {
        seedExistingPage();
        fake.enqueueList(listJson(pageJson(1, "Первая", 2)));
        fake.setContent("1", contentJson(1, "Первая", 2, "new").replace("SPC", "OTHER"));
        assertEquals(1, synchronizer.sync("SPC").removed());
        assertTrue(store.search("сохранённый текст", 10).isEmpty());
        assertTrue(store.existingPages().isEmpty());
    }

    @Test
    void pageFromOtherSpaceIsNotIndexed() {
        // Страница из другого пространства — не индексируется.
        fake.enqueueList(listJson(pageJson(1, "Первая", 1)));
        fake.setContent("1", """
                {"id":"1","title":"Первая","space":{"key":"OTHER"},
                 "version":{"number":1},"body":{"storage":{"value":"<p>текст</p>"}}}
                """);

        SyncReport report = synchronizer.sync("SPC");

        assertTrue(report.listComplete());
        assertEquals(0, report.added(), "страница из другого пространства не добавлена");
        assertTrue(store.existingPages().isEmpty(), "индекс пуст");
    }
}

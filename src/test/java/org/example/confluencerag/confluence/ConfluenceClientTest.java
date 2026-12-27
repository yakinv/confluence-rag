package org.example.confluencerag.confluence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ConfluenceClientTest {

    private FakeConfluence fake;
    private ConfluenceClient client;

    @BeforeEach
    void setUp() throws Exception {
        fake = new FakeConfluence();
        client = new ConfluenceClient(fake.baseUrl(), "secret-token-123");
    }

    @AfterEach
    void tearDown() {
        client.close();
        fake.close();
    }

    @Test
    void listsSinglePage() {
        fake.enqueueList("""
                {"results":[
                  {"id":"101","title":"Первая","status":"current",
                   "version":{"number":3},
                   "space":{"key":"SPC"},
                   "_links":{"webui":"/pages/viewpage.action?pageId=101"}}
                ]}
                """);

        List<PageRef> pages = client.listPages("SPC");

        assertEquals(1, pages.size());
        PageRef p = pages.get(0);
        assertEquals(101L, p.id());
        assertEquals("Первая", p.title());
        assertEquals("SPC", p.spaceKey());
        assertEquals(3, p.version());
        assertTrue(p.url().endsWith("/pages/viewpage.action?pageId=101"));
    }

    @Test
    void followsPaginationViaNextLink() {
        fake.enqueueList("""
                {"results":[{"id":"1","title":"A","version":{"number":1},"space":{"key":"SPC"}}],
                 "_links":{"next":"/rest/api/content?spaceKey=SPC&start=200"}}
                """);
        fake.enqueueList("""
                {"results":[{"id":"2","title":"B","version":{"number":1},"space":{"key":"SPC"}}]}
                """);

        List<PageRef> pages = client.listPages("SPC");

        assertEquals(2, pages.size());
        assertEquals(1L, pages.get(0).id());
        assertEquals(2L, pages.get(1).id());
    }

    @Test
    void resolvesAbsoluteNextLink() {
        String next = fake.baseUrl() + "/rest/api/content?spaceKey=SPC&start=200";
        fake.enqueueList("""
                {"results":[{"id":"1","title":"A","version":{"number":1},"space":{"key":"SPC"}}],
                 "_links":{"next":"%s"}}
                """.formatted(next));
        fake.enqueueList("""
                {"results":[{"id":"2","title":"B","version":{"number":1},"space":{"key":"SPC"}}]}
                """);

        assertEquals(2, client.listPages("SPC").size());
    }

    @Test
    void fetchesPageContent() {
        fake.setContent("55", """
                {"id":"55","title":"Страница","space":{"key":"SPC"},
                 "version":{"number":7},
                 "body":{"storage":{"value":"<p>Текст</p>"}},
                 "_links":{"webui":"/pages/viewpage.action?pageId=55"}}
                """);

        PageContent c = client.getPageContent(55L);

        assertEquals(55L, c.id());
        assertEquals("Страница", c.title());
        assertEquals("SPC", c.spaceKey());
        assertEquals(7, c.version());
        assertEquals("<p>Текст</p>", c.bodyStorage());
    }

    @Test
    void treats404AsNotFound() {
        fake.setStatus("999", 404);

        ConfluenceException e = assertThrows(ConfluenceException.class, () -> client.getPageContent(999L));

        assertTrue(e.isNotFound());
        assertEquals(404, e.httpStatus());
    }

    @Test
    void surfacesOtherHttpErrors() {
        fake.setStatus("77", 500);

        ConfluenceException e = assertThrows(ConfluenceException.class, () -> client.getPageContent(77L));

        assertFalse(e.isNotFound());
        assertEquals(500, e.httpStatus());
    }

    @Test
    void listFailureIsReportedAsError() {
        fake.setListError(500);

        ConfluenceException e = assertThrows(ConfluenceException.class, () -> client.listPages("SPC"));

        assertEquals(500, e.httpStatus());
    }

    @Test
    void listsDescendantsRecursively() {
        fake.enqueueChildren("1", """
                {"results":[
                  {"id":"2","title":"Дочка 1","version":{"number":1},"space":{"key":"SPC"}},
                  {"id":"3","title":"Дочка 2","version":{"number":1},"space":{"key":"SPC"}}
                ]}
                """);
        fake.enqueueChildren("2", """
                {"results":[{"id":"4","title":"Внучка","version":{"number":1},"space":{"key":"SPC"}}]}
                """);

        List<PageRef> descendants = client.listDescendantPages(1L);

        assertEquals(List.of(2L, 3L, 4L), descendants.stream().map(PageRef::id).toList());
    }

    @Test
    void followsChildPaginationViaNextLink() {
        fake.enqueueChildren("10", """
                {"results":[{"id":"20","title":"A","version":{"number":1},"space":{"key":"SPC"}}],
                 "_links":{"next":"/rest/api/content/10/child/page?limit=200&start=200"}}
                """);
        fake.enqueueChildren("10", """
                {"results":[{"id":"21","title":"B","version":{"number":1},"space":{"key":"SPC"}}]}
                """);

        List<PageRef> descendants = client.listDescendantPages(10L);

        assertEquals(List.of(20L, 21L), descendants.stream().map(PageRef::id).toList());
    }

    @Test
    void sendsTokenInAuthorizationHeaderAndKeepsItOutOfErrors() {
        fake.setContent("1", """
                {"id":"1","title":"t","space":{"key":"SPC"},"version":{"number":1},
                 "body":{"storage":{"value":"<p>x</p>"}}}
                """);
        fake.setStatus("2", 500);

        client.getPageContent(1L);
        assertEquals("Bearer secret-token-123", fake.lastAuth());

        ConfluenceException e = assertThrows(ConfluenceException.class, () -> client.getPageContent(2L));
        assertFalse(e.getMessage().contains("secret-token-123"), "токен не должен попадать в сообщение об ошибке");
    }

    @Test
    void retriesTemporaryServerErrors() {
        fake.enqueueListStatus(503);
        fake.enqueueListStatus(429);
        fake.enqueueListStatus(200);
        fake.enqueueList("{\"results\":[]}");

        assertTrue(client.listPages("SPC").isEmpty());
        assertEquals(3, fake.listRequests());
    }

    @Test
    void rejectsUnsafeBaseUrls() {
        assertThrows(IllegalArgumentException.class,
                () -> new ConfluenceClient("file:///tmp/confluence", "token"));
        assertThrows(IllegalArgumentException.class,
                () -> new ConfluenceClient("https://user:password@example.com", "token"));
        assertThrows(IllegalArgumentException.class,
                () -> new ConfluenceClient("https://example.com?token=secret", "token"));
    }
}

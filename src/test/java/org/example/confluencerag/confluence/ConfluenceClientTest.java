package org.example.confluencerag.confluence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.time.Duration;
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
    void rejectsSuccessfulListResponseWithoutResults() {
        fake.enqueueList("{\"_links\":{}}");

        ConfluenceException error = assertThrows(ConfluenceException.class, () -> client.listPages("SPC"));

        assertTrue(error.getMessage().contains("results"));
    }

    @Test
    void rejectsSuccessfulListResponseWithNonArrayResults() {
        fake.enqueueList("{\"results\":{\"id\":\"1\"}}");

        ConfluenceException error = assertThrows(ConfluenceException.class, () -> client.listPages("SPC"));

        assertTrue(error.getMessage().contains("results"));
    }

    @Test
    void rejectsMalformedPageInsideResults() {
        fake.enqueueList("{\"results\":[{\"id\":\"1\",\"title\":\"A\",\"version\":{\"number\":1}}]}");

        ConfluenceException error = assertThrows(ConfluenceException.class, () -> client.listPages("SPC"));

        assertTrue(error.getMessage().contains("space"));
    }

    @Test
    void rejectsMalformedNextLinkInsteadOfTreatingItAsEndOfPagination() {
        fake.enqueueList("{\"results\":[],\"_links\":{\"next\":17}}");

        ConfluenceException error = assertThrows(ConfluenceException.class, () -> client.listPages("SPC"));

        assertTrue(error.getMessage().contains("_links.next"));
    }

    @Test
    void acceptsEmptyResultsArrayAsCompleteList() {
        fake.enqueueList("{\"results\":[]}");

        assertTrue(client.listPages("SPC").isEmpty());
    }

    @Test
    void failsIfLaterPaginationPageCannotBeFetched() {
        fake.enqueueListStatus(200);
        fake.enqueueList("{\"results\":[],\"_links\":{\"next\":\"/rest/api/content?start=200\"}}");
        fake.enqueueListStatus(500);

        ConfluenceException error = assertThrows(ConfluenceException.class, () -> client.listPages("SPC"));

        assertEquals(500, error.httpStatus());
        assertEquals(2, fake.listRequests());
    }

    @Test
    void allowsRelativePaginationLink() {
        assertEquals(fake.baseUrl() + "/rest/api/content?start=200",
                client.resolveNext("/rest/api/content?start=200"));
    }

    @Test
    void allowsRelativePaginationLinkWithContextPath() {
        String contextBaseUrl = fake.baseUrl() + "/confluence";
        ConfluenceClient contextClient = new ConfluenceClient(contextBaseUrl, "secret-token-123");
        try {
            assertEquals(contextBaseUrl + "/rest/api/content?start=200",
                    contextClient.resolveNext("/rest/api/content?start=200"));
        } finally {
            contextClient.close();
        }
    }

    @Test
    void rejectsPaginationLinkWithDifferentHostname() {
        assertThrows(ConfluenceException.class,
                () -> client.resolveNext("http://evil.example/rest/api/content?start=200"));
    }

    @Test
    void rejectsHostnameWithTrailingDot() {
        int port = java.net.URI.create(fake.baseUrl()).getPort();
        assertThrows(ConfluenceException.class,
                () -> client.resolveNext("http://127.0.0.1.:" + port + "/rest/api/content?start=200"));
    }

    @Test
    void rejectedUntrustedUrlErrorDoesNotContainPat() {
        ConfluenceException error = assertThrows(ConfluenceException.class,
                () -> client.resolveNext("http://secret-token-123@evil.example/rest/api/content"));

        assertFalse(error.getMessage().contains("secret-token-123"));
        assertFalse(error.getMessage().contains("Authorization"));
        assertFalse(error.getMessage().contains("Bearer"));
    }

    @Test
    void productionHttpClientUsesNeverRedirectPolicy() throws ReflectiveOperationException {
        java.lang.reflect.Field httpField = ConfluenceClient.class.getDeclaredField("http");
        httpField.setAccessible(true);
        HttpClient productionClient = (HttpClient) httpField.get(client);

        assertEquals(HttpClient.Redirect.NEVER, productionClient.followRedirects());
    }

    @Test
    void rejectsPaginationLinkWithDifferentPort() {
        int port = java.net.URI.create(fake.baseUrl()).getPort();
        assertThrows(ConfluenceException.class,
                () -> client.resolveNext("http://127.0.0.1:" + (port + 1) + "/rest/api/content?start=200"));
    }

    @Test
    void rejectsPaginationLinkThatChangesHttpsToHttp() {
        ConfluenceClient.Origin httpsOrigin = new ConfluenceClient.Origin("https", "example.com", 443);
        assertThrows(ConfluenceException.class,
                () -> ConfluenceClient.resolveNext("https://example.com", httpsOrigin,
                        "http://example.com/rest/api/content?start=200"));
    }

    @Test
    void hostnameCaseDoesNotChangeOrigin() {
        String baseUrl = fake.baseUrl().replace("127.0.0.1", "LOCALHOST");
        ConfluenceClient localhostClient = new ConfluenceClient(baseUrl, "secret-token-123");
        try {
            assertEquals("http://localhost:" + java.net.URI.create(fake.baseUrl()).getPort()
                            + "/rest/api/content?start=200",
                    localhostClient.resolveNext("http://localhost:"
                            + java.net.URI.create(fake.baseUrl()).getPort()
                            + "/rest/api/content?start=200"));
        } finally {
            localhostClient.close();
        }
    }

    @Test
    void nonStandardHostnameCannotBypassOriginCheck() {
        assertThrows(ConfluenceException.class,
                () -> client.resolveNext("http://127.0.0.1@evil.example/rest/api/content?start=200"));
        assertThrows(ConfluenceException.class,
                () -> client.resolveNext("//evil.example/rest/api/content?start=200"));
    }

    @Test
    void redirectToAnotherOriginDoesNotForwardPat() throws Exception {
        FakeConfluence redirected = new FakeConfluence();
        try {
            fake.setListRedirect(redirected.baseUrl() + "/rest/api/content");
            redirected.enqueueList("{\"results\":[]}");
            client.close();
            client = new ConfluenceClient(fake.baseUrl(), "secret-token-123",
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build(),
                    Duration.ofSeconds(2));

            assertTrue(client.listPages("SPC").isEmpty());
            assertNull(redirected.lastAuth());
        } finally {
            redirected.close();
        }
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
    void requestsRequiredChildMetadata() {
        assertTrue(client.listDescendantPages(10L).isEmpty());
        assertTrue(fake.childQueries().getFirst().contains("expand=version,space"));
    }

    @Test
    void followsChildPaginationViaNextLink() {
        fake.enqueueChildren("10", """
                {"results":[{"id":"20","title":"A","version":{"number":1},"space":{"key":"SPC"}}],
                 "_links":{"next":"/rest/api/content/10/child/page?limit=200&start=200"}}
                """);
        fake.enqueueChildren("10", """
                {"results":[{"id":"21","title":"B","version":{"number":1},"space":{"key":"SPC"}}],
                 "_links":{"next":"/rest/api/content/10/child/page?expand=version&start=400"}}
                """);
        fake.enqueueChildren("10", "{\"results\":[]}");

        List<PageRef> descendants = client.listDescendantPages(10L);

        assertEquals(List.of(20L, 21L), descendants.stream().map(PageRef::id).toList());
        assertTrue(fake.childQueries().get(1).contains("start=200"));
        assertTrue(fake.childQueries().get(2).contains("start=400"));
        assertTrue(fake.childQueries().stream().allMatch(query -> query.contains("expand=version,space")));
    }

    @Test
    void rejectsMalformedContentWithoutExposingResponseOrCause() {
        String valid = """
                {"id":"1","title":"BODY_MARK","space":{"key":"SPC"},"version":{"number":1},
                 "body":{"storage":{"value":""}}}
                """;
        for (String invalid : List.of("null", "[]", "BODY_MARK", valid.replace("\"id\":\"1\",", ""),
                valid.replace("\"1\"", "\"0\""), valid.replace("\"1\"", "\"2\""),
                valid.replace("\"version\":{\"number\":1},", ""),
                valid.replace("\"number\":1", "\"number\":2147483648"),
                valid.replace("\"number\":1", "\"number\":1.5"),
                valid.replace("\"number\":1", "\"number\":\"1\""),
                valid.replace("\"title\":\"BODY_MARK\",", ""),
                valid.replace("\"BODY_MARK\"", "true"), valid.replace("\"BODY_MARK\"", "\"  \""),
                valid.replace("\"space\":{\"key\":\"SPC\"},", ""),
                valid.replace("\"SPC\"", "null"), valid.replace("\"SPC\"", "123"))) {
            fake.setContent("1", invalid);
            ConfluenceException e = assertThrows(ConfluenceException.class, () -> client.getPageContent(1));
            assertEquals(200, e.httpStatus());
            assertTrue(e.getMessage().contains("GET /rest/api/content/{id}"));
            assertFalse(e.getMessage().contains("BODY_MARK"));
            assertNull(e.getCause());
        }
    }

    @Test
    void childPaginationRejectsForeignOriginWithoutLeakingLink() {
        fake.enqueueChildren("1", """
                {"results":[],"_links":{"next":"https://other.invalid/private?key=QUERY_MARK"}}
                """);
        ConfluenceException e = assertThrows(ConfluenceException.class, () -> client.listDescendantPages(1));
        assertTrue(e.getMessage().contains("origin"));
        assertTrue(e.getMessage().contains("GET /rest/api/content/{id}/child/page"));
        assertFalse(e.getMessage().contains("QUERY_MARK"));
        assertNull(e.getCause());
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

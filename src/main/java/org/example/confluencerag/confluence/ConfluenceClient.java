package org.example.confluencerag.confluence;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Клиент Confluence Data Center 8.2.3 на JDK HttpClient.
 *
 * <p>Токен передаётся только в заголовке {@code Authorization: Bearer ...} и
 * никогда не попадает в сообщения об ошибках или логи: в них фигурирует лишь URL
 * запроса (без секретов).
 *
 * <p>Получение списка страниц использует полноценную пагинацию по
 * {@code _links.next}; CQL как источник перечня не применяется.
 */
public final class ConfluenceClient implements AutoCloseable {

    /** Защита от бесконечного цикла пагинации. */
    private static final int MAX_PAGES = 1_000_000;
    private static final int MAX_RETRIES = 3;
    private static final long RETRY_BACKOFF_MILLIS = 250L;

    private final String baseUrl;
    private final String token;
    private final HttpClient http;
    private final Duration timeout;
    private final JsonMapper mapper = JsonMapper.shared();

    /** Создаёт клиент с параметрами по умолчанию. */
    public ConfluenceClient(String baseUrl, String token) {
        this(baseUrl, token, HttpClient.newHttpClient(), Duration.ofSeconds(30));
    }

    /**
     * @param baseUrl базовый URL Confluence (завершающий {@code /} допустим)
     * @param token   Personal Access Token
     * @param http    экземпляр {@link HttpClient} (для тестов — с локальным сервером)
     * @param timeout таймаут одного запроса
     */
    public ConfluenceClient(String baseUrl, String token, HttpClient http, Duration timeout) {
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.token = Objects.requireNonNull(token, "token");
        this.http = Objects.requireNonNull(http, "http");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
    }

    private static String normalizeBaseUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("baseUrl is required");
        }
        String u = url.trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        URI parsed;
        try {
            parsed = URI.create(u);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Некорректный URL Confluence", e);
        }
        if (!("http".equalsIgnoreCase(parsed.getScheme())
                || "https".equalsIgnoreCase(parsed.getScheme()))
                || parsed.getHost() == null
                || parsed.getHost().isBlank()
                || parsed.getUserInfo() != null
                || parsed.getQuery() != null
                || parsed.getFragment() != null) {
            throw new IllegalArgumentException("URL Confluence должен быть HTTP(S)-адресом без учётных данных и query");
        }
        return u;
    }

    /**
     * Получает полный список текущих ({@code status=current}) страниц пространства
     * с пагинацией.
     *
     * @throws ConfluenceException если любой запрос страницы списка завершился ошибкой
     */
    public List<PageRef> listPages(String spaceKey) {
        Objects.requireNonNull(spaceKey, "spaceKey");
        List<PageRef> all = new ArrayList<>();
        String url = baseUrl + "/rest/api/content?spaceKey=" + enc(spaceKey)
                + "&type=page&status=current&expand=version,space&limit=200";
        int pages = 0;
        while (url != null) {
            if (++pages > MAX_PAGES) {
                throw new ConfluenceException("Превышено допустимое число страниц пагинации", 0);
            }
            JsonNode root = getJson(url);
            JsonNode results = root.path("results");
            if (results.isArray()) {
                for (JsonNode r : results) {
                    all.add(toPageRef(r));
                }
            }
            JsonNode next = root.path("_links").path("next");
            url = (next.isTextual() && !next.asText().isBlank()) ? resolveNext(next.asText()) : null;
        }
        return all;
    }

    /**
     * Рекурсивно получает все потомки указанной страницы (включая вложенные
     * поддерева) через {@code GET /rest/api/content/{id}/child/page} с пагинацией.
     * Сама корневая страница в результат не входит.
     *
     * @throws ConfluenceException если любой запрос списка дочерних страниц завершился ошибкой
     */
    public List<PageRef> listDescendantPages(long rootId) {
        List<PageRef> result = new ArrayList<>();
        Set<Long> visited = new HashSet<>();
        Deque<Long> queue = new ArrayDeque<>();
        queue.add(rootId);
        while (!queue.isEmpty()) {
            long id = queue.poll();
            for (PageRef child : listChildPages(id)) {
                if (visited.add(child.id())) {
                    result.add(child);
                    queue.add(child.id());
                }
            }
        }
        return result;
    }

    private List<PageRef> listChildPages(long parentId) {
        List<PageRef> all = new ArrayList<>();
        String url = baseUrl + "/rest/api/content/" + parentId + "/child/page?limit=200";
        int pages = 0;
        while (url != null) {
            if (++pages > MAX_PAGES) {
                throw new ConfluenceException("Превышено допустимое число страниц пагинации", 0);
            }
            JsonNode root = getJson(url);
            JsonNode results = root.path("results");
            if (results.isArray()) {
                for (JsonNode r : results) {
                    all.add(toPageRef(r));
                }
            }
            JsonNode next = root.path("_links").path("next");
            url = (next.isTextual() && !next.asText().isBlank()) ? resolveNext(next.asText()) : null;
        }
        return all;
    }

    /**
     * Получает содержимое отдельной страницы.
     *
     * @throws ConfluenceException с {@link #isNotFound() 404}, если страница отсутствует,
     *                             или с другим HTTP-статусом при ошибке
     */
    public PageContent getPageContent(long id) {
        String url = baseUrl + "/rest/api/content/" + id + "?expand=body.storage,version,space";
        JsonNode root = getJson(url);
        long pid = root.path("id").asLong(id);
        String title = root.path("title").asText("");
        String spaceKey = root.path("space").path("key").asText("");
        int version = root.path("version").path("number").asInt(0);
        String body = root.path("body").path("storage").path("value").asText("");
        String pageUrl = resolveUrl(root.path("_links").path("webui").asText(""), pid);
        return new PageContent(pid, title, spaceKey, pageUrl, version, body);
    }

    private PageRef toPageRef(JsonNode r) {
        long id = r.path("id").asLong();
        String title = r.path("title").asText("");
        String spaceKey = r.path("space").path("key").asText("");
        int version = r.path("version").path("number").asInt(0);
        String url = resolveUrl(r.path("_links").path("webui").asText(""), id);
        return new PageRef(id, title, spaceKey, version, url);
    }

    private String resolveUrl(String webui, long id) {
        if (webui == null || webui.isBlank()) {
            return baseUrl + "/pages/" + id;
        }
        if (webui.startsWith("http://") || webui.startsWith("https://")) {
            return webui;
        }
        return baseUrl + (webui.startsWith("/") ? webui : "/" + webui);
    }

    private String resolveNext(String next) {
        if (next.startsWith("http://") || next.startsWith("https://")) {
            return next;
        }
        return baseUrl + (next.startsWith("/") ? next : "/" + next);
    }

    private JsonNode getJson(String url) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(timeout)
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                response = http.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ConfluenceException("Прерван запрос к Confluence: " + url, 0, e);
            } catch (IOException e) {
                if (attempt == MAX_RETRIES) {
                    throw new ConfluenceException("Ошибка сети при запросе к Confluence: " + url, 0, e);
                }
                sleepBeforeRetry(attempt);
                continue;
            }
            if (!isRetryable(response.statusCode()) || attempt == MAX_RETRIES) {
                break;
            }
            sleepBeforeRetry(attempt);
        }

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw new ConfluenceException("Confluence вернул HTTP " + status + " для " + url, status);
        }
        try {
            return mapper.readTree(response.body());
        } catch (JacksonException e) {
            throw new ConfluenceException("Не удалось разобрать JSON-ответ Confluence: " + url, status, e);
        }
    }

    private static boolean isRetryable(int status) {
        return status == 429 || status == 502 || status == 503 || status == 504;
    }

    private static void sleepBeforeRetry(int attempt) {
        try {
            Thread.sleep(RETRY_BACKOFF_MILLIS * (1L << attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConfluenceException("Прервано ожидание повтора запроса к Confluence", 0, e);
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        try {
            http.close();
        } catch (RuntimeException ignored) {
            // HttpClient может быть общим; закрытие не является критичным
        }
    }
}

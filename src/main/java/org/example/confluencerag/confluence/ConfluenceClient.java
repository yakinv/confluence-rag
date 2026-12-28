package org.example.confluencerag.confluence;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.net.IDN;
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
import java.util.function.Function;

/**
 * Клиент Confluence Data Center 8.2.3 на JDK HttpClient.
 *
 * <p>Токен передаётся только в заголовке {@code Authorization: Bearer ...} и
 * не включается в диагностику. Маршрут для сообщений задаётся отдельно от URI.
 *
 * <p>Получение списка страниц использует полноценную пагинацию по
 * {@code _links.next}; CQL как источник перечня не применяется.
 */
public final class ConfluenceClient implements AutoCloseable {

    /** Защита от бесконечного цикла пагинации. */
    private static final int MAX_PAGES = 1_000_000;
    private static final int MAX_RETRIES = 3;
    private static final long RETRY_BACKOFF_MILLIS = 250L;
    private static final String CONTENT = "/rest/api/content";
    private static final String PAGE = CONTENT + "/{id}";
    private static final String CHILDREN = PAGE + "/child/page";

    private final String baseUrl;
    private final Origin baseOrigin;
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
        this.baseOrigin = originOf(URI.create(this.baseUrl));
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
            throw new IllegalArgumentException("Некорректный URL Confluence");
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
        String url = baseUrl + CONTENT + "?spaceKey=" + enc(spaceKey)
                + "&type=page&status=current&expand=version,space&limit=200";
        return readPages(url, CONTENT, spaceKey);
    }

    /**
     * Рекурсивно получает все потомки указанной страницы (включая вложенные
     * поддерева) через {@code GET /rest/api/content/{id}/child/page} с пагинацией.
     * Сама корневая страница в результат не входит.
     *
     * @throws ConfluenceException если любой запрос списка дочерних страниц завершился ошибкой
     */
    public List<PageRef> listDescendantPages(long rootId) {
        return listDescendantPages(rootId, null);
    }

    public List<PageRef> listDescendantPages(long rootId, String spaceKey) {
        List<PageRef> result = new ArrayList<>();
        Set<Long> visited = new HashSet<>();
        visited.add(rootId);
        Deque<Long> queue = new ArrayDeque<>();
        queue.add(rootId);
        while (!queue.isEmpty()) {
            long id = queue.poll();
            for (PageRef child : listChildPages(id, spaceKey)) {
                if (visited.add(child.id())) {
                    result.add(child);
                    queue.add(child.id());
                }
            }
        }
        return result;
    }

    private List<PageRef> listChildPages(long parentId, String spaceKey) {
        String url = baseUrl + CONTENT + "/" + parentId + "/child/page?limit=200&expand=version,space";
        return readPages(url, CHILDREN, spaceKey);
    }

    private List<PageRef> readPages(String url, String route, String spaceKey) {
        List<PageRef> all = new ArrayList<>();
        int pages = 0;
        while (url != null) {
            if (++pages > MAX_PAGES) {
                throw requestError(route, 0, "Превышено допустимое число страниц пагинации");
            }
            url = getJson(url, route, root -> {
                for (JsonNode r : requireResults(root)) {
                    PageRef page = toPageRef(r);
                    if (spaceKey != null && !spaceKey.equalsIgnoreCase(page.spaceKey())) {
                        throw malformedResponse("Страница из другого пространства в списке");
                    }
                    all.add(page);
                }
                return nextPageUrl(root);
            });
            if (url != null && CHILDREN.equals(route)) {
                url = withChildExpansion(url);
            }
        }
        return all;
    }

    // Сохраняем путь и параметры пагинации, даже если сервер потерял часть expand.
    private static String withChildExpansion(String url) {
        int separator = url.indexOf('?');
        if (separator < 0) {
            return url + "?expand=version,space";
        }
        StringBuilder next = new StringBuilder(url.substring(0, separator + 1));
        for (String param : url.substring(separator + 1).split("&")) {
            if (!param.isEmpty() && !param.startsWith("expand=")) {
                next.append(param).append('&');
            }
        }
        return next.append("expand=version,space").toString();
    }

    /**
     * Получает содержимое отдельной страницы.
     *
     * @throws ConfluenceException с {@link #isNotFound() 404}, если страница отсутствует,
     *                             или с другим HTTP-статусом при ошибке
     */
    public PageContent getPageContent(long id) {
        return getPageContent(id, null);
    }

    /** Для корневой страницы проверяем пространство до начала обхода дерева. */
    public PageContent getPageContent(long id, String requiredSpace) {
        String url = baseUrl + CONTENT + "/" + id + "?expand=body.storage,version,space";
        return getJson(url, PAGE, root -> {
            PageContent page = parsePage(root, id);
            if (requiredSpace != null && !requiredSpace.equalsIgnoreCase(page.spaceKey())) {
                throw malformedResponse("Корневая страница вне настроенного пространства");
            }
            return page;
        });
    }

    private PageContent parsePage(JsonNode root, long id) {
        PageRef page = toPageRef(root);
        if (page.id() != id) {
            throw malformedResponse("ID страницы не совпадает с запрошенным ID " + id);
        }
        JsonNode body = root.path("body").path("storage").path("value");
        if (!body.isTextual()) {
            throw malformedResponse("Поле body.storage.value должно быть строкой");
        }
        return new PageContent(id, page.title(), page.spaceKey(), page.url(), page.version(), body.asText());
    }

    private PageRef toPageRef(JsonNode r) {
        if (r == null || !r.isObject()) {
            throw malformedResponse("Ожидался JSON-объект страницы");
        }
        long id = requiredLong(r.get("id"), "id");
        String title = requiredText(r.get("title"), "title");
        JsonNode space = r.get("space");
        if (space == null || !space.isObject()) {
            throw malformedResponse("У страницы отсутствует объект space");
        }
        String spaceKey = requiredText(space.get("key"), "space.key");
        JsonNode versionNode = r.get("version");
        if (versionNode == null || !versionNode.isObject()) {
            throw malformedResponse("У страницы отсутствует объект version");
        }
        int version = requiredInt(versionNode.get("number"), "version.number");

        String webui = "";
        JsonNode links = r.get("_links");
        if (links != null) {
            if (!links.isObject()) {
                throw malformedResponse("Поле _links страницы должно быть объектом");
            }
            JsonNode webuiNode = links.get("webui");
            if (webuiNode != null) {
                if (!webuiNode.isTextual()) {
                    throw malformedResponse("Поле _links.webui страницы должно быть строкой");
                }
                webui = webuiNode.asText();
            }
        }
        String url = resolveUrl(webui, id);
        return new PageRef(id, title, spaceKey, version, url);
    }

    private JsonNode requireResults(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw malformedResponse("Ответ списка страниц должен быть JSON-объектом");
        }
        JsonNode results = root.get("results");
        if (results == null || !results.isArray()) {
            throw malformedResponse("В ответе списка страниц поле results должно быть массивом");
        }
        return results;
    }

    private String nextPageUrl(JsonNode root) {
        JsonNode links = root.get("_links");
        if (links == null) {
            return null;
        }
        if (!links.isObject()) {
            throw malformedResponse("Поле _links в ответе списка страниц должно быть объектом");
        }
        JsonNode next = links.get("next");
        if (next == null) {
            return null;
        }
        if (!next.isTextual() || next.asText().isBlank()) {
            throw malformedResponse("Поле _links.next должно быть непустой строкой");
        }
        return resolveNext(next.asText());
    }

    private static String requiredText(JsonNode value, String field) {
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw malformedResponse("Поле страницы " + field + " должно быть непустой строкой");
        }
        return value.asText();
    }

    private static long requiredLong(JsonNode value, String field) {
        if (value == null || !(value.isTextual() || value.isIntegralNumber())) {
            throw malformedResponse("Поле страницы " + field + " должно быть целым числом");
        }
        try {
            long parsed = Long.parseLong(value.asText());
            if (parsed <= 0) {
                throw new NumberFormatException("non-positive");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw malformedResponse("Поле страницы " + field + " содержит некорректный ID");
        }
    }

    private static int requiredInt(JsonNode value, String field) {
        if (value == null || !value.isIntegralNumber()) {
            throw malformedResponse("Поле страницы " + field + " должно быть целым числом");
        }
        try {
            int parsed = Integer.parseInt(value.asText());
            if (parsed <= 0) {
                throw new NumberFormatException("non-positive");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw malformedResponse("Поле страницы " + field + " содержит некорректную версию");
        }
    }

    private static ConfluenceException malformedResponse(String details) {
        return new ConfluenceException("Некорректный ответ Confluence: " + details, 0);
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

    String resolveNext(String next) {
        return resolveNext(baseUrl, baseOrigin, next);
    }

    /** Resolves a Confluence pagination link without allowing it to change origin. */
    static String resolveNext(String baseUrl, Origin baseOrigin, String next) {
        try {
            URI candidate = URI.create(next);
            URI resolved;
            if (candidate.isAbsolute()) {
                resolved = candidate;
            } else if (candidate.getRawAuthority() != null) {
                // Network-path references (//host/path) inherit the base scheme and
                // are checked below exactly like absolute URLs.
                resolved = URI.create(baseOrigin.scheme() + ":" + next);
            } else {
                // Confluence commonly returns /rest/... while baseUrl may include a
                // deployment context path. Preserve the existing concatenation rule.
                resolved = URI.create(baseUrl + (next.startsWith("/") ? next : "/" + next));
            }

            Origin targetOrigin = originOf(resolved);
            if (resolved.getUserInfo() != null || resolved.getFragment() != null || !baseOrigin.equals(targetOrigin)) {
                throw new ConfluenceException("URL пагинации указывает на недоверенный origin", 0);
            }
            return resolved.toASCIIString();
        } catch (IllegalArgumentException e) {
            throw new ConfluenceException("Недопустимый URL пагинации", 0);
        }
    }

    private static Origin originOf(URI uri) {
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null || host.isBlank()
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("URL должен содержать HTTP(S) scheme и hostname");
        }

        String normalizedScheme = scheme.toLowerCase(java.util.Locale.ROOT);
        String normalizedHost;
        try {
            // IDN normalization and case folding avoid spelling-based hostname
            // differences while rejecting authorities URI cannot parse safely.
            normalizedHost = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES)
                    .toLowerCase(java.util.Locale.ROOT);
        } catch (IllegalArgumentException e) {
            // IPv6 literals are not IDNs; URI already validated their syntax.
            if (host.indexOf(':') < 0) {
                throw e;
            }
            normalizedHost = host.toLowerCase(java.util.Locale.ROOT);
        }
        int port = uri.getPort();
        if (port == -1) {
            port = normalizedScheme.equals("https") ? 443 : 80;
        }
        return new Origin(normalizedScheme, normalizedHost, port);
    }

    record Origin(String scheme, String host, int port) {
    }

    private static ConfluenceException requestError(String route, int status, String category) {
        String http = status == 0 ? "" : " HTTP " + status;
        return new ConfluenceException("GET " + route + http + ": " + category, status);
    }

    private <T> T getJson(String url, String route, Function<JsonNode, T> decode) {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
        } catch (IllegalArgumentException e) {
            throw requestError(route, 0, "Некорректные параметры запроса");
        }
        HttpResponse<String> response = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                response = http.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw requestError(route, 0, "Запрос прерван");
            } catch (IllegalArgumentException e) {
                throw requestError(route, 0, "Некорректные параметры запроса");
            } catch (IOException e) {
                if (attempt == MAX_RETRIES) {
                    throw requestError(route, 0, "Ошибка сети");
                }
                sleepBeforeRetry(attempt, route, 0);
                continue;
            }
            if (!isRetryable(response.statusCode()) || attempt == MAX_RETRIES) {
                break;
            }
            sleepBeforeRetry(attempt, route, response.statusCode());
        }

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw requestError(route, status, "Ошибка HTTP");
        }
        try {
            return decode.apply(mapper.readTree(response.body()));
        } catch (JacksonException e) {
            throw requestError(route, status, "Некорректный JSON");
        } catch (ConfluenceException e) {
            throw requestError(route, status, e.getMessage());
        }
    }

    private static boolean isRetryable(int status) {
        return status == 429 || status == 502 || status == 503 || status == 504;
    }

    private static void sleepBeforeRetry(int attempt, String route, int status) {
        try {
            Thread.sleep(RETRY_BACKOFF_MILLIS * (1L << attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw requestError(route, status, "Прервано ожидание повтора запроса");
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

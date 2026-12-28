package org.example.confluencerag.confluence;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Изолированный локальный HTTP-сервер, имитирующий Confluence REST API.
 *
 * <p>Список страниц отдаётся очередью заранее заданных JSON-ответов (для проверки
 * пагинации); содержимое страниц — по ID (JSON или HTTP-статус). Сервер запоминает
 * последний заголовок {@code Authorization} для проверки передачи токена.
 */
public final class FakeConfluence implements AutoCloseable {

    private final HttpServer server;
    private final Queue<String> listResponses = new ConcurrentLinkedQueue<>();
    private final Queue<Integer> listStatuses = new ConcurrentLinkedQueue<>();
    private final Map<String, Object> content = new ConcurrentHashMap<>();
    private final Map<String, Queue<String>> childResponses = new ConcurrentHashMap<>();
    private volatile String lastAuth;
    private final Queue<String> childQueries = new ConcurrentLinkedQueue<>();
    private volatile String listRedirect;
    private volatile int listErrorStatus = 0;
    private final java.util.concurrent.atomic.AtomicInteger listRequests = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger contentRequests = new java.util.concurrent.atomic.AtomicInteger();

    public FakeConfluence() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rest/api/content", this::handle);
        server.start();
    }

    private void handle(HttpExchange ex) {
        try {
            lastAuth = ex.getRequestHeaders().getFirst("Authorization");
            String path = ex.getRequestURI().getPath();
            if (path.equals("/rest/api/content")) {
                listRequests.incrementAndGet();
            } else {
                contentRequests.incrementAndGet();
            }
            String response;
            int status = 200;
            if (path.equals("/rest/api/content")) {
                if (listRedirect != null) {
                    ex.getResponseHeaders().set("Location", listRedirect);
                    status = 302;
                    response = "";
                } else {
                    Integer queuedStatus = listStatuses.poll();
                    if (queuedStatus != null) {
                        status = queuedStatus;
                        response = status == 200 ? listResponses.poll() : "{\"message\":\"BODY_MARK\"}";
                        if (response == null) response = "{\"results\":[]}";
                    } else if (listErrorStatus != 0) {
                        status = listErrorStatus;
                        response = "{\"message\":\"error\"}";
                    } else {
                        response = listResponses.poll();
                        if (response == null) {
                            response = "{\"results\":[]}";
                        }
                    }
                }
            } else {
                String rest = path.substring("/rest/api/content/".length());
                int childIdx = rest.indexOf("/child/page");
                if (childIdx > 0) {
                    String query = ex.getRequestURI().getQuery();
                    if (query == null || !List.of(query.split("&")).contains("expand=version,space")) {
                        status = 400;
                        response = "{\"message\":\"missing expand\"}";
                    } else {
                        childQueries.add(query);
                        Queue<String> q = childResponses.get(rest.substring(0, childIdx));
                        response = (q == null || q.isEmpty()) ? "{\"results\":[]}" : q.poll();
                    }
                } else {
                    Object v = content.get(rest);
                    if (v instanceof Integer i) {
                        status = i;
                        response = "{\"message\":\"error\"}";
                    } else if (v instanceof String s) {
                        response = s;
                    } else {
                        status = 404;
                        response = "{\"message\":\"No content found with id\"}";
                    }
                }
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            if (status != 302) {
                ex.getResponseHeaders().set("Content-Type", "application/json");
            }
            ex.sendResponseHeaders(status, status == 302 ? -1 : bytes.length);
            if (status != 302) {
                ex.getResponseBody().write(bytes);
            }
        } catch (IOException ignored) {
            // тестовый сервер: ошибки записи не критичны
        } finally {
            ex.close();
        }
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void enqueueList(String json) {
        listResponses.add(json);
    }

    public void enqueueListStatus(int status) {
        listStatuses.add(status);
    }

    /** Задает ответ на {@code GET /rest/api/content/{parentId}/child/page}. */
    public void enqueueChildren(String parentId, String json) {
        childResponses.computeIfAbsent(parentId, k -> new ConcurrentLinkedQueue<>()).add(json);
    }

    public void setContent(String id, String json) {
        content.put(id, json);
    }

    public void setStatus(String id, int status) {
        content.put(id, status);
    }

    public void setListError(int status) {
        this.listErrorStatus = status;
    }

    public void setListRedirect(String location) {
        this.listRedirect = location;
    }

    public List<String> childQueries() {
        return List.copyOf(childQueries);
    }

    public String lastAuth() {
        return lastAuth;
    }

    public int listRequests() {
        return listRequests.get();
    }

    public int contentRequests() {
        return contentRequests.get();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

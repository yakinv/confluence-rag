package org.example.confluencerag.confluence;

/**
 * Страница с содержимым, полученная запросом
 * {@code GET /rest/api/content/{id}?expand=body.storage,version,space}.
 *
 * @param id          числовой идентификатор страницы
 * @param title       название страницы
 * @param spaceKey    ключ пространства
 * @param url         полный URL страницы
 * @param version     номер версии, полученный вместе с содержимым
 * @param bodyStorage содержимое в Confluence Storage Format (XML-фрагмент)
 */
public record PageContent(long id, String title, String spaceKey, String url, int version, String bodyStorage) {
}

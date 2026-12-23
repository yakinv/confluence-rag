package org.example.confluencerag.confluence;

/**
 * Метаданные страницы из списка {@code GET /rest/api/content}.
 *
 * @param id       числовой идентификатор страницы
 * @param title    название страницы
 * @param spaceKey ключ пространства
 * @param version  номер текущей версии (из {@code expand=version})
 * @param url      полный URL страницы
 */
public record PageRef(long id, String title, String spaceKey, int version, String url) {
}

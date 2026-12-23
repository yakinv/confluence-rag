package org.example.confluencerag.storage;

/**
 * Метаданные страницы из локального индекса (для сравнения с Confluence).
 *
 * @param pageId идентификатор страницы
 * @param version номер версии, сохранённый в индексе
 */
public record PageMeta(long pageId, int version) {
}

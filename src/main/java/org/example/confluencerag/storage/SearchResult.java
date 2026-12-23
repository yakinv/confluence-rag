package org.example.confluencerag.storage;

/**
 * Результат полнотекстового поиска по фрагментам.
 *
 * @param pageId      идентификатор страницы
 * @param title       название страницы
 * @param url         URL страницы
 * @param version     версия страницы
 * @param headingPath путь заголовков фрагмента
 * @param text        текст фрагмента
 * @param rank        ранг релевантности (bm25; меньше — релевантнее)
 * @param position    порядковый номер результата (с 1)
 */
public record SearchResult(long chunkId, long pageId, String title, String url, int version,
                           String headingPath, String text, double rank, int position) {
}

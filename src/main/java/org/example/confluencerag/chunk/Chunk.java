package org.example.confluencerag.chunk;

/**
 * Поисковый фрагмент, готовый к индексации.
 *
 * @param headingPath путь заголовков раздела (например {@code "Раздел > Подраздел"})
 * @param text        текст фрагмента
 * @param tokenCount  приближённое число токенов
 */
public record Chunk(String headingPath, String text, int tokenCount) {
}

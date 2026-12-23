package org.example.confluencerag.parse;

/**
 * Структурный элемент, извлечённый парсером из {@code body.storage} в порядке
 * документа.
 *
 * @param headingPath путь заголовков на момент элемента (например {@code "Раздел > Подраздел"})
 * @param text        текст элемента (абзац, пункт списка, строка таблицы и т.п.)
 */
public record ParsedBlock(String headingPath, String text) {
}

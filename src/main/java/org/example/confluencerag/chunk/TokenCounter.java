package org.example.confluencerag.chunk;

/**
 * Подсчёт токенов для фрагментов.
 *
 * <p>На этом этапе используется приближённая оценка; интерфейс позволяет в будущем
 * подставить точный токенизатор embedding-модели без изменения chunker'а.
 */
public interface TokenCounter {
    int count(String text);
}

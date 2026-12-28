package org.example.confluencerag.sync;

/**
 * Итог прогона синхронизации.
 *
 * @param added       добавлено новых страниц
 * @param updated     обновлено страниц (изменилась версия)
 * @param unchanged   страниц без изменений (не перезагружались)
 * @param removed     исключено/удалено страниц из индекса
 * @param failed      страниц, которые не удалось загрузить, разобрать, сохранить или удалить
 * @param listComplete {@code true}, если полный список страниц получен успешно
 * @param error       причина сбоя получения списка (если есть)
 */
public record SyncReport(int added, int updated, int unchanged, int removed, int failed,
                         boolean listComplete, String error) {

    public static SyncReport listFailed(String error) {
        return new SyncReport(0, 0, 0, 0, 0, false, error);
    }
}

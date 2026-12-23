package org.example.confluencerag.sync;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.example.confluencerag.chunk.Chunk;
import org.example.confluencerag.chunk.Chunker;
import org.example.confluencerag.confluence.ConfluenceClient;
import org.example.confluencerag.confluence.ConfluenceException;
import org.example.confluencerag.confluence.PageContent;
import org.example.confluencerag.confluence.PageRef;
import org.example.confluencerag.parse.ParseException;
import org.example.confluencerag.parse.ParsedBlock;
import org.example.confluencerag.parse.Parser;
import org.example.confluencerag.storage.PageMeta;
import org.example.confluencerag.storage.SqliteStore;

/**
 * Синхронизация локального индекса с Confluence.
 *
 * <p>Алгоритм:
 * <ol>
 *   <li>Получить полный список страниц со статусом {@code current} (со всеми страницами
 *       пагинации). При ошибке — прекратить синхронизацию и ничего не удалять.</li>
 *   <li>Сравнить ID и версии с таблицей {@code pages}.</li>
 *   <li>Новые и изменённые страницы загрузить, разобрать, выполнить chunking и сохранить
 *       (каждая — в собственной транзакции).</li>
 *   <li>Неизменённые страницы не перезагружать.</li>
 *   <li>При {@code 404} при загрузке — исключить страницу из индекса.</li>
 *   <li>При временной HTTP-ошибке или ошибке разбора — сохранить старый индекс и продолжить.</li>
 *   <li>После успешного получения полного списка удалить страницы, отсутствующие в нём.</li>
 * </ol>
 */
public final class Synchronizer {

    private static final Logger LOG = Logger.getLogger(Synchronizer.class.getName());

    private final ConfluenceClient client;
    private final SqliteStore store;
    private final Parser parser;
    private final Chunker chunker;

    public Synchronizer(ConfluenceClient client, SqliteStore store, Parser parser, Chunker chunker) {
        this.client = client;
        this.store = store;
        this.parser = parser;
        this.chunker = chunker;
    }

    public SyncReport sync(String spaceKey) {
        List<PageRef> remote;
        try {
            remote = client.listPages(spaceKey);
        } catch (ConfluenceException e) {
            LOG.log(Level.WARNING, "Не удалось получить полный список страниц: " + e.getMessage());
            return SyncReport.listFailed(e.getMessage());
        }

        Map<Long, Integer> existing = new HashMap<>();
        for (PageMeta m : store.existingPages()) {
            existing.put(m.pageId(), m.version());
        }

        // Убираем дубликаты: если API вернул один ID дважды, обрабатываем страницу один раз.
        List<PageRef> unique = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (PageRef ref : remote) {
            if (seen.add(ref.id())) {
                unique.add(ref);
            }
        }

        Set<Long> remoteIds = new HashSet<>();

        int added = 0;
        int updated = 0;
        int unchanged = 0;
        int removed = 0;
        int failed = 0;

        for (PageRef ref : unique) {
            remoteIds.add(ref.id());
            Integer oldVersion = existing.get(ref.id());
            if (oldVersion != null && oldVersion == ref.version()) {
                unchanged++;
                continue;
            }
            try {
                PageContent content = client.getPageContent(ref.id());
                // Индексируем только настроенное пространство.
                if (!spaceKey.equalsIgnoreCase(content.spaceKey())) {
                    LOG.fine("Пропускаем страницу из другого пространства: " + ref.id());
                    continue;
                }
                List<ParsedBlock> blocks = parser.parse(content.bodyStorage());
                List<Chunk> chunks = chunker.chunk(blocks);
                store.upsertPage(content, chunks);
                if (oldVersion == null) {
                    added++;
                } else {
                    updated++;
                }
            } catch (ConfluenceException e) {
                if (e.isNotFound()) {
                    store.deletePage(ref.id());
                    removed++;
                } else {
                    failed++;
                    LOG.log(Level.WARNING, "Не удалось загрузить страницу " + ref.id()
                            + ": " + e.getMessage());
                }
            } catch (ParseException e) {
                failed++;
                LOG.log(Level.WARNING, "Не удалось разобрать страницу " + ref.id()
                        + ": " + e.getMessage());
            }
        }

        // Удаление отсутствующих — только после успешно полученного полного списка.
        for (Long id : existing.keySet()) {
            if (!remoteIds.contains(id)) {
                store.deletePage(id);
                removed++;
            }
        }

        return new SyncReport(added, updated, unchanged, removed, failed, true, null);
    }
}

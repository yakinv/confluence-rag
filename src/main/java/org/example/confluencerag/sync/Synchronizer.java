package org.example.confluencerag.sync;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.example.confluencerag.chunk.Chunk;
import org.example.confluencerag.chunk.Chunker;
import org.example.confluencerag.confluence.ConfluenceClient;
import org.example.confluencerag.confluence.ConfluenceException;
import org.example.confluencerag.confluence.PageContent;
import org.example.confluencerag.confluence.PageRef;
import org.example.confluencerag.embed.EmbeddingException;
import org.example.confluencerag.parse.ParseException;
import org.example.confluencerag.parse.ParsedBlock;
import org.example.confluencerag.parse.Parser;
import org.example.confluencerag.embed.EmbeddingService;
import org.example.confluencerag.storage.PageMeta;
import org.example.confluencerag.storage.SqliteStore;
import org.example.confluencerag.storage.StorageException;
import org.example.confluencerag.storage.VectorStore;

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
 *
 * <p>Если задан непустой список корневых страниц, индексируются только эти
 * страницы и их потомки (остальное пространство не затрагивается); страницы
 * вне этого набора удаляются из индекса. Корневые страницы обязаны находиться
 * в том же пространстве — иначе синхронизация прерывается с ошибкой.
 */
public final class Synchronizer {

    private static final Logger LOG = Logger.getLogger(Synchronizer.class.getName());

    private final ConfluenceClient client;
    private final SqliteStore store;
    private final Parser parser;
    private final Chunker chunker;
    private final DocumentEmbedder documentEmbedder;
    private final VectorStore vectorStore;

    public Synchronizer(ConfluenceClient client, SqliteStore store, Parser parser, Chunker chunker) {
        this(client, store, parser, chunker, (EmbeddingService) null, null);
    }

    public Synchronizer(ConfluenceClient client, SqliteStore store, Parser parser, Chunker chunker,
                        EmbeddingService embeddingService, VectorStore vectorStore) {
        this(client, store, parser, chunker,
                embeddingService == null ? null : embeddingService::embedDocument, vectorStore);
    }

    /** Package-private inference seam for deterministic transaction tests. */
    Synchronizer(ConfluenceClient client, SqliteStore store, Parser parser, Chunker chunker,
                 DocumentEmbedder documentEmbedder, VectorStore vectorStore) {
        this.client = client;
        this.store = store;
        this.parser = parser;
        this.chunker = chunker;
        this.documentEmbedder = documentEmbedder;
        this.vectorStore = vectorStore;
    }

    @FunctionalInterface
    interface DocumentEmbedder {
        float[] embedDocument(String text);
    }

    public SyncReport sync(String spaceKey) {
        return sync(spaceKey, List.of());
    }

    /**
     * Синхронизирует индекс, ограничивая его корневыми страницами.
     *
     * @param spaceKey    ключ пространства
     * @param rootPageIds ID корневых страниц; пустой список — всё пространство.
     *                    Каждая корневая страница обязана находиться в {@code spaceKey},
     *                    иначе бросается {@link ConfluenceException}
     */
    public SyncReport sync(String spaceKey, List<Long> rootPageIds) {
        Objects.requireNonNull(rootPageIds, "rootPageIds");
        List<PageRef> remote;
        try {
            if (rootPageIds.isEmpty()) {
                remote = client.listPages(spaceKey);
            } else {
                remote = collectRootPages(spaceKey, rootPageIds);
            }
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
                // Устаревший ответ не подтверждает ни обновление, ни перенос страницы.
                if (content.version() < ref.version() || (oldVersion != null && content.version() < oldVersion)) {
                    failed++;
                    LOG.warning("Получена устаревшая версия страницы " + ref.id());
                    continue;
                }
                // Индексируем только настроенное пространство.
                if (!spaceKey.equalsIgnoreCase(content.spaceKey())) {
                    // Общая фаза очистки удалит старую запись и векторы в одной транзакции.
                    remoteIds.remove(ref.id());
                    continue;
                }
                List<ParsedBlock> blocks = parser.parse(content.bodyStorage());
                List<Chunk> chunks = chunker.chunk(blocks);
                
                // Сохраняем chunks (и векторы, если доступен гибридный режим) в одной транзакции
                upsertPage(content, chunks);
                
                if (oldVersion == null) {
                    added++;
                } else {
                    updated++;
                }
            } catch (ConfluenceException e) {
                if (e.isNotFound()) {
                    try {
                        deletePageWithVectors(ref.id());
                        removed++;
                    } catch (StorageException storageError) {
                        if (!store.isUsable()) throw storageError;
                        failed++;
                        LOG.log(Level.WARNING, "Не удалось удалить отсутствующую страницу " + ref.id()
                                + " из индекса: " + storageError.getMessage());
                    }
                } else {
                    failed++;
                    LOG.log(Level.WARNING, "Не удалось загрузить страницу " + ref.id()
                            + ": " + e.getMessage());
                }
            } catch (ParseException e) {
                failed++;
                LOG.log(Level.WARNING, "Не удалось разобрать страницу " + ref.id()
                        + ": " + e.getMessage());
            } catch (EmbeddingException e) {
                failed++;
                LOG.log(Level.WARNING, "Не удалось вычислить embedding для страницы " + ref.id()
                        + "; прежняя версия индекса сохранена: " + e.getMessage());
            } catch (StorageException e) {
                if (!store.isUsable()) throw e;
                failed++;
                LOG.log(Level.WARNING, "Не удалось сохранить страницу " + ref.id()
                        + "; прежняя версия индекса сохранена: " + e.getMessage());
            }
        }

        // Удаление отсутствующих — только после успешно полученного полного списка.
        for (Long id : existing.keySet()) {
            if (!remoteIds.contains(id)) {
                try {
                    deletePageWithVectors(id);
                    removed++;
                } catch (StorageException e) {
                    if (!store.isUsable()) throw e;
                    failed++;
                    LOG.log(Level.WARNING, "Не удалось удалить страницу " + id
                            + " из индекса: " + e.getMessage());
                }
            }
        }

        return new SyncReport(added, updated, unchanged, removed, failed, true, null);
    }

    /**
     * Собирает корневые страницы и всех их потомков.
     *
     * @throws ConfluenceException если корневая страница не существует
     *         или находится в другом пространстве
     */
    private List<PageRef> collectRootPages(String spaceKey, List<Long> rootPageIds) {
        List<PageRef> refs = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (long rootId : rootPageIds) {
            PageContent root = client.getPageContent(rootId, spaceKey);
            if (seen.add(rootId)) {
                refs.add(new PageRef(rootId, root.title(), root.spaceKey(), root.version(), root.url()));
            }
            for (PageRef child : client.listDescendantPages(rootId, spaceKey)) {
                if (seen.add(child.id())) {
                    refs.add(child);
                }
            }
        }
        return refs;
    }

    /**
     * Сохраняет страницу с chunks (и векторами, если доступен гибридный режим)
     * в одной транзакции. При ошибке транзакция откатывается — прежний индекс сохраняется.
     *
     * <p>Порядок важен: векторы удаляются <b>до</b> chunks, потому что
     * {@code deleteVectorsForPage} ищет {@code chunk_id} через таблицу {@code chunks}.
     * Если сначала удалить chunks, старые векторы останутся «бесхозными».
     *
     * <p>Векторы удаляются в обоих режимах (FTS5 и гибридном), чтобы переход между
     * режимами не оставлял несогласованные векторные данные.
     */
    private void upsertPage(PageContent page, List<Chunk> chunks) {
        store.beginTransaction();
        try {
            // 1. Сначала удаляем векторы (пока chunks ещё существуют).
            //    В режиме без sqlite-vec таблица vec_chunks может отсутствовать —
            //    тогда ничего не удаляем.
            deletePageVectors(page.id());
            // 2. Удаляем старые chunks и FTS-записи.
            store.deletePageData(page.id());
            // 3. Сохраняем страницу.
            store.upsertPageRow(page);
            // 4. Вставляем chunks и FTS.
            List<Long> chunkIds = store.insertChunksAndGetIds(page, chunks);
            // 5. Генерируем embeddings и сохраняем векторы (только в гибридном режиме).
            if (documentEmbedder != null && vectorStore != null) {
                for (int i = 0; i < chunks.size(); i++) {
                    float[] embedding = documentEmbedder.embedDocument(chunks.get(i).text());
                    vectorStore.upsertVector(chunkIds.get(i), embedding);
                }
            }
            // 6. Коммитим.
            store.commitTransaction();
        } catch (Exception e) {
            try {
                store.rollbackTransaction();
            } catch (StorageException rollbackFailure) {
                if (!store.isUsable()) {
                    rollbackFailure.addSuppressed(e);
                    throw rollbackFailure;
                }
                e.addSuppressed(rollbackFailure);
            }
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Не удалось сохранить страницу: " + page.id(), e);
        }
    }

    /**
     * Удаляет страницу с chunks и векторами в одной транзакции.
     *
     * <p>Порядок важен: векторы удаляются <b>до</b> chunks, потому что
     * {@code deleteVectorsForPage} ищет {@code chunk_id} через таблицу {@code chunks}.
     */
    private void deletePageWithVectors(long pageId) {
        store.beginTransaction();
        try {
            // 1. Сначала удаляем векторы (пока chunks ещё существуют).
            //    В режиме без sqlite-vec таблица vec_chunks может отсутствовать —
            //    тогда ничего не удаляем.
            deletePageVectors(pageId);
            // 2. Удаляем chunks и FTS.
            store.deletePageData(pageId);
            // 3. Удаляем страницу.
            store.deletePageRow(pageId);
            // 4. Коммитим.
            store.commitTransaction();
        } catch (Exception e) {
            try {
                store.rollbackTransaction();
            } catch (StorageException rollbackFailure) {
                if (!store.isUsable()) {
                    rollbackFailure.addSuppressed(e);
                    throw rollbackFailure;
                }
                e.addSuppressed(rollbackFailure);
            }
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Не удалось удалить страницу: " + pageId, e);
        }
    }

    /**
     * Удаляет векторы страницы, если таблица {@code vec_chunks} существует.
     * В режиме без sqlite-vec таблица может отсутствовать — тогда ничего не делаем.
     *
     * <p>Важно: нужно вызывать <b>до</b> удаления chunks страницы.
     */
    private void deletePageVectors(long pageId) {
        VectorStore vs = vectorStore != null
                ? vectorStore
                : new VectorStore(store.getConnection(), 384);
        vs.deleteVectorsForPageIfPresent(pageId);
    }
}

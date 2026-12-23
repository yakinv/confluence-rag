package org.example.confluencerag.search;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.example.confluencerag.embed.EmbeddingService;
import org.example.confluencerag.storage.SearchResult;
import org.example.confluencerag.storage.SqliteStore;
import org.example.confluencerag.storage.VectorStore;

/**
 * Гибридный поиск, объединяющий FTS5 и векторный поиск с помощью Reciprocal Rank Fusion (RRF).
 *
 * <p>Алгоритм:
 * <ol>
 *   <li>Выполнить FTS5-поиск (до 20 результатов).</li>
 *   <li>Сгенерировать embedding запроса.</li>
 *   <li>Выполнить векторный поиск (до 20 результатов).</li>
 *   <li>Объединить результаты по chunk_id с помощью RRF: score = Σ 1/(k + rank), k=60.</li>
 *   <li>Отсортировать по убыванию RRF score.</li>
 *   <li>Вернуть первые N результатов (по умолчанию 10).</li>
 * </ol>
 */
public final class HybridSearchService {

    private static final int RRF_K = 60;
    private static final int MAX_RESULTS_PER_SOURCE = 20;
    private static final int DEFAULT_LIMIT = 10;

    private final SqliteStore store;
    private final VectorStore vectorStore;
    private final EmbeddingService embeddingService;

    public HybridSearchService(SqliteStore store, VectorStore vectorStore, EmbeddingService embeddingService) {
        this.store = store;
        this.vectorStore = vectorStore;
        this.embeddingService = embeddingService;
    }

    /**
     * Выполняет гибридный поиск.
     *
     * @param query поисковый запрос
     * @param limit количество результатов (по умолчанию 10)
     * @return список результатов, отсортированных по RRF score
     */
    public List<HybridSearchResult> search(String query, int limit) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        if (limit <= 0) {
            limit = DEFAULT_LIMIT;
        }

        // 1. FTS5-поиск
        List<SearchResult> ftsResults = store.search(query, MAX_RESULTS_PER_SOURCE);

        // 2. Векторный поиск
        List<VectorStore.VectorSearchResult> vectorResults = List.of();
        if (vectorStore != null && embeddingService != null) {
            float[] queryEmbedding = embeddingService.embedQuery(query);
            vectorResults = vectorStore.search(queryEmbedding, MAX_RESULTS_PER_SOURCE);
        }

        // 3. Объединение с помощью RRF
        return mergeWithRRF(ftsResults, vectorResults, limit);
    }

    /**
     * Объединяет результаты двух поисков с помощью RRF.
     */
    private List<HybridSearchResult> mergeWithRRF(
            List<SearchResult> ftsResults,
            List<VectorStore.VectorSearchResult> vectorResults,
            int limit) {

        // Map: chunk_id -> accumulated RRF score
        Map<Long, Double> rrfScores = new HashMap<>();
        // Map: chunk_id -> metadata (from either source)
        Map<Long, HybridSearchResult> results = new HashMap<>();

        // Add FTS results
        for (SearchResult r : ftsResults) {
            long chunkId = r.chunkId();
            double score = 1.0 / (RRF_K + r.position());
            rrfScores.merge(chunkId, score, Double::sum);

            results.put(chunkId, new HybridSearchResult(
                    chunkId,
                    r.pageId(),
                    r.title(),
                    r.url(),
                    r.version(),
                    r.headingPath(),
                    r.text(),
                    score,
                    r.rank(),
                    null
            ));
        }

        // Add vector results
        for (VectorStore.VectorSearchResult r : vectorResults) {
            long chunkId = r.chunkId();
            double score = 1.0 / (RRF_K + r.position());
            rrfScores.merge(chunkId, score, Double::sum);

            // Update existing or create new
            HybridSearchResult existing = results.get(chunkId);
            if (existing != null) {
                // Update with combined score and vector distance
                results.put(chunkId, new HybridSearchResult(
                        chunkId,
                        existing.pageId(),
                        existing.title(),
                        existing.url(),
                        existing.version(),
                        existing.headingPath(),
                        existing.text(),
                        rrfScores.get(chunkId),
                        existing.ftsScore(),
                        r.distance()
                ));
            } else {
                results.put(chunkId, new HybridSearchResult(
                        chunkId,
                        r.pageId(),
                        r.title(),
                        r.url(),
                        r.version(),
                        r.headingPath(),
                        r.text(),
                        score,
                        null,
                        r.distance()
                ));
            }
        }

        // Sort by RRF score descending
        List<HybridSearchResult> sorted = new ArrayList<>(results.values());
        sorted.sort((a, b) -> Double.compare(b.rrfScore(), a.rrfScore()));

        // Apply limit
        return sorted.subList(0, Math.min(limit, sorted.size()));
    }

    /**
     * Результат гибридного поиска.
     */
    public record HybridSearchResult(
            long chunkId,
            long pageId,
            String title,
            String url,
            int version,
            String headingPath,
            String text,
            double rrfScore,
            Double ftsScore,
            Double vectorDistance
    ) {}
}

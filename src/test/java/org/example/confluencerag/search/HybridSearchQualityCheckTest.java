package org.example.confluencerag.search;

import org.example.confluencerag.embed.EmbeddingService;
import org.example.confluencerag.storage.SearchResult;
import org.example.confluencerag.storage.SqliteStore;
import org.example.confluencerag.storage.VectorStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Проверка качества гибридного поиска: детальный вывод результатов.
 */
@Tag("local-index")
class HybridSearchQualityCheckTest {

    private static final String DLL_PATH = "models/sqlite-vec/vec0.dll";
    private static final int DIMENSION = 384;

    @Test
    void detailedQualityCheck() throws Exception {
        Assumptions.assumeTrue(Files.exists(Path.of("models/multilingual-e5-small-int8/model_int8.onnx"))
                        && Files.exists(Path.of(DLL_PATH))
                        && Files.exists(Path.of("data/index.db")),
                "Локальные модели, sqlite-vec или БД не найдены — тест пропускается");

        String dbPath = "data/index.db";
        
        try (SqliteStore store = new SqliteStore(dbPath, DLL_PATH)) {
            store.createVectorSchema(DIMENSION);
            VectorStore vectorStore = new VectorStore(store.getConnection(), DIMENSION);
            
            Path modelPath = Path.of("models/multilingual-e5-small-int8/model_int8.onnx");
            Path tokenizerPath = Path.of("models/multilingual-e5-small-int8/tokenizer.json");
            
            try (EmbeddingService embeddingService = EmbeddingService.load(modelPath, tokenizerPath)) {
                HybridSearchService hybridSearch = new HybridSearchService(store, vectorStore, embeddingService);
                
                String[] queries = {"шаблон", "как работает функция", "approveDocumentUpdate"};
                
                for (String query : queries) {
                    System.out.println("\n" + "=".repeat(80));
                    System.out.println("ЗАПРОС: \"" + query + "\"");
                    System.out.println("=".repeat(80));
                    
                    // FTS results
                    List<SearchResult> ftsResults = store.search(query, 20);
                    System.out.println("\n--- FTS RESULTS (top 10) ---");
                    System.out.printf("%-8s %-40s %-20s%n", "chunk_id", "title", "position");
                    System.out.println("-".repeat(70));
                    for (int i = 0; i < Math.min(10, ftsResults.size()); i++) {
                        SearchResult r = ftsResults.get(i);
                        System.out.printf("%-8d %-40s %-20d%n", 
                                r.chunkId(), 
                                truncate(r.title(), 40), 
                                r.position());
                    }
                    if (ftsResults.isEmpty()) {
                        System.out.println("(пусто)");
                    }
                    
                    // Vector results
                    float[] queryEmbedding = embeddingService.embedQuery(query);
                    List<VectorStore.VectorSearchResult> vectorResults = vectorStore.search(queryEmbedding, 20);
                    System.out.println("\n--- VECTOR RESULTS (top 10) ---");
                    System.out.printf("%-8s %-40s %-12s %-20s%n", "chunk_id", "title", "distance", "position");
                    System.out.println("-".repeat(82));
                    for (int i = 0; i < Math.min(10, vectorResults.size()); i++) {
                        VectorStore.VectorSearchResult r = vectorResults.get(i);
                        System.out.printf("%-8d %-40s %-12.6f %-20d%n", 
                                r.chunkId(), 
                                truncate(r.title(), 40), 
                                r.distance(),
                                r.position());
                    }
                    if (vectorResults.isEmpty()) {
                        System.out.println("(пусто)");
                    }
                    
                    // Hybrid results
                    List<HybridSearchService.HybridSearchResult> hybridResults = hybridSearch.search(query, 10);
                    System.out.println("\n--- HYBRID RESULTS (top 10) ---");
                    System.out.printf("%-8s %-40s %-12s %-12s %-12s %-12s%n", 
                            "chunk_id", "title", "RRF_score", "FTS_pos", "VEC_pos", "heading");
                    System.out.println("-".repeat(90));
                    
                    for (int i = 0; i < hybridResults.size(); i++) {
                        HybridSearchService.HybridSearchResult r = hybridResults.get(i);
                        
                        // Find position in FTS
                        String ftsPos = "—";
                        for (SearchResult fr : ftsResults) {
                            if (fr.chunkId() == r.chunkId()) {
                                ftsPos = String.valueOf(fr.position());
                                break;
                            }
                        }
                        
                        // Find position in vector
                        String vecPos = "—";
                        for (VectorStore.VectorSearchResult vr : vectorResults) {
                            if (vr.chunkId() == r.chunkId()) {
                                vecPos = String.valueOf(vr.position());
                                break;
                            }
                        }
                        
                        System.out.printf("%-8d %-40s %-12.6f %-12s %-12s %-12s%n", 
                                r.chunkId(), 
                                truncate(r.title(), 40), 
                                r.rrfScore(),
                                ftsPos,
                                vecPos,
                                truncate(r.headingPath() != null ? r.headingPath() : "", 12));
                    }
                    
                    // RRF verification
                    System.out.println("\n--- RRF VERIFICATION ---");
                    for (int i = 0; i < Math.min(3, hybridResults.size()); i++) {
                        HybridSearchService.HybridSearchResult r = hybridResults.get(i);
                        
                        double ftsScore = 0;
                        for (SearchResult fr : ftsResults) {
                            if (fr.chunkId() == r.chunkId()) {
                                ftsScore = 1.0 / (60 + fr.position());
                                break;
                            }
                        }
                        
                        double vecScore = 0;
                        for (VectorStore.VectorSearchResult vr : vectorResults) {
                            if (vr.chunkId() == r.chunkId()) {
                                vecScore = 1.0 / (60 + vr.position());
                                break;
                            }
                        }
                        
                        double expected = ftsScore + vecScore;
                        System.out.printf("chunk %d: FTS=%.6f + VEC=%.6f = %.6f (actual: %.6f) %s%n",
                                r.chunkId(), ftsScore, vecScore, expected, r.rrfScore(),
                                Math.abs(expected - r.rrfScore()) < 0.0001 ? "✓" : "✗ MISMATCH");
                    }
                }
                
                // Detailed distance check for "шаблон"
                System.out.println("\n" + "=".repeat(80));
                System.out.println("ДЕТАЛЬНАЯ ПРОВЕРКА РАССТОЯНИЙ ДЛЯ \"шаблон\"");
                System.out.println("=".repeat(80));
                
                float[] queryEmbedding = embeddingService.embedQuery("шаблон");
                List<VectorStore.VectorSearchResult> vectorResults = vectorStore.search(queryEmbedding, 20);
                
                System.out.println("\nВсе расстояния (полная точность):");
                for (VectorStore.VectorSearchResult r : vectorResults) {
                    System.out.printf("chunk %d: distance = %.10f — %s%n", 
                            r.chunkId(), r.distance(), truncate(r.text(), 60));
                }
                
                // Check for identical distances
                System.out.println("\nПроверка одинаковых расстояний:");
                for (int i = 0; i < vectorResults.size(); i++) {
                    for (int j = i + 1; j < vectorResults.size(); j++) {
                        if (vectorResults.get(i).distance() == vectorResults.get(j).distance()) {
                            System.out.printf("chunk %d и chunk %d имеют одинаковое расстояние: %.10f%n",
                                    vectorResults.get(i).chunkId(),
                                    vectorResults.get(j).chunkId(),
                                    vectorResults.get(i).distance());
                        }
                    }
                }
            }
        }
    }
    
    private String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen - 3) + "...";
    }
}

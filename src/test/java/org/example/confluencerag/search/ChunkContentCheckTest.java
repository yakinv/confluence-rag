package org.example.confluencerag.search;

import org.example.confluencerag.storage.SqliteStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * Проверка содержимого chunks с одинаковыми расстояниями.
 */
@Tag("local-index")
class ChunkContentCheckTest {

    private static final String DLL_PATH = "models/sqlite-vec/vec0.dll";

    @Test
    void checkChunkContent() throws Exception {
        Assumptions.assumeTrue(Files.exists(Path.of(DLL_PATH)) && Files.exists(Path.of("data/index.db")),
                "Локальная БД или sqlite-vec не найдены — тест пропускается");

        String dbPath = "data/index.db";
        
        try (SqliteStore store = new SqliteStore(dbPath, DLL_PATH)) {
            Connection conn = store.getConnection();
            Statement st = conn.createStatement();
            
            int[] chunkIds = {118, 97, 89, 46, 30, 102, 14, 110, 22, 115, 94, 86, 79, 72, 65, 58};
            
            System.out.println("Содержимое chunks с одинаковыми расстояниями:");
            System.out.println("=".repeat(80));
            
            for (int id : chunkIds) {
                ResultSet rs = st.executeQuery(
                        "SELECT c.chunk_id, p.title, c.heading_path, c.text FROM chunks c JOIN pages p ON p.page_id = c.page_id WHERE c.chunk_id = " + id);
                if (rs.next()) {
                    System.out.printf("\nchunk %d (%s):%n", id, rs.getString(2));
                    System.out.printf("  heading: %s%n", rs.getString(3) != null ? rs.getString(3) : "(null)");
                    String text = rs.getString(4);
                    System.out.printf("  text: %s%n", text.length() > 150 ? text.substring(0, 150) + "..." : text);
                }
                rs.close();
            }
        }
    }
}

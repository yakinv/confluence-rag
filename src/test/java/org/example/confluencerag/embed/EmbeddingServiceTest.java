package org.example.confluencerag.embed;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Тесты для EmbeddingService.
 */
class EmbeddingServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldThrowOnMissingModelFile() {
        Path missingModel = tempDir.resolve("nonexistent.onnx");
        Path missingTokenizer = tempDir.resolve("nonexistent.json");

        IOException exception = assertThrows(IOException.class, () -> {
            EmbeddingService.load(missingModel, missingTokenizer);
        });

        assertTrue(exception.getMessage().contains("not found"));
    }

    @Test
    void shouldThrowOnMissingTokenizerFile() throws IOException {
        Path modelFile = tempDir.resolve("model.onnx");
        Files.createFile(modelFile);

        Path missingTokenizer = tempDir.resolve("nonexistent.json");

        IOException exception = assertThrows(IOException.class, () -> {
            EmbeddingService.load(modelFile, missingTokenizer);
        });

        assertTrue(exception.getMessage().contains("not found"));
    }

    // --- Интеграционные тесты с реальной моделью ---

    private EmbeddingService loadTestService() throws IOException {
        Path modelDir = Path.of("models/multilingual-e5-small-int8");
        if (!Files.exists(modelDir.resolve("model_int8.onnx"))) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Model not found, skipping integration test");
        }
        Path modelPath = modelDir.resolve("model_int8.onnx");
        Path tokenizerPath = modelDir.resolve("tokenizer.json");
        return EmbeddingService.load(modelPath, tokenizerPath);
    }

    @Test
    void shouldEmbedRussianText() {
        try (EmbeddingService service = loadTestService()) {
            float[] embedding = service.embedDocument("Это тестовый текст на русском языке для проверки работы модели");

            assertNotNull(embedding);
            assertEquals(service.getEmbeddingDimension(), embedding.length);

            for (float v : embedding) {
                assertTrue(Float.isFinite(v), "Embedding value must be finite, got: " + v);
            }
        } catch (IOException e) {
            fail("Failed to load model: " + e.getMessage());
        }
    }

    @Test
    void shouldEmbedEnglishText() {
        try (EmbeddingService service = loadTestService()) {
            float[] embedding = service.embedDocument("This is a test text in English for model verification");

            assertNotNull(embedding);
            assertEquals(service.getEmbeddingDimension(), embedding.length);

            for (float v : embedding) {
                assertTrue(Float.isFinite(v), "Embedding value must be finite, got: " + v);
            }
        } catch (IOException e) {
            fail("Failed to load model: " + e.getMessage());
        }
    }

    @Test
    void shouldEmbedQuery() {
        try (EmbeddingService service = loadTestService()) {
            float[] embedding = service.embedQuery("how to configure Confluence Data Center");

            assertNotNull(embedding);
            assertEquals(service.getEmbeddingDimension(), embedding.length);

            for (float v : embedding) {
                assertTrue(Float.isFinite(v), "Embedding value must be finite, got: " + v);
            }
        } catch (IOException e) {
            fail("Failed to load model: " + e.getMessage());
        }
    }

    @Test
    void shouldProduceNormalizedVector() {
        try (EmbeddingService service = loadTestService()) {
            float[] embedding = service.embedDocument("Test text for normalization check");

            float norm = 0f;
            for (float v : embedding) {
                norm += v * v;
            }
            norm = (float) Math.sqrt(norm);

            assertTrue(Math.abs(norm - 1.0f) < 0.01f,
                    "Vector should be L2 normalized, but norm = " + norm);
        } catch (IOException e) {
            fail("Failed to load model: " + e.getMessage());
        }
    }

    @Test
    void shouldBeReproducible() {
        try (EmbeddingService service = loadTestService()) {
            String text = "Reproducibility test text for embeddings";

            float[] embedding1 = service.embedDocument(text);
            float[] embedding2 = service.embedDocument(text);

            assertEquals(embedding1.length, embedding2.length);
            for (int i = 0; i < embedding1.length; i++) {
                assertEquals(embedding1[i], embedding2[i], 1e-5f,
                        "Embeddings should be reproducible at index " + i);
            }
        } catch (IOException e) {
            fail("Failed to load model: " + e.getMessage());
        }
    }

    @Test
    void shouldHaveExpectedDimension() {
        try (EmbeddingService service = loadTestService()) {
            assertEquals(384, service.getEmbeddingDimension(),
                    "multilingual-e5-small should have 384 dimensions");
        } catch (IOException e) {
            fail("Failed to load model: " + e.getMessage());
        }
    }

    @Test
    void shouldThrowOnEmptyText() {
        try (EmbeddingService service = loadTestService()) {
            assertThrows(IllegalArgumentException.class, () -> service.embedDocument(""));
            assertThrows(IllegalArgumentException.class, () -> service.embedDocument("   "));
            assertThrows(IllegalArgumentException.class, () -> service.embedDocument(null));
        } catch (IOException e) {
            fail("Failed to load model: " + e.getMessage());
        }
    }

    @Test
    void inferenceFailureUsesEmbeddingException() {
        try (EmbeddingService service = loadTestService()) {
            service.close();

            EmbeddingException error = assertThrows(EmbeddingException.class,
                    () -> service.embedDocument("inference after session close"));

            assertNotNull(error.getCause(), "исходная ошибка ONNX должна сохраняться как cause");
        } catch (IOException e) {
            fail("Failed to load model: " + e.getMessage());
        }
    }
}

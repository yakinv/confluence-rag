package org.example.confluencerag.embed;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.OrtSession.Result;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Сервис для получения embeddings текста через ONNX Runtime.
 * Использует модель multilingual-e5-small INT8.
 *
 * <p>Для документов используется префикс "passage: ",
 * для поисковых запросов — "query: ".
 *
 * <p>Pooling: mean pooling с учётом attention mask.
 * Нормализация: L2.
 */
public final class EmbeddingService implements AutoCloseable {

    private static final String PASSAGE_PREFIX = "passage: ";
    private static final String QUERY_PREFIX = "query: ";

    private final OrtEnvironment env;
    private final OrtSession session;
    private final UnigramTokenizer tokenizer;
    private final int embeddingDimension;
    private final int maxSequenceLength;

    private EmbeddingService(OrtEnvironment env, OrtSession session, UnigramTokenizer tokenizer,
                             int embeddingDimension, int maxSequenceLength) {
        this.env = env;
        this.session = session;
        this.tokenizer = tokenizer;
        this.embeddingDimension = embeddingDimension;
        this.maxSequenceLength = maxSequenceLength;
    }

    /**
     * Загружает модель и токенизатор.
     *
     * @param modelPath путь к ONNX-модели
     * @param tokenizerPath путь к tokenizer.json
     * @return экземпляр EmbeddingService
     */
    public static EmbeddingService load(Path modelPath, Path tokenizerPath) throws IOException {
        if (!Files.exists(modelPath)) {
            throw new IOException("Model file not found: " + modelPath);
        }
        if (!Files.exists(tokenizerPath)) {
            throw new IOException("Tokenizer file not found: " + tokenizerPath);
        }

        try {
            OrtEnvironment env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions options = new OrtSession.SessionOptions();
            options.setIntraOpNumThreads(4);
            options.setInterOpNumThreads(2);

            OrtSession session = env.createSession(modelPath.toString(), options);

            UnigramTokenizer tokenizer = UnigramTokenizer.load(tokenizerPath);

            int embeddingDimension = determineEmbeddingDimension(session);
            int maxSequenceLength = 512; // стандарт для e5-small

            return new EmbeddingService(env, session, tokenizer, embeddingDimension, maxSequenceLength);
        } catch (ai.onnxruntime.OrtException e) {
            throw new IOException("Failed to load ONNX model: " + e.getMessage(), e);
        }
    }

    private static int determineEmbeddingDimension(OrtSession session) {
        // multilingual-e5-small имеет размерность 384
        // Можно определить по выходу модели, но для простоты используем известное значение
        return 384;
    }

    /**
     * Получает embedding для индексируемого фрагмента (документа).
     */
    public float[] embedDocument(String text) {
        return embed(text, PASSAGE_PREFIX);
    }

    /**
     * Получает embedding для поискового запроса.
     */
    public float[] embedQuery(String text) {
        return embed(text, QUERY_PREFIX);
    }

    private float[] embed(String text, String prefix) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Text must not be null or blank");
        }

        String prefixedText = prefix + text;
        List<Integer> tokenIds = tokenizer.encode(prefixedText);

        if (tokenIds.isEmpty()) {
            throw new IllegalArgumentException("Failed to tokenize text: no tokens produced");
        }

        // Ограничиваем длину до maxSequenceLength
        if (tokenIds.size() > maxSequenceLength) {
            tokenIds = tokenIds.subList(0, maxSequenceLength);
        }

        int seqLen = tokenIds.size();
        long[] shape = {1, seqLen};

        // Создаём input tensors используя LongBuffer
        java.nio.LongBuffer inputIdsBuffer = java.nio.LongBuffer.allocate(seqLen);
        for (Integer id : tokenIds) {
            inputIdsBuffer.put(id.longValue());
        }
        inputIdsBuffer.rewind();

        java.nio.LongBuffer attentionMaskBuffer = java.nio.LongBuffer.allocate(seqLen);
        for (int i = 0; i < seqLen; i++) {
            attentionMaskBuffer.put(1L);
        }
        attentionMaskBuffer.rewind();

        java.nio.LongBuffer tokenTypeIdsBuffer = java.nio.LongBuffer.allocate(seqLen);
        // все 0 для одного сегмента — буфер уже заполнен нулями
        tokenTypeIdsBuffer.rewind();

        try {
            OnnxTensor inputIdsTensor = OnnxTensor.createTensor(env, inputIdsBuffer, shape);
            OnnxTensor attentionMaskTensor = OnnxTensor.createTensor(env, attentionMaskBuffer, shape);
            OnnxTensor tokenTypeIdsTensor = OnnxTensor.createTensor(env, tokenTypeIdsBuffer, shape);

            Map<String, OnnxTensor> inputs = Map.of(
                    "input_ids", inputIdsTensor,
                    "attention_mask", attentionMaskTensor,
                    "token_type_ids", tokenTypeIdsTensor
            );

            try (Result result = session.run(inputs)) {
                // Получаем last_hidden_state: [1, seq_len, hidden_size]
                OnnxTensor outputTensor = (OnnxTensor) result.get(0);
                float[][][] output = (float[][][]) outputTensor.getValue();

                // Mean pooling: все токены валидны (attention_mask = 1)
                long[] attentionMask = new long[seqLen];
                java.util.Arrays.fill(attentionMask, 1L);
                float[] pooled = meanPooling(output[0], attentionMask);

                // L2 нормализация
                float[] normalized = l2Normalize(pooled);

                return normalized;
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to compute embedding", e);
        }
    }

    /**
     * Mean pooling: усреднение по последним скрытым состояниям с учётом attention mask.
     */
    private float[] meanPooling(float[][] hiddenStates, long[] attentionMask) {
        int seqLen = hiddenStates.length;
        int hiddenSize = hiddenStates[0].length;

        float[] sum = new float[hiddenSize];
        int maskSum = 0;

        for (int i = 0; i < seqLen; i++) {
            if (attentionMask[i] == 1) {
                maskSum++;
                for (int j = 0; j < hiddenSize; j++) {
                    sum[j] += hiddenStates[i][j];
                }
            }
        }

        if (maskSum == 0) {
            throw new IllegalStateException("All tokens are masked");
        }

        for (int j = 0; j < hiddenSize; j++) {
            sum[j] /= maskSum;
        }

        return sum;
    }

    /**
     * L2 нормализация вектора.
     */
    private float[] l2Normalize(float[] vector) {
        float norm = 0f;
        for (float v : vector) {
            norm += v * v;
        }
        norm = (float) Math.sqrt(norm);

        if (norm == 0f) {
            return vector;
        }

        float[] normalized = new float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            normalized[i] = vector[i] / norm;
        }
        return normalized;
    }

    public int getEmbeddingDimension() {
        return embeddingDimension;
    }

    public int getMaxSequenceLength() {
        return maxSequenceLength;
    }

    @Override
    public void close() {
        try {
            session.close();
        } catch (Exception e) {
            // ignore
        }
    }
}

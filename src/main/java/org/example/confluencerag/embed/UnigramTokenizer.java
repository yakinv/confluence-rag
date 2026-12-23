package org.example.confluencerag.embed;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Unigram-токенизатор для SentencePiece (XLMRobertaTokenizer).
 *
 * Реализует:
 * - Metaspace pre-tokenization (замена не-алфавитно-цифровых символов на U+2581)
 * - Viterbi-алгоритм для поиска наиболее вероятной последовательности токенов
 * - BOS/EOS токены
 * - Обработку специальных токенов
 */
public class UnigramTokenizer {

    private static final char METASPACE = '\u2581'; // ▁

    private final Map<String, Integer> tokenToId;
    private final Map<Integer, String> idToToken;
    private final Map<String, Double> tokenToScore;
    private final int unkId;
    private final int bosId;
    private final int eosId;
    private final int maxSequenceLength;

    private UnigramTokenizer(Map<String, Integer> tokenToId, Map<Integer, String> idToToken,
                             Map<String, Double> tokenToScore, int unkId, int bosId, int eosId,
                             int maxSequenceLength) {
        this.tokenToId = tokenToId;
        this.idToToken = idToToken;
        this.tokenToScore = tokenToScore;
        this.unkId = unkId;
        this.bosId = bosId;
        this.eosId = eosId;
        this.maxSequenceLength = maxSequenceLength;
    }

    public static UnigramTokenizer load(Path tokenizerJsonPath) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode root = mapper.readTree(Files.readAllBytes(tokenizerJsonPath));

        JsonNode model = root.get("model");
        int unkId = model.has("unk_id") ? model.get("unk_id").asInt() : 3;
        int maxSeqLen = 512;

        // Читаем vocab: массив [token, score] пар
        JsonNode vocab = model.get("vocab");
        Map<String, Integer> tokenToId = new HashMap<>();
        Map<Integer, String> idToToken = new HashMap<>();
        Map<String, Double> tokenToScore = new HashMap<>();

        for (int i = 0; i < vocab.size(); i++) {
            JsonNode entry = vocab.get(i);
            String token = entry.get(0).asText();
            double score = entry.get(1).asDouble();
            tokenToId.put(token, i);
            idToToken.put(i, token);
            tokenToScore.put(token, score);
        }

        // BOS/EOS из added_tokens
        int bosId = 0;  // <s>
        int eosId = 2;  // </s>

        if (root.has("added_tokens")) {
            for (JsonNode token : root.get("added_tokens")) {
                String content = token.get("content").asText();
                int id = token.get("id").asInt();
                if ("<s>".equals(content)) bosId = id;
                if ("</s>".equals(content)) eosId = id;
            }
        }

        return new UnigramTokenizer(tokenToId, idToToken, tokenToScore, unkId, bosId, eosId, maxSeqLen);
    }

    /**
     * Токенизирует текст и возвращает список token IDs.
     * Включает BOS/EOS токены.
     */
    public List<Integer> encode(String text) {
        if (text == null || text.isEmpty()) {
            return List.of(bosId, eosId);
        }

        // 1. Обработка специальных токенов
        // Если текст содержит спец-токены, обрабатываем их отдельно
        List<Integer> result = new ArrayList<>();
        result.add(bosId);

        // Разбиваем текст на части, разделяя спец-токены
        String[] parts = splitBySpecialTokens(text);
        for (String part : parts) {
            // Убираем пробелы по краям
            String trimmed = part.trim();
            if (trimmed.isEmpty()) continue;

            // Проверяем, является ли часть спец-токеном
            Integer specialId = tokenToId.get(trimmed);
            if (specialId != null && isSpecialToken(trimmed)) {
                result.add(specialId);
            } else {
                // 2. Pre-tokenization: Metaspace
                String preTokenized = metaspacePreTokenize(trimmed);
                // 3. Viterbi-алгоритм
                List<Integer> tokenIds = viterbiTokenize(preTokenized);
                result.addAll(tokenIds);
            }
        }

        result.add(eosId);

        return result;
    }

    /**
     * Разбивает текст на части по специальным токенам.
     */
    private String[] splitBySpecialTokens(String text) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        
        // Специальные токены для поиска
        String[] specialTokens = {"<s>", "</s>", "<pad>", "<unk>", "<mask>"};
        
        while (start < text.length()) {
            boolean found = false;
            for (String special : specialTokens) {
                int idx = text.indexOf(special, start);
                if (idx != -1 && (start == 0 || idx == start || 
                    (idx > start && (text.charAt(idx - 1) == ' ' || text.charAt(idx) == ' ')))) {
                    // Добавляем часть до спец-токена
                    if (idx > start) {
                        parts.add(text.substring(start, idx));
                    }
                    // Добавляем сам спец-токен
                    parts.add(special);
                    start = idx + special.length();
                    found = true;
                    break;
                }
            }
            if (!found) {
                parts.add(text.substring(start));
                break;
            }
        }
        
        return parts.toArray(new String[0]);
    }

    /**
     * Проверяет, является ли токен специальным.
     */
    private boolean isSpecialToken(String token) {
        return "<s>".equals(token) || "</s>".equals(token) || "<pad>".equals(token) 
            || "<unk>".equals(token) || "<mask>".equals(token);
    }

    /**
     * Metaspace pre-tokenization: заменяет пробелы и переносы строк на U+2581.
     * Пунктуация и другие символы остаются как есть.
     * Добавляет U+2581 в начале текста (перед первым словом).
     * Схлопывает множественные пробелы в один U+2581.
     */
    private String metaspacePreTokenize(String text) {
        StringBuilder sb = new StringBuilder(text.length() + 1);
        // Добавляем metaspace в начале (указывает на начало предложения)
        sb.append(METASPACE);
        boolean lastWasWhitespace = true; // начинаем с "whitespace" чтобы первый символ не добавил лишний
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isWhitespace(c)) {
                if (!lastWasWhitespace) {
                    sb.append(METASPACE);
                    lastWasWhitespace = true;
                }
            } else {
                sb.append(c);
                lastWasWhitespace = false;
            }
        }
        return sb.toString();
    }

    private boolean isWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == '\u00A0';
    }

    /**
     * Viterbi-алгоритм для Unigram-токенизации.
     * Находит наиболее вероятную последовательность токенов для данной строки.
     */
    private List<Integer> viterbiTokenize(String text) {
        int n = text.length();
        if (n == 0) return List.of();

        // dp[i] = максимальная лог-вероятность для префикса text[0..i)
        // back[i] = индекс предыдущей позиции для восстановления пути
        double[] dp = new double[n + 1];
        int[] back = new int[n + 1];
        Arrays.fill(dp, Double.NEGATIVE_INFINITY);
        dp[0] = 0.0;

        for (int i = 0; i < n; i++) {
            if (dp[i] == Double.NEGATIVE_INFINITY) continue;

            // Пробуем все возможные токены, начинающиеся с позиции i
            for (int len = 1; len <= n - i; len++) {
                String sub = text.substring(i, i + len);
                Double score = tokenToScore.get(sub);

                if (score != null) {
                    double newScore = dp[i] + score;
                    if (newScore > dp[i + len]) {
                        dp[i + len] = newScore;
                        back[i + len] = i;
                    }
                }

                // Ограничиваем длину токена
                if (len > 100) break;
            }
        }

        // Если не удалось токенизировать — возвращаем UNK для каждого символа
        if (dp[n] == Double.NEGATIVE_INFINITY) {
            List<Integer> result = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                result.add(unkId);
            }
            return result;
        }

        // Восстанавливаем путь
        List<Integer> result = new ArrayList<>();
        int pos = n;
        while (pos > 0) {
            int prev = back[pos];
            String token = text.substring(prev, pos);
            Integer id = tokenToId.get(token);
            if (id == null) id = unkId;
            result.add(id);
            pos = prev;
        }
        Collections.reverse(result);

        return result;
    }

    public int getUnkId() {
        return unkId;
    }

    public int getBosId() {
        return bosId;
    }

    public int getEosId() {
        return eosId;
    }

    public int getMaxSequenceLength() {
        return maxSequenceLength;
    }

    public int getVocabSize() {
        return tokenToId.size();
    }

    public String decodeToken(int id) {
        return idToToken.getOrDefault(id, "<unk>");
    }
}

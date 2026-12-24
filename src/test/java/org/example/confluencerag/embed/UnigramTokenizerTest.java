package org.example.confluencerag.embed;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Тесты для UnigramTokenizer.
 * Проверяет совпадение token IDs с эталонной реализацией (Hugging Face transformers).
 */
class UnigramTokenizerTest {

    private static UnigramTokenizer tokenizer;

    @BeforeAll
    static void setup() throws IOException {
        Path tokenizerPath = Path.of("models/multilingual-e5-small-int8/tokenizer.json");
        Assumptions.assumeTrue(Files.exists(tokenizerPath),
                "Tokenizer file not found: " + tokenizerPath);
        tokenizer = UnigramTokenizer.load(tokenizerPath);
    }

    @Test
    void shouldTokenizeRussianText() {
        List<Integer> ids = tokenizer.encode("Это тестовый текст на русском языке");

        // Эталон: [0, 4619, 142281, 4018, 13587, 29, 199907, 121971, 2]
        List<Integer> expected = List.of(0, 4619, 142281, 4018, 13587, 29, 199907, 121971, 2);

        assertEquals(expected, ids, "Russian text tokenization should match reference");
    }

    @Test
    void shouldTokenizeEnglishText() {
        List<Integer> ids = tokenizer.encode("This is a test text in English");

        // Эталон: [0, 3293, 83, 10, 3034, 7986, 23, 14941, 2]
        List<Integer> expected = List.of(0, 3293, 83, 10, 3034, 7986, 23, 14941, 2);

        assertEquals(expected, ids, "English text tokenization should match reference");
    }

    @Test
    void shouldTokenizeChineseText() {
        List<Integer> ids = tokenizer.encode("这是一个测试文本");

        // Эталон: [0, 6, 100013, 49125, 189061, 2]
        List<Integer> expected = List.of(0, 6, 100013, 49125, 189061, 2);

        assertEquals(expected, ids, "Chinese text tokenization should match reference");
    }

    @Test
    void shouldTokenizeMixedText() {
        List<Integer> ids = tokenizer.encode("Hello мир world тест");

        // Эталон: [0, 35378, 11373, 8999, 15930, 2]
        List<Integer> expected = List.of(0, 35378, 11373, 8999, 15930, 2);

        assertEquals(expected, ids, "Mixed text tokenization should match reference");
    }

    @Test
    void shouldTokenizeNumbers() {
        List<Integer> ids = tokenizer.encode("123 456 789");

        // Эталон: [0, 37638, 6, 121317, 6, 153781, 2]
        List<Integer> expected = List.of(0, 37638, 6, 121317, 6, 153781, 2);

        assertEquals(expected, ids, "Numbers tokenization should match reference");
    }

    @Test
    void shouldTokenizePunctuation() {
        List<Integer> ids = tokenizer.encode("Hello, world! How are you?");

        // Эталон: [0, 35378, 4, 8999, 38, 11249, 621, 398, 32, 2]
        List<Integer> expected = List.of(0, 35378, 4, 8999, 38, 11249, 621, 398, 32, 2);

        assertEquals(expected, ids, "Punctuation tokenization should match reference");
    }

    @Test
    void shouldTokenizeUrl() {
        List<Integer> ids = tokenizer.encode("https://example.com/path?query=test");

        // Эталон: [0, 3975, 696, 3355, 11, 33209, 5, 277, 64, 128405, ...]
        // Проверяем только первые 10 токенов
        List<Integer> expectedFirst10 = List.of(0, 3975, 696, 3355, 11, 33209, 5, 277, 64, 128405);

        assertTrue(ids.size() >= 10, "URL should produce at least 10 tokens");
        assertEquals(expectedFirst10, ids.subList(0, 10), "URL tokenization should match reference (first 10)");
    }

    @Test
    void shouldCollapseMultipleSpaces() {
        List<Integer> ids = tokenizer.encode("Hello   world\n\nNew line");

        // Эталон: [0, 35378, 8999, 2356, 13315, 2]
        List<Integer> expected = List.of(0, 35378, 8999, 2356, 13315, 2);

        assertEquals(expected, ids, "Multiple spaces should be collapsed");
    }

    @Test
    void shouldHandleSpecialTokens() {
        List<Integer> ids = tokenizer.encode("test <s> </s> <pad>");

        // Эталон: [0, 3034, 0, 2, 1, 2]
        List<Integer> expected = List.of(0, 3034, 0, 2, 1, 2);

        assertEquals(expected, ids, "Special tokens should be handled correctly");
    }

    @Test
    void shouldHandleLongText() {
        String longText = "word ".repeat(600);
        List<Integer> ids = tokenizer.encode(longText);

        // Должно быть 602 токена (600 "word" + BOS + EOS)
        assertEquals(602, ids.size(), "Long text should produce 602 tokens");
        assertEquals(0, ids.get(0), "First token should be BOS");
        assertEquals(2, ids.get(ids.size() - 1), "Last token should be EOS");
    }

    @Test
    void shouldHandleEmptyText() {
        List<Integer> ids = tokenizer.encode("");

        // Пустой текст: только BOS и EOS
        assertEquals(List.of(0, 2), ids, "Empty text should produce only BOS and EOS");
    }

    @Test
    void shouldHandleNullText() {
        List<Integer> ids = tokenizer.encode(null);

        // Null текст: только BOS и EOS
        assertEquals(List.of(0, 2), ids, "Null text should produce only BOS and EOS");
    }

    @Test
    void shouldHaveCorrectSpecialTokenIds() {
        assertEquals(0, tokenizer.getBosId(), "BOS token ID should be 0");
        assertEquals(2, tokenizer.getEosId(), "EOS token ID should be 2");
        assertEquals(3, tokenizer.getUnkId(), "UNK token ID should be 3");
    }

    @Test
    void shouldHaveCorrectVocabSize() {
        assertEquals(250002, tokenizer.getVocabSize(), "Vocab size should be 250002");
    }
}

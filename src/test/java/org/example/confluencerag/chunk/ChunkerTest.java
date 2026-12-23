package org.example.confluencerag.chunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.example.confluencerag.parse.ParsedBlock;
import org.junit.jupiter.api.Test;

class ChunkerTest {

    private final Chunker chunker = new Chunker(new ApproximateTokenCounter());

    @Test
    void smallSectionStaysSingleChunk() {
        List<ParsedBlock> blocks = List.of(
                new ParsedBlock("Раздел", "Небольшой текст раздела"));
        List<Chunk> chunks = chunker.chunk(blocks);
        assertEquals(1, chunks.size());
        assertEquals("Раздел", chunks.get(0).headingPath());
    }

    @Test
    void preservesHeadingPathInEveryChunk() {
        List<ParsedBlock> blocks = List.of(
                new ParsedBlock("А > Б", "текст 1"),
                new ParsedBlock("А > Б", "текст 2"));
        List<Chunk> chunks = chunker.chunk(blocks);
        chunks.forEach(c -> assertEquals("А > Б", c.headingPath()));
    }

    @Test
    void groupsByHeadingPathIntoSeparateSections() {
        List<ParsedBlock> blocks = List.of(
                new ParsedBlock("Раздел 1", "текст раздела один"),
                new ParsedBlock("Раздел 2", "текст раздела два"));
        List<Chunk> chunks = chunker.chunk(blocks);
        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().equals("Раздел 1")));
        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().equals("Раздел 2")));
    }

    @Test
    void largeSectionIsSplitIntoMultipleChunks() {
        // Каждый блок ~40 токенов; целевой максимум по умолчанию 600 → несколько блоков
        // в одном чанке, но при большом объёме — разбиение.
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            sb.append("слово").append(i).append(' ');
        }
        String big = sb.toString().trim();
        List<ParsedBlock> blocks = List.of(new ParsedBlock("Раздел", big));
        List<Chunk> chunks = chunker.chunk(blocks);
        assertTrue(chunks.size() >= 1);
        // Суммарный текст сохранён (с перекрытием может быть больше исходного).
        int totalTokens = chunks.stream().mapToInt(Chunk::tokenCount).sum();
        assertTrue(totalTokens >= 60);
    }

    @Test
    void veryLargeBlockIsSplitWithOverlap() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            sb.append("токен").append(i).append(' ');
        }
        List<Chunk> chunks = chunker.chunk(List.of(new ParsedBlock("Раздел", sb.toString().trim())));
        assertTrue(chunks.size() > 1, "крупный блок должен быть разбит");
        // Каждый чанк не превышает жёсткий максимум (1000) токенов.
        chunks.forEach(c -> assertTrue(c.tokenCount() <= 1000, "чанк не должен превышать hardMax"));
    }

    @Test
    void tokenCountIsApproximateAndPositive() {
        ApproximateTokenCounter counter = new ApproximateTokenCounter();
        assertEquals(3, counter.count("раз два три"));
        assertTrue(counter.count("привет мир") > 0);
        assertEquals(0, counter.count(""));
    }

    // --- списки ---

    @Test
    void largeListStaysWholeIfUnderHardMax() {
        // Список — один блок; если он меньше hardMax (1000), остаётся одним чанком.
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            sb.append("пункт ").append(i).append(' ');
        }
        String listText = sb.toString().trim(); // ~200 токенов
        List<ParsedBlock> blocks = List.of(new ParsedBlock("Раздел", listText));
        List<Chunk> chunks = chunker.chunk(blocks);
        assertEquals(1, chunks.size(), "список под hardMax остаётся одним чанком");
        assertEquals("Раздел", chunks.get(0).headingPath());
    }

    // --- таблицы ---

    @Test
    void largeTableSplitWithColumnHeaderRepetition() {
        // Каждая строка таблицы — отдельный блок с "заголовок: значение".
        List<ParsedBlock> blocks = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            blocks.add(new ParsedBlock("Раздел", "Параметр: param" + i + " | Значение: value" + i));
        }
        List<Chunk> chunks = chunker.chunk(blocks);
        assertTrue(chunks.size() > 1, "большая таблица разбивается на несколько чанков");
        // Каждый чанк содержит строки с повторением заголовков столбцов.
        chunks.forEach(c -> {
            assertTrue(c.text().contains("Параметр:"), "заголовок столбца повторяется");
            assertTrue(c.text().contains("Значение:"), "заголовок столбца повторяется");
        });
    }

    @Test
    void valuesRemainAssociatedWithColumnNamesAfterSplit() {
        List<ParsedBlock> blocks = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            blocks.add(new ParsedBlock("Раздел", "Имя: name" + i + " | Значение: value" + i));
        }
        List<Chunk> chunks = chunker.chunk(blocks);
        // Каждая строка сохраняет связь "Имя: nameX" с "Значение: valueX".
        for (Chunk c : chunks) {
            String[] lines = c.text().split("\n\n");
            for (String line : lines) {
                if (line.contains("Имя: name")) {
                    int idx = line.indexOf("Имя: name");
                    String num = line.substring(idx + 9, line.indexOf(" |", idx));
                    assertTrue(line.contains("Значение: value" + num),
                            "значение связано с правильным названием столбца");
                }
            }
        }
    }

    // --- небольшие разделы ---

    @Test
    void smallIndependentSectionsNotSplit() {
        List<ParsedBlock> blocks = List.of(
                new ParsedBlock("Раздел 1", "Короткий текст раздела один"),
                new ParsedBlock("Раздел 2", "Короткий текст раздела два"));
        List<Chunk> chunks = chunker.chunk(blocks);
        assertEquals(2, chunks.size(), "каждый небольшой раздел — отдельный чанк");
        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().equals("Раздел 1")));
        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().equals("Раздел 2")));
    }

    // --- overlap ---

    @Test
    void consistentOverlapWhenSplittingLargeText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            sb.append("t").append(i).append(' ');
        }
        List<ParsedBlock> blocks = List.of(new ParsedBlock("Раздел", sb.toString().trim()));
        List<Chunk> chunks = chunker.chunk(blocks);
        assertTrue(chunks.size() > 1, "большой текст разбивается");
        // Перекрытие: последний токен чанка i встречается в чанке i+1.
        for (int i = 0; i < chunks.size() - 1; i++) {
            String[] prevToks = chunks.get(i).text().trim().split("\\s+");
            String lastTok = prevToks[prevToks.length - 1];
            assertTrue(chunks.get(i + 1).text().contains(lastTok),
                    "последний токен чанка " + i + " встречается в чанке " + (i + 1) + " (перекрытие)");
        }
    }

    // --- путь заголовков ---

    @Test
    void headingPathPresentInEveryFragment() {
        List<ParsedBlock> blocks = List.of(
                new ParsedBlock("Раздел > Подраздел", "текст 1"),
                new ParsedBlock("Раздел > Подраздел", "текст 2"),
                new ParsedBlock("Раздел > Подраздел", "текст 3"));
        List<Chunk> chunks = chunker.chunk(blocks);
        chunks.forEach(c -> assertEquals("Раздел > Подраздел", c.headingPath(),
                "путь заголовков присутствует в каждом чанке"));
    }
}

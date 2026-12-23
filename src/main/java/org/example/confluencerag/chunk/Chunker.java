package org.example.confluencerag.chunk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.example.confluencerag.parse.ParsedBlock;

/**
 * Формирует поисковые фрагменты из блоков, извлечённых парсером.
 *
 * <p>Правила: блоки группируются по пути заголовков (смысловые разделы); внутри
 * раздела накапливаются блоки до целевого размера (по умолчанию до 600 токенов);
 * небольшие разделы не дробятся; крупные блоки (до 1000 токенов) разбиваются с
 * перекрытием; путь заголовков сохраняется в каждом фрагменте.
 */
public final class Chunker {

    private final TokenCounter tokens;
    private final int targetMax;
    private final int hardMax;
    private final int overlap;

    public Chunker(TokenCounter tokens) {
        this(tokens, 600, 1000, 100);
    }

    public Chunker(TokenCounter tokens, int targetMax, int hardMax, int overlap) {
        this.tokens = tokens;
        this.targetMax = targetMax;
        this.hardMax = hardMax;
        this.overlap = overlap;
    }

    public List<Chunk> chunk(List<ParsedBlock> blocks) {
        List<Chunk> out = new ArrayList<>();
        for (List<ParsedBlock> section : groupByHeadingPath(blocks)) {
            chunkSection(section, out);
        }
        return out;
    }

    private void chunkSection(List<ParsedBlock> section, List<Chunk> out) {
        String path = section.isEmpty() ? "" : section.get(0).headingPath();
        List<ParsedBlock> current = new ArrayList<>();
        int currentTokens = 0;
        for (ParsedBlock block : section) {
            int bt = tokens.count(block.text());
            if (bt > hardMax) {
                if (!current.isEmpty()) {
                    emit(current, path, out);
                    current.clear();
                    currentTokens = 0;
                }
                for (String part : splitLarge(block.text(), hardMax, overlap)) {
                    out.add(new Chunk(path, part, tokens.count(part)));
                }
                continue;
            }
            if (currentTokens > 0 && currentTokens + bt > targetMax) {
                emit(current, path, out);
                current.clear();
                currentTokens = 0;
            }
            current.add(block);
            currentTokens += bt;
        }
        if (!current.isEmpty()) {
            emit(current, path, out);
        }
    }

    private void emit(List<ParsedBlock> blocks, String path, List<Chunk> out) {
        StringBuilder text = new StringBuilder();
        int total = 0;
        for (ParsedBlock b : blocks) {
            if (text.length() > 0) {
                text.append("\n\n");
            }
            text.append(b.text());
            total += tokens.count(b.text());
        }
        out.add(new Chunk(path, text.toString(), total));
    }

    private List<String> splitLarge(String text, int hardMax, int overlap) {
        String[] toks = text.trim().split("\\s+");
        List<String> parts = new ArrayList<>();
        int step = hardMax - overlap;
        if (step <= 0) {
            step = 1;
        }
        for (int i = 0; i < toks.length; i += step) {
            int end = Math.min(toks.length, i + hardMax);
            parts.add(String.join(" ", Arrays.copyOfRange(toks, i, end)));
            if (end == toks.length) {
                break;
            }
        }
        return parts;
    }

    private List<List<ParsedBlock>> groupByHeadingPath(List<ParsedBlock> blocks) {
        List<List<ParsedBlock>> sections = new ArrayList<>();
        List<ParsedBlock> current = new ArrayList<>();
        String currentPath = null;
        for (ParsedBlock b : blocks) {
            if (currentPath == null || currentPath.equals(b.headingPath())) {
                current.add(b);
                currentPath = b.headingPath();
            } else {
                sections.add(current);
                current = new ArrayList<>();
                current.add(b);
                currentPath = b.headingPath();
            }
        }
        if (!current.isEmpty()) {
            sections.add(current);
        }
        return sections;
    }
}

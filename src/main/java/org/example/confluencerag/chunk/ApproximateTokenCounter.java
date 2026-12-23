package org.example.confluencerag.chunk;

/**
 * Приближённый подсчёт токенов: число слов по пробельным разделителям плюс число
 * CJK-символов (для которых «слово» по пробелам не имеет смысла).
 *
 * <p>Это намеренно простая оценка, отделённая от будущего точного токенизатора
 * embedding-модели; она достаточна для управления размером фрагментов.
 */
public final class ApproximateTokenCounter implements TokenCounter {

    @Override
    public int count(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int words = 0;
        int cjk = 0;
        boolean inWord = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (isCjk(ch)) {
                cjk++;
            } else if (Character.isWhitespace(ch)) {
                inWord = false;
            } else {
                if (!inWord) {
                    words++;
                    inWord = true;
                }
            }
        }
        return words + cjk;
    }

    private static boolean isCjk(char ch) {
        return (ch >= 0x4E00 && ch <= 0x9FFF)
                || (ch >= 0x3040 && ch <= 0x30FF)
                || (ch >= 0xAC00 && ch <= 0xD7AF);
    }
}

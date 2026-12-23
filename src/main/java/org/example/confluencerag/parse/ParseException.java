package org.example.confluencerag.parse;

/** Ошибка разбора {@code body.storage} (некорректная разметка). */
public class ParseException extends RuntimeException {
    public ParseException(String message, Throwable cause) {
        super(message, cause);
    }
}

package org.example.confluencerag.confluence;

/**
 * Ошибка обращения к Confluence REST API.
 *
 * <p>Низкоуровневые исключения могут содержать URI, заголовки или часть тела
 * ответа. Передаём только безопасное описание и статус.
 */
public class ConfluenceException extends RuntimeException {

    /** HTTP-статус ответа; {@code 0}, если ошибка не связана с HTTP-ответом. */
    private final int httpStatus;

    public ConfluenceException(String message, int httpStatus) {
        super(message);
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }

    /** {@code true}, если сервер ответил {@code 404} (страница отсутствует для целей RAG). */
    public boolean isNotFound() {
        return httpStatus == 404;
    }
}

package org.example.confluencerag.embed;

/** Ошибка выполнения локального инференса embeddings. */
public final class EmbeddingException extends RuntimeException {

    public EmbeddingException(String message, Throwable cause) {
        super(message, cause);
    }
}

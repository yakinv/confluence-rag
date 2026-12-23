package org.example.confluencerag.storage;

/** Ошибка работы с локальным SQLite-хранилищем. */
public class StorageException extends RuntimeException {
    public StorageException(String message) {
        super(message);
    }
    
    public StorageException(String message, Throwable cause) {
        super(message, cause);
    }
}

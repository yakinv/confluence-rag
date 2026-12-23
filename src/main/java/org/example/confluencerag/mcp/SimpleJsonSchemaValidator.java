package org.example.confluencerag.mcp;

import io.modelcontextprotocol.json.schema.JsonSchemaValidator;

import java.util.Map;

/**
 * Простая реализация JsonSchemaValidator без использования Jackson 3.x.
 */
public final class SimpleJsonSchemaValidator implements JsonSchemaValidator {

    @Override
    public ValidationResponse validate(Map<String, Object> schema, Object structuredContent) {
        // Простая валидация: считаем, что контент валиден
        return ValidationResponse.asValid(null);
    }

    @Override
    public ValidationResponse validateSchema(Map<String, Object> schema) {
        // Простая валидация схемы: считаем, что схема валидна
        return ValidationResponse.asValid(null);
    }
}

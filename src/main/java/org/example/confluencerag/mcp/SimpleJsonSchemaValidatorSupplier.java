package org.example.confluencerag.mcp;

import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.json.schema.JsonSchemaValidatorSupplier;

/**
 * Supplier для SimpleJsonSchemaValidator.
 */
public final class SimpleJsonSchemaValidatorSupplier implements JsonSchemaValidatorSupplier {

    private static final SimpleJsonSchemaValidator INSTANCE = new SimpleJsonSchemaValidator();

    @Override
    public JsonSchemaValidator get() {
        return INSTANCE;
    }
}

package org.example.confluencerag.mcp;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.McpJsonMapperSupplier;

/**
 * Supplier для Jackson2McpJsonMapper.
 */
public final class Jackson2McpJsonMapperSupplier implements McpJsonMapperSupplier {

    private static final Jackson2McpJsonMapper INSTANCE = new Jackson2McpJsonMapper();

    @Override
    public McpJsonMapper get() {
        return INSTANCE;
    }
}

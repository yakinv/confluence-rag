package org.example.confluencerag.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;

import java.io.IOException;

/**
 * Реализация McpJsonMapper на основе Jackson 2.x.
 */
public final class Jackson2McpJsonMapper implements McpJsonMapper {

    private final ObjectMapper mapper;

    public Jackson2McpJsonMapper() {
        this.mapper = new ObjectMapper();
    }

    @Override
    public <T> T readValue(String content, Class<T> type) throws IOException {
        try {
            return mapper.readValue(content, type);
        } catch (JsonProcessingException e) {
            throw new IOException(e);
        }
    }

    @Override
    public <T> T readValue(byte[] content, Class<T> type) throws IOException {
        try {
            return mapper.readValue(content, type);
        } catch (JsonProcessingException e) {
            throw new IOException(e);
        }
    }

    @Override
    public <T> T readValue(String content, TypeRef<T> type) throws IOException {
        try {
            return mapper.readValue(content, toTypeReference(type));
        } catch (JsonProcessingException e) {
            throw new IOException(e);
        }
    }

    @Override
    public <T> T readValue(byte[] content, TypeRef<T> type) throws IOException {
        try {
            return mapper.readValue(content, toTypeReference(type));
        } catch (JsonProcessingException e) {
            throw new IOException(e);
        }
    }

    @Override
    public <T> T convertValue(Object fromValue, Class<T> type) {
        return mapper.convertValue(fromValue, type);
    }

    @Override
    public <T> T convertValue(Object fromValue, TypeRef<T> type) {
        return mapper.convertValue(fromValue, toTypeReference(type));
    }

    @Override
    public String writeValueAsString(Object value) throws IOException {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IOException(e);
        }
    }

    @Override
    public byte[] writeValueAsBytes(Object value) throws IOException {
        try {
            return mapper.writeValueAsBytes(value);
        } catch (JsonProcessingException e) {
            throw new IOException(e);
        }
    }

    private <T> TypeReference<T> toTypeReference(TypeRef<T> typeRef) {
        // Создаём TypeReference на основе Type из TypeRef
        java.lang.reflect.Type type = typeRef.getType();
        return new TypeReference<T>() {
            @Override
            public java.lang.reflect.Type getType() {
                return type;
            }
        };
    }
}

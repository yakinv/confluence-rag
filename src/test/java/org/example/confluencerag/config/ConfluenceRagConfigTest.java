package org.example.confluencerag.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Минимальный тест, подтверждающий корректную сборку тестовой инфраструктуры
 * (JUnit 5 + Surefire) и базовое поведение конфигурации.
 */
class ConfluenceRagConfigTest {

    private Map<String, String> validEnv() {
        Map<String, String> env = new HashMap<>();
        env.put(ConfluenceRagConfig.ENV_BASE_URL, "https://confluence.example.com");
        env.put(ConfluenceRagConfig.ENV_TOKEN, "test-token");
        env.put(ConfluenceRagConfig.ENV_SPACE_KEY, "DOC");
        return env;
    }

    @Test
    void readsRequiredValuesAndAppliesDefaultDbPath() {
        ConfluenceRagConfig config = new ConfluenceRagConfig(validEnv());

        assertEquals("https://confluence.example.com", config.getBaseUrl());
        assertEquals("test-token", config.getToken());
        assertEquals("DOC", config.getSpaceKey());
        assertEquals("data/index.db", config.getDbPath());
    }

    @Test
    void usesExplicitDbPathWhenProvided() {
        Map<String, String> env = validEnv();
        env.put(ConfluenceRagConfig.ENV_DB_PATH, "custom/index.db");

        assertEquals("custom/index.db", new ConfluenceRagConfig(env).getDbPath());
    }

    @Test
    void rejectsMissingRequiredValue() {
        Map<String, String> env = validEnv();
        env.remove(ConfluenceRagConfig.ENV_TOKEN);

        assertThrows(ConfluenceRagConfig.ConfigException.class, () -> new ConfluenceRagConfig(env));
    }

    @Test
    void rejectsMissingSpaceKey() {
        Map<String, String> env = validEnv();
        env.remove(ConfluenceRagConfig.ENV_SPACE_KEY);

        assertThrows(ConfluenceRagConfig.ConfigException.class, () -> new ConfluenceRagConfig(env));
    }

    @Test
    void stripsTrailingSlashFromBaseUrl() {
        Map<String, String> env = validEnv();
        env.put(ConfluenceRagConfig.ENV_BASE_URL, "https://confluence.example.com/");

        assertEquals("https://confluence.example.com", new ConfluenceRagConfig(env).getBaseUrl());
    }

    @Test
    void stripsMultipleTrailingSlashesFromBaseUrl() {
        Map<String, String> env = validEnv();
        env.put(ConfluenceRagConfig.ENV_BASE_URL, "https://confluence.example.com///");

        assertEquals("https://confluence.example.com", new ConfluenceRagConfig(env).getBaseUrl());
    }
}

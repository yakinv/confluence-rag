package org.example.confluencerag.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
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
    void emptyRootPagesByDefault() {
        assertTrue(new ConfluenceRagConfig(validEnv()).getRootPageIds().isEmpty());
    }

    @Test
    void parsesRootPageIds() {
        Map<String, String> env = validEnv();
        env.put(ConfluenceRagConfig.ENV_ROOT_PAGES, "101, 202 ,303");

        assertEquals(List.of(101L, 202L, 303L), new ConfluenceRagConfig(env).getRootPageIds());
    }

    @Test
    void blankRootPagesMeansWholeSpace() {
        Map<String, String> env = validEnv();
        env.put(ConfluenceRagConfig.ENV_ROOT_PAGES, "  ");

        assertTrue(new ConfluenceRagConfig(env).getRootPageIds().isEmpty());
    }

    @Test
    void rejectsInvalidRootPageId() {
        Map<String, String> env = validEnv();
        for (String invalid : new String[]{"101,abc", ",,,", ",101", "101,", "101, ,202", "0", "-1"}) {
            env.put(ConfluenceRagConfig.ENV_ROOT_PAGES, invalid);
            assertThrows(ConfluenceRagConfig.ConfigException.class, () -> new ConfluenceRagConfig(env), invalid);
        }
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

    @Test
    void forLocalSearchDoesNotRequireConfluenceVariables() {
        // MCP-сервер и локальный поиск не требуют подключения к Confluence.
        Map<String, String> env = new HashMap<>();
        env.put(ConfluenceRagConfig.ENV_DB_PATH, "custom/index.db");

        ConfluenceRagConfig config = ConfluenceRagConfig.forLocalSearch(env);

        assertEquals("custom/index.db", config.getDbPath());
        assertEquals(ConfluenceRagConfig.DEFAULT_MODEL_DIR, config.getModelDir());
        assertEquals(ConfluenceRagConfig.DEFAULT_SQLITE_VEC_DLL, config.getSqliteVecDll());
    }

    @Test
    void forLocalSearchWorksWithEmptyEnv() {
        ConfluenceRagConfig config = ConfluenceRagConfig.forLocalSearch(new HashMap<>());

        assertEquals(ConfluenceRagConfig.DEFAULT_DB_PATH, config.getDbPath());
        assertTrue(config.getRootPageIds().isEmpty());
    }
}

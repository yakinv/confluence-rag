package org.example.confluencerag.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Конфигурация локального RAG-индекса Confluence.
 *
 * <p>Все значения поступают из переменных окружения (или локальной конфигурации,
 * исключённой из Git). Реальные секреты (PAT) не должны храниться в репозитории.
 *
 * <p>Класс не содержит логики доступа к Confluence: он только читает и
 * валидирует параметры. Подключение, синхронизация и локальный поиск
 * создаются отдельными компонентами приложения.
 */
public final class ConfluenceRagConfig {

    /** Базовый HTTP(S)-URL Confluence Data Center 8.2.3. */
    public static final String ENV_BASE_URL = "CONFLUENCE_BASE_URL";
    /** Personal Access Token; секреты только через окружение/локальную конфигурацию. */
    public static final String ENV_TOKEN = "CONFLUENCE_TOKEN";
    /** Ключ документационного пространства — единственного индексируемого. */
    public static final String ENV_SPACE_KEY = "CONFLUENCE_DOCUMENTATION_SPACE_KEY";
    /** Путь к локальному хранилищу индекса (по умолчанию {@code data/index.db}). */
    public static final String ENV_DB_PATH = "CONFLUENCE_RAG_DB_PATH";
    /** Путь к каталогу с моделью embeddings (по умолчанию {@code models/multilingual-e5-small-int8}). */
    public static final String ENV_MODEL_DIR = "CONFLUENCE_RAG_MODEL_DIR";
    /** Путь к DLL sqlite-vec (по умолчанию {@code models/sqlite-vec/vec0.dll}). */
    public static final String ENV_SQLITE_VEC_DLL = "CONFLUENCE_RAG_SQLITE_VEC_DLL";
    /**
     * Список ID корневых страниц для индексации (через запятую).
     * Пустой или не заданный список — индексируется всё пространство.
     * Корневые страницы обязаны находиться в том же пространстве.
     */
    public static final String ENV_ROOT_PAGES = "CONFLUENCE_RAG_ROOT_PAGES";

    public static final String DEFAULT_DB_PATH = "data/index.db";
    public static final String DEFAULT_MODEL_DIR = "models/multilingual-e5-small-int8";
    public static final String DEFAULT_SQLITE_VEC_DLL = "models/sqlite-vec/vec0.dll";

    private final String baseUrl;
    private final String token;
    private final String spaceKey;
    private final String dbPath;
    private final String modelDir;
    private final String sqliteVecDll;
    private final List<Long> rootPageIds;

    /**
     * Создаёт конфигурацию из произвольного набора переменных окружения.
     *
     * @param env набор пар «имя переменной — значение»; не может быть {@code null}
     * @throws ConfigException если отсутствует обязательный параметр
     */
    public ConfluenceRagConfig(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        this.baseUrl = normalizeBaseUrl(require(env, ENV_BASE_URL));
        this.token = require(env, ENV_TOKEN);
        this.spaceKey = require(env, ENV_SPACE_KEY);
        this.dbPath = env.getOrDefault(ENV_DB_PATH, DEFAULT_DB_PATH);
        this.modelDir = env.getOrDefault(ENV_MODEL_DIR, DEFAULT_MODEL_DIR);
        this.sqliteVecDll = env.getOrDefault(ENV_SQLITE_VEC_DLL, DEFAULT_SQLITE_VEC_DLL);
        this.rootPageIds = parseRootPageIds(env.get(ENV_ROOT_PAGES));
    }

    /**
     * Создаёт конфигурацию для локального поиска и MCP-сервера.
     *
     * <p>Переменные подключения к Confluence не обязательны — они нужны только
     * для {@code sync}. Это позволяет MCP-клиенту запустить сервер и получить
     * список инструментов даже без настроек подключения к Confluence.
     *
     * @param env набор пар «имя переменной — значение»; не может быть {@code null}
     */
    public static ConfluenceRagConfig forLocalSearch(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        String baseUrl = optional(env, ENV_BASE_URL);
        return new ConfluenceRagConfig(
                baseUrl == null ? null : normalizeBaseUrl(baseUrl),
                optional(env, ENV_TOKEN),
                optional(env, ENV_SPACE_KEY),
                env.getOrDefault(ENV_DB_PATH, DEFAULT_DB_PATH),
                env.getOrDefault(ENV_MODEL_DIR, DEFAULT_MODEL_DIR),
                env.getOrDefault(ENV_SQLITE_VEC_DLL, DEFAULT_SQLITE_VEC_DLL),
                List.of());
    }

    private ConfluenceRagConfig(String baseUrl, String token, String spaceKey,
                                String dbPath, String modelDir, String sqliteVecDll,
                                List<Long> rootPageIds) {
        this.baseUrl = baseUrl;
        this.token = token;
        this.spaceKey = spaceKey;
        this.dbPath = dbPath;
        this.modelDir = modelDir;
        this.sqliteVecDll = sqliteVecDll;
        this.rootPageIds = rootPageIds;
    }

    /** Создаёт конфигурацию из реального окружения процесса. */
    public static ConfluenceRagConfig fromEnvironment() {
        return new ConfluenceRagConfig(System.getenv());
    }

    private static String require(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw new ConfigException("Обязательная переменная окружения не задана: " + name);
        }
        return value.trim();
    }

    /** Возвращает необязательное значение или {@code null}, если оно не задано. */
    private static String optional(Map<String, String> env, String name) {
        String value = env.get(name);
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** Убирает завершающие {@code /} из базового URL. */
    private static String normalizeBaseUrl(String url) {
        String u = url;
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getToken() {
        return token;
    }

    public String getSpaceKey() {
        return spaceKey;
    }

    public String getDbPath() {
        return dbPath;
    }

    public String getModelDir() {
        return modelDir;
    }

    public String getSqliteVecDll() {
        return sqliteVecDll;
    }

    /**
     * ID корневых страниц для индексации; пустой список означает
     * индексацию всего пространства.
     */
    public List<Long> getRootPageIds() {
        return rootPageIds;
    }

    /** Разбирает список ID страниц через запятую; пустая строка — пустой список. */
    private static List<Long> parseRootPageIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (String part : raw.split(",", -1)) {
            String id = part.trim();
            try {
                long pageId = Long.parseLong(id);
                if (pageId <= 0) {
                    throw new NumberFormatException();
                }
                ids.add(pageId);
            } catch (NumberFormatException e) {
                throw new ConfigException("Некорректный ID корневой страницы в "
                        + ENV_ROOT_PAGES + ": " + id);
            }
        }
        return List.copyOf(ids);
    }

    /** Ошибка конфигурации: отсутствует или некорректен обязательный параметр. */
    public static final class ConfigException extends RuntimeException {
        public ConfigException(String message) {
            super(message);
        }
    }
}

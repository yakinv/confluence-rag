# Архитектура

Документ описывает компоненты проекта и их статус.

## Цель

Локальный RAG-индекс документационного пространства Confluence:
индексация страниц, локальный полнотекстовый и гибридный (векторный) поиск
и доступ к поиску для внешних агентов через MCP-сервер.

## Принципы

- **Confluence — единственный источник истины.** Локальный индекс — производное
  представление и не подменяет оригинальные страницы.
- **Данные — только локально.** Индекс, модели и результаты поиска хранятся на
  машине пользователя. Никакие данные документации не передаются во внешние
  векторные хранилища.
- **Confluence — только чтение.** Проект не изменяет страницы Confluence.
- **Секреты — только через окружение.** PAT и токены не попадают в репозиторий.

## Компоненты

| Компонент | Назначение | Статус |
|---|---|---|
| `config.ConfluenceRagConfig` | Конфигурация из переменных окружения. `fromEnvironment()` — для `sync` (требует подключения к Confluence); `forLocalSearch()` — для поиска и MCP (подключение не требуется) | Реализован |
| `confluence.ConfluenceClient` | Чтение страниц и дерева пространства через REST API | Реализован |
| `confluence.FakeConfluence` | Локальный HTTP-двойник Confluence для тестов | Реализован |
| `parse.Parser` | Разметка Confluence (storage format) → Markdown | Реализован |
| `chunk.Chunker` | Разбиение текста на фрагменты по заголовкам и лимиту токенов | Реализован |
| `chunk.ApproximateTokenCounter` | Оценка количества токенов без загрузки модели | Реализован |
| `embed.EmbeddingService` | Векторизация текста через ONNX Runtime (multilingual-e5-small-int8, 384 измерения) | Реализован |
| `embed.UnigramTokenizer` | Токенизация, совместимая с Hugging Face (unigram) | Реализован |
| `storage.SqliteStore` | SQLite-хранилище: страницы, фрагменты, FTS5, транзакции, sqlite-vec | Реализован |
| `storage.VectorStore` | Векторные embeddings и KNN-поиск (sqlite-vec, виртуальная таблица `vec_chunks`) | Реализован |
| `search.HybridSearchService` | Гибридный поиск: FTS5 + векторный, объединение через RRF | Реализован |
| `sync.Synchronizer` | Инкрементальная синхронизация пространства в одной транзакции | Реализован |
| `mcp.McpServerRunner` | MCP-сервер (STDIO): инструмент `search_documentation`, валидация аргументов через SDK (`DefaultJsonSchemaValidator`) | Реализован |
| `Main` | CLI: `sync`, `search`, `vector-search`, `hybrid-search`, `mcp` | Реализован |

## Схема данных (SQLite)

```sql
pages(page_id, space_key, title, url, version, indexed_at)
chunks(chunk_id, page_id, position, heading_path, text, token_count)
chunks_fts — виртуальная таблица FTS5 (page_title, heading_path, text)
vec_chunks — виртуальная таблица sqlite-vec (rowid, embedding BLOB, 384 измерения)
```

## Синхронизация и векторы

- При обновлении или удалении страницы векторы удаляются **до** chunks,
  потому что `deleteVectorsForPage` ищет `chunk_id` через таблицу `chunks`.
  Если сначала удалить chunks, старые векторы останутся «бесхозными».
- В режиме без sqlite-vec таблица `vec_chunks` может отсутствовать —
  удаление векторов пропускается (`hasVectorTable()`), ошибка не возникает.
- Если `vec_chunks` осталась от предыдущего гибридного запуска, она
  очищается даже в FTS-only режиме (при обновлении/удалении страницы).

### Переключение режимов

| Переход | Поведение | Примечание |
|---|---|---|
| Hybrid → FTS-only | Векторы остаются в `vec_chunks` | Неиспользуемые данные, не мешают FTS-поиску. При обратном переходе готовы к использованию |
| FTS-only → Hybrid | Векторы **не создаются** для unchanged-страниц | Синхронизация отслеживает версию страницы, а не наличие векторов. Для получения векторов: bump версии в Confluence или пересоздать индекс |

## Поиск

- **Полнотекстовый (FTS5)** — работает без моделей и sqlite-vec.
- **Векторный** — требует `models/multilingual-e5-small-int8/` и `models/sqlite-vec/vec0.dll`.
- **Гибридный** — FTS5 + KNN, объединение результатов через Reciprocal Rank Fusion.
- Если модели или sqlite-vec отсутствуют, поиск деградирует до FTS5;
  это не блокирует запуск.
- Если файлы моделей присутствуют, но загрузка модели упала (повреждённый файл,
  несовместимый ONNX Runtime), поиск деградирует до FTS5 с явным предупреждением
  и диагностикой в stderr.
- Ошибки хранилища (SQLite, sqlite-vec, повреждение БД) не маскируются как
  fallback модели: сервер возвращается с `store == null`, и ошибка возвращается
  при вызове `search_documentation`.

## MCP-сервер

- Транспорт: STDIO (JSON-RPC по stdin/stdout), диагностические сообщения — только на stderr.
- Инструмент: `search_documentation(query, limit)` с аннотациями
  (`readOnlyHint=true`, `destructiveHint=false`, `idempotentHint=true`).
- Сервер запускается и отвечает на `initialize`/`tools/list` без переменных
  подключения к Confluence и даже без локальной БД: ошибка возвращается
  при вызове `search_documentation`, а не при старте.

### Валидация аргументов

Валидация выполняется стандартным механизмом MCP SDK
(`DefaultJsonSchemaValidator` на базе Jackson 3 и networknt JSON Schema Validator)
**до вызова обработчика**. Некорректные аргументы отклоняются с ошибкой
`isError=true`.

Схема инструмента:

| Поле | Тип | Обязательное | Ограничения |
|---|---|---|---|
| `query` | `string` | да | `minLength: 1` (непустая строка) |
| `limit` | `integer` | нет | `minimum: 1`, `maximum: 20` |

- Неизвестные свойства отклоняются (`additionalProperties: false`).
- `limit` как строка, дробное число, `null`, `< 1` или `> 20` — ошибка.
- `limit` отсутствует — используется значение по умолчанию `10`.
- `limit` не «обрезается» до 20: значение `> 20` отклоняется как ошибка.

### Режимы поиска

| Состояние | Поведение |
|---|---|
| Модели и DLL загружены | Гибридный поиск (FTS5 + векторный, RRF) |
| Модели/DLL отсутствуют | FTS5 (полнотекстовый), без предупреждений об ошибке |
| Модели есть, но загрузка упала | FTS5 + явное предупреждение и диагностика в stderr |
| Ошибка хранилища (SQLite, sqlite-vec) | Критическая ошибка: `store == null`, ошибка при вызове поиска |
| БД отсутствует | Сервер запускается, `initialize`/`tools/list` работают, ошибка при вызове поиска |

## Конфигурация

| Переменная | Обязательна | Назначение |
|---|---|---|
| `CONFLUENCE_BASE_URL` | для `sync` | URL Confluence |
| `CONFLUENCE_TOKEN` | для `sync` | PAT |
| `CONFLUENCE_DOCUMENTATION_SPACE_KEY` | для `sync` | Ключ пространства |
| `CONFLUENCE_RAG_DB_PATH` | нет | Путь к SQLite (по умолчанию `data/index.db`) |
| `CONFLUENCE_RAG_MODEL_DIR` | нет | Каталог модели (по умолчанию `models/multilingual-e5-small-int8`) |
| `CONFLUENCE_RAG_SQLITE_VEC_DLL` | нет | Путь к sqlite-vec (по умолчанию `models/sqlite-vec/vec0.dll`) |
| `CONFLUENCE_RAG_ROOT_PAGES` | нет | Список корневых страниц через запятую |

## Зависимости

- **Jackson 3** (`tools.jackson.core:jackson-databind:3.1.9`) — единый JSON-стек
  для проекта и MCP SDK. Jackson 2 (databind/core) в проекте отсутствует;
  `com.fasterxml.jackson.core:jackson-annotations` присутствует как общий
  annotations-артефакт (совместим с Jackson 2 и 3).
- **MCP SDK** (`io.modelcontextprotocol.sdk:mcp:2.2.1`) — включает
  `mcp-json-jackson3` (JSON-маппер SDK поверх Jackson 3) и
  `com.networknt:json-schema-validator:3.0.8` (движок валидации JSON Schema).
- **ONNX Runtime** — локальный инференс моделей embeddings.
- **sqlite-jdbc** + **sqlite-vec** — локальное хранилище и векторный поиск.

## Тесты

- `mvn clean test` выполняется после чистого клонирования без скачанных моделей:
  тесты, требующие локальных моделей/DLL/БД, пропускаются через JUnit assumptions.
- `McpServerTest` проверяет MCP-сервер через реального MCP-клиента
  (STDIO-транспорт, сервер запускается в отдельном процессе) в режиме FTS5,
  без локальных моделей. Покрыты: валидация `query`/`limit` (типы, диапазоны,
  неизвестные свойства), отсутствие БД, отсутствие конфигурации Confluence.
- `McpServerFullTextTest` проверяет `createSearchComponents`: FTS5 без моделей,
  FTS5 при ошибке загрузки модели, отсутствие БД.

## Не реализованы

- Фоновая служба и автоматическое подключение к VeAI (интеграция — через
  MCP-сервер, запуск вручную).
- Периодическая синхронизация по таймеру (запуск `sync` — вручную).

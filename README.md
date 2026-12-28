# confluence-rag

[![M8ven Score](https://m8ven.ai/badge/mcp/yakinv/confluence-rag)](https://m8ven.ai/mcp/yakinv/confluence-rag?s=readme)

Локальная индексация документации Confluence Data Center 8.2.3 и полнотекстовый/семантический поиск по ней.

Проект предназначен для использования VeAI как вспомогательного механизма поиска релевантных документов. **Confluence остаётся единственным источником истины** — локальный индекс является производным представлением и не подменяет оригинальные страницы.

> Реализовано: подключение к Confluence, индексация страниц,
> полнотекстовый поиск (FTS5), локальные embeddings, векторный поиск, гибридный поиск (RRF)
> и MCP-сервер для интеграции с AI-агентами.

## Privacy

См. [PRIVACY.md](PRIVACY.md) — политику конфиденциальности: какие данные обрабатывает приложение, как используется токен Confluence, что сохраняется локально, что попадает в stdout/stderr и отсутствие телеметрии.

## Технологии

- Java 21 (`maven.compiler.release=21`);
- Maven;
- JDK `HttpClient` (без внешних HTTP-библиотек);
- SQLite JDBC + **FTS5** (полнотекстовый поиск);
- **ONNX Runtime** (локальные embeddings через `multilingual-e5-small` INT8);
- **sqlite-vec** (векторный поиск в SQLite);
- **MCP Java SDK** (STDIO-сервер для интеграции с AI-агентами);
- Jackson (разбор JSON REST API);
- JUnit 5 (тесты).

## Структура проекта

```text
confluence-rag/
├── pom.xml
├── .gitignore
├── README.md
├── AGENTS.md
├── run-confluence-rag-sync-template.bat   # шаблон запуска синхронизации (Windows)
├── run-confluence-rag-mcp-template.bat    # шаблон запуска MCP-сервера (Windows)
├── docs/
│   └── ARCHITECTURE.md          # Компоненты, схема данных, статус
├── models/                      # Локальные модели (не в Git)
│   ├── multilingual-e5-small-int8/   # ONNX модель embeddings
│   └── sqlite-vec/                  # sqlite-vec DLL
└── src/
    ├── main/java/org/example/confluencerag/
    │   ├── Main.java            # CLI: sync / search / vector-search / hybrid-search / mcp
    │   ├── config/ConfluenceRagConfig.java
    │   ├── confluence/          # REST-клиент (список, содержимое, пагинация)
    │   ├── parse/               # Разбор body.storage (XML) в блоки
    │   ├── chunk/               # Разбиение на фрагменты
    │   ├── embed/               # Локальные embeddings (ONNX Runtime)
    │   ├── storage/             # SQLite-хранилище (метаданные, фрагменты, FTS5, векторы)
    │   ├── search/              # Гибридный поиск (RRF)
    │   ├── sync/                # Синхронизация индекса
    │   └── mcp/                 # MCP STDIO-сервер
    └── test/java/org/example/confluencerag/   # unit-тесты всех компонентов
```

## Требования к окружению

- JDK 21+ (сборка выполняется с `release=21`);
- Maven 3.9+;
- доступ к Confluence Data Center 8.2.3 (для `sync`);
- локальные модели embeddings ([см. ниже](#локальные-модели)).

## Конфигурация

Все значения поступают через переменные окружения или локальную конфигурацию, исключённую из Git (см. `.gitignore`). Реальные значения не хранятся в репозитории.

| Переменная | Обязательная | Описание |
|---|---|---|
| `CONFLUENCE_BASE_URL` | да (для `sync`) | Базовый HTTP(S)-URL Confluence (завершающий `/` игнорируется) |
| `CONFLUENCE_TOKEN` | да (для `sync`) | Personal Access Token (секрет) |
| `CONFLUENCE_DOCUMENTATION_SPACE_KEY` | да (для `sync`) | Ключ документационного пространства (единственного индексируемого) |
| `CONFLUENCE_RAG_DB_PATH` | нет | Путь к локальному хранилищу индекса (по умолчанию `data/index.db`) |
| `CONFLUENCE_RAG_MODEL_DIR` | нет | Путь к каталогу с моделью embeddings (по умолчанию `models/multilingual-e5-small-int8`) |
| `CONFLUENCE_RAG_SQLITE_VEC_DLL` | нет | Путь к DLL sqlite-vec (по умолчанию `models/sqlite-vec/vec0.dll`) |
| `CONFLUENCE_RAG_ROOT_PAGES` | нет | Положительные ID корневых страниц того же пространства через запятую (например `12345,67890`). Отсутствующее или пустое значение означает всё пространство. Пустые элементы списка, нулевые и отрицательные ID прерывают синхронизацию с ошибкой. |

Команды `search`, `vector-search`, `hybrid-search` и `mcp` используют только локальные данные. URL, токен и ключ пространства не требуются. Список `CONFLUENCE_RAG_ROOT_PAGES` проверяется только при `sync`.

## Локальные модели

Векторный и гибридный поиск используют локальные модели, которые **не хранятся в Git** (см. `.gitignore`) и размещаются локально:

- **`multilingual-e5-small` (INT8)** — ONNX-модель embeddings и токенизатор в каталоге `models/multilingual-e5-small-int8/`. Скачивается из Hugging Face (`Xenova/multilingual-e5-small`) скриптом:
  ```bash
  bash download-model.sh
  ```
- **sqlite-vec** — расширение SQLite для векторного поиска: DLL `models/sqlite-vec/vec0.dll` (версия `v0.1.9`). Берётся из официальных релизов [sqlite-vec](https://github.com/asymmetric-research/sqlite-vec) под вашу ОС/архитектуру.

### Работа без моделей

Приложение — CLI, каждая команда запускается отдельно. Если модели не скачаны:

| Команда | Поведение без моделей |
|---|---|
| `sync` | Новые векторы не создаются. Если в базе есть `vec_chunks`, для очистки старых векторов требуется sqlite-vec. Без расширения синхронизация такой базы останавливается до обращения к Confluence. |
| `search` | Работает: только полнотекстовый поиск (FTS5) |
| `vector-search` | Не работает: «Ошибка векторного поиска: Model file not found …» |
| `hybrid-search` | Не работает: «Ошибка гибридного поиска: Model file not found …» |
| `mcp` | Работает: только полнотекстовый поиск (FTS5) |

То есть без моделей приложение не «падает» с необработанным исключением — команды либо работают в полнотекстовом режиме, либо сообщают понятную ошибку.

При временных ошибках Confluence (`429`, `502`, `503`, `504`) клиент выполняет до
трёх повторов с увеличивающейся задержкой. Ошибка сохранения одной страницы не
останавливает обработку остальных: её транзакция откатывается, а результат
попадает в счётчик `failed` отчёта синхронизации. Полная синхронизация не является
одной глобальной транзакцией — разные страницы могут обновиться независимо.

Если список содержит страницу другого пространства или ответ для корневой
страницы некорректен, `sync` останавливается до изменения индекса. Если перенос
страницы подтверждён уже при загрузке её содержимого, старая локальная запись
удаляется вместе с фрагментами и векторами.

Если версия содержимого ниже версии из списка или локального индекса, `sync`
учитывает ошибку в `failed` и не обновляет и не удаляет страницу.
При некорректном ответе для отдельной страницы сохраняется прежняя версия,
а синхронизация продолжается. Пустая строка в `body.storage.value` допустима.
Отсутствующее поле, `null` или другой тип считаются ошибкой. При неполном
списке или ненулевом `failed` команда возвращает код 1.

Вместо полного адреса в диагностике HTTP используются метод и шаблон маршрута,
например `GET /rest/api/content/{id}`. Сообщение содержит категорию ошибки
и статус, если ответ получен. Параметры запроса, заголовки, содержимое ответа
и тексты исходных исключений HTTP-клиента в диагностику не попадают.

## Сборка и запуск

```bash
# Тесты
mvn test

# Сборка исполняемого jar (maven-shade-plugin)
mvn package
```

Результат сборки — `target/confluence-rag-0.1.0-SNAPSHOT.jar`.

Обычный запуск тестов не читает рабочий индекс. Команда `mvn -Plocal-index test`
запускает только локальную диагностику `data/index.db`. Заголовки и фрагменты
документации попадают в консоль и `target/local-index-reports/`. Не публикуйте
эти отчёты и журналы. Старые отчёты в `target/surefire-reports/` могут содержать
данные предыдущих запусков, поэтому перед публикацией используйте `mvn clean test`.

```bash
# Синхронизация индекса с Confluence
export CONFLUENCE_BASE_URL=https://confluence.example.com
export CONFLUENCE_TOKEN=<personal-access-token>
export CONFLUENCE_DOCUMENTATION_SPACE_KEY=SPC
# Необязательно: индексировать только указанные корневые страницы и их потомков
# (например, только раздел инструкций поддержки). Без переменной — всё пространство.
# export CONFLUENCE_RAG_ROOT_PAGES=12345,67890
java -jar target/confluence-rag-0.1.0-SNAPSHOT.jar sync

# Полнотекстовый поиск по локальному индексу
java -jar target/confluence-rag-0.1.0-SNAPSHOT.jar search "настройка токена" 10

# Векторный поиск (семантический)
java -jar target/confluence-rag-0.1.0-SNAPSHOT.jar vector-search "как настроить интеграцию" 10

# Гибридный поиск (FTS + векторный, RRF)
java -jar target/confluence-rag-0.1.0-SNAPSHOT.jar hybrid-search "как настроить интеграцию" 10

# MCP-сервер (STDIO)
java -jar target/confluence-rag-0.1.0-SNAPSHOT.jar mcp
```

## Запуск на Windows (батники)

В корне репозитория лежат **шаблоны** батников (с плейсхолдером токена). Реальные батники с токеном создаются локально и исключены из Git (см. `.gitignore`).

| Шаблон (в репозитории) | Реальный файл (локально, в `.gitignore`) | Что делает |
|---|---|---|
| `run-confluence-rag-sync-template.bat` | `run-confluence-rag-sync.bat` | Разовая синхронизация индекса с Confluence: печатает отчёт и завершается |
| `run-confluence-rag-mcp-template.bat` | `run-confluence-rag-mcp.bat` | MCP STDIO-сервер (запускает MCP-клиент, а не человек) |

Как пользоваться:

1. Скопируйте нужный шаблон и переименуйте в реальный файл (без суффикса `-template`).
2. Заполните значения, отмеченные как «ЗАМЕНИТЬ»: `CONFLUENCE_BASE_URL`, `CONFLUENCE_TOKEN`, `CONFLUENCE_DOCUMENTATION_SPACE_KEY`.
3. Соберите JAR (`mvn package`), если его ещё нет.
4. Запустите:
   - `run-confluence-rag-sync.bat` — вручную или по расписанию (Планировщик заданий Windows / cron);
   - `run-confluence-rag-mcp.bat` — подключите к MCP-клиенту (см. [MCP-сервер](#mcp-сервер)).

> Токен — секрет: файл с реальным токеном не коммитьте — он уже в `.gitignore`.

## MCP-сервер

MCP-сервер предоставляет инструмент `search_documentation` для поиска в локальном RAG-индексе.

### Параметры

| Параметр | Тип | Обязательный | Описание |
|---|---|---|---|
| `query` | string | да | Поисковый вопрос |
| `limit` | integer | нет | Количество результатов (по умолчанию 10, максимум 20) |

### Пример использования

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "tools/call",
  "params": {
    "name": "search_documentation",
    "arguments": {
      "query": "как настроить интеграцию",
      "limit": 5
    }
  }
}
```

### Результат

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "Найдено 5 результатов:\n\n[1] Название страницы\n    URL: ...\n    ..."
      }
    ],
    "isError": false
  }
}
```

### Подключение к MCP-клиенту

MCP-сервер использует STDIO-транспорт, поэтому его запускает MCP-клиент (VeAI, Cursor и т.п.), а не человек вручную. Пример конфигурации клиента (JSON), указывающей на реальный батник:

```json
{
  "mcpServers": {
    "confluence-rag": {
      "command": "cmd",
      "args": ["/c", "C:\\путь\\к\\run-confluence-rag-mcp.bat"]
    }
  }
}
```

## Лицензия

Проект распространяется под лицензией [MIT](LICENSE).

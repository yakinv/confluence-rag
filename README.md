# confluence-rag

Локальная индексация документации Confluence Data Center 8.2.3 и полнотекстовый поиск по ней.

Проект предназначен для использования VeAI как вспомогательного механизма поиска релевантных документов. **Confluence остаётся единственным источником истины** — локальный индекс является производным представлением и не подменяет оригинальные страницы.

> Реализован **первый рабочий этап**: подключение к Confluence, индексация страниц
> документационного пространства в локальную SQLite-базу и полнотекстовый поиск (FTS5).
> Векторный поиск, RAG и MCP-интерфейс реализуются на последующих этапах.

## Технологии

- Java 21 (`maven.compiler.release=21`);
- Maven;
- JDK `HttpClient` (без внешних HTTP-библиотек);
- SQLite JDBC + **FTS5** (полнотекстовый поиск);
- Jackson (разбор JSON REST API);
- JUnit 5 (тесты).

Зависимости для embeddings, векторного поиска и RAG на данном этапе **не добавляются**.

## Структура проекта

```text
confluence-rag/
├── pom.xml
├── .gitignore
├── README.md
├── AGENTS.md
├── docs/
│   ├── ARCHITECTURE.md          # Компоненты, схема данных, статус
│   └── CONFLUENCE_SYNC_RESEARCH.md
└── src/
    ├── main/java/org/example/confluencerag/
    │   ├── Main.java            # CLI: sync / search
    │   ├── config/ConfluenceRagConfig.java
    │   ├── confluence/          # REST-клиент (список, содержимое, пагинация)
    │   ├── parse/               # Разбор body.storage (XML) в блоки
    │   ├── chunk/               # Разбиение на фрагменты
    │   ├── storage/             # SQLite-хранилище (метаданные, фрагменты, FTS5)
    │   └── sync/                # Синхронизация индекса
    └── test/java/org/example/confluencerag/   # unit-тесты всех компонентов
```

## Требования к окружению

- JDK 21+ (сборка выполняется с `release=21`);
- Maven 3.9+;
- доступ к Confluence Data Center 8.2.3 (для `sync`).

## Конфигурация

Все значения поступают через переменные окружения или локальную конфигурацию, исключённую из Git (см. `.gitignore`). Реальные значения не хранятся в репозитории.

| Переменная | Обязательная | Описание |
|---|---|---|
| `CONFLUENCE_BASE_URL` | да (для `sync`) | Базовый HTTP(S)-URL Confluence (завершающий `/` игнорируется) |
| `CONFLUENCE_TOKEN` | да (для `sync`) | Personal Access Token (секрет) |
| `CONFLUENCE_DOCUMENTATION_SPACE_KEY` | да (для `sync`) | Ключ документационного пространства (единственного индексируемого) |
| `CONFLUENCE_RAG_DB_PATH` | нет | Путь к локальному хранилищу индекса (по умолчанию `data/index.db`) |

Команда `search` использует только `CONFLUENCE_RAG_DB_PATH` — токен и URL не требуются.

## Сборка и запуск

```bash
# Тесты
mvn test

# Сборка исполняемого jar (maven-shade-plugin)
mvn package
```

Результат сборки — `target/confluence-rag-0.1.0-SNAPSHOT.jar`.

```bash
# Синхронизация индекса с Confluence
export CONFLUENCE_BASE_URL=https://confluence.example.com
export CONFLUENCE_TOKEN=<personal-access-token>
export CONFLUENCE_DOCUMENTATION_SPACE_KEY=SPC
java -jar target/confluence-rag-0.1.0-SNAPSHOT.jar sync

# Полнотекстовый поиск по локальному индексу
java -jar target/confluence-rag-0.1.0-SNAPSHOT.jar search "настройка токена" 10
```

## Этапы дальнейшей разработки

1. ~~Клиент Confluence и получение страниц~~ — реализовано.
2. ~~Обработка и разбиение документов на фрагменты~~ — реализовано.
3. ~~Локальное хранилище (SQLite) и полнотекстовый поиск (FTS5)~~ — реализовано.
4. Семантический поиск на локальном векторном решении.
5. Интеграция с VeAI как механизма поиска (MCP-сервер).

Каждый этап согласуется отдельно; переход к реализации без согласования не выполняется.

## Лицензия

Проект распространяется под лицензией [MIT](LICENSE).

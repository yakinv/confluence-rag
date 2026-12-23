# Отчёт: Этап 5 — MCP STDIO-сервер

## Цель

Реализовать MCP STDIO-сервер для `confluence-rag`, позволяющий AI-агентам искать в локальном RAG-индексе Confluence через MCP-протокол.

## Что реализовано

### 1. MCP-сервер

- **Класс**: `org.example.confluencerag.mcp.McpServerRunner`
- **Транспорт**: STDIO (stdin/stdout)
- **Инструмент**: `search_documentation`
  - Параметры: `query` (обязательный, string), `limit` (опциональный, integer, по умолчанию 10, максимум 20)
  - Результат: список найденных фрагментов с метаданными (page_id, title, url, version, heading_path, text, rrf_score)

### 2. CLI-режим

- Команда: `java -jar confluence-rag.jar mcp`
- Запускает MCP-сервер, ожидающий запросов через stdin
- Диагностические сообщения выводятся в stderr
- Корректное завершение по сигналу (shutdown hook)

### 3. Совместимость с Jackson 2.x

MCP Java SDK v2.2.1 использует Jackson 3.x (`tools.jackson`), который несовместим с Jackson 2.x (`com.fasterxml.jackson`), используемым в проекте.

**Решение**:
- Создана кастомная реализация `McpJsonMapper` на основе Jackson 2.x: `Jackson2McpJsonMapper`
- Создана кастомная реализация `JsonSchemaValidator`: `SimpleJsonSchemaValidator`
- Зарегистрированы через ServiceLoader (`META-INF/services/`)

### 4. Тесты

- `McpServerTest` — 6 тестов:
  - Поиск с результатами
  - Пустой запрос
  - Некорректный limit
  - Максимальный limit
  - Формат результата
  - Пустой результат

## Результаты

### Тесты

```
Tests run: 134, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

### Проверка на Windows x64

MCP-сервер успешно:
1. Инициализируется и отвечает на `initialize` запрос
2. Обрабатывает `tools/call` запросы
3. Возвращает корректные результаты поиска
4. Выводит диагностические сообщения в stderr
5. Корректно завершается по сигналу

**Пример ответа**:
```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "Найдено 5 результатов:\n\n[1] Шаблон описания модели данных\n    URL: http://localhost:8090/pages/viewpage.action?pageId=4882442\n    Page ID: 4882442\n    Version: 4\n    Heading: Инструкции для ИИ\n    RRF Score: 0,016393\n    Text: Инструкции для ИИ\n\n..."
      }
    ],
    "isError": false
  }
}
```

## Изменённые файлы

### Новые файлы
- `src/main/java/org/example/confluencerag/mcp/McpServerRunner.java`
- `src/main/java/org/example/confluencerag/mcp/Jackson2McpJsonMapper.java`
- `src/main/java/org/example/confluencerag/mcp/Jackson2McpJsonMapperSupplier.java`
- `src/main/java/org/example/confluencerag/mcp/SimpleJsonSchemaValidator.java`
- `src/main/java/org/example/confluencerag/mcp/SimpleJsonSchemaValidatorSupplier.java`
- `src/main/resources/META-INF/services/io.modelcontextprotocol.json.McpJsonMapperSupplier`
- `src/main/resources/META-INF/services/io.modelcontextprotocol.json.schema.JsonSchemaValidatorSupplier`
- `src/test/java/org/example/confluencerag/mcp/McpServerTest.java`

### Изменённые файлы
- `pom.xml` — добавлена зависимость `io.modelcontextprotocol.sdk:mcp:2.2.1` и `jackson-annotations:2.17.2`
- `src/main/java/org/example/confluencerag/Main.java` — добавлена команда `mcp`
- `README.md` — обновлена документация

## Ограничения

1. **Совместимость Jackson**: MCP SDK v2.2.1 требует Jackson 3.x, но проект использует Jackson 2.x. Решено через кастомные реализации `McpJsonMapper` и `JsonSchemaValidator`.
2. **Валидация схемы**: `SimpleJsonSchemaValidator` не выполняет реальную валидацию JSON-схем — это упрощение для совместимости с Jackson 2.x.

## Вывод

MCP-сервер успешно реализован и проверен. AI-агенты могут теперь искать в локальном RAG-индексе Confluence через MCP-протокол.

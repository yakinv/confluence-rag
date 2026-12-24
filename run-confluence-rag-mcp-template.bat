@echo off
rem ============================================================
rem  ШАБЛОН запуска Confluence RAG MCP Server (Windows, cmd / Git Bash)
rem
rem  Как пользоваться:
rem    1. Скопируйте этот файл и переименуйте, например, в
rem       run-confluence-rag-mcp.bat
rem    2. Заполните все значения, отмеченные как «ЗАМЕНИТЬ»
rem    3. Убедитесь, что Java 21 установлена и доступна в PATH
rem       (проверка: java -version)
rem    4. Соберите JAR, если его ещё нет:
rem       mvn clean package
rem    5. Создайте локальный индекс (нужен для поиска):
rem       java -jar target\confluence-rag-0.1.0-SNAPSHOT.jar sync
rem    6. Запустите скрипт — сервер работает через STDIO,
rem       поэтому его обычно запускает MCP-клиент (VeAI,
rem       Cursor и т.п.), а не человек вручную.
rem
rem  Важно: MCP-сервер читает ТОЛЬКО локальный индекс (data/index.db)
rem  и локальную модель embeddings. Токен и URL Confluence не
rem  используются при поиске, но обязательны для загрузки
rem  конфигурации (см. ConfluenceRagConfig) — без них сервер не стартует.
rem ============================================================

setlocal

rem Переходим в каталог, где лежит сам скрипт.
rem
rem Разбор команды по частям:
rem   %~dp0  — каталог (d) и путь (p) к файлу, из которого запущен скрипт
rem            (0 = сам скрипт). Тильда (~) снимает кавычки.
rem   /d     — разрешить переход между дисками: без /d cd не сработает,
rem            если скрипт на другом диске, чем текущий каталог.
rem   ""     — кавычки обязательны: путь может содержать пробелы.
rem
rem Зачем это нужно:
rem   1. Путь к JAR ниже относительный (target\...jar) — он корректен
rem      только если текущий каталог = каталог проекта.
rem   2. Относительные пути по умолчанию (data/index.db, models/...)
rem      будут разрешаться относительно каталога скрипта.
rem   3. Скрипт можно запускать из любого места — поведение одинаковое.
cd /d "%~dp0"

rem ------------------------------------------------------------
rem 1. Подключение к Confluence (ОБЯЗАТЕЛЬНО для загрузки конфигурации)
rem ------------------------------------------------------------

rem Базовый URL вашего Confluence Data Center / Server.
rem Должен быть абсолютным HTTP(S)-URL без завершающего слэша.
rem Примеры:
rem   http://localhost:8090          — локальный Confluence
rem   https://wiki.example.com       — корпоративный Confluence
rem ЗАМЕНИТЬ на ваш URL:
set "CONFLUENCE_BASE_URL=http://localhost:8090"

rem Personal Access Token для API Confluence.
rem Где взять: Confluence -> Настройки профиля -> API-токены
rem (или у администратора). Токен — секрет: не коммитьте файл
rem с реальным токеном в git, добавьте его в .gitignore.
rem ЗАМЕНИТЬ на ваш токен:
set "CONFLUENCE_TOKEN=ТВОЙ-api-key-confluence"

rem Ключ документационного пространства — единственного индексируемого.
rem ЗАМЕНИТЬ на ключ вашего пространства:
set "CONFLUENCE_DOCUMENTATION_SPACE_KEY=SPC"

rem ------------------------------------------------------------
rem 2. Локальный индекс и модель (НЕОБЯЗАТЕЛЬНО, есть значения по умолчанию)
rem ------------------------------------------------------------
rem Путь к локальному хранилищу индекса (по умолчанию data/index.db).
rem set "CONFLUENCE_RAG_DB_PATH=data/index.db"

rem Путь к каталогу с моделью embeddings
rem (по умолчанию models/multilingual-e5-small-int8).
rem set "CONFLUENCE_RAG_MODEL_DIR=models/multilingual-e5-small-int8"

rem Путь к DLL sqlite-vec (по умолчанию models/sqlite-vec/vec0.dll).
rem set "CONFLUENCE_RAG_SQLITE_VEC_DLL=models/sqlite-vec/vec0.dll"

rem ID корневых страниц для индексации через запятую (НЕОБЯЗАТЕЛЬНО).
rem Пустой список — индексируется всё пространство.
rem Корневые страницы обязаны быть в том же пространстве.
rem set "CONFLUENCE_RAG_ROOT_PAGES=12345,67890"

rem ------------------------------------------------------------
rem 3. Запуск сервера
rem ------------------------------------------------------------

rem Сервер использует STDIO-транспорт: JSON-RPC сообщения
rem MCP идут через stdin/stdout, а служебные логи — в stderr.
rem Поэтому его обычно не запускают вручную, а подключают
rem к MCP-клиенту. Пример конфигурации клиента (JSON):
rem
rem   {
rem     "mcpServers": {
rem       "confluence-rag": {
rem         "command": "cmd",
rem         "args": ["/c", "C:\\путь\\к\\run-confluence-rag-mcp.bat"]
rem       }
rem     }
rem   }
rem
rem Если JAR ещё не собран — сначала выполните: mvn clean package
rem Если индекс ещё не создан — сначала выполните:
rem   java -jar target\confluence-rag-0.1.0-SNAPSHOT.jar sync
java -jar "target\confluence-rag-0.1.0-SNAPSHOT.jar" mcp

endlocal

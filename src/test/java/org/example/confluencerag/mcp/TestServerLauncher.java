package org.example.confluencerag.mcp;

import org.example.confluencerag.config.ConfluenceRagConfig;

/**
 * Запускает MCP-сервер в отдельном процессе для тестов.
 *
 * <p>MCP-клиент (STDIO-транспорт) запускает этот процесс так же, как это
 * делают реальные клиенты (VeAI, Cursor и т.п.). Конфигурация берётся из
 * переменных окружения процесса; переменные подключения к Confluence
 * не требуются.
 */
public final class TestServerLauncher {

    private TestServerLauncher() {
    }

    public static void main(String[] args) throws InterruptedException {
        ConfluenceRagConfig config = ConfluenceRagConfig.forLocalSearch(System.getenv());
        McpServerRunner server = McpServerRunner.start(config);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}

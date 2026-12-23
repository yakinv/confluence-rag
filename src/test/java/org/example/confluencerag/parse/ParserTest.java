package org.example.confluencerag.parse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ParserTest {

    private final Parser parser = new Parser();

    @Test
    void extractsHeadingsAndHeadingPath() {
        String xml = """
                <h1>Раздел</h1>
                <h2>Подраздел</h2>
                <p>Текст в подразделе</p>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);

        ParsedBlock para = blocks.stream()
                .filter(b -> b.text().equals("Текст в подразделе"))
                .findFirst().orElseThrow();
        assertEquals("Раздел > Подраздел", para.headingPath());
    }

    @Test
    void headingPathResetsOnHigherLevel() {
        String xml = """
                <h1>Один</h1>
                <h2>Два</h2>
                <p>a</p>
                <h1>Три</h1>
                <p>b</p>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);

        ParsedBlock a = find(blocks, "a");
        ParsedBlock b = find(blocks, "b");
        assertEquals("Один > Два", a.headingPath());
        assertEquals("Три", b.headingPath());
    }

    @Test
    void extractsParagraphs() {
        List<ParsedBlock> blocks = parser.parse("<p>Первый абзац</p><p>Второй абзац</p>");
        assertTrue(blocks.stream().anyMatch(b -> b.text().equals("Первый абзац")));
        assertTrue(blocks.stream().anyMatch(b -> b.text().equals("Второй абзац")));
    }

    @Test
    void extractsListsIncludingNested() {
        String xml = """
                <ul>
                  <li>один</li>
                  <li>два
                    <ul><li>два-а</li></ul>
                  </li>
                </ul>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        ParsedBlock list = blocks.stream()
                .filter(b -> b.text().contains("один") && b.text().contains("два-а"))
                .findFirst().orElseThrow();
        assertTrue(list.text().contains("один; два"));
    }

    @Test
    void extractsTextFromInfoNotePanelMacros() {
        String xml = """
                <ac:structured-macro ac:name="info">
                  <ac:rich-text-body><p>Важная информация</p></ac:rich-text-body>
                </ac:structured-macro>
                <ac:structured-macro ac:name="note">
                  <ac:rich-text-body><p>Примечание</p></ac:rich-text-body>
                </ac:structured-macro>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertTrue(blocks.stream().anyMatch(b -> b.text().equals("Важная информация")));
        assertTrue(blocks.stream().anyMatch(b -> b.text().equals("Примечание")));
    }

    @Test
    void extractsExpandContentEvenWhenCollapsed() {
        String xml = """
                <ac:structured-macro ac:name="expand">
                  <ac:parameter ac:name="title">Подробнее</ac:parameter>
                  <ac:rich-text-body><p>Скрытое содержимое</p></ac:rich-text-body>
                </ac:structured-macro>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertTrue(blocks.stream().anyMatch(b -> b.text().equals("Скрытое содержимое")));
    }

    @Test
    void includeMacroExtractsTargetWithoutExpanding() {
        String xml = """
                <ac:structured-macro ac:name="include">
                  <ac:parameter ac:name="page">Целевая страница</ac:parameter>
                </ac:structured-macro>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        ParsedBlock ref = blocks.stream()
                .filter(b -> b.text().contains("Целевая страница"))
                .findFirst().orElseThrow();
        assertTrue(ref.text().startsWith("Включает страницу:"));
    }

    @Test
    void excerptIncludeExtractsTarget() {
        String xml = """
                <ac:structured-macro ac:name="excerpts">
                  <ac:parameter ac:name="page">Другая страница</ac:parameter>
                </ac:structured-macro>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertTrue(blocks.stream().anyMatch(b -> b.text().contains("Другая страница")));
    }

    @Test
    void dynamicMacroContentIsNotExecuted() {
        String xml = """
                <ac:structured-macro ac:name="some-dynamic-macro">
                  <ac:rich-text-body><p>Не должно попасть в индекс</p></ac:rich-text-body>
                </ac:structured-macro>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertFalse(blocks.stream().anyMatch(b -> b.text().contains("Не должно попасть")));
    }

    @Test
    void tableRowsRepeatColumnHeaders() {
        String xml = """
                <table>
                  <thead><tr><th>Имя</th><th>Значение</th></tr></thead>
                  <tbody>
                    <tr><td>alpha</td><td>1</td></tr>
                    <tr><td>beta</td><td>2</td></tr>
                  </tbody>
                </table>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        ParsedBlock row1 = blocks.stream().filter(b -> b.text().contains("alpha")).findFirst().orElseThrow();
        ParsedBlock row2 = blocks.stream().filter(b -> b.text().contains("beta")).findFirst().orElseThrow();
        assertTrue(row1.text().contains("Имя: alpha"));
        assertTrue(row1.text().contains("Значение: 1"));
        assertTrue(row2.text().contains("Имя: beta"));
        assertTrue(row2.text().contains("Значение: 2"));
    }

    @Test
    void imageWithoutAltIsSkipped() {
        List<ParsedBlock> blocks = parser.parse("<p>текст</p><img src=\"x.png\"/>");
        assertEquals(1, blocks.size());
        assertEquals("текст", blocks.get(0).text());
    }

    @Test
    void imageWithAltIsExtracted() {
        List<ParsedBlock> blocks = parser.parse("<img alt=\"Описание схемы\" src=\"x.png\"/>");
        assertTrue(blocks.stream().anyMatch(b -> b.text().equals("Описание схемы")));
    }

    @Test
    void malformedXmlThrowsParseException() {
        assertThrows(ParseException.class, () -> parser.parse("<p>незакрытый абзац"));
    }

    @Test
    void blankInputYieldsNoBlocks() {
        assertTrue(parser.parse("   ").isEmpty());
        assertTrue(parser.parse(null).isEmpty());
    }

    // --- namespace ri ---

    @Test
    void linkToPageWithRiPageIsParsed() {
        String xml = """
                <p>См. <ac:link><ri:page ri:space-key="SPC" ri:content-title="Другая страница"/>здесь</ac:link></p>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertTrue(blocks.stream().anyMatch(b -> b.text().contains("здесь")), "текст ссылки извлекается");
        assertFalse(blocks.stream().anyMatch(b -> b.text().contains("ri:page")), "служебные элементы не попадают в текст");
    }

    @Test
    void userMentionWithRiUserIsParsed() {
        String xml = """
                <p>Спроси <ac:link><ri:user ri:username="ivanov"/>Иванова</ac:link></p>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertTrue(blocks.stream().anyMatch(b -> b.text().contains("Иванова")), "текст упоминания извлекается");
    }

    @Test
    void imageWithRiAttachmentIsParsed() {
        String xml = """
                <p>Схема:</p>
                <ac:image><ri:attachment ri:filename="arch.png"/></ac:image>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertTrue(blocks.stream().anyMatch(b -> b.text().equals("Схема:")), "текст до изображения сохраняется");
        assertFalse(blocks.stream().anyMatch(b -> b.text().contains("arch.png")), "имя вложения не попадает в текст");
    }

    @Test
    void includeMacroWithRiPageExtractsTarget() {
        String xml = """
                <ac:structured-macro ac:name="include">
                  <ri:page ri:space-key="SPC" ri:content-title="Целевая страница"/>
                </ac:structured-macro>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        ParsedBlock ref = blocks.stream()
                .filter(b -> b.text().contains("Целевая страницу") || b.text().contains("Целевая страница"))
                .findFirst().orElseThrow();
        assertTrue(ref.text().startsWith("Включает страницу:"), "цель include из ri:page извлекается");
    }

    @Test
    void excerptMacroWithRiPageExtractsTarget() {
        String xml = """
                <ac:structured-macro ac:name="excerpts">
                  <ri:page ri:space-key="SPC" ri:content-title="Другая страница"/>
                </ac:structured-macro>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertTrue(blocks.stream().anyMatch(b -> b.text().contains("Другая страница")), "цель excerpts из ri:page извлекается");
    }

    @Test
    void realisticPageWithLinksImagesAndMentionsIsParsed() {
        String xml = """
                <h1>Настройка</h1>
                <p>См. <ac:link><ri:page ri:space-key="SPC" ri:content-title="API"/>API</ac:link></p>
                <ac:image><ri:attachment ri:filename="x.png"/></ac:image>
                <p>Спроси <ac:link><ri:user ri:username="ivanov"/>Иванова</ac:link></p>
                <p>Готово</p>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertTrue(blocks.stream().anyMatch(b -> b.text().equals("Настройка")), "заголовок");
        assertTrue(blocks.stream().anyMatch(b -> b.text().contains("API")), "ссылка");
        assertTrue(blocks.stream().anyMatch(b -> b.text().contains("Иванова")), "упоминание");
        assertTrue(blocks.stream().anyMatch(b -> b.text().equals("Готово")), "абзац");
        assertFalse(blocks.stream().anyMatch(b -> b.text().contains("x.png")), "имя файла не в тексте");
    }

    // --- ac:image ---

    @Test
    void acImageWithSrcDoesNotLeakUrl() {
        String xml = """
                <ac:image><ac:parameter ac:name="src">https://example.com/diagram.png</ac:parameter></ac:image>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertTrue(blocks.isEmpty(), "изображение без описания пропускается, URL не утекает");
    }

    @Test
    void acImageWithTitleExtractsDescription() {
        String xml = """
                <ac:image>
                  <ac:parameter ac:name="title">Схема архитектуры</ac:parameter>
                  <ac:parameter ac:name="src">https://example.com/x.png</ac:parameter>
                </ac:image>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertEquals(1, blocks.size(), "только описание, без URL");
        assertEquals("Схема архитектуры", blocks.get(0).text());
    }

    @Test
    void acImageWithRiAttachmentIsSkipped() {
        String xml = """
                <ac:image><ri:attachment ri:filename="diagram.png"/></ac:image>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        assertTrue(blocks.isEmpty(), "изображение через вложение без описания пропускается");
    }

    // --- вложенные таблицы ---

    @Test
    void nestedTableRowsAreNotAddedToOuterTable() {
        String xml = """
                <table>
                  <tr><td>внешняя</td><td><table><tr><td>внутренняя</td></tr></table></td></tr>
                </table>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        // Внешняя таблица: одна строка, вложенная таблица — часть ячейки.
        ParsedBlock row = blocks.stream().filter(b -> b.text().contains("внешняя")).findFirst().orElseThrow();
        assertTrue(row.text().contains("внутренняя"), "текст вложенной таблицы сохраняется в ячейке");
        // Строка вложенной таблицы не должна быть отдельным блоком.
        long separateNestedRows = blocks.stream().filter(b -> b.text().equals("col1: внутренняя")).count();
        assertEquals(0, separateNestedRows, "строки вложенной таблицы не добавляются как отдельные блоки");
    }

    @Test
    void nestedTableInsideTheadTbodyStructure() {
        String xml = """
                <table>
                  <thead><tr><th>Имя</th><th>Значение</th></tr></thead>
                  <tbody>
                    <tr><td>alpha</td><td><table><tr><td>вложенное</td></tr></table></td></tr>
                  </tbody>
                </table>
                """;
        List<ParsedBlock> blocks = parser.parse(xml);
        ParsedBlock row = blocks.stream().filter(b -> b.text().contains("alpha")).findFirst().orElseThrow();
        assertTrue(row.text().contains("Имя: alpha"), "заголовок столбца сохраняется");
        assertTrue(row.text().contains("вложенное"), "текст вложенной таблицы в ячейке");
        // Вложенная строка не должна быть отдельным блоком.
        long separateNestedRows = blocks.stream().filter(b -> b.text().equals("col1: вложенное")).count();
        assertEquals(0, separateNestedRows);
    }

    private static ParsedBlock find(List<ParsedBlock> blocks, String text) {
        return blocks.stream().filter(b -> b.text().equals(text)).findFirst().orElseThrow();
    }
}

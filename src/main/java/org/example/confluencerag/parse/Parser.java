package org.example.confluencerag.parse;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * Парсер Confluence Storage Format на JDK DOM (без дополнительных библиотек).
 *
 * <p>{@code body.storage} — XML-фрагмент, а не полноценный документ: он оборачивается
 * в корневой элемент с объявлением пространства имён {@code ac}, чтобы префиксы
 * макросов стали корректными. Извлекаются в порядке документа: заголовки, абзацы,
 * списки, таблицы и содержимое обычных макросов; для каждого элемента сохраняется
 * путь заголовков.
 *
 * <p>Правила макросов:
 * <ul>
 *   <li>Panel/Info/Note/Warning/Tip/Expand — извлекается внутренний текст;</li>
 *   <li>Include Page и Excerpt Include — не разворачиваются, извлекается ссылка на
 *       целевую страницу;</li>
 *   <li>остальные (динамические) макросы не выполняются и не копируются.</li>
 * </ul>
 */
public final class Parser {

    private static final Logger LOG = Logger.getLogger(Parser.class.getName());
    private static final String AC_NS = "http://www.atlassian.com/confluence";
    private static final String RI_NS = "http://www.atlassian.com/confluence/ri";

    /**
     * Разбирает {@code body.storage} в список блоков в порядке документа.
     *
     * @throws ParseException если разметку невозможно разобрать целиком
     */
    public List<ParsedBlock> parse(String bodyStorage) {
        if (bodyStorage == null || bodyStorage.isBlank()) {
            return List.of();
        }
        Document doc = parseDocument(bodyStorage);
        List<ParsedBlock> out = new ArrayList<>();
        walk(doc.getDocumentElement(), new ArrayList<>(), out);
        return out;
    }

    private Document parseDocument(String fragment) {
        String wrapped = "<confluence-fragment xmlns:ac=\"" + AC_NS + "\" xmlns:ri=\"" + RI_NS + "\">"
                + fragment
                + "</confluence-fragment>";
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            // Стандартный обработчик может вывести фрагменты разметки в stderr.
            builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
            return builder.parse(new InputSource(new StringReader(wrapped)));
        } catch (SAXException e) {
            throw new ParseException("Не удалось разобрать body.storage", e);
        } catch (IOException | ParserConfigurationException e) {
            throw new ParseException("Ошибка разбора body.storage", e);
        }
    }

    private void walk(Node node, List<String> headingPath, List<ParsedBlock> out) {
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.TEXT_NODE) {
                String t = normalize(child.getTextContent());
                if (!t.isEmpty()) {
                    out.add(new ParsedBlock(joinPath(headingPath), t));
                }
                continue;
            }
            if (child.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            Element el = (Element) child;
            switch (localName(el)) {
                case "h1", "h2", "h3", "h4", "h5", "h6" -> handleHeading(el, headingPath, out);
                case "p" -> {
                    String t = textOf(el);
                    if (!t.isEmpty()) {
                        out.add(new ParsedBlock(joinPath(headingPath), t));
                    }
                }
                case "ul", "ol" -> handleList(el, headingPath, out);
                case "table" -> handleTable(el, headingPath, out);
                case "pre", "code" -> {
                    String t = normalize(el.getTextContent());
                    if (!t.isEmpty()) {
                        out.add(new ParsedBlock(joinPath(headingPath), t));
                    }
                }
                case "img" -> {
                    String alt = el.getAttribute("alt");
                    if (alt != null && !alt.isBlank()) {
                        out.add(new ParsedBlock(joinPath(headingPath), alt.trim()));
                    }
                }
                case "image" -> handleImage(el, headingPath, out);
                case "div", "section", "blockquote", "dl", "dt", "dd", "rich-text-body" ->
                        walk(el, headingPath, out);
                case "structured-macro" -> handleMacro(el, headingPath, out);
                default -> walk(el, headingPath, out);
            }
        }
    }

    private void handleHeading(Element el, List<String> headingPath, List<ParsedBlock> out) {
        int level = levelOf(el);
        String text = textOf(el);
        while (headingPath.size() >= level) {
            headingPath.remove(headingPath.size() - 1);
        }
        if (!text.isEmpty()) {
            headingPath.add(text);
            out.add(new ParsedBlock(joinPath(headingPath), text));
        }
    }

    private void handleList(Element el, List<String> headingPath, List<ParsedBlock> out) {
        List<String> items = new ArrayList<>();
        collectItems(el, items);
        if (!items.isEmpty()) {
            out.add(new ParsedBlock(joinPath(headingPath), String.join("; ", items)));
        }
    }

    private void collectItems(Element listEl, List<String> items) {
        NodeList children = listEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            Element e = (Element) n;
            if (!"li".equals(localName(e))) {
                continue;
            }
            String t = liText(e);
            if (!t.isEmpty()) {
                items.add(t);
            }
            NodeList sub = e.getChildNodes();
            for (int j = 0; j < sub.getLength(); j++) {
                Node sn = sub.item(j);
                if (sn.getNodeType() == Node.ELEMENT_NODE) {
                    Element se = (Element) sn;
                    String sl = localName(se);
                    if ("ul".equals(sl) || "ol".equals(sl)) {
                        collectItems(se, items);
                    }
                }
            }
        }
    }

    private String liText(Element li) {
        StringBuilder sb = new StringBuilder();
        NodeList children = li.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.TEXT_NODE) {
                sb.append(n.getTextContent());
            } else if (n.getNodeType() == Node.ELEMENT_NODE) {
                Element e = (Element) n;
                String local = localName(e);
                if (!"ul".equals(local) && !"ol".equals(local)) {
                    sb.append(e.getTextContent());
                }
            }
        }
        return normalize(sb.toString());
    }

    private void handleTable(Element table, List<String> headingPath, List<ParsedBlock> out) {
        List<Element> rows = allRows(table);
        if (rows.isEmpty()) {
            return;
        }
        // Заголовки — первая строка с ячейками th.
        List<String> headers = new ArrayList<>();
        int headerRowIdx = -1;
        for (int i = 0; i < rows.size(); i++) {
            List<Element> ths = childElements(rows.get(i), "th");
            if (!ths.isEmpty()) {
                headerRowIdx = i;
                for (Element th : ths) {
                    headers.add(textOf(th));
                }
                break;
            }
        }
        // Каждая строка — отдельный блок с повторением названий столбцов.
        for (int i = 0; i < rows.size(); i++) {
            if (i == headerRowIdx) {
                continue;
            }
            Element row = rows.get(i);
            List<Element> cells = childElements(row, "td");
            if (cells.isEmpty()) {
                cells = childElements(row, "th");
            }
            if (cells.isEmpty()) {
                continue;
            }
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < cells.size(); c++) {
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                String header = c < headers.size() && !headers.get(c).isEmpty()
                        ? headers.get(c) : "col" + (c + 1);
                sb.append(header).append(": ").append(textOf(cells.get(c)));
            }
            String rowText = sb.toString().trim();
            if (!rowText.isEmpty()) {
                out.add(new ParsedBlock(joinPath(headingPath), rowText));
            }
        }
    }

    /**
     * Изображение: извлекается только текстовое описание (атрибут {@code alt} или
     * параметр {@code title}/{@code alt}). Технические параметры ({@code src}) и
     * ссылки на вложения ({@code ri:attachment}) не попадают в поисковый текст.
     */
    private void handleImage(Element image, List<String> headingPath, List<ParsedBlock> out) {
        String desc = image.getAttribute("alt");
        if (desc == null || desc.isBlank()) {
            desc = param(image, "title");
        }
        if (desc == null || desc.isBlank()) {
            desc = param(image, "alt");
        }
        if (desc != null && !desc.isBlank()) {
            out.add(new ParsedBlock(joinPath(headingPath), desc.trim()));
        }
    }

    private void handleMacro(Element macro, List<String> headingPath, List<ParsedBlock> out) {
        String name = macro.getAttribute("ac:name");
        switch (name) {
            case "panel", "info", "note", "warning", "tip", "expand" -> {
                Element body = findChild(macro, "rich-text-body");
                if (body != null) {
                    walk(body, headingPath, out);
                }
            }
            case "include" -> {
                String target = param(macro, "page");
                if (target.isEmpty()) {
                    target = param(macro, "pageId");
                }
                if (target.isEmpty()) {
                    target = riPageTarget(macro);
                }
                if (!target.isEmpty()) {
                    out.add(new ParsedBlock(joinPath(headingPath), "Включает страницу: " + target));
                }
            }
            case "excerpts" -> {
                String target = param(macro, "page");
                if (target.isEmpty()) {
                    target = riPageTarget(macro);
                }
                if (!target.isEmpty()) {
                    out.add(new ParsedBlock(joinPath(headingPath), "Включает фрагмент страницы: " + target));
                }
            }
            default -> LOG.fine("Пропускаем макрос: " + name);
        }
    }

    // --- вспомогательные методы ---

    private static int levelOf(Element el) {
        String name = localName(el);
        if (name.length() == 2 && name.charAt(0) == 'h') {
            int d = name.charAt(1) - '0';
            if (d >= 1 && d <= 6) {
                return d;
            }
        }
        return 6;
    }

    private static String textOf(Element el) {
        return normalize(el.getTextContent());
    }

    private static String normalize(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("\\s+", " ").trim();
    }

    private static String joinPath(List<String> path) {
        return String.join(" > ", path);
    }

    private static String localName(Element e) {
        String ln = e.getLocalName();
        return ln != null ? ln : e.getTagName();
    }

    /**
     * Собирает только собственные строки таблицы: прямые {@code tr} и {@code tr}
     * внутри {@code thead}/{@code tbody}/{@code tfoot}. Строки вложенных таблиц
     * (внутри ячеек) не добавляются — их текст сохраняется как часть ячейки.
     */
    private List<Element> allRows(Element table) {
        List<Element> rows = new ArrayList<>();
        for (Element child : directChildren(table)) {
            String local = localName(child);
            if ("tr".equals(local)) {
                rows.add(child);
            } else if ("thead".equals(local) || "tbody".equals(local) || "tfoot".equals(local)) {
                rows.addAll(childElements(child, "tr"));
            }
        }
        return rows;
    }

    private List<Element> directChildren(Element parent) {
        List<Element> out = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE) {
                out.add((Element) n);
            }
        }
        return out;
    }

    private List<Element> childElements(Element parent, String local) {
        List<Element> out = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && local.equals(localName((Element) n))) {
                out.add((Element) n);
            }
        }
        return out;
    }

    private Element findChild(Element parent, String local) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && local.equals(localName((Element) n))) {
                return (Element) n;
            }
        }
        return null;
    }

    private String param(Element macro, String name) {
        NodeList params = macro.getElementsByTagName("ac:parameter");
        for (int i = 0; i < params.getLength(); i++) {
            Element p = (Element) params.item(i);
            if (name.equals(p.getAttribute("ac:name"))) {
                return normalize(p.getTextContent());
            }
        }
        return "";
    }

    /** Извлекает название целевой страницы из элемента {@code ri:page} (если есть). */
    private String riPageTarget(Element macro) {
        NodeList pages = macro.getElementsByTagNameNS(RI_NS, "page");
        if (pages.getLength() > 0) {
            Element page = (Element) pages.item(0);
            String title = page.getAttributeNS(RI_NS, "content-title");
            if (title == null || title.isEmpty()) {
                title = page.getAttribute("ri:content-title");
            }
            if (title != null && !title.isEmpty()) {
                return title;
            }
        }
        return "";
    }
}

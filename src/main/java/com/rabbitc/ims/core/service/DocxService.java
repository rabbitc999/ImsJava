package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 通用办公文档生成服务：纯代码生成最小 Office Open XML 包，不调用本机办公软件或外部组件。
 *
 * <p>中文由文档内指定的东亚字体呈现；所有写入内容均经 XML 转义，避免特殊字符破坏文档结构。
 * 与 Rust 侧 {@code docx.rs}、{@code score_export.rs} 的输出口径保持一致。
 */
public final class DocxService {

    /** 标题与正文统一使用的东亚字体。 */
    private static final String FONT = "<w:rFonts w:ascii=\"宋体\" w:hAnsi=\"宋体\" w:eastAsia=\"宋体\"/>";

    /** 禁止实例化工具类。 */
    private DocxService() {}

    /**
     * 把标题与键值对渲染为 Word 文档，用于论文过程材料信息单。
     *
     * @param title 文档标题
     * @param rows 键值对列表，每项为 {@code [字段名, 字段内容]}
     * @return Word 文档字节
     */
    public static byte[] renderDocument(String title, List<String[]> rows) {
        StringBuilder body = new StringBuilder();
        body.append(paragraph(title, true, 32));
        List<List<String>> cells = new java.util.ArrayList<>();
        for (String[] row : rows) {
            cells.add(List.of(row.length > 0 ? row[0] : "", row.length > 1 ? row[1] : ""));
        }
        body.append(table(List.of("项目", "内容"), cells, true));
        return wordPackage(body.toString());
    }

    /**
     * 把标题、汇总说明与多列表格渲染为 Word 文档，用于教师成绩表。
     *
     * @param title 文档标题
     * @param subtitle 汇总说明
     * @param headers 表头
     * @param rows 表格行
     * @return Word 文档字节
     */
    public static byte[] renderTableDocument(String title, String subtitle,
                                             List<String> headers, List<List<String>> rows) {
        StringBuilder body = new StringBuilder();
        body.append(paragraph(title, true, 30));
        body.append(paragraph(subtitle, false, 20));
        body.append(table(headers, rows, false));
        return wordPackage(body.toString());
    }

    /**
     * 把标题、表头与数据渲染为 Excel 工作簿字节流，指定列以数值写入便于汇总。
     *
     * @param title 工作表标题
     * @param headers 表头
     * @param rows 数据行
     * @param numericColumns 数值列下标集合
     * @param widths 各列宽度（字符数）
     * @return Excel 工作簿字节
     */
    public static byte[] renderXlsx(String title, List<String> headers, List<List<String>> rows,
                                    Set<Integer> numericColumns, List<Integer> widths) {
        // ---- 工作簿元数据与样式部件 ----
        String contentTypes = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
            + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>"
            + "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>"
            + "</Types>";
        String rels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
            + "</Relationships>";
        String workbook = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
            + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
            + "<sheets><sheet name=\"学生成绩\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>";
        String workbookRels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>"
            + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
            + "</Relationships>";
        String styles = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
            + "<fonts count=\"2\"><font><sz val=\"11\"/><name val=\"宋体\"/></font>"
            + "<font><b/><sz val=\"11\"/><name val=\"宋体\"/></font></fonts>"
            + "<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill>"
            + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFEEF2FF\"/><bgColor indexed=\"64\"/></patternFill></fill></fills>"
            + "<borders count=\"1\"><border/></borders>"
            + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
            + "<cellXfs count=\"2\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>"
            + "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"1\" borderId=\"0\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\"/></cellXfs>"
            + "</styleSheet>";
        // ---- 列宽与标题表头组装 ----
        StringBuilder sheet = new StringBuilder();
        sheet.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
            .append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">");
        if (widths != null && !widths.isEmpty()) {
            sheet.append("<cols>");
            for (int i = 0; i < widths.size(); i++) {
                sheet.append("<col min=\"").append(i + 1).append("\" max=\"").append(i + 1)
                    .append("\" width=\"").append(widths.get(i)).append("\" customWidth=\"1\"/>");
            }
            sheet.append("</cols>");
        }
        sheet.append("<sheetData>");
        sheet.append(rowXml(0, List.of(title), Set.of()));
        sheet.append(rowXml(1, headers, Set.of()));
        // ---- 数据行写入与打包输出 ----
        for (int i = 0; i < rows.size(); i++) {
            sheet.append(rowXml(i + 2, rows.get(i), numericColumns == null ? Set.of() : numericColumns));
        }
        sheet.append("</sheetData></worksheet>");
        return zipPackage(List.of(
            new ZipPart("[Content_Types].xml", contentTypes),
            new ZipPart("_rels/.rels", rels),
            new ZipPart("xl/workbook.xml", workbook),
            new ZipPart("xl/_rels/workbook.xml.rels", workbookRels),
            new ZipPart("xl/styles.xml", styles),
            new ZipPart("xl/worksheets/sheet1.xml", sheet.toString())
        ));
    }

    // ---- Word 文档装配 ----

    /** 打包最小 Word 文档所需的三个 XML 部件。 */
    private static byte[] wordPackage(String body) {
        String contentTypes = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
            + "</Types>";
        String rels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>"
            + "</Relationships>";
        String document = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
            + "<w:body>" + body
            + "<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>"
            + "<w:pgMar w:top=\"1134\" w:right=\"1134\" w:bottom=\"1134\" w:left=\"1134\"/></w:sectPr>"
            + "</w:body></w:document>";
        return zipPackage(List.of(
            new ZipPart("[Content_Types].xml", contentTypes),
            new ZipPart("_rels/.rels", rels),
            new ZipPart("word/document.xml", document)
        ));
    }

    /** 生成表格 XML；两列模式时第一列固定宽度并加浅色底纹。 */
    private static String table(List<String> headers, List<List<String>> rows, boolean twoColumn) {
        StringBuilder xml = new StringBuilder(
            "<w:tbl><w:tblPr><w:tblW w:w=\"5000\" w:type=\"pct\"/><w:tblBorders>"
            + "<w:top w:val=\"single\" w:sz=\"4\"/><w:left w:val=\"single\" w:sz=\"4\"/>"
            + "<w:bottom w:val=\"single\" w:sz=\"4\"/><w:right w:val=\"single\" w:sz=\"4\"/>"
            + "<w:insideH w:val=\"single\" w:sz=\"4\"/><w:insideV w:val=\"single\" w:sz=\"4\"/>"
            + "</w:tblBorders></w:tblPr><w:tr>");
        for (int i = 0; i < headers.size(); i++) {
            xml.append(cell(headers.get(i), true, twoColumn && i == 0));
        }
        xml.append("</w:tr>");
        for (List<String> row : rows) {
            xml.append("<w:tr>");
            for (int i = 0; i < row.size(); i++) {
                xml.append(cell(row.get(i), false, twoColumn && i == 0));
            }
            xml.append("</w:tr>");
        }
        return xml.append("</w:tbl>").toString();
    }

    /** 生成 Word 段落 XML，按字号与粗体控制标题样式。 */
    private static String paragraph(String text, boolean bold, int halfPoints) {
        String run = bold
            ? "<w:rPr>" + FONT + "<w:b/><w:sz w:val=\"" + halfPoints + "\"/></w:rPr>"
            : "<w:rPr>" + FONT + "<w:sz w:val=\"" + halfPoints + "\"/></w:rPr>";
        return "<w:p><w:r>" + run + "<w:t xml:space=\"preserve\">" + xmlEscape(text) + "</w:t></w:r></w:p>";
    }

    /** 生成 Word 表格单元格 XML。 */
    private static String cell(String text, boolean bold, boolean label) {
        String width = label ? "<w:tcW w:w=\"1800\" w:type=\"dxa\"/>" : "";
        String shade = label ? "<w:shd w:fill=\"F2F4F8\"/>" : "";
        String run = bold ? "<w:rPr><w:b/></w:rPr>" : "";
        return "<w:tc><w:tcPr>" + width + shade + "</w:tcPr><w:p><w:r>" + FONT + run
            + "<w:t xml:space=\"preserve\">" + xmlEscape(text) + "</w:t></w:r></w:p></w:tc>";
    }

    // ---- Excel 工作表装配 ----

    /** 生成一行 Excel 单元格 XML，支持文本与数值两种写法。 */
    private static String rowXml(int rowIndex, List<String> values, Set<Integer> numericColumns) {
        StringBuilder xml = new StringBuilder("<row r=\"").append(rowIndex + 1).append("\">");
        for (int col = 0; col < values.size(); col++) {
            String ref = columnName(col) + (rowIndex + 1);
            String value = values.get(col) == null ? "" : values.get(col);
            String style = rowIndex <= 1 ? " s=\"1\"" : "";
            if (rowIndex > 1 && numericColumns.contains(col) && isNumber(value)) {
                xml.append("<c r=\"").append(ref).append('"').append(style)
                    .append("><v>").append(value).append("</v></c>");
            } else {
                xml.append("<c r=\"").append(ref).append('"').append(style)
                    .append(" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                    .append(xmlEscape(value)).append("</t></is></c>");
            }
        }
        return xml.append("</row>").toString();
    }

    /** 将 0 起始列下标转换为 Excel 列名。 */
    private static String columnName(int index) {
        StringBuilder out = new StringBuilder();
        int value = index + 1;
        while (value > 0) {
            int rem = (value - 1) % 26;
            out.insert(0, (char) ('A' + rem));
            value = (value - 1) / 26;
        }
        return out.toString();
    }

    /** 判断文本是否为可直接写入 Excel 的数值。 */
    private static boolean isNumber(String raw) {
        if (raw.isEmpty()) {
            return false;
        }
        try {
            Double.parseDouble(raw);
            return true;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    // ---- 通用打包与转义 ----

    /** 将 XML 部件打包为 ZIP 文档。 */
    private static byte[] zipPackage(List<ZipPart> parts) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer, StandardCharsets.UTF_8)) {
            zip.setLevel(Deflater.DEFAULT_COMPRESSION);
            for (ZipPart part : parts) {
                zip.putNextEntry(new ZipEntry(part.name()));
                zip.write(part.content().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw ApiError.internal("生成办公文档失败，请稍后重试");
        }
        return buffer.toByteArray();
    }

    /** 转义 XML 中的特殊字符。 */
    private static String xmlEscape(String text) {
        return (text == null ? "" : text)
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;");
    }

    /** ZIP 内的单个 XML 部件。 */
    private record ZipPart(String name, String content) {}
}

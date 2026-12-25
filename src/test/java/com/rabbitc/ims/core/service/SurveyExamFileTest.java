package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.core.model.ModelCatalog;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.dialect.SqlDialect;
import com.rabbitc.ims.db.mapper.SqliteGenericMapper;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.security.DataScope;
import com.rabbitc.ims.security.PermissionSnapshot;
import com.rabbitc.ims.security.TokenService;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/** 基于 SQLite 测试库验证问卷、试卷、文件分类上传、成绩表与办公文档生成口径。 */
class SurveyExamFileTest {

    /** 测试库文件，每个用例独立重建，避免并发占用同一句柄。 */
    private static final String DB_FILE = "target/test-business.db";
    /** 测试库 JDBC 地址。 */
    private static final String JDBC = "jdbc:sqlite:" + DB_FILE;

    /** 公共业务支撑服务。 */
    private FileAccessService access;
    /** 问卷服务。 */
    private SurveyService survey;
    /** 试卷服务。 */
    private ExamService exam;
    /** 分类文件服务。 */
    private PortalFileService portalFiles;
    /** 成绩导出服务。 */
    private ScoreExportService scoreExport;
    /** 保持测试库存活的连接。 */
    private Connection keepAlive;
    /** 持有通用 Mapper 的会话。 */
    private SqlSession session;
    /** 管理员权限快照。 */
    private PermissionSnapshot admin;

    /** 按元数据建表并装配真实通用 Mapper 与业务服务。 */
    @BeforeEach
    void setUp() throws Exception {
        java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(DB_FILE));
        keepAlive = DriverManager.getConnection(JDBC);
        UnpooledDataSource ds = new UnpooledDataSource("org.sqlite.JDBC", JDBC, null, null);
        Configuration cfg = new Configuration(new Environment("test", new JdbcTransactionFactory(), ds));
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("mapper/sqlite/GenericMapper.xml")) {
            assertNotNull(in);
            new XMLMapperBuilder(in, cfg, "mapper/sqlite/GenericMapper.xml", cfg.getSqlFragments()).parse();
        }
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(cfg);
        session = factory.openSession(true);
        SqliteGenericMapper sqlite = session.getMapper(SqliteGenericMapper.class);
        DbExecutor db = new DbExecutor(null, null, sqlite, Dialect.SQLITE);
        ModelRegistry registry = new ModelRegistry(ModelCatalog.all(), true);
        SqlDialect sql = db.sqlDialect();
        try (Statement st = keepAlive.createStatement()) {
            for (ModelMeta meta : ModelCatalog.all()) {
                List<String> columns = new ArrayList<>();
                for (FieldDef field : meta.columnFields()) {
                    if (field.ty == FieldType.ASSOCIATION_MODEL || field.ty == FieldType.AGGREGATION) {
                        continue;
                    }
                    columns.add(sql.quote(field.column) + " " + sql.columnType(field.rust, field));
                }
                st.execute("CREATE TABLE IF NOT EXISTS " + sql.quote(meta.table)
                    + " (" + String.join(", ", columns) + ")");
            }
        }
        TokenService tokens = new TokenService("test-only-secret", 24);
        AuthService auth = new AuthService(db, tokens, registry);
        access = new FileAccessService(db, registry, auth, tokens, ds);
        survey = new SurveyService(access);
        exam = new ExamService(access);
        portalFiles = new PortalFileService(access);
        scoreExport = new ScoreExportService(access);
        admin = new PermissionSnapshot("admin-1", ModelPermission.SUPER_ADMIN, 1L,
            "admin", null, Set.of(), Set.of(), DataScope.ALL, null);
    }

    /** 释放会话与测试库连接。 */
    @AfterEach
    void tearDown() throws Exception {
        if (session != null) {
            session.close();
        }
        if (keepAlive != null) {
            keepAlive.close();
        }
    }

    /** 验证 Word 与 Excel 都是有效 Office 包并包含中文业务内容。 */
    @Test
    void renderChineseOfficeDocuments() throws Exception {
        byte[] docx = DocxService.renderTableDocument("学生成绩表", "共 1 条记录",
            ScoreExportService.HEADERS,
            List.of(List.of("20260001", "示例学生", "2026", "示例学院", "示例班级",
                "示例题目", "88", "90", "85", "89", "良好")));
        byte[] xlsx = DocxService.renderXlsx("学生成绩表", ScoreExportService.HEADERS,
            List.of(List.of("20260001", "示例学生", "2026", "示例学院", "示例班级",
                "示例题目", "88", "90", "85", "89", "良好")),
            Set.of(6, 7, 8, 9), List.of(12, 10, 8, 18, 20, 48, 10, 10, 10, 10, 8));
        String docXml = zipEntry(docx, "word/document.xml");
        assertTrue(docXml.contains("宋体"));
        assertTrue(docXml.contains("示例学生"));
        assertTrue(docXml.contains("学生成绩表"));
        assertTrue(zipEntry(xlsx, "xl/worksheets/sheet1.xml").contains("示例学生"));
        assertTrue(zipEntry(xlsx, "xl/worksheets/sheet1.xml").contains("<v>88</v>"));
    }

    /** 验证学生毕业论文上传、归属、下载与删除，以及伪装文件被拒绝。 */
    @Test
    void portalThesisUploadDownloadDelete() {
        access.insert(access.meta("disStudent"), Map.of(
            "id", "stu-1", "name", "示例学生", "studentNo", "20260001",
            "cohort", 2026, "status", "STUDYING"));
        access.insert(access.meta("disPaper"), Map.of(
            "id", "paper-1", "studentId", "stu-1", "teacherId", "tea-1",
            "cohort", 2026, "studentName", "示例学生", "title", "示例题目"));
        FileAccessService.PortalIdentity student = new FileAccessService.PortalIdentity(
            "u-stu", "stu-1", "student", "示例学生", "student", "STUDYING");
        assertEquals(1, ((List<?>) portalFiles.categories("student").get("categories")).size());
        assertTrue(((List<?>) portalFiles.categories("teacher").get("categories")).size() >= 2);
        byte[] pdf = "%PDF-1.4\n示例论文".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> stored = portalFiles.upload(student, "student", "THESIS", "论文.pdf",
            "application/pdf", pdf);
        assertEquals("paper-1", stored.get("paperId"));
        assertEquals("THESIS", stored.get("category"));
        String id = String.valueOf(stored.get("id"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) portalFiles.list(student, "student", null).get("items");
        assertEquals(1, items.size());
        PortalFileService.Download download = portalFiles.download(student, "student", id);
        assertArrayEquals(pdf, download.data());
        ApiError bad = assertThrows(ApiError.class, () -> portalFiles.upload(student, "student", "THESIS",
            "伪装.pdf", "application/pdf", "not-a-pdf".getBytes(StandardCharsets.UTF_8)));
        assertTrue(bad.getMessage().contains("文件内容与扩展名不符"));
        portalFiles.delete(student, "student", id);
        assertTrue(((List<?>) portalFiles.list(student, "student", null).get("items")).isEmpty());
    }

    /** 验证主观题按 Unicode 字符数校验，且平均分只计选择题。 */
    @Test
    void surveyUnicodeLengthAndChoiceOnlyAverage() {
        access.insert(access.meta("disTeacher"), Map.of("id", "tea-1", "name", "示例教师", "status", "ACTIVE"));
        access.insert(access.meta("disStudent"), Map.of(
            "id", "stu-1", "name", "示例学生", "cohort", 2026, "status", "STUDYING"));
        access.insert(access.meta("disPaper"), Map.of(
            "id", "paper-1", "studentId", "stu-1", "teacherId", "tea-1", "cohort", 2026));
        Map<String, Object> choice = survey.adminSaveQuestion(admin, Map.of(
            "title", "总体评价", "kind", "SINGLE", "sortNo", 1, "enabled", true,
            "options", List.of(Map.of("label", "优秀", "score", 10, "isCorrect", true),
                Map.of("label", "良好", "score", 6, "isCorrect", false))), "-");
        String choiceId = String.valueOf(choice.get("id"));
        Map<String, Object> textQuestion = survey.adminSaveQuestion(admin, Map.of(
            "title", "改进建议", "kind", "TEXT", "sortNo", 2, "enabled", true,
            "minLength", 2, "maxLength", 3), "-");
        String textId = String.valueOf(textQuestion.get("id"));
        FileAccessService.PortalIdentity student = new FileAccessService.PortalIdentity(
            "u-stu", "stu-1", "student", "示例学生", "student", "STUDYING");
        Map<String, Object> loaded = survey.studentQuestions(student);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> questions = (List<Map<String, Object>>) loaded.get("questions");
        String optionId = "";
        for (Map<String, Object> question : questions) {
            if (choiceId.equals(String.valueOf(question.get("id")))
                && question.get("options") instanceof List<?> opts && !opts.isEmpty()
                && opts.getFirst() instanceof Map<?, ?> first) {
                optionId = String.valueOf(first.get("id"));
            }
        }
        assertFalse(optionId.isEmpty());
        final String selectedOptionId = optionId;
        // ---- 主观题按 Unicode 字符数校验：4 个表情占 8 个 UTF-16 单元，但超限按字符数判定 ----
        ApiError tooLong = assertThrows(ApiError.class, () -> survey.studentSubmit(student, Map.of(
            "answers", List.of(Map.of("questionId", choiceId, "optionIds", List.of(selectedOptionId)),
                Map.of("questionId", textId, "text", "😀😀😀😀"))), "-"));
        assertTrue(tooLong.getMessage().contains("最多 3 个字符"));
        Map<String, Object> submission = survey.studentSubmit(student, Map.of(
            "answers", List.of(Map.of("questionId", choiceId, "optionIds", List.of(selectedOptionId)),
                Map.of("questionId", textId, "text", "😀😀"))), "-");
        assertEquals("10.0", String.valueOf(submission.get("avgScore")));
    }

    /** 验证试卷占分数比例超 100 时返回中文警告但不阻止保存。 */
    @Test
    void examRatioWarningAndPaperSave() {
        access.insert(access.meta("disTeacher"), Map.of("id", "tea-1", "name", "示例教师", "status", "ACTIVE"));
        FileAccessService.PortalIdentity teacher = new FileAccessService.PortalIdentity(
            "u-tea", "tea-1", "teacher", "示例教师", "teacher", "ACTIVE");
        exam.teacherSavePaper(teacher, Map.of(
            "title", "期末试卷一", "passScore", 60, "scoreRatio", 60, "totalScore", 100,
            "useForFinalScore", true, "enabled", true), "-");
        Map<String, Object> second = exam.teacherSavePaper(teacher, Map.of(
            "title", "补考试卷", "passScore", 60, "scoreRatio", 60, "totalScore", 100,
            "useForFinalScore", true, "enabled", true), "-");
        assertTrue(String.valueOf(second.getOrDefault("ratioWarning", "")).contains("超过 100%"));
        Map<String, Object> papers = exam.teacherPapers(teacher);
        assertTrue(String.valueOf(papers.get("ratioWarning")).contains("超过 100%"));
    }

    /** 验证成绩表表头与教师所带学生范围过滤，并支持 Word 导出。 */
    @Test
    void scoreExportRowsAndWordFormat() {
        access.insert(access.meta("disTeacher"), Map.of("id", "tea-1", "name", "示例教师", "status", "ACTIVE"));
        access.insert(access.meta("disStudent"), Map.of(
            "id", "stu-1", "name", "示例学生", "studentNo", "20260001", "cohort", 2026,
            "status", "STUDYING", "classId", "cls-1"));
        access.insert(access.meta("disDepartment"), Map.of("id", "dep-1", "name", "示例学院"));
        access.insert(access.meta("disClass"), Map.of("id", "cls-1", "name", "示例班级", "departmentId", "dep-1"));
        access.insert(access.meta("disPaper"), Map.of(
            "id", "paper-1", "studentId", "stu-1", "teacherId", "tea-1",
            "cohort", 2026, "departmentId", "dep-1", "title", "示例题目"));
        access.insert(access.meta("disScore"), Map.of(
            "id", "score-1", "paperId", "paper-1", "thesisScore", "88", "defenseScore", "90",
            "examScore", "85", "comprehensiveScore", "89", "grade", "良好"));
        FileAccessService.PortalIdentity teacher = new FileAccessService.PortalIdentity(
            "u-tea", "tea-1", "teacher", "示例教师", "teacher", "ACTIVE");
        List<ScoreExportService.ScoreRow> rows = scoreExport.rows(teacher, Map.of());
        assertEquals(1, rows.size());
        assertEquals("示例学生", rows.getFirst().studentName());
        assertEquals("示例学院", rows.getFirst().departmentName());
        ScoreExportService.Download doc = scoreExport.export(teacher, "docx", Map.of());
        assertTrue(doc.name().startsWith("学生成绩表_示例教师_"));
        assertTrue(doc.contentType().contains("wordprocessingml"));
        assertArrayEquals(new byte[]{'P', 'K', 0x03, 0x04}, java.util.Arrays.copyOf(doc.data(), 4));
        assertEquals(11, ScoreExportService.HEADERS.size());
    }

    /** 从内存 ZIP 包中读取指定 XML 部件内容。 */
    private static String zipEntry(byte[] zipBytes, String entryName) throws Exception {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entryName.equals(entry.getName())) {
                    return new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        return "";
    }
}

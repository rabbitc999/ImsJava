package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.core.model.ModelCatalog;
import com.rabbitc.ims.core.service.DissertationConfig.CohortWeights;
import com.rabbitc.ims.core.service.DissertationConfig.ScoreWindow;
import com.rabbitc.ims.core.service.DissertationService.PortalIdentity;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.mapper.SqliteGenericMapper;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.security.DataScope;
import com.rabbitc.ims.security.PermissionSnapshot;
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

import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 基于 SQLite 测试库验证毕业论文流程、届别归档锁定、成绩比例、评分窗口与师生分配口径。 */
class DissertationServiceTest {

    /** 测试库文件，每个用例独立重建，保证多连接共享同一份表结构。 */
    private static final String DB_FILE = "target/test-dissertation.db";
    /** 测试库 JDBC 地址。 */
    private static final String JDBC = "jdbc:sqlite:" + DB_FILE;

    /** 毕业论文业务服务。 */
    private DissertationService service;
    /** 保持测试库存活的连接。 */
    private Connection keepAlive;
    /** 持有通用 Mapper 的会话。 */
    private SqlSession session;
    /** 管理员权限快照。 */
    private PermissionSnapshot admin;

    /** 建表并装配真实通用 Mapper 与服务。 */
    @BeforeEach
    void setUp() throws Exception {
        java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(DB_FILE));
        keepAlive = DriverManager.getConnection(JDBC);
        try (Statement st = keepAlive.createStatement()) {
            st.execute("CREATE TABLE sys_setting (setting_id VARCHAR(255) PRIMARY KEY, setting_key VARCHAR(255),"
                    + " setting_value VARCHAR(255), updated_at VARCHAR(255))");
            st.execute("CREATE TABLE sys_audit_log (log_id VARCHAR(255) PRIMARY KEY, actor_id VARCHAR(255),"
                    + " actor_name VARCHAR(255), action_name VARCHAR(255), model_name VARCHAR(255),"
                    + " target_id VARCHAR(255), detail VARCHAR(255), ip VARCHAR(255), created_at VARCHAR(255))");
            st.execute("CREATE TABLE sys_portal_user (id VARCHAR(255) PRIMARY KEY, portal_id VARCHAR(255),"
                    + " account VARCHAR(255), password_hash VARCHAR(255), name VARCHAR(255), gender VARCHAR(255),"
                    + " cohort INTEGER, status VARCHAR(255), email VARCHAR(255), email_verified INTEGER,"
                    + " profile_id VARCHAR(255), department_id VARCHAR(255), token_version INTEGER, created_at VARCHAR(255))");
            st.execute("CREATE TABLE dis_department (id VARCHAR(255) PRIMARY KEY, name VARCHAR(255), remark VARCHAR(255))");
            st.execute("CREATE TABLE dis_profession (id VARCHAR(255) PRIMARY KEY, department_id VARCHAR(255), name VARCHAR(255))");
            st.execute("CREATE TABLE dis_class (id VARCHAR(255) PRIMARY KEY, name VARCHAR(255),"
                    + " profession_id VARCHAR(255), department_id VARCHAR(255), duration_years INTEGER,"
                    + " cohort INTEGER, class_type VARCHAR(255), grade INTEGER)");
            st.execute("CREATE TABLE dis_direction (id VARCHAR(255) PRIMARY KEY, name VARCHAR(255))");
            st.execute("CREATE TABLE dis_teacher (id VARCHAR(255) PRIMARY KEY, teacher_no VARCHAR(255),"
                    + " name VARCHAR(255), gender VARCHAR(255), status VARCHAR(255), post VARCHAR(255),"
                    + " education VARCHAR(255), qq VARCHAR(255), wechat VARCHAR(255), phone VARCHAR(255),"
                    + " detail VARCHAR(255), advisor_capacity INTEGER, defense_capacity INTEGER)");
            st.execute("CREATE TABLE dis_student (id VARCHAR(255) PRIMARY KEY, class_id VARCHAR(255),"
                    + " name VARCHAR(255), gender VARCHAR(255), student_no VARCHAR(255), cohort INTEGER,"
                    + " status VARCHAR(255), teacher_id VARCHAR(255), detail VARCHAR(255), grade INTEGER,"
                    + " preferred_teacher_id VARCHAR(255))");
            st.execute("CREATE TABLE dis_paper (id VARCHAR(255) PRIMARY KEY, student_id VARCHAR(255),"
                    + " teacher_id VARCHAR(255), cohort INTEGER, department_id VARCHAR(255), title VARCHAR(255),"
                    + " nature VARCHAR(255), type VARCHAR(255), source VARCHAR(255), difficulty VARCHAR(255),"
                    + " current_stage VARCHAR(255), defense_teacher_id VARCHAR(255))");
            st.execute("CREATE TABLE dis_progress (id VARCHAR(255) PRIMARY KEY, paper_id VARCHAR(255),"
                    + " step_no INTEGER, stage_code VARCHAR(255), stage_name VARCHAR(255), status VARCHAR(255),"
                    + " submitter_id VARCHAR(255), submitted_at VARCHAR(255), reviewed_at VARCHAR(255),"
                    + " reviewer_id VARCHAR(255), comment VARCHAR(255), attachment_name VARCHAR(255), version VARCHAR(255))");
            st.execute("CREATE TABLE dis_score (id VARCHAR(255) PRIMARY KEY, paper_id VARCHAR(255),"
                    + " proposal_score VARCHAR(255), midterm_score VARCHAR(255), thesis_score VARCHAR(255),"
                    + " defense_score VARCHAR(255), comprehensive_score VARCHAR(255), grade VARCHAR(255),"
                    + " status VARCHAR(255), scored_by VARCHAR(255), scored_at VARCHAR(255), exam_score VARCHAR(255))");
        }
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
        MetaService metaService = new MetaService(registry, db);
        CrudService crud = new CrudService(registry, metaService, db);
        service = new DissertationService(crud);
        admin = new PermissionSnapshot("admin-1", ModelPermission.SUPER_ADMIN, 1L,
                "admin", null, Set.of(), Set.of(), DataScope.ALL, null);
    }

    /** 释放会话与数据库连接。 */
    @AfterEach
    void tearDown() throws Exception {
        if (session != null) {
            session.close();
        }
        if (keepAlive != null) {
            keepAlive.close();
        }
    }

    /** 插入院系、教师、学生与论文基础档案。 */
    private void seedBase() {
        try (Statement st = keepAlive.createStatement()) {
            st.execute("INSERT INTO dis_department VALUES ('d1','人工智能学院','')");
            st.execute("INSERT INTO dis_profession VALUES ('p1','d1','计算机科学与技术')");
            st.execute("INSERT INTO dis_class VALUES ('c1','22计科本2班','p1','d1',4,2026,'本科',22)");
            st.execute("INSERT INTO dis_teacher VALUES ('t1','T20260001','教师甲','男','ACTIVE','教授','博士','','','','',10,10)");
            st.execute("INSERT INTO dis_teacher VALUES ('t2','T20260002','教师乙','女','ACTIVE','副教授','博士','','','','',10,10)");
            st.execute("INSERT INTO dis_student VALUES ('s1','c1','学生甲','男','2242151202',2026,'GRADUATED','t1','',22,'t1')");
            st.execute("INSERT INTO dis_student VALUES ('s2','c1','学生乙','女','2342151203',2027,'STUDYING','t2','',23,'t1')");
            st.execute("INSERT INTO dis_paper VALUES ('p1','s1','t1',2026,'d1','边缘视觉小车','应用','设计','自选','中','TOPIC_CONFIRM','t2')");
            st.execute("INSERT INTO dis_paper VALUES ('p2','s2','t2',2027,'d1','智能问答系统','应用','设计','自选','中','TOPIC_CONFIRM','')");
            st.execute("INSERT INTO sys_portal_user VALUES ('a1','portal-student','2242151202','','学生甲','男',2026,"
                    + "'STUDYING','',0,'s1','d1',0,'')");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 构造用户侧身份。 */
    private static PortalIdentity identity(String portal, String profileId) {
        return new PortalIdentity("u-" + profileId, "account", "演示用户", portal, profileId, "d1", 0L);
    }

    /** 验证学号前缀绑定届别、默认配置与按届别归档锁定比例。 */
    @Test
    void cohortBindingAndArchivedCohortLocksWeights() {
        assertEquals(2025, DissertationSupport.cohortOfStudentNo("2142151201"));
        assertEquals(2026, DissertationSupport.cohortOfStudentNo("2242151202"));
        assertEquals(2027, DissertationSupport.cohortOfStudentNo("2342151203"));
        assertEquals(0, DissertationSupport.cohortOfStudentNo("invalid"));

        seedBase();
        Map<String, Object> config = service.getConfig().toMap();
        assertEquals("0.4000", config.get("thesisWeight"));
        assertEquals("0.6000", config.get("defenseWeight"));
        @SuppressWarnings("unchecked")
        Map<String, Object> weights = (Map<String, Object>) config.get("cohortWeights");
        @SuppressWarnings("unchecked")
        Map<String, Object> closed = (Map<String, Object>) weights.get("2026");
        assertEquals(Boolean.TRUE, closed.get("locked"));
        assertEquals("2026届已全部毕业归档，分数比例不可修改", closed.get("lockReason"));
        @SuppressWarnings("unchecked")
        Map<String, Object> open = (Map<String, Object>) weights.get("2027");
        assertEquals(Boolean.FALSE, open.get("locked"));

        ApiError denied = assertThrows(ApiError.class, () -> service.saveCohortWeights(admin,
                Map.of("cohort", 2026, "thesisWeight", 0.5, "defenseWeight", 0.5, "examWeight", 0), ""));
        assertEquals(400, denied.status());
        assertTrue(denied.getMessage().contains("2026届已全部毕业归档"));

        Map<String, Object> saved = service.saveCohortWeights(admin,
                Map.of("cohort", 2027, "thesisWeight", 0.5, "defenseWeight", 0.3, "examWeight", 0.2), "");
        @SuppressWarnings("unchecked")
        Map<String, Object> after = (Map<String, Object>) saved.get("cohortWeights");
        @SuppressWarnings("unchecked")
        Map<String, Object> w2027 = (Map<String, Object>) after.get("2027");
        assertEquals("0.5", w2027.get("thesisWeight"));
        assertEquals("0.3", w2027.get("defenseWeight"));
        assertEquals("0.2", w2027.get("examWeight"));
    }

    /** 验证权重校验、评分窗口拒绝与成绩按届别比例计算并幂等。 */
    @Test
    void scoreWeightsWindowAndIdempotency() {
        seedBase();
        ApiError badSum = assertThrows(ApiError.class, () -> service.saveConfig(admin,
                Map.of("thesisWeight", 0.4, "defenseWeight", 0.4, "examWeight", 0.4), ""));
        assertEquals(400, badSum.status());
        assertTrue(badSum.getMessage().contains("权重之和必须为 1"));

        String future = java.time.LocalDateTime.now().plusDays(3)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        service.saveConfig(admin, Map.of("windows", Map.of("DEFENSE",
                Map.of("startAt", future, "endAt", ""))), "");
        ApiError windowBlocked = assertThrows(ApiError.class, () -> service.saveScore(
                identity("teacher", "t2"), Map.of("paperId", "p2", "thesisScore", 85, "defenseScore", 90), ""));
        assertEquals(400, windowBlocked.status());
        assertTrue(windowBlocked.getMessage().contains("评分窗口尚未开放"));

        service.saveConfig(admin, Map.of("windows",
                java.util.Collections.singletonMap("DEFENSE", null)), "");
        Map<String, Object> first = service.saveScore(identity("teacher", "t2"),
                Map.of("paperId", "p2", "thesisScore", 80, "defenseScore", 90, "comment", "优良"), "");
        assertEquals(false, first.get("idempotent"));
        @SuppressWarnings("unchecked")
        Map<String, Object> score = (Map<String, Object>) first.get("score");
        assertEquals("86.0", score.get("comprehensiveScore"));
        assertEquals("良好", score.get("grade"));
        assertEquals("0", score.get("proposalScore"));
        assertEquals("0", score.get("midtermScore"));

        Map<String, Object> second = service.saveScore(identity("teacher", "t2"),
                Map.of("paperId", "p2", "thesisScore", 80, "defenseScore", 90), "");
        assertEquals(true, second.get("idempotent"));
    }

    /** 验证过程提交、审核回退与已归档届别拒绝审核。 */
    @Test
    void stageSubmitReviewAndArchivedLock() {
        seedBase();
        Map<String, Object> submitted = service.submitStage(identity("student", "s2"),
                "student", Map.of("stageCode", "TOPIC_CONFIRM", "attachmentName", "选题确认.pdf", "comment", "已提交"), "");
        assertEquals("SUBMITTED", submitted.get("status"));
        assertEquals("1.0", submitted.get("version"));

        Map<String, Object> rejected = service.reviewStage(identity("teacher", "t2"),
                Map.of("decision", "REJECT", "comment", "请补充题目说明"), "p2", "");
        assertEquals("REJECTED", rejected.get("decision"));

        Map<String, Object> resubmitted = service.submitStage(identity("student", "s2"),
                "student", Map.of("paperId", "p2", "stageCode", "TOPIC_CONFIRM", "attachmentName", "选题确认.pdf"), "");
        assertEquals("2.0", resubmitted.get("version"));

        Map<String, Object> approved = service.reviewStage(identity("teacher", "t2"),
                Map.of("decision", "APPROVE"), "p2", "");
        assertEquals("APPROVED", approved.get("decision"));

        Map<String, Object> papers = service.teacherPapers(identity("teacher", "t2"), Map.of());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) papers.get("rows");
        assertEquals(1, rows.size());
        assertEquals(Boolean.FALSE, rows.getFirst().get("reviewLocked"));

        // 已归档届别禁止审核过程材料，列表返回中文锁定原因。
        try (Statement st = keepAlive.createStatement()) {
            st.execute("INSERT INTO dis_progress VALUES ('prog-archived','p1',2,'TASK_BOOK','任务书下达',"
                    + "'SUBMITTED','t1','2026-01-01 10:00:00','','','','任务书.pdf','1.0')");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        ApiError locked = assertThrows(ApiError.class, () -> service.reviewStage(identity("teacher", "t1"),
                Map.of("decision", "APPROVE"), "p1", ""));
        assertEquals(400, locked.status());
        assertTrue(locked.getMessage().contains("不能审核过程材料"));
        Map<String, Object> archived = service.adminPapers(admin, Map.of("cohort", "2026"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> archivedRows = (List<Map<String, Object>>) archived.get("rows");
        assertEquals(Boolean.TRUE, archivedRows.getFirst().get("reviewLocked"));
        assertEquals("2026届已全部毕业归档", archivedRows.getFirst().get("reviewLockReason"));
    }

    /** 验证管理员手动分配冲突（师生同人、教师名额）与自动分配。 */
    @Test
    void teacherAssignmentEnforcesDistinctAndCapacity() {
        seedBase();
        ApiError sameTeacher = assertThrows(ApiError.class, () -> service.adminAssignTeachers(admin,
                Map.of("studentId", "s2", "advisorTeacherId", "t2", "defenseTeacherId", "t2"), ""));
        assertEquals(400, sameTeacher.status());
        assertTrue(sameTeacher.getMessage().contains("不能与指导老师为同一人"));

        service.saveConfig(admin, Map.of("advisorCapacity", 1, "defenseCapacity", 1), "");
        try (Statement st = keepAlive.createStatement()) {
            st.execute("UPDATE dis_teacher SET advisor_capacity = 1 WHERE id = 't1'");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        ApiError full = assertThrows(ApiError.class, () -> service.adminAssignTeachers(admin,
                Map.of("studentId", "s2", "advisorTeacherId", "t1", "defenseTeacherId", "t2"), ""));
        assertEquals(409, full.status());
        assertTrue(full.getMessage().contains("名额已满"));

        service.saveConfig(admin, Map.of("advisorCapacity", 10, "defenseCapacity", 10), "");
        Map<String, Object> assigned = service.adminAssignTeachers(admin,
                Map.of("mode", "AUTO", "cohort", 2027, "overwrite", true), "");
        assertEquals(1, assigned.get("covered"));
        Map<String, Object> overview = service.adminAssignmentOverview(admin, Map.of("cohort", "2027"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> students = (List<Map<String, Object>>) overview.get("students");
        assertEquals(1, students.size());
        assertFalse(students.getFirst().get("advisorTeacherId").toString().isEmpty());
        assertNotEquals(students.getFirst().get("advisorTeacherId"), students.getFirst().get("defenseTeacherId"));
    }

    /** 验证统计、字典与材料信息单下载归属校验。 */
    @Test
    void statsDictionariesAndMaterialDownload() {
        seedBase();
        Map<String, Object> stats = service.adminStats(admin, Map.of("cohort", "2027"));
        assertEquals(1, stats.get("total"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> stages = (List<Map<String, Object>>) stats.get("byStage");
        assertEquals(14, stages.size());
        assertEquals(1L, service.adminDepartments(admin, Map.of()).get("total"));
        assertEquals(2L, service.adminTeachers(admin, Map.of()).get("total"));
        assertEquals(2L, service.adminStudents(admin, Map.of()).get("total"));

        try (Statement st = keepAlive.createStatement()) {
            st.execute("INSERT INTO dis_progress VALUES ('prog1','p2',1,'TOPIC_CONFIRM','选题确认','APPROVED',"
                    + "'s2','2026-01-01 10:00:00','','','','选题确认.pdf','1.0')");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        DissertationService.DownloadSheet sheet = service.downloadProgressMaterial(
                identity("student", "s2"), "student", "prog1");
        assertEquals("application/pdf", sheet.contentType());
        assertTrue(new String(sheet.data(), java.nio.charset.StandardCharsets.ISO_8859_1).startsWith("%PDF-1.4"));
        assertTrue(sheet.fileName().startsWith("材料信息_"));

        ApiError denied = assertThrows(ApiError.class, () -> service.downloadProgressMaterial(
                identity("student", "s1"), "student", "prog1"));
        assertEquals(404, denied.status());
    }

    /** 验证成绩换算与届别比例口径的纯函数行为。 */
    @Test
    void pureScoreAndWindowHelpers() {
        assertEquals(new BigDecimal("86.0"), DissertationSupport.comprehensiveScore(
                new BigDecimal("80"), new BigDecimal("90"), null,
                new BigDecimal("0.4"), new BigDecimal("0.6"), BigDecimal.ZERO));
        assertEquals("优秀", DissertationSupport.gradeOf(new BigDecimal("90")));
        assertEquals("不及格", DissertationSupport.gradeOf(new BigDecimal("59.9")));
        DissertationSupport.validateWeights(new BigDecimal("0.4"), new BigDecimal("0.6"), BigDecimal.ZERO);
        assertThrows(ApiError.class, () -> DissertationSupport.validateWeights(
                new BigDecimal("0.5"), new BigDecimal("0.5"), new BigDecimal("0.1")));

        Map<String, ScoreWindow> windows = Map.of("DEFENSE",
                new ScoreWindow("2099-01-01 00:00:00", "2099-12-31 23:59:59"));
        ApiError blocked = assertThrows(ApiError.class,
                () -> DissertationSupport.checkScoreWindow(windows, "DEFENSE", "答辩完成"));
        assertTrue(blocked.getMessage().contains("评分窗口尚未开放"));
        assertEquals(2026, DissertationSupport.cohortOfStudent(
                Map.of("studentNo", "2242151202", "cohort", 2025)));
    }
}

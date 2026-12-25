package com.rabbitc.ims.core.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.model.ModelCatalog;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.mapper.SqliteGenericMapper;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.PasswordHash;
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

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 基于真实 SQLite 库验证用户侧首次设密、注册、侧别隔离与归属范围口径。 */
class PortalAuthServiceTest {

    /** 测试库文件，每个测试方法独立重建。 */
    private static final String DB_FILE = "target/test-portal-auth.db";
    /** 测试库 JDBC 地址。 */
    private static final String JDBC = "jdbc:sqlite:" + DB_FILE;
    /** 测试签名密钥，仅用于本地隔离测试。 */
    private static final String SECRET = "portal-local-test-secret";

    /** 保持连接存活，避免文件库被重建。 */
    private Connection keepAlive;
    /** 持有 Mapper 的会话。 */
    private SqlSession session;
    /** 数据库执行器。 */
    private DbExecutor db;
    /** 模型注册表。 */
    private ModelRegistry registry;
    /** 令牌服务。 */
    private TokenService tokens;
    /** 用户侧认证服务。 */
    private PortalAuthService portalAuth;
    /** 用户侧通用数据服务。 */
    private PortalCrudService portalCrud;

    /** 建表并装配真实通用 Mapper 与服务。 */
    @BeforeEach
    void setUp() throws Exception {
        Files.deleteIfExists(Path.of(DB_FILE));
        keepAlive = DriverManager.getConnection(JDBC);
        try (Statement st = keepAlive.createStatement()) {
            st.execute("CREATE TABLE sys_portal (id VARCHAR(255) PRIMARY KEY, code VARCHAR(255),"
                    + " name VARCHAR(255), description VARCHAR(255), enabled BOOLEAN, sort_no INTEGER)");
            st.execute("CREATE TABLE sys_portal_user (id VARCHAR(255) PRIMARY KEY, portal_id VARCHAR(255),"
                    + " account VARCHAR(255), password_hash VARCHAR(255), name VARCHAR(255), gender VARCHAR(255),"
                    + " cohort INTEGER, status VARCHAR(255), email VARCHAR(255), email_verified BOOLEAN,"
                    + " profile_id VARCHAR(255), department_id VARCHAR(255), token_version LONG,"
                    + " created_at VARCHAR(255))");
            st.execute("CREATE TABLE sys_setting (setting_id VARCHAR(255) PRIMARY KEY, setting_key VARCHAR(255),"
                    + " setting_value VARCHAR(255), updated_at VARCHAR(255))");
            st.execute("CREATE TABLE sys_audit_log (log_id VARCHAR(255) PRIMARY KEY, actor_id VARCHAR(255),"
                    + " actor_name VARCHAR(255), action_name VARCHAR(255), model_name VARCHAR(255),"
                    + " target_id VARCHAR(255), detail VARCHAR(255), ip VARCHAR(255), created_at VARCHAR(255))");
            st.execute("CREATE TABLE ims_asset (asset_id VARCHAR(255) PRIMARY KEY, asset_code VARCHAR(255),"
                    + " asset_name VARCHAR(255), category VARCHAR(255), dept_id VARCHAR(255), keeper_id VARCHAR(255),"
                    + " price DECIMAL, purchase_date VARCHAR(255), asset_status VARCHAR(255),"
                    + " create_by VARCHAR(255), created_at VARCHAR(255))");
            st.execute("INSERT INTO sys_portal (id, code, name, enabled, sort_no) VALUES "
                    + "('00000000-0000-4000-8000-000000000001', 'student', '学生端', 1, 1),"
                    + "('00000000-0000-4000-8000-000000000002', 'teacher', '教师端', 1, 2)");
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
        db = new DbExecutor(null, null, sqlite, Dialect.SQLITE);
        registry = new ModelRegistry(ModelCatalog.all(), true);
        tokens = new TokenService(SECRET, 12);
        portalAuth = new PortalAuthService(db, registry, tokens, true, "123456");
        portalCrud = new PortalCrudService(registry, db);
    }

    /** 释放测试数据库连接。 */
    @AfterEach
    void tearDown() throws Exception {
        if (session != null) {
            session.close();
        }
        if (keepAlive != null) {
            keepAlive.close();
        }
    }

    /** 插入测试用户侧账号。 */
    private String insertUser(String portal, String account, String hash, String status, String email,
                              String profileId) {
        var meta = registry.requireInternal("sysPortalUser");
        String id = java.util.UUID.randomUUID().toString();
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("id", id);
        row.put("portalId", "student".equals(portal)
            ? "00000000-0000-4000-8000-000000000001" : "00000000-0000-4000-8000-000000000002");
        row.put("account", account);
        row.put("passwordHash", hash);
        row.put("name", "测试账号");
        row.put("gender", "男");
        row.put("status", status);
        row.put("email", email);
        row.put("profileId", profileId);
        row.put("departmentId", "dept-1");
        row.put("tokenVersion", 0L);
        db.insert(meta, row);
        return id;
    }

    /** 验证首次设密：空密码登录返回一次性凭证，仅填新密码即可完成设密并签发用户侧令牌。 */
    @Test
    void firstPasswordSetupNeedsOnlyNewPassword() throws Exception {
        String uid = insertUser("student", "S2026001", "", "STUDYING", "stu@example.com", "profile-1");
        assertInstanceOf(PortalAuthService.NeedPasswordSetup.class,
            portalAuth.login("student", "S2026001", ""));
        PortalAuthService.NeedPasswordSetup need = (PortalAuthService.NeedPasswordSetup)
            portalAuth.login("student", "S2026001", "");
        assertEquals("该账号尚未设置密码，请先设置登录密码", need.message());
        assertTrue(need.setupToken().length() >= 32);

        PortalAuthService.LoginOutcome outcome = portalAuth.setupPassword(
            "student", need.setupToken(), "", "", null, "abc12345", "-");
        assertInstanceOf(PortalAuthService.Ready.class, outcome);
        PortalAuthService.Ready ready = (PortalAuthService.Ready) outcome;
        assertEquals(uid, ready.user().id());
        assertEquals("profile-1", ready.user().profileId());
        assertEquals("dept-1", ready.user().departmentId());
        JsonNode claims = decodePayload(ready.token());
        assertEquals("portal", claims.get("side").asText());
        assertEquals("student", claims.get("portal").asText());
        assertEquals(1, claims.get("ver").asLong());
        assertEquals(uid, portalAuth.authenticate("Bearer " + ready.token(), "student").id());
    }

    /** 验证侧别与入口隔离：跨侧别、跨入口与管理端令牌在用户侧均被拒绝，用户侧令牌在管理端被拒绝。 */
    @Test
    void rejectsCrossSideAndCrossPortalTokens() throws Exception {
        String sid = insertUser("student", "S2026002", PasswordHash.hash("abc12345"), "STUDYING", "s2@example.com", "p-s");
        String tid = insertUser("teacher", "T2026002", PasswordHash.hash("abc12345"), "ACTIVE", "t2@example.com", "p-t");
        PortalAuthService.Ready student = (PortalAuthService.Ready)
            portalAuth.login("student", "S2026002", "abc12345");
        PortalAuthService.Ready teacher = (PortalAuthService.Ready)
            portalAuth.login("teacher", "T2026002", "abc12345");
        String adminToken = tokens.issue("admin-1", 0);

        assertEquals(sid, student.user().id());
        assertEquals(tid, teacher.user().id());
        assertThrows(ApiError.class, () -> portalAuth.authenticate("Bearer " + teacher.token(), "student"));
        assertThrows(ApiError.class, () -> portalAuth.authenticate("Bearer " + student.token(), "teacher"));
        assertThrows(ApiError.class, () -> portalAuth.authenticate("Bearer " + adminToken, "student"));
        var portalTokens = new com.rabbitc.ims.security.PortalTokenService(tokens);
        assertEquals(401, assertThrows(ApiError.class,
            () -> portalTokens.verifyAdmin(student.token())).status());
        assertEquals(401, assertThrows(ApiError.class,
            () -> portalTokens.verifyPortal(adminToken, "student")).status());

        // 管理端令牌载荷仅含三字段，用户侧令牌额外携带侧别与入口
        JsonNode adminClaims = decodePayload(adminToken);
        assertEquals(Set.of("uid", "ver", "exp"), fieldNames(adminClaims));
        assertEquals(Set.of("uid", "ver", "exp", "side", "portal"), fieldNames(decodePayload(student.token())));
    }

    /** 验证模拟邮箱验证码、学生端注册与退出登录后旧令牌失效。 */
    @Test
    void mockEmailCodeRegisterAndLogoutInvalidateToken() {
        Map<String, Object> sent = portalAuth.sendEmailCode("student",
            PortalAuthService.VerifyPurpose.REGISTER, "New@Example.COM", null, "-");
        assertEquals(true, sent.get("simulated"));
        assertEquals("123456", sent.get("mockCode"));
        String confirm = portalAuth.verifyEmailCode("student",
            PortalAuthService.VerifyPurpose.REGISTER, "new@example.com", "123456", null, "-");
        assertEquals(400, assertThrows(ApiError.class, () -> portalAuth.verifyEmailCode("student",
            PortalAuthService.VerifyPurpose.REGISTER, "new@example.com", "123456", null, "-")).status());

        assertThrows(ApiError.class, () -> portalAuth.register("teacher", "T9999999",
            "abc12345", "测试", "男", null, "new@example.com", confirm, "-"));
        PortalAuthService.Ready registered = (PortalAuthService.Ready) portalAuth.register(
            "student", "S2026999", "abc12345", "测试同学", "女", 2027,
            "new@example.com", confirm, "-");
        assertEquals("S2026999", registered.user().account());
        assertTrue(registered.user().hasPermission("student:progress:submit"));

        portalAuth.logout("Bearer " + registered.token(), "student", "-");
        assertThrows(ApiError.class, () -> portalAuth.authenticate("Bearer " + registered.token(), "student"));
    }

    /** 验证管理员仅能清空密码与调整状态，绝不返回密码摘要。 */
    @Test
    void adminCanOnlyClearPasswordAndUpdateStatus() {
        insertUser("student", "S2026003", PasswordHash.hash("abc12345"), "STUDYING", "s3@example.com", "p3");
        var meta = registry.requireInternal("sysPortalUser");
        Query query = Query.of(meta);
        query.whereEq("account", "S2026003");
        String uid = db.toBusinessRow(meta, db.selectAll(query).getFirst()).get("id").toString();
        PortalAuthService.Ready ready = (PortalAuthService.Ready)
            portalAuth.login("student", "S2026003", "abc12345");

        var admin = new com.rabbitc.ims.security.PermissionSnapshot(
            "admin-1", 4, 0, "admin", null, Set.of(), Set.of(),
            com.rabbitc.ims.security.DataScope.ALL, null);
        Map<String, Object> cleared = portalAuth.adminClearPassword(admin, uid, "-");
        assertFalse(cleared.containsKey("passwordHash"));
        assertThrows(ApiError.class, () -> portalAuth.authenticate("Bearer " + ready.token(), "student"));
        assertInstanceOf(PortalAuthService.NeedPasswordSetup.class,
            portalAuth.login("student", "S2026003", ""));
        assertEquals(400, assertThrows(ApiError.class,
            () -> portalAuth.adminUpdateStatus(admin, uid, "UNKNOWN", "-")).status());
        Map<String, Object> updated = portalAuth.adminUpdateStatus(admin, uid, "SUSPENDED", "-");
        assertEquals("休学", updated.get("statusText"));
        assertThrows(ApiError.class, () -> portalAuth.login("student", "S2026003", ""));
    }

    /** 验证用户侧通用 CRUD 强制注入归属条件，列表与单行口径一致。 */
    @Test
    void portalCrudForcesOwnershipCondition() {
        String uid = insertUser("teacher", "T2026004", PasswordHash.hash("abc12345"), "ACTIVE", "t4@example.com", "p4");
        PortalAuthService.PortalUser student = portalAuth.loadPortalUser(uid, "teacher");
        var meta = registry.require("asset");
        Map<String, Object> own = new java.util.LinkedHashMap<>();
        own.put("id", "asset-1");
        own.put("code", "A1");
        own.put("name", "本人资产");
        own.put("createBy", uid);
        db.insert(meta, own);
        Map<String, Object> other = new java.util.LinkedHashMap<>();
        other.put("id", "asset-2");
        other.put("code", "A2");
        other.put("name", "他人资产");
        other.put("createBy", "p9");
        db.insert(meta, other);

        List<Map<String, Object>> visible = db.selectAll(portalCrud.buildQuery(student, meta, Map.of()));
        assertEquals(1, visible.size());
        Query scopeQuery = Query.withDialect(meta, Dialect.SQLITE);
        String field = portalCrud.applyScope(student, meta, scopeQuery);
        assertEquals("createBy", field);
        assertEquals(1, scopeQuery.conditions.size());
        assertEquals(uid, scopeQuery.conditions.getFirst().value());
        assertFalse(portalCrud.visibleRow(student, meta, other));
        assertEquals(403, assertThrows(ApiError.class,
            () -> portalCrud.get(student, "asset", "asset-2")).status());
        Map<String, Object> created = portalCrud.create(student, "asset",
            Map.of("code", "A3", "name", "自建", "createBy", "p9"));
        assertEquals("A3", created.get("code"));
        Map<String, Object> saved = db.toBusinessRow(meta,
            db.findById(meta, String.valueOf(created.get("id"))));
        assertEquals(uid, saved.get("createBy"));
        assertEquals(2, portalCrud.page(student, "asset", Map.of()).rows().size());
    }

    /** 解析载荷段为 JSON 节点。 */
    private static JsonNode decodePayload(String token) throws Exception {
        String encoded = token.split("\\.", -1)[0];
        return new ObjectMapper().readTree(Base64.getUrlDecoder().decode(encoded));
    }

    /** 读取载荷字段名集合。 */
    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new java.util.LinkedHashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}

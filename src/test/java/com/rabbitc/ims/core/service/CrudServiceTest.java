package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.core.model.ModelCatalog;
import com.rabbitc.ims.core.model.PageResult;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.mapper.MySqlGenericMapper;
import com.rabbitc.ims.db.mapper.PostgresGenericMapper;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 基于 SQLite 内存库验证通用 CRUD、字段权限、校验规则与数据范围口径。 */
class CrudServiceTest {

    /** 测试用 SQLite 库文件，每个测试方法独立重建，保证多连接共享同一份表结构。 */
    private static final String DB_FILE = "target/test-crud.db";
    /** 测试库 JDBC 地址。 */
    private static final String JDBC = "jdbc:sqlite:" + DB_FILE;

    /** 通用 CRUD 服务。 */
    private CrudService crud;
    /** 元数据服务。 */
    private MetaService metaService;
    /** 数据库执行器。 */
    private DbExecutor db;
    /** 模型注册表。 */
    private ModelRegistry registry;
    /** 保持内存库存活的连接。 */
    private Connection keepAlive;
    /** 持有 Mapper 的会话，测试期间不可关闭。 */
    private SqlSession session;

    /** 建立内存库、建表并装配真实 MyBatis 通用 Mapper。 */
    @BeforeEach
    void setUp() throws Exception {
        java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(DB_FILE));
        keepAlive = DriverManager.getConnection(JDBC);
        try (Statement st = keepAlive.createStatement()) {
            st.execute("CREATE TABLE ims_department ("
                    + "dept_id VARCHAR(255) PRIMARY KEY, dept_code VARCHAR(255), dept_name VARCHAR(255),"
                    + " leader VARCHAR(255), phone VARCHAR(255), sort_no INTEGER, remark VARCHAR(255))");
            st.execute("CREATE TABLE sys_role (role_id VARCHAR(255) PRIMARY KEY, role_code VARCHAR(255),"
                    + " role_name VARCHAR(255), role_level INTEGER, data_scope VARCHAR(255),"
                    + " builtin INTEGER, remark VARCHAR(255))");
            st.execute("CREATE TABLE sys_audit_log (log_id VARCHAR(255) PRIMARY KEY, actor_id VARCHAR(255),"
                    + " actor_name VARCHAR(255), action_name VARCHAR(255), model_name VARCHAR(255),"
                    + " target_id VARCHAR(255), detail VARCHAR(255), ip VARCHAR(255), created_at VARCHAR(255))");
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
        metaService = new MetaService(registry, db);
        crud = new CrudService(registry, metaService, db);
    }

    /** 释放会话与内存库连接。 */
    @org.junit.jupiter.api.AfterEach
    void tearDown() throws Exception {
        if (session != null) {
            session.close();
        }
        if (keepAlive != null) {
            keepAlive.close();
        }
    }

    /** 构造测试用户快照。 */
    private static PermissionSnapshot user(int level, DataScope scope, String deptId) {
        return new PermissionSnapshot("u-1", level, 1L, "admin", null, Set.of(), Set.of(), scope, deptId);
    }

    /** 验证新增、读取、分页、更新与删除的完整闭环及物理列名还原。 */
    @Test
    void createReadPageUpdateDeleteRoundTrip() {
        PermissionSnapshot admin = user(ModelPermission.SUPER_ADMIN, DataScope.ALL, null);
        Map<String, Object> created = crud.create(admin, "department",
                Map.of("code", "D01", "name", "研发部", "sortNo", 3));
        String id = String.valueOf(created.get("id"));
        assertFalse(id.isBlank());
        assertEquals("D01", created.get("code"));
        assertEquals("研发部", created.get("name"));
        assertEquals(3, created.get("sortNo"));

        Map<String, Object> fetched = crud.get(admin, "department", id);
        assertEquals("研发部", fetched.get("name"));
        assertFalse(fetched.containsKey("passwordHash"));

        PageResult page = crud.page(admin, "department", Map.of("kw", "研发"));
        assertEquals(1, page.total());
        assertEquals("研发部", page.rows().getFirst().get("name"));

        crud.update(admin, "department", id, Map.of("name", "技术部"));
        assertEquals("技术部", crud.get(admin, "department", id).get("name"));

        crud.delete(admin, "department", id);
        assertEquals(0, crud.count(admin, "department"));
    }

    /** 验证权限不足时按中文业务口径拒绝，且内部表不暴露为通用入口。 */
    @Test
    void permissionsAndInternalTablesAreEnforced() {
        PermissionSnapshot low = user(ModelPermission.STUDENT, DataScope.SELF, "d-1");
        ApiError err = assertThrows(ApiError.class, () -> crud.create(low, "department", Map.of("code", "D02", "name", "测试部")));
        assertEquals(403, err.status());
        assertTrue(err.getMessage().contains("没有编辑「部门」的权限"));

        ApiError unknown = assertThrows(ApiError.class, () -> crud.get(low, "sysSetting", "x"));
        assertEquals(404, unknown.status());
        assertTrue(unknown.getMessage().contains("未知模型"));
    }

    /** 验证必填校验与字段长度校验返回中文业务提示。 */
    @Test
    void fieldValidatorsReturnBusinessMessages() {
        PermissionSnapshot admin = user(ModelPermission.SUPER_ADMIN, DataScope.ALL, null);
        ApiError missing = assertThrows(ApiError.class, () -> crud.create(admin, "department", Map.of("name", "研发部")));
        assertEquals(400, missing.status());
        assertEquals("部门编码不能为空", missing.getMessage());

        ApiError tooLong = assertThrows(ApiError.class,
                () -> crud.create(admin, "department", Map.of("code", "D01", "name", "长".repeat(100))));
        assertEquals(400, tooLong.status());
        assertTrue(tooLong.getMessage().contains("最长 64"));
    }

    /** 验证隐藏列与模型权限在 schema 中收敛，密码列永不下发给前端。 */
    @Test
    void schemaHidesFieldsBeyondUserLevel() {
        PermissionSnapshot admin = user(ModelPermission.SUPER_ADMIN, DataScope.ALL, null);
        Map<String, Object> schema = metaService.schema(admin, "user");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fields = (List<Map<String, Object>>) schema.get("fields");
        assertFalse(fields.stream().anyMatch(f -> "passwordHash".equals(f.get("name"))));
        PermissionSnapshot low = user(ModelPermission.STUDENT, DataScope.SELF, null);
        ApiError denied = assertThrows(ApiError.class, () -> metaService.schema(low, "user"));
        assertEquals(403, denied.status());
        assertTrue(denied.getMessage().contains("没有查看「用户」的权限"));
    }
}

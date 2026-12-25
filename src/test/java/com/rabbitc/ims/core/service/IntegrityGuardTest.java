package com.rabbitc.ims.core.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.core.model.ModelCatalog;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.dialect.MySqlDialectImpl;
import com.rabbitc.ims.db.mapper.MySqlGenericMapper;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.db.query.Query;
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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 应用层关联完整性校验的集成测试：使用 MySQL 通用映射在 SQLite 兼容占位符上验证校验口径。
 */
class IntegrityGuardTest {

    /** 测试库文件，避免内存库多连接隔离。 */
    private static final String DB_FILE = "target/test-integrity-guard.db";
    /** 测试库 JDBC 地址。 */
    private static final String JDBC = "jdbc:sqlite:" + DB_FILE;

    /** 保持库文件存活的连接。 */
    private Connection keepAlive;
    /** 持有 Mapper 的会话。 */
    private SqlSession session;
    /** 数据库执行器。 */
    private DbExecutor db;
    /** 模型注册表。 */
    private ModelRegistry registry;

    /** 建立测试库、按元数据建表并装配 MySQL 通用映射。 */
    @BeforeEach
    void setUp() throws Exception {
        java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(DB_FILE));
        keepAlive = DriverManager.getConnection(JDBC);
        registry = new ModelRegistry(ModelCatalog.all(), true);
        MySqlDialectImpl sql = new MySqlDialectImpl();
        try (Statement st = keepAlive.createStatement()) {
            for (ModelMeta meta : registry.all()) {
                Map<String, String> columns = new LinkedHashMap<>();
                for (FieldDef field : meta.fields) {
                    columns.putIfAbsent(field.column, sql.columnType(field.rust, field));
                }
                StringBuilder ddl = new StringBuilder("CREATE TABLE ").append(sql.quote(meta.table)).append(" (");
                boolean first = true;
                for (Map.Entry<String, String> entry : columns.entrySet()) {
                    if (!first) {
                        ddl.append(", ");
                    }
                    first = false;
                    ddl.append(sql.quote(entry.getKey())).append(' ').append(entry.getValue());
                }
                st.execute(ddl.append(')').toString());
            }
        }
        UnpooledDataSource ds = new UnpooledDataSource("org.sqlite.JDBC", JDBC, null, null);
        Configuration cfg = new Configuration(new Environment("test", new JdbcTransactionFactory(), ds));
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("mapper/mysql/GenericMapper.xml")) {
            assertNotNull(in);
            new XMLMapperBuilder(in, cfg, "mapper/mysql/GenericMapper.xml", cfg.getSqlFragments()).parse();
        }
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(cfg);
        session = factory.openSession(true);
        db = new DbExecutor(null, session.getMapper(MySqlGenericMapper.class), null, Dialect.MYSQL);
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

    /** 验证执行器把默认方言查询对齐到当前方言，避免 PostgreSQL 引号泄漏到 MySQL。 */
    @Test
    void executorAlignsQueryDialectBeforeExecution() {
        Query query = Query.of(registry.require("department"));
        assertEquals(Dialect.POSTGRES, query.dialect());
        assertDoesNotThrow(() -> db.selectAll(query));
        assertEquals(Dialect.MYSQL, query.dialect());
    }

    /** 验证 MySQL 启用应用层校验，其他方言沿用原有约束。 */
    @Test
    void appIntegrityOnlyEnabledForMySql() {
        assertTrue(IntegrityGuard.needsAppIntegrity(Dialect.MYSQL));
        assertFalse(IntegrityGuard.needsAppIntegrity(Dialect.POSTGRES));
        assertFalse(IntegrityGuard.needsAppIntegrity(Dialect.SQLITE));
    }

    /** 验证写入与删除前的关联完整性校验能拦截悬空引用与未清理的反向引用。 */
    @Test
    void rejectsDanglingAndIncomingReferences() {
        ModelMeta dept = registry.require("department");
        ModelMeta employee = registry.require("employee");
        db.insert(dept, Map.of("id", "dept-1", "name", "研发一部", "code", "D01"));

        // ---- 有效关联通过，悬空关联返回业务提示 ----
        Map<String, Object> valid = Map.of("deptId", "dept-1");
        assertDoesNotThrow(() -> IntegrityGuard.ensureAssociationsExist(db, employee, valid, registry));
        ApiError err = assertThrows(ApiError.class,
                () -> IntegrityGuard.ensureAssociationsExist(db, employee, Map.of("deptId", "missing"), registry));
        assertEquals("关联数据不存在或仍被引用", err.getMessage());

        // ---- 存在反向引用时禁止删除，清理后可删除 ----
        db.insert(employee, Map.of("id", "emp-1", "name", "张三", "deptId", "dept-1"));
        err = assertThrows(ApiError.class,
                () -> IntegrityGuard.ensureNoIncomingReferences(db, dept, "dept-1", registry));
        assertEquals("关联数据不存在或仍被引用", err.getMessage());
        db.delete(employee, "emp-1");
        assertDoesNotThrow(() -> IntegrityGuard.ensureNoIncomingReferences(db, dept, "dept-1", registry));
    }
}

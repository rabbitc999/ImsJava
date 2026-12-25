package com.rabbitc.ims.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.common.meta.OperatorType;
import com.rabbitc.ims.common.meta.RustType;
import com.rabbitc.ims.common.meta.Validator;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.dialect.SqlDialect;
import com.rabbitc.ims.db.dialect.SqliteDialectImpl;
import com.rabbitc.ims.db.mapper.SqliteGenericMapper;
import com.rabbitc.ims.db.query.Query;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * 三套 MyBatis 通用 Mapper XML 的结构断言与 SQLite 内存库端到端执行测试。
 */
class GenericMapperXmlTest {

    /** 三套 XML 必须实现的语句 id。 */
    private static final List<String> STATEMENT_IDS = List.of(
        "selectByConditions", "countByConditions", "selectOneById",
        "insertOne", "updateOneById", "deleteOneById", "upsertOne"
    );

    /** XML 中允许使用 ${} 的标识符白名单键，业务值不在此列。 */
    private static final Set<String> IDENTIFIER_KEYS = Set.of(
        "table", "alias", "selectColumns", "whereClauses", "wc.column", "wc.symbol",
        "orderByClause", "idColumn", "columns", "col", "setClauses", "sc.column",
        "conflictColumns", "updateColumns"
    );

    /** 构造测试元数据，供端到端 SQL 执行使用。 */
    private static ModelMeta meta() {
        return new ModelMeta("department", "部门", "ims_test_department", "", "${deptName}",
            ModelPermission.STUDENT, ModelPermission.NORMAL, ModelPermission.TEACHER,
            null, null, null, List.of(
                field("id", "dept_id", FieldType.MODEL_ID, RustType.STR),
                field("deptName", "dept_name", FieldType.STRING, RustType.STR),
                field("sortNo", "sort_no", FieldType.NUMBER, RustType.INT),
                field("enabled", "enabled", FieldType.BOOLEAN, RustType.BOOL)
            ));
    }

    /** 构造单个字段定义。 */
    private static FieldDef field(String name, String column, FieldType ty, RustType rust) {
        return new FieldDef(name, column, name, ty, 1, false, true,
            ModelPermission.STUDENT, ModelPermission.NORMAL, rust,
            null, null, null, false, Validator.NONE);
    }

    /** 读取 classpath 下的 XML 原文。 */
    private static String readXml(String path) throws Exception {
        try (InputStream in = GenericMapperXmlTest.class.getClassLoader().getResourceAsStream(path)) {
            assertNotNull(in, path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 校验三套 XML 的命名空间、语句集合、方言差异与 ${} 白名单约束。 */
    @Test
    void xmlStructuresAndDialectDifferences() throws Exception {
        Map<String, String> files = Map.of(
            "postgres", "mapper/postgres/GenericMapper.xml",
            "mysql", "mapper/mysql/GenericMapper.xml",
            "sqlite", "mapper/sqlite/GenericMapper.xml"
        );
        Map<String, String> namespaces = Map.of(
            "postgres", "com.rabbitc.ims.db.mapper.PostgresGenericMapper",
            "mysql", "com.rabbitc.ims.db.mapper.MySqlGenericMapper",
            "sqlite", "com.rabbitc.ims.db.mapper.SqliteGenericMapper"
        );
        Pattern dollar = Pattern.compile("\\$\\{([^}]+)\\}");
        for (Map.Entry<String, String> entry : files.entrySet()) {
            String text = readXml(entry.getValue());
            Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(GenericMapperXmlTest.class.getClassLoader().getResourceAsStream(entry.getValue()));
            Element root = doc.getDocumentElement();
            assertEquals(namespaces.get(entry.getKey()), root.getAttribute("namespace"));
            NodeList statements = root.getElementsByTagName("*");
            for (String id : STATEMENT_IDS) {
                assertTrue(text.contains("id=\"" + id + "\""), entry.getKey() + " 缺少 " + id);
            }
            assertTrue(statements.getLength() > 0);
            Matcher matcher = dollar.matcher(text.replaceAll("(?s)<!--.*?-->", ""));
            while (matcher.find()) {
                String key = matcher.group(1).trim();
                assertTrue(IDENTIFIER_KEYS.contains(key), entry.getKey() + " 出现非白名单 ${} 键：" + key);
            }
        }
        String pg = readXml(files.get("postgres"));
        String my = readXml(files.get("mysql"));
        String sq = readXml(files.get("sqlite"));
        assertTrue(pg.contains("LIMIT #{limit}</if>\n        <if test=\"offset != null\"> OFFSET #{offset}"));
        assertTrue(pg.contains("EXCLUDED.${col}"));
        assertTrue(my.contains("LIMIT #{offset}, #{limit}"));
        assertTrue(my.contains("18446744073709551615"));
        assertTrue(my.contains("VALUES(${col})"));
        assertTrue(sq.contains("LIMIT -1</if>"));
        assertTrue(sq.contains("excluded.${col}"));
        assertFalse(my.contains("EXCLUDED"));
        assertFalse(pg.contains("VALUES(${col})"));
    }

    /** 通过 MyBatis 加载 SQLite XML 并在内存库上执行全部 7 个通用语句。 */
    @Test
    void sqliteGenericMapperEndToEnd() throws Exception {
        // 共享内存库 URL 需保持一个常驻连接，避免各连接各自得到空库。
        String url = "jdbc:sqlite:file:ims_db_mapper_test?mode=memory&cache=shared";
        Configuration configuration = new Configuration();
        configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(),
            new UnpooledDataSource("org.sqlite.JDBC", url, null, null)));
        String path = "mapper/sqlite/GenericMapper.xml";
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(path)) {
            new XMLMapperBuilder(in, configuration, path, configuration.getSqlFragments()).parse();
        }
        if (!configuration.hasMapper(SqliteGenericMapper.class)) {
            configuration.addMapper(SqliteGenericMapper.class);
        }
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(configuration);

        ModelMeta meta = meta();
        SqlDialect dialect = new SqliteDialectImpl();
        try (Connection keepAlive = DriverManager.getConnection(url);
             Statement st = keepAlive.createStatement()) {
            st.execute("CREATE TABLE " + dialect.quote(meta.table) + " ("
                + dialect.quote(meta.idColumn()) + " " + dialect.columnType(RustType.STR, meta.idField()) + ", "
                + dialect.quote("dept_name") + " " + dialect.columnType(RustType.STR, meta.field("deptName")) + ", "
                + dialect.quote("sort_no") + " " + dialect.columnType(RustType.INT, meta.field("sortNo")) + ", "
                + dialect.quote("enabled") + " " + dialect.columnType(RustType.BOOL, meta.field("enabled")) + ")");

            try (SqlSession session = factory.openSession(true)) {
                SqliteGenericMapper mapper = session.getMapper(SqliteGenericMapper.class);
                assertEquals(1, mapper.insertOne(Query.insertParams(meta, dialect,
                    Map.of("id", "d1", "deptName", "研发部", "sortNo", 1, "enabled", true))));
                assertEquals(1, mapper.insertOne(Query.insertParams(meta, dialect,
                    Map.of("id", "d2", "deptName", "测试部", "sortNo", 2, "enabled", false))));

                Map<String, Object> one = mapper.selectOneById(Query.idParams(meta, dialect, "d1"));
                assertNotNull(one);
                assertEquals("研发部", one.get("t_dept_name"));

                Query query = Query.withDialect(meta, Dialect.SQLITE)
                    .whereValue("deptName", OperatorType.LIKE, "研发")
                    .orderBy("sortNo", true);
                query.limit = 10L;
                query.offset = 0L;
                List<Map<String, Object>> rows = mapper.selectByConditions(query.toSelectParams());
                assertEquals(1, rows.size());
                assertEquals("d1", rows.get(0).get("t_dept_id"));
                assertEquals(1L, mapper.countByConditions(query.toSelectParams()));

                assertEquals(1, mapper.updateOneById(Query.updateParams(meta, dialect, "d1",
                    Map.of("deptName", "研发中心"))));
                assertEquals("研发中心", mapper.selectOneById(Query.idParams(meta, dialect, "d1")).get("t_dept_name"));

                assertEquals(1, mapper.upsertOne(Query.upsertParams(meta, dialect,
                    Map.of("id", "d1", "deptName", "研发中心升级", "sortNo", 9))));
                assertEquals("研发中心升级", mapper.selectOneById(Query.idParams(meta, dialect, "d1")).get("t_dept_name"));

                assertEquals(1, mapper.deleteOneById(Query.idParams(meta, dialect, "d2")));
                assertEquals(1L, mapper.countByConditions(Query.selectParams(Query.withDialect(meta, Dialect.SQLITE))));
            }
        }
    }
}

package spelunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import spelunk.Analysis.Sql;
import spelunk.Analysis.TableAccess;

class MyBatisScanTest {
    private static final String DOCTYPE = """
            <?xml version="1.0" encoding="UTF-8" ?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                "http://mybatis.invalid/dtd/mybatis-3-mapper.dtd">
            """;

    @TempDir
    Path root;

    private final List<Sql> sql = new ArrayList<>();
    private final List<String> diagnostics = new ArrayList<>();

    private void write(String rel, String content) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    private void scan() throws IOException {
        MyBatisScan.scan(root, sql, diagnostics);
    }

    private Sql find(String id) {
        return sql.stream().filter(s -> s.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError("missing " + id + " in " + sql));
    }

    private static TableAccess read(String t) {
        return new TableAccess(t, "READ");
    }

    private static TableAccess write(String t) {
        return new TableAccess(t, "WRITE");
    }

    @Test
    void commaJoinCrudAndLocationsLikeJPetStoreOrderMapper() throws IOException {
        write("src/main/resources/org/example/OrderMapper.xml", DOCTYPE + """
                <mapper namespace="org.example.OrderMapper">
                  <select id="getOrder" resultType="Order">
                    SELECT BILLADDR1 AS billAddress1, ORDERS.ORDERID, ORDERSTATUS.STATUS
                    FROM ORDERS, ORDERSTATUS
                    WHERE ORDERS.ORDERID = #{value}
                      AND ORDERS.ORDERID = ORDERSTATUS.ORDERID
                  </select>
                  <insert id="insertOrderStatus" parameterType="Order">
                    INSERT INTO ORDERSTATUS (ORDERID, LINENUM, TIMESTAMP, STATUS)
                    VALUES (#{orderId,jdbcType=NUMERIC}, #{orderId}, #{orderDate}, #{status})
                  </insert>
                  <update id="updateInventoryQuantity">
                    UPDATE INVENTORY SET QTY = QTY - #{increment} WHERE ITEMID = #{itemId}
                  </update>
                  <delete id="removeStatus">
                    DELETE FROM orderstatus WHERE ORDERID = #{id}
                  </delete>
                </mapper>
                """);
        scan();

        assertEquals(List.of("org.example.OrderMapper.getOrder", "org.example.OrderMapper.insertOrderStatus",
                "org.example.OrderMapper.updateInventoryQuantity", "org.example.OrderMapper.removeStatus"),
                sql.stream().map(Sql::id).toList());

        Sql getOrder = find("org.example.OrderMapper.getOrder");
        assertEquals("SELECT", getOrder.operation());
        assertEquals(List.of(read("ORDERS"), read("ORDERSTATUS")), getOrder.tables());
        assertEquals(new Analysis.Location("src/main/resources/org/example/OrderMapper.xml", 5), getOrder.location());
        assertTrue(getOrder.text().startsWith("SELECT BILLADDR1"));
        assertFalse(getOrder.text().contains("\n"));

        assertEquals("INSERT", find("org.example.OrderMapper.insertOrderStatus").operation());
        assertEquals(List.of(write("ORDERSTATUS")), find("org.example.OrderMapper.insertOrderStatus").tables());
        assertEquals(List.of(write("INVENTORY")), find("org.example.OrderMapper.updateInventoryQuantity").tables());
        assertEquals("DELETE", find("org.example.OrderMapper.removeStatus").operation());
        assertEquals(List.of(write("ORDERSTATUS")), find("org.example.OrderMapper.removeStatus").tables());
        assertEquals(List.of(), diagnostics);
    }

    @Test
    void ordinaryJoinsAliasesAndSubqueries() throws IOException {
        write("mapper/ItemMapper.xml", DOCTYPE + """
                <mapper namespace="demo.ItemMapper">
                  <select id="getItem">
                    select I.ITEMID, P.NAME, V.QTY
                    from ITEM I
                      inner join PRODUCT P on P.PRODUCTID = I.PRODUCTID
                      LEFT OUTER JOIN jpetstore.INVENTORY AS V ON V.ITEMID = I.ITEMID
                      join (select SUPPID from SUPPLIER where STATUS = 'from X') S on S.SUPPID = I.SUPPLIER
                    where I.ITEMID = #{itemId} -- from COMMENTED
                  </select>
                </mapper>
                """);
        scan();

        assertEquals(List.of(read("ITEM"), read("PRODUCT"), read("JPETSTORE.INVENTORY"), read("SUPPLIER")),
                find("demo.ItemMapper.getItem").tables());
        assertEquals(List.of(), diagnostics);
    }

    @Test
    void includesExpandAcrossNamespacesWithProperties() throws IOException {
        write("a/Common.xml", DOCTYPE + """
                <mapper namespace="demo.Common">
                  <sql id="accountCols">${alias}.USERID, ${alias}.EMAIL</sql>
                  <sql id="fromAccount">FROM ACCOUNT <include refid="joinProfile"/></sql>
                  <sql id="joinProfile">JOIN PROFILE ON PROFILE.USERID = ACCOUNT.USERID</sql>
                </mapper>
                """);
        write("b/AccountMapper.xml", DOCTYPE + """
                <mapper namespace="demo.AccountMapper">
                  <select id="getAccount">
                    SELECT <include refid="demo.Common.accountCols"><property name="alias" value="ACCOUNT"/></include>
                    <include refid="demo.Common.fromAccount"/>
                    WHERE ACCOUNT.USERID = #{username}
                  </select>
                  <select id="broken">SELECT 1 FROM DUAL <include refid="missing"/></select>
                </mapper>
                """);
        scan();

        Sql get = find("demo.AccountMapper.getAccount");
        assertEquals("SELECT ACCOUNT.USERID, ACCOUNT.EMAIL FROM ACCOUNT JOIN PROFILE ON PROFILE.USERID = "
                + "ACCOUNT.USERID WHERE ACCOUNT.USERID = #{username}", get.text());
        assertEquals(List.of(read("ACCOUNT"), read("PROFILE")), get.tables());
        assertEquals(List.of(
                "mybatis: b/AccountMapper.xml:10: unresolved <include refid=\"missing\"> in demo.AccountMapper.broken"),
                diagnostics);
    }

    @Test
    void dynamicSqlIsMergedAndDiagnosed() throws IOException {
        write("Dyn.xml", DOCTYPE + """
                <mapper namespace="demo.Dyn">
                  <select id="search">
                    SELECT * FROM PRODUCT
                    <where>
                      <if test="name != null">NAME LIKE #{name}</if>
                      <choose>
                        <when test="cat != null">AND CATEGORY IN (SELECT CATID FROM CATEGORY)</when>
                        <otherwise>AND 1 = 1</otherwise>
                      </choose>
                      <foreach collection="ids" item="id" open="AND ID IN (" separator="," close=")">#{id}</foreach>
                    </where>
                    ORDER BY ${sort}
                  </select>
                  <update id="patch">
                    UPDATE ACCOUNT <set><if test="email != null">EMAIL = #{email},</if></set> WHERE USERID = #{id}
                  </update>
                </mapper>
                """);
        scan();

        Sql search = find("demo.Dyn.search");
        assertTrue(search.text().contains("WHERE"), search.text());
        assertEquals(List.of(read("PRODUCT"), read("CATEGORY")), search.tables());
        assertEquals(List.of(write("ACCOUNT")), find("demo.Dyn.patch").tables());
        assertEquals(List.of(
                "mybatis: Dyn.xml:5: dynamic SQL in demo.Dyn.search <choose>,<foreach>,<if>,<otherwise>,<when>,<where>;"
                        + " all branches merged",
                "mybatis: Dyn.xml:5: string substitution ${...} in demo.Dyn.search; text may be incomplete",
                "mybatis: Dyn.xml:17: dynamic SQL in demo.Dyn.patch <if>,<set>; all branches merged"),
                diagnostics);
    }

    @Test
    void dtdAndExternalEntitiesAreNeverResolved() throws IOException {
        Path secret = root.resolve("outside-secret.txt");
        Files.writeString(secret, "SECRET_TABLE");
        write("Ext.xml", """
                <?xml version="1.0"?>
                <!DOCTYPE mapper SYSTEM "http://mybatis.invalid/never-fetched.dtd" [
                  <!ENTITY ext SYSTEM "%s">
                ]>
                <mapper namespace="demo.Ext">
                  <select id="q">SELECT * FROM SAFE &ext;</select>
                </mapper>
                """.formatted(secret.toUri()));
        scan();

        Sql q = find("demo.Ext.q");
        assertFalse(q.text().contains("SECRET_TABLE"), q.text());
        assertEquals(List.of(read("SAFE")), q.tables());
    }

    @Test
    void selectKeyTablesAreReadsAndNotPartOfStatementText() throws IOException {
        write("Seq.xml", DOCTYPE + """
                <mapper namespace="demo.Seq">
                  <insert id="add">
                    <selectKey keyProperty="id" resultType="int" order="BEFORE">SELECT NEXTID FROM SEQUENCE</selectKey>
                    INSERT INTO LINEITEM (ID) VALUES (#{id})
                  </insert>
                </mapper>
                """);
        scan();

        Sql add = find("demo.Seq.add");
        assertEquals("INSERT INTO LINEITEM (ID) VALUES (#{id})", add.text());
        assertEquals(List.of(write("LINEITEM"), read("SEQUENCE")), add.tables());
    }

    @Test
    void malformedNonMapperDuplicateAndBuildOutputAreDeterministic() throws IOException {
        write("src/main/resources/mybatis-config.xml", """
                <configuration><mappers><mapper resource="x.xml"/></mappers></configuration>
                """);
        write("target/classes/Copy.xml", "<mapper namespace=\"demo.Copy\"><select id=\"x\">SELECT * FROM T</select></mapper>");
        write("z/Bad.xml", "<mapper namespace=\"demo.Bad\">\n<select id=\"x\">SELECT</mapper>");
        write("m/NoNs.xml", "<mapper>\n<select id=\"x\">SELECT * FROM T</select></mapper>");
        write("m/Dup.xml", """
                <mapper namespace="demo.Dup">
                  <select id="x">SELECT * FROM A</select>
                  <select id="x">SELECT 1</select>
                </mapper>
                """);
        scan();
        List<String> first = List.copyOf(diagnostics);

        assertEquals(List.of("demo.Dup.x", "demo.Dup.x"), sql.stream().map(Sql::id).toList());
        // Load-phase diagnostics (sorted by path) precede statement-phase diagnostics.
        assertEquals(4, first.size(), first.toString());
        assertEquals("mybatis: m/NoNs.xml:1: mapper without namespace skipped", first.get(0));
        // Parser message text is JDK/locale dependent; only the stable prefix is asserted.
        assertTrue(first.get(1).startsWith("mybatis: z/Bad.xml:2: XML parse error:"), first.get(1));
        assertEquals(List.of(
                "mybatis: m/Dup.xml:3: duplicate statement id 'demo.Dup.x'",
                "mybatis: m/Dup.xml:3: no tables found in demo.Dup.x"),
                first.subList(2, 4));

        sql.clear();
        diagnostics.clear();
        scan();
        assertEquals(first, diagnostics);
    }
}

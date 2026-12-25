package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.FetchColumnByEntityClass;
import com.landawn.abacus.jdbc.annotation.PrefixFieldMapping;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.util.Dataset;

/**
 * {@code @PrefixFieldMapping} on a {@code Dataset}-returning method: the columns are read through the DAO's entity class,
 * which maps the leading segment of a column label only. An entry naming a property of the entity class types the
 * columns carrying its prefix; an entry naming a property of a nested bean only would be ignored there, so it fails DAO
 * creation (as on a method mapping each row), while a {@code @MergedById}/{@code @MappedByKey} method, whose merge applies
 * the entries at every nesting level, accepts it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class DaoImplPrefixFieldMappingDatasetTest extends TestBase {

    private final JdbcDataSource dataSource = new JdbcDataSource();
    private Connection keeper;

    @BeforeAll
    void createDatabase() throws SQLException {
        dataSource.setURL("jdbc:h2:mem:dao_impl_prefix_field_mapping_dataset_" + System.nanoTime());
        keeper = dataSource.getConnection();

        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE pfd_owner (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            statement.execute("INSERT INTO pfd_owner VALUES (1, 'a')");
        }
    }

    @AfterAll
    void closeDatabase() throws SQLException {
        if (keeper != null) {
            try (Statement statement = keeper.createStatement()) {
                statement.execute("SHUTDOWN");
            } finally {
                keeper.close();
            }
        }
    }

    // The entry types the column it maps: '7' is read as the Integer property address.zip, not as the SQL string.
    @Test
    void rootEntry_typesTheMappedColumn() {
        final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, dataSource);

        final Dataset mapped = dao.rootEntry();
        assertEquals(Integer.valueOf(7), mapped.moveToRow(0).get("a.zip"));
        assertEquals("a", mapped.moveToRow(0).get("NAME"));

        // Without the entry, the label names no property and the column is read as the driver returns it.
        assertEquals("7", dao.noEntry().moveToRow(0).get("a.zip"));
    }

    // A label nested below the mapped prefix is mapped through the entry too (address.city.code).
    @Test
    void rootEntry_typesANestedPathBelowThePrefix() {
        final Dataset mapped = JdbcUtil.createDao(OwnerDao.class, dataSource).rootEntryNestedPath();

        assertEquals(Integer.valueOf(9), mapped.moveToRow(0).get("a.city.code"));
    }

    // An entry naming a property of a nested bean only (City.code is reached as address.city) is rejected at DAO creation.
    @Test
    void nestedLevelEntry_isRejectedAtDaoCreation() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(NestedLevelEntryDao.class, dataSource));

        assertTrue(e.getMessage()
                .startsWith("The field name of the entry: \"c=city\" configured by @PrefixFieldMapping on method: "
                        + NestedLevelEntryDao.class.getName().replace('$', '.') + ".read is not a property of class: "
                        + PfdOwner.class.getName().replace('$', '.') + ". It must name a direct property"),
                e.getMessage());
    }

    @Test
    void missingEqualsSignIdentifiesTheMalformedEntryAndMethod() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(MalformedMappingDao.class, dataSource));
        assertTrue(failure.getMessage().contains("Invalid @PrefixFieldMapping entry: \"missing\""), failure.getMessage());
        assertTrue(failure.getMessage().contains("MalformedMappingDao.read"), failure.getMessage());
    }

    public interface MalformedMappingDao extends UncheckedCrudDao<PfdOwner, Long, MalformedMappingDao> {
        @Query("SELECT id FROM pfd_owner")
        @PrefixFieldMapping("a=address, missing")
        @FetchColumnByEntityClass
        Dataset read();
    }

    public interface OwnerDao extends UncheckedCrudDao<PfdOwner, Long, OwnerDao> {
        @Query("SELECT id, name, '7' AS \"a.zip\" FROM pfd_owner")
        @PrefixFieldMapping("a=address")
        @FetchColumnByEntityClass
        Dataset rootEntry();

        @Query("SELECT id, name, '7' AS \"a.zip\" FROM pfd_owner")
        @FetchColumnByEntityClass
        Dataset noEntry();

        @Query("SELECT id, name, '9' AS \"a.city.code\" FROM pfd_owner")
        @PrefixFieldMapping("a=address")
        @FetchColumnByEntityClass
        Dataset rootEntryNestedPath();
    }

    public interface NestedLevelEntryDao extends UncheckedCrudDao<PfdOwner, Long, NestedLevelEntryDao> {
        @Query("SELECT id, name, '7' AS \"a.c.code\" FROM pfd_owner")
        @PrefixFieldMapping("a=address, c=city")
        @FetchColumnByEntityClass
        Dataset read();
    }

    @Table("pfd_owner")
    public static class PfdOwner {
        @Id
        private Long id;
        private String name;
        private PfdAddress address;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public PfdAddress getAddress() {
            return address;
        }

        public void setAddress(final PfdAddress address) {
            this.address = address;
        }
    }

    public static class PfdAddress {
        private Integer zip;
        private PfdCity city;

        public Integer getZip() {
            return zip;
        }

        public void setZip(final Integer zip) {
            this.zip = zip;
        }

        public PfdCity getCity() {
            return city;
        }

        public void setCity(final PfdCity city) {
            this.city = city;
        }
    }

    public static class PfdCity {
        private Integer code;

        public Integer getCode() {
            return code;
        }

        public void setCode(final Integer code) {
            this.code = code;
        }
    }
}

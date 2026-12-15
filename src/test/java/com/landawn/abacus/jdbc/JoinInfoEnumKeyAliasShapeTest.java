package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.util.EnumType;

/**
 * A join key bound by enum name can meet a case-insensitive column, so the join verifies key aliases and a
 * many-to-many join deduplicates the junction pairs after comparing them. An enum bound by ordinal or code binds
 * a distinct integer per constant, so neither the verification nor the heavier many-to-many SQL is needed.
 */
@Tag("2025")
class JoinInfoEnumKeyAliasShapeTest {
    public enum Level {
        LOW, HIGH
    }

    public static class OrdinalOwner {
        public long id;
        @Type(enumerated = EnumType.ORDINAL)
        public Level level;
        @JoinedBy("level")
        public List<OrdinalItem> items;
        @JoinedBy("level=JoinInfoEnumKeyAliasShapeTest$OrdinalLink.ownerLevel, JoinInfoEnumKeyAliasShapeTest$OrdinalLink.itemLevel=level")
        public List<OrdinalItem> linked;
    }

    public static class OrdinalItem {
        public long id;
        @Type(enumerated = EnumType.ORDINAL)
        public Level level;
    }

    @Table("ordinal_links")
    public static class OrdinalLink {
        @Type(enumerated = EnumType.ORDINAL)
        public Level ownerLevel;
        @Type(enumerated = EnumType.ORDINAL)
        public Level itemLevel;
    }

    public static class NamedOwner {
        public long id;
        public Level level;
        @JoinedBy("level")
        public List<NamedItem> items;
        @JoinedBy("level=JoinInfoEnumKeyAliasShapeTest$NamedLink.ownerLevel, JoinInfoEnumKeyAliasShapeTest$NamedLink.itemLevel=level")
        public List<NamedItem> linked;
    }

    public static class NamedItem {
        public long id;
        public Level level;
    }

    @Table("named_links")
    public static class NamedLink {
        public Level ownerLevel;
        public Level itemLevel;
    }

    private static boolean flag(final JoinInfo info, final String name) throws ReflectiveOperationException {
        final Field field = JoinInfo.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getBoolean(info);
    }

    @Test
    void ordinalEnumKeysNeedNoAliasVerification() throws ReflectiveOperationException {
        final JoinInfo info = new JoinInfo(OrdinalOwner.class, "ordinal_owners", "items", false);

        assertFalse(flag(info, "verifyKeyAliases"));
        assertFalse(flag(info, "checkUnmatchedKeys"));
    }

    @Test
    void nameBoundEnumKeysStillVerifyAliases() throws ReflectiveOperationException {
        final JoinInfo info = new JoinInfo(NamedOwner.class, "named_owners", "items", false);

        assertTrue(flag(info, "verifyKeyAliases"));
    }

    @Test
    void manyToManyOnOrdinalEnumKeysUsesTheDistinctPairShape() {
        final String ordinal = new JoinInfo(OrdinalOwner.class, "ordinal_owners", "linked", false).batchSelectSqlPlan(Dsl.PSC)._1.apply(null, 2);
        final String named = new JoinInfo(NamedOwner.class, "named_owners", "linked", false).batchSelectSqlPlan(Dsl.PSC)._1.apply(null, 2);

        assertFalse(ordinal.contains("_keys"), ordinal);
        assertTrue(named.contains("_keys"), named);
    }
}

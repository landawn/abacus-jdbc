package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.parser.ParserUtil;

/**
 * A restored mutable ID must not alias the snapshot's captured value: {@code copyInitialValues()} of a consumed snapshot
 * (taken by {@code DaoImpl} when a write continues after a nested rollback) must still hand out the pre-insert IDs after the
 * application edits the restored ID in place.
 */
class RollbackActionLogRestoredIdCopyTest extends TestBase {

    public static final class AtomicIdEntity {
        private AtomicLong id;

        public AtomicLong getId() {
            return id;
        }

        public void setId(final AtomicLong id) {
            this.id = id;
        }
    }

    public static final class BinaryIdEntity {
        private byte[] id;

        public byte[] getId() {
            return id;
        }

        public void setId(final byte[] id) {
            this.id = id;
        }
    }

    @Test
    void inPlaceEditOfRestoredAtomicIdDoesNotChangeCopiedInitialValues() {
        final AtomicIdEntity entity = new AtomicIdEntity();
        entity.id = new AtomicLong(1);
        final var snapshot = RollbackActionLog.captureIdValues(List.of(entity), List.of("id"), ParserUtil.getBeanInfo(AtomicIdEntity.class));

        entity.id = new AtomicLong(5); // the insert writes a generated ID
        snapshot.run(); // a nested rollback puts the captured ID back
        assertEquals(1L, entity.id.get());

        entity.id.set(7); // a generator finishes by assigning the restored ID object in place
        final var copy = snapshot.copyInitialValues();
        copy.run(); // the outer rollback

        assertEquals(1L, entity.id.get());
    }

    @Test
    void inPlaceEditOfRestoredBinaryIdDoesNotChangeCopiedInitialValues() {
        final BinaryIdEntity entity = new BinaryIdEntity();
        entity.id = new byte[] { 1 };
        final var snapshot = RollbackActionLog.captureIdValues(List.of(entity), List.of("id"), ParserUtil.getBeanInfo(BinaryIdEntity.class));

        entity.id = new byte[] { 5 };
        snapshot.run();
        assertArrayEquals(new byte[] { 1 }, entity.id);

        entity.id[0] = 7;
        snapshot.copyInitialValues().run();

        assertArrayEquals(new byte[] { 1 }, entity.id);
    }
}

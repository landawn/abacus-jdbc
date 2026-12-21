package jdbc.testsupport;

import java.util.LinkedHashMap;

/**
 * Kept outside {@code com.landawn.abacus}: custom factories cannot be registered for library classes.
 */
public final class RegisteredJoinMap<K, V> extends LinkedHashMap<K, V> {
    private static final long serialVersionUID = 1L;

    private RegisteredJoinMap() {
    }

    public static <K, V> RegisteredJoinMap<K, V> create() {
        return new RegisteredJoinMap<>();
    }
}

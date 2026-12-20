package io.github.mmallya775.tamboui.devtools.agent;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Whether the agent may write final fields by reflection. From JDK 26 on (JEP 500) the JVM prints a
 * warning onto the terminal, which belongs to the app, the first time that happens, unless final
 * field mutation was enabled on the command line; later JDKs deny it. The supervisor enables it and
 * says so in a system property. Without that, final fields are left alone: the state they hold is
 * not restored, which is logged once.
 */
final class FinalFields {

    /** The first JDK that warns about (or denies) writing final fields by reflection. */
    static final int FIRST_RESTRICTED_FEATURE = 26;

    private static volatile Boolean override;
    private static volatile AgentLogger log = message -> {};
    private static final AtomicBoolean REPORTED = new AtomicBoolean();

    private FinalFields() {}

    static void setLogger(AgentLogger logger) {
        log = logger;
    }

    static boolean writable(int jdkFeature, String property) {
        return jdkFeature < FIRST_RESTRICTED_FEATURE || Boolean.parseBoolean(property);
    }

    static boolean writable() {
        Boolean o = override;
        return o != null
                ? o
                : writable(
                        Runtime.version().feature(), System.getProperty(SessionLayout.FINAL_FIELD_MUTATION_PROPERTY));
    }

    /**
     * @return whether {@code field} may be written; false for a final field when that is not allowed
     */
    static boolean mayWrite(Field field) {
        if (!Modifier.isFinal(field.getModifiers()) || writable()) {
            return true;
        }
        if (REPORTED.compareAndSet(false, true)) {
            log.info("final fields are not written on this JDK (state they hold is not restored); start the app with"
                    + " --enable-final-field-mutation=ALL-UNNAMED to allow it. First one: " + field);
        }
        return false;
    }

    /** Tests: forces the answer of {@link #writable()}, or null for the real one. */
    static void overrideForTesting(Boolean writable) {
        override = writable;
        REPORTED.set(false);
    }
}

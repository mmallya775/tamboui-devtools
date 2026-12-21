package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class ClassFilesTest {

    @Test
    void everyPartOfAClassFileIsTruncated() throws Exception {
        for (Class<?> c : new Class<?>[] {SwapPlanner.class, CompanionAccess.class, Constants.class}) {
            byte[] bytes = bytes(c);
            assertFalse(ClassFiles.isTruncated(bytes), c.getName());
            for (int length = 0; length < bytes.length; length += bytes.length > 10_000 ? 97 : 1) {
                assertTrue(ClassFiles.isTruncated(Arrays.copyOf(bytes, length)), c.getName() + " at " + length);
            }
            assertTrue(ClassFiles.isTruncated(Arrays.copyOf(bytes, bytes.length - 1)), c.getName());
        }
    }

    @Test
    void whatIsNotAClassFileIsNotTruncated() {
        // The JVM has to judge those: waiting for more of them would be pointless.
        assertFalse(ClassFiles.isTruncated("not a class file".getBytes()));
    }

    /** Long and double constants take two places in the constant pool. */
    static final class Constants {
        static final long LONG = 1L << 40;
        static final double DOUBLE = 0.5;
        static final int INT = 1 << 20;
        static final float FLOAT = 0.25f;
        static final String STRING = "s";

        private Constants() {}
    }

    private static byte[] bytes(Class<?> c) throws Exception {
        String name = c.getName().substring(c.getName().lastIndexOf('.') + 1) + ".class";
        try (InputStream in = c.getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }
}

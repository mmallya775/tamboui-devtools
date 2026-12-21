package io.github.mmallya775.tamboui.devtools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/**
 * The DevState file damaged at random (a crash while writing, a disk error, a file from somewhere
 * else): the app always starts, from its initial values, and reading never tries to allocate more
 * than the file could hold.
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES) // the session property; DevState is a singleton
public class DevStateFuzzTest {

    static final int CASES = Integer.getInteger("state.fuzz.cases", 400);

    static class Counter implements Serializable {
        int count;
        String label = "x";
        List<Integer> history = new ArrayList<>();
    }

    @TempDir
    Path session;

    @BeforeEach
    void setUp() {
        System.setProperty(SessionLayout.SESSION_PROPERTY, session.toString());
        DevState.reset();
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(SessionLayout.SESSION_PROPERTY);
        DevState.reset();
    }

    private byte[] savedFile() throws IOException {
        Counter c = DevState.retain("counter", Counter::new);
        c.count = 7;
        c.history.addAll(List.of(1, 2, 3));
        DevState.retain("text", () -> new StringBuilder("hello"));
        DevState.save();
        DevState.reset();
        return Files.readAllBytes(session.resolve(SessionLayout.STATE_FILE));
    }

    /** Reads the file through the API; returns the bytes the reading allocated. */
    private long retainFrom(byte[] file) throws IOException {
        Files.write(session.resolve(SessionLayout.STATE_FILE), file);
        DevState.reset();
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        Counter c = DevState.retain("counter", Counter::new);
        StringBuilder text = DevState.retain("text", () -> new StringBuilder("initial"));
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertTrue(c != null && text != null);
        return allocated;
    }

    public static byte[] corrupt(byte[] original, Random random) {
        byte[] b = original.clone();
        switch (random.nextInt(5)) {
            case 0 -> b[random.nextInt(b.length)] ^= (byte) (1 << random.nextInt(8));
            case 1 -> b = java.util.Arrays.copyOf(b, random.nextInt(b.length));
            case 2 -> {
                int at = random.nextInt(b.length - 4);
                int v = random.nextBoolean() ? Integer.MAX_VALUE - random.nextInt(16) : random.nextInt();
                b[at] = (byte) (v >>> 24);
                b[at + 1] = (byte) (v >>> 16);
                b[at + 2] = (byte) (v >>> 8);
                b[at + 3] = (byte) v;
            }
            case 3 -> {
                for (int i = 0; i < 1 + random.nextInt(20); i++) {
                    b[random.nextInt(b.length)] = (byte) random.nextInt();
                }
            }
            default -> {
                int at = random.nextInt(b.length);
                byte[] junk = new byte[1 + random.nextInt(64)];
                random.nextBytes(junk);
                byte[] out = new byte[b.length + junk.length];
                System.arraycopy(b, 0, out, 0, at);
                System.arraycopy(junk, 0, out, at, junk.length);
                System.arraycopy(b, at, out, at + junk.length, b.length - at);
                b = out;
            }
        }
        return b;
    }

    @Test
    void aDamagedFileNeverStopsTheApp() throws IOException {
        byte[] file = savedFile();
        assertEquals(7, ((Counter) readBack(file)).count, "the undamaged file is read");
        List<String> failures = new ArrayList<>();
        for (long seed = 1; seed <= CASES && failures.size() < 10; seed++) {
            byte[] damaged = corrupt(file, new Random(seed));
            try {
                long allocated = retainFrom(damaged);
                if (allocated > 64L * 1024 * 1024) {
                    failures.add("seed " + seed + ": reading allocated " + allocated + " bytes");
                }
            } catch (Throwable t) {
                failures.add("seed " + seed + ": " + t);
            }
        }
        if (!failures.isEmpty()) {
            fail(String.join("\n", failures));
        }
    }

    private Object readBack(byte[] file) throws IOException {
        Files.write(session.resolve(SessionLayout.STATE_FILE), file);
        DevState.reset();
        return DevState.retain("counter", Counter::new);
    }

    /** A stream holding a byte array whose length field claims nearly 2 GB. */
    static byte[] withHugeArrayLength(byte[] stream, byte[] marker) {
        for (int i = 4; i + marker.length <= stream.length; i++) {
            if (java.util.Arrays.equals(stream, i, i + marker.length, marker, 0, marker.length)) {
                byte[] b = stream.clone();
                b[i - 4] = 0x7f;
                b[i - 3] = (byte) 0xff;
                b[i - 2] = (byte) 0xff;
                b[i - 1] = (byte) 0xf0;
                return b;
            }
        }
        throw new AssertionError("marker not found");
    }

    @Test
    void aLengthClaimingGigabytesIsNotAllocated() throws IOException {
        byte[] marker = "MARKER-0123456789".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        // the file: a map of key -> serialized value
        Map<String, byte[]> values = new HashMap<>();
        values.put("counter", marker);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(values);
        }
        long allocated = retainFrom(withHugeArrayLength(bytes.toByteArray(), marker));
        assertTrue(allocated < 64L * 1024 * 1024, "allocated " + allocated);

        // a value: its own serialized form, with an array inside
        Counter counter = new Counter();
        counter.label = new String(marker, java.nio.charset.StandardCharsets.US_ASCII);
        ByteArrayOutputStream value = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(value)) {
            out.writeObject(new Object[] {marker});
        }
        values.put("counter", withHugeArrayLength(value.toByteArray(), marker));
        bytes.reset();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(values);
        }
        allocated = retainFrom(bytes.toByteArray());
        assertTrue(allocated < 64L * 1024 * 1024, "allocated " + allocated);
    }
}

package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.fail;

import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Random code edits between two runs, compiled for real: each case is a class in two versions
 * (fields added, removed, renamed, retyped, initializers changed). The old version's object is
 * changed at runtime, then merged into a new object of the new version, loaded by another class
 * loader as after a restart. A field the edit left alone gets the last run's value; one whose
 * initializer changed keeps the code's new value; added, renamed and retyped fields keep the new
 * value too.
 * <p>
 * Long run: {@code -Dstate.fuzz.cases=2000} (it compiles 2 sources per case, in two javac runs).
 */
class StateEditFuzzTest {

    static final int CASES = Math.max(20, Integer.getInteger("state.fuzz.cases", 400) / 10);
    static final long FIRST_SEED = Long.getLong("state.fuzz.seed", 1L);

    /** A field type: its declaration, and how to write an initial value and a runtime value. */
    record Type(String decl, String[] inits) {}

    static final List<Type> TYPES = List.of(
            new Type("int", new String[] {"0", "1", "42"}),
            new Type("long", new String[] {"0L", "7L"}),
            new Type("double", new String[] {"0.0", "0.5"}),
            new Type("boolean", new String[] {"false", "true"}),
            new Type("Integer", new String[] {"null", "3"}),
            new Type("String", new String[] {"\"\"", "\"title\"", "null"}),
            new Type("java.util.List<String>", new String[] {
                "new java.util.ArrayList<>()", "new java.util.ArrayList<>(java.util.List.of(\"a\"))"
            }),
            new Type(
                    "java.util.List<Integer>",
                    new String[] {"new java.util.ArrayList<>()", "new java.util.ArrayList<>(java.util.List.of(1))"}),
            new Type("java.util.Map<String, Integer>", new String[] {"new java.util.HashMap<>()"}),
            new Type("java.util.Map<String, String>", new String[] {"new java.util.HashMap<>()"}),
            new Type("int[]", new String[] {"new int[2]", "new int[3]"}),
            new Type("long[]", new String[] {"new long[2]"}));

    /** A field of one version: name, type, initializer. */
    record Decl(String name, Type type, String init) {}

    /** What the edit did to a field of the new version. */
    enum Edit {
        KEPT,
        INITIALIZER,
        RETYPED,
        ADDED
    }

    record Case(String pkg, List<Decl> before, List<Decl> after, Map<String, Edit> edits) {}

    static Case generate(long seed) {
        Random r = new Random(seed);
        List<Decl> before = new ArrayList<>();
        int n = 1 + r.nextInt(6);
        for (int i = 0; i < n; i++) {
            Type t = TYPES.get(r.nextInt(TYPES.size()));
            before.add(new Decl("f" + i, t, t.inits()[r.nextInt(t.inits().length)]));
        }
        List<Decl> after = new ArrayList<>();
        Map<String, Edit> edits = new LinkedHashMap<>();
        for (Decl d : before) {
            switch (r.nextInt(8)) {
                case 0 -> {} // removed
                case 1 -> { // renamed
                    after.add(new Decl(d.name() + "Renamed", d.type(), d.init()));
                    edits.put(d.name() + "Renamed", Edit.ADDED);
                }
                case 2 -> { // initializer changed
                    String[] inits = d.type().inits();
                    String init = inits[r.nextInt(inits.length)];
                    after.add(new Decl(d.name(), d.type(), init));
                    edits.put(d.name(), init.equals(d.init()) ? Edit.KEPT : Edit.INITIALIZER);
                }
                case 3 -> { // retyped
                    Type t = TYPES.get(r.nextInt(TYPES.size()));
                    after.add(new Decl(d.name(), t, t.inits()[0]));
                    edits.put(
                            d.name(),
                            t != d.type()
                                    ? Edit.RETYPED
                                    : t.inits()[0].equals(d.init()) ? Edit.KEPT : Edit.INITIALIZER);
                }
                default -> {
                    after.add(d);
                    edits.put(d.name(), Edit.KEPT);
                }
            }
        }
        if (r.nextBoolean()) {
            Type t = TYPES.get(r.nextInt(TYPES.size()));
            after.add(r.nextInt(after.size() + 1), new Decl("added", t, t.inits()[r.nextInt(t.inits().length)]));
            edits.put("added", Edit.ADDED);
        }
        return new Case("edit" + seed, before, after, edits);
    }

    static String source(String pkg, List<Decl> fields) {
        StringBuilder s = new StringBuilder("package " + pkg + ";\n\npublic class State {\n");
        for (Decl d : fields) {
            s.append("    public ").append(d.type().decl()).append(' ').append(d.name());
            s.append(" = ").append(d.init()).append(";\n");
        }
        return s.append("}\n").toString();
    }

    /** What the user does: a new value of the field's type. */
    @SuppressWarnings("unchecked")
    static void change(Object o, Field f, Random r) throws ReflectiveOperationException {
        Class<?> t = f.getType();
        String generic = f.getGenericType().getTypeName();
        if (t == int.class) {
            f.setInt(o, 100 + r.nextInt(100));
        } else if (t == long.class) {
            f.setLong(o, 1000L + r.nextInt(100));
        } else if (t == double.class) {
            f.setDouble(o, 2 + r.nextDouble());
        } else if (t == boolean.class) {
            f.setBoolean(o, !f.getBoolean(o));
        } else if (t == Integer.class) {
            f.set(o, 500 + r.nextInt(100));
        } else if (t == String.class) {
            f.set(o, "typed" + r.nextInt(100));
        } else if (generic.contains("List<String>")) {
            ((List<String>) f.get(o)).add("item" + r.nextInt(100));
        } else if (generic.contains("List<Integer>")) {
            ((List<Integer>) f.get(o)).add(r.nextInt(100));
        } else if (generic.contains("Map<String, Integer>")) {
            ((Map<String, Integer>) f.get(o)).put("k" + r.nextInt(9), r.nextInt(100));
        } else if (generic.contains("Map<String, String>")) {
            ((Map<String, String>) f.get(o)).put("k" + r.nextInt(9), "v" + r.nextInt(100));
        } else if (t == int[].class) {
            ((int[]) f.get(o))[0] = 9 + r.nextInt(100);
        } else if (t == long[].class) {
            ((long[]) f.get(o))[1] = 9L + r.nextInt(100);
        }
    }

    /** Equality of field values, arrays by content. */
    static boolean same(Object a, Object b) {
        if (a instanceof int[] x && b instanceof int[] y) {
            return java.util.Arrays.equals(x, y);
        }
        if (a instanceof long[] x && b instanceof long[] y) {
            return java.util.Arrays.equals(x, y);
        }
        return Objects.equals(a, b);
    }

    /** Whether every element of a collection field is of the element type its declaration names. */
    static boolean typeSafe(Field f, Object value) {
        String generic = f.getGenericType().getTypeName();
        Class<?> element = generic.endsWith("<String>") || generic.endsWith("String, String>")
                ? String.class
                : generic.endsWith("<Integer>") || generic.endsWith("String, Integer>") ? Integer.class : null;
        if (element == null || value == null) {
            return true;
        }
        Iterable<?> items = value instanceof Map<?, ?> m ? m.values() : (Iterable<?>) value;
        for (Object item : items) {
            if (item != null && !element.isInstance(item)) {
                return false;
            }
        }
        return true;
    }

    @TempDir
    Path work;

    @Test
    void codeEditsWinAndTheRestIsRestored() throws Exception {
        List<Case> cases = new ArrayList<>();
        for (long seed = FIRST_SEED; seed < FIRST_SEED + CASES; seed++) {
            Case c = generate(seed);
            cases.add(c);
            Javac.write(work.resolve("src-old"), c.pkg() + ".State", source(c.pkg(), c.before()));
            Javac.write(work.resolve("src-new"), c.pkg() + ".State", source(c.pkg(), c.after()));
        }
        Javac.compileAll(work.resolve("src-old"), work.resolve("old"));
        Javac.compileAll(work.resolve("src-new"), work.resolve("new"));
        List<String> failures = new ArrayList<>();
        try (URLClassLoader oldLoader = new URLClassLoader(
                        new URL[] {work.resolve("old").toUri().toURL()});
                URLClassLoader newLoader = new URLClassLoader(
                        new URL[] {work.resolve("new").toUri().toURL()})) {
            for (int i = 0; i < cases.size() && failures.size() < 10; i++) {
                Case c = cases.get(i);
                String r = run(c, FIRST_SEED + i, oldLoader, newLoader);
                if (r != null) {
                    failures.add("seed " + (FIRST_SEED + i) + ": " + r + "\nold:\n" + source(c.pkg(), c.before())
                            + "new:\n" + source(c.pkg(), c.after()));
                }
            }
        }
        if (!failures.isEmpty()) {
            fail(failures.size() + " failing case(s):\n" + String.join("\n", failures));
        }
    }

    private static String run(Case c, long seed, ClassLoader oldLoader, ClassLoader newLoader) throws Exception {
        Random r = new Random(seed);
        Class<?> oldType = Class.forName(c.pkg() + ".State", true, oldLoader);
        Class<?> newType = Class.forName(c.pkg() + ".State", true, newLoader);
        Object old = oldType.getConstructor().newInstance();
        StateCapture start = StateCapture.capture(List.of(old));
        StateSnapshot base = StateFuzzTest.roundTrip(start.snapshot);
        for (Field f : oldType.getFields()) {
            if (r.nextInt(3) > 0) {
                change(old, f, r);
            }
        }
        StateSnapshot last = StateFuzzTest.roundTrip(
                StateCapture.capture(List.of(old), Long.MAX_VALUE / 2, start.identities()).snapshot);

        Object fresh = newType.getConstructor().newInstance();
        Object initial = newType.getConstructor().newInstance();
        try {
            StateMerger.merge(StateCapture.capture(List.of(fresh)), base, last, newLoader);
        } catch (Throwable t) {
            return "merge threw " + t;
        }
        for (Field f : newType.getFields()) {
            Object now = f.get(fresh);
            Object code = f.get(initial);
            if (!typeSafe(f, now)) {
                return f.getName() + " holds values of another type than " + f.getGenericType() + ": " + now;
            }
            Edit edit = c.edits().get(f.getName());
            Object lastValue =
                    edit == Edit.ADDED ? null : oldType.getField(f.getName()).get(old);
            boolean ok = switch (edit) {
                case KEPT -> same(now, lastValue);
                case INITIALIZER, ADDED -> same(now, code);
                // retyped: never a value of the old type; the old value only where it is
                // still of the declared type
                case RETYPED -> same(now, code) || (same(now, lastValue) && same(code, f.get(initial)));
            };
            if (!ok) {
                return f.getName() + " (" + edit + ") is " + show(now) + "; the last run had " + show(lastValue)
                        + ", the new code makes " + show(code);
            }
        }
        return null;
    }

    private static String show(Object v) {
        if (v instanceof int[] a) {
            return java.util.Arrays.toString(a);
        }
        if (v instanceof long[] a) {
            return java.util.Arrays.toString(a);
        }
        return String.valueOf(v);
    }
}

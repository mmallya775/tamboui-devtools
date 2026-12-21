package io.github.mmallya775.tamboui.devtools.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.UnaryOperator;

/**
 * A small generated app for {@link SwapFuzz}: a list of features, each a piece of code of some kind
 * (a lambda, a private helper, a switch on an enum, an anonymous class, a record, ...) with a variant
 * (its structure) and a value (a number in its body, which edits change). Rendered into the sources
 * of package {@code fz}; {@link #mutate} makes the next version, the way a developer edits code.
 * <p>
 * Every feature adds a term to {@code App.probe()}, the observable output that a hot-swapped JVM
 * must produce exactly like a fresh one; some also add a long-lived object to {@code App.hold()},
 * created by the first version and called after every swap. Its output starts with its tag
 * ({@code <id>:}), so an old object that runs another feature's code shows up. {@code App.kept()} is
 * an App created by the first probe of the JVM, so edits to instance initialization that a hot swap
 * wouldn't apply to it show up as a difference.
 */
record SwapFuzzProgram(List<Feature> features, List<String> colors, int labelSalt, int nextId) {

    enum Kind {
        LAMBDA(8),
        HELD(3),
        HELD_PAIR(3),
        HELPER(12),
        CONSTANT(2),
        STATIC_INIT(4),
        ENUM_SWITCH(3),
        STRING_SWITCH(2),
        PATTERN_SWITCH(2),
        ANON(2),
        INNER(3),
        NESTED(5),
        RECORD(4),
        INTERFACE(4),
        CONCAT(1),
        TRY(3),
        INIT(5),
        BRIDGE(2),
        STATIC_LAMBDA(2),
        LOCAL_CLASS(2),
        SUPER(3);

        final int variants;

        Kind(int variants) {
            this.variants = variants;
        }
    }

    /**
     * @param open    non-private (helpers and lambda methods), which the enhanced swap can't add
     * @param guarded called through a lambda in {@code probe()} that catches exceptions
     */
    record Feature(Kind kind, int id, int variant, int value, boolean open, boolean guarded) {
        Feature with(int variant, int value, boolean open, boolean guarded) {
            return new Feature(kind, id, variant, value, open, guarded);
        }

        @Override
        public String toString() {
            return kind + "#" + id + "(v" + variant + "=" + value + (open ? ",open" : "") + (guarded ? ",guarded" : "")
                    + ")";
        }
    }

    private static final List<String> ALL_COLORS = List.of("RED", "GREEN", "BLUE", "CYAN", "PINK");

    static SwapFuzzProgram initial(Random rnd) {
        SwapFuzzProgram p = new SwapFuzzProgram(List.of(), List.of("RED", "GREEN", "BLUE"), 1, 1);
        int n = 3 + rnd.nextInt(6);
        for (int i = 0; i < n; i++) {
            p = p.addFeature(rnd);
        }
        return p;
    }

    // ------------------------------------------------------------------------------------------
    // Mutation

    SwapFuzzProgram mutate(Random rnd) {
        SwapFuzzProgram p = this;
        int edits = 1 + (rnd.nextInt(4) == 0 ? 1 + rnd.nextInt(2) : 0);
        for (int i = 0; i < edits; i++) {
            p = p.mutateOnce(rnd);
        }
        return p;
    }

    private SwapFuzzProgram mutateOnce(Random rnd) {
        int r = rnd.nextInt(100);
        if (features.isEmpty() || r < 15) {
            return addFeature(rnd);
        }
        int at = rnd.nextInt(features.size());
        Feature f = features.get(at);
        if (r < 55) { // edit a body
            return replace(at, f.with(f.variant(), f.value() + 1 + rnd.nextInt(5), f.open(), f.guarded()));
        }
        if (r < 65) {
            return remove(at);
        }
        if (r < 77) { // restructure
            return replace(at, f.with(rnd.nextInt(f.kind().variants), f.value(), f.open(), f.guarded()));
        }
        if (r < 87) { // move it elsewhere in the class
            List<Feature> list = new ArrayList<>(features);
            list.remove(at);
            list.add(rnd.nextInt(list.size() + 1), f);
            return new SwapFuzzProgram(List.copyOf(list), colors, labelSalt, nextId);
        }
        if (r < 91) {
            return replace(at, f.with(f.variant(), f.value(), f.open(), !f.guarded()));
        }
        if (r < 93) {
            return replace(at, f.with(f.variant(), f.value(), !f.open(), f.guarded()));
        }
        return mutateColors(rnd);
    }

    private SwapFuzzProgram mutateColors(Random rnd) {
        List<String> c = new ArrayList<>(colors);
        int r = rnd.nextInt(10);
        if (r < 5) {
            return new SwapFuzzProgram(features, colors, labelSalt + 1, nextId);
        }
        if (r < 8) {
            int i = rnd.nextInt(c.size());
            int j = rnd.nextInt(c.size());
            String t = c.get(i);
            c.set(i, c.get(j));
            c.set(j, t);
        } else if (r < 9 && c.size() < ALL_COLORS.size()) {
            ALL_COLORS.stream().filter(x -> !c.contains(x)).findFirst().ifPresent(c::add);
        } else if (c.size() > 2) {
            String victim = c.get(rnd.nextInt(c.size()));
            if (!victim.equals("RED") && !victim.equals("GREEN")) {
                c.remove(victim);
            }
        }
        return new SwapFuzzProgram(features, List.copyOf(c), labelSalt, nextId);
    }

    private SwapFuzzProgram addFeature(Random rnd) {
        Kind kind = Kind.values()[rnd.nextInt(Kind.values().length)];
        Feature f = new Feature(
                kind, nextId, rnd.nextInt(kind.variants), rnd.nextInt(10), rnd.nextInt(25) == 0, rnd.nextInt(3) == 0);
        List<Feature> list = new ArrayList<>(features);
        list.add(rnd.nextInt(list.size() + 1), f);
        return new SwapFuzzProgram(List.copyOf(list), colors, labelSalt, nextId + 1);
    }

    private SwapFuzzProgram replace(int at, Feature f) {
        List<Feature> list = new ArrayList<>(features);
        list.set(at, f);
        return new SwapFuzzProgram(List.copyOf(list), colors, labelSalt, nextId);
    }

    private SwapFuzzProgram remove(int at) {
        List<Feature> list = new ArrayList<>(features);
        list.remove(at);
        return new SwapFuzzProgram(List.copyOf(list), colors, labelSalt, nextId);
    }

    /** For minimizing: this program without the feature with that id. */
    SwapFuzzProgram without(int id) {
        return new SwapFuzzProgram(features.stream().filter(f -> f.id() != id).toList(), colors, labelSalt, nextId);
    }

    SwapFuzzProgram withColors(List<String> colors, int labelSalt) {
        return new SwapFuzzProgram(features, colors, labelSalt, nextId);
    }

    // ------------------------------------------------------------------------------------------
    // Rendering

    /** Sources by class name. */
    Map<String, String> sources() {
        StringBuilder members = new StringBuilder();
        StringBuilder probe = new StringBuilder();
        StringBuilder hold = new StringBuilder();
        List<String> other = new ArrayList<>();
        for (Feature f : features) {
            Parts parts = render(f);
            members.append(parts.members);
            if (parts.call != null) {
                probe.append(
                        f.guarded()
                                ? "        out.append(guard(() -> " + parts.call + ")).append('|');\n"
                                : "        out.append(" + parts.call + ").append('|');\n");
            }
            hold.append(parts.hold);
            if (parts.other != null) {
                other.add(parts.other);
            }
        }
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("fz.App", """
            package fz;

            import java.util.*;
            import java.util.function.*;
            import java.util.stream.*;

            public class App extends Base {
                private String name = "app";
                private final StringBuilder log = new StringBuilder();
            %s
                static String guard(Supplier<String> s) {
                    try {
                        return s.get();
                    } catch (RuntimeException e) {
                        return "!" + e.getClass().getSimpleName() + ":" + e.getMessage() + "@" + frame(e);
                    }
                }

                /** Where the exception left the app's code (lambda frames left out: javac numbers them). */
                static String frame(Throwable t) {
                    for (StackTraceElement e : t.getStackTrace()) {
                        if (e.getClassName().startsWith("fz.") && !e.getMethodName().startsWith("lambda$")) {
                            return e.getClassName() + "." + e.getMethodName() + ":" + e.getLineNumber();
                        }
                    }
                    return "?";
                }

                public static String probe() {
                    App app = new App();
                    StringBuilder out = new StringBuilder();
            %s        out.append(Other.all()).append('|');
                    out.append(Arrays.toString(Color.values())).append('|');
                    out.append(app.log).append('|').append(kept().log);
                    return out.toString();
                }

                /** An App created by the first probe of this JVM and kept for the following ones. */
                static App kept() {
                    if (Harness.kept == null) {
                        Harness.kept = new App();
                    }
                    return Harness.kept;
                }

                public static Map<String, Supplier<String>> hold() {
                    App app = new App();
                    Map<String, Supplier<String>> m = new LinkedHashMap<>();
            %s        return m;
                }
            }
            """.formatted(members, probe, hold));
        sources.put("fz.Other", """
            package fz;

            final class Other {
                static String all() {
                    return ""%s;
                }
            }
            """.formatted(other.stream().map(o -> " + " + o).reduce("", String::concat)));
        StringBuilder constants = new StringBuilder();
        for (int i = 0; i < colors.size(); i++) {
            String c = colors.get(i);
            constants
                    .append(i == 0 ? "    " : ",\n    ")
                    .append(c)
                    .append("(\"")
                    .append(c.toLowerCase().charAt(0))
                    .append(labelSalt)
                    .append("\")");
        }
        sources.put("fz.Color", """
            package fz;

            public enum Color {
            %s;

                final String label;

                Color(String label) {
                    this.label = label;
                }

                @Override
                public String toString() {
                    return name() + "/" + label;
                }
            }
            """.formatted(constants));
        sources.put("fz.Base", """
            package fz;

            class Base {
                protected int count = 3;

                protected String greet(String s) {
                    return "hi " + s;
                }
            }
            """);
        sources.put("fz.Harness", HARNESS);
        return sources;
    }

    /** Fixed: never changes, so it is never swapped. Runs the probe on request, in the app JVM. */
    static final String HARNESS = """
        package fz;

        import java.io.BufferedReader;
        import java.io.InputStreamReader;
        import java.util.Map;
        import java.util.function.Supplier;

        public final class Harness {
            /** See App.kept(). */
            static App kept;

            public static String probe() {
                try {
                    return App.probe();
                } catch (Throwable t) {
                    return "!!" + t;
                }
            }

            public static Map<String, Supplier<String>> hold() {
                try {
                    return App.hold();
                } catch (Throwable t) {
                    return Map.of("hold", () -> "!!" + t);
                }
            }

            /** Objects created by later versions, kept for the next few swaps: key prefix g<generation>. */
        static final java.util.LinkedHashMap<String, Supplier<String>> LATER = new java.util.LinkedHashMap<>();
        static int generation;

        static String esc(String s) {
                return s.replace("\\\\", "\\\\\\\\").replace("\\n", "\\\\n").replace("\\t", "\\\\t");
            }

            public static void main(String[] args) throws Exception {
                Map<String, Supplier<String>> held = hold();
                BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
                System.out.println("READY " + ProcessHandle.current().pid());
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.equals("probe")) {
                        StringBuilder h = new StringBuilder();
                        for (Map.Entry<String, Supplier<String>> e : held.entrySet()) {
                            String r;
                            try {
                                r = e.getValue().get();
                            } catch (Throwable t) {
                                r = "!!" + t;
                            }
                            h.append(e.getKey()).append('=').append(esc(r)).append('\\t');
                        }
                        for (Map.Entry<String, Supplier<String>> e : LATER.entrySet()) {
                            String r;
                            try {
                                r = e.getValue().get();
                            } catch (Throwable t) {
                                r = "!!" + t;
                            }
                            h.append(e.getKey()).append('=').append(esc(r)).append('\\t');
                        }
                        System.out.println("P " + esc(probe()));
                        System.out.println("H " + h);
                        generation++;
                        LATER.keySet().removeIf(k -> Integer.parseInt(k.substring(1, k.indexOf('.'))) < generation - 2);
                        hold().forEach((k, v) -> LATER.put("g" + generation + "." + k, v));
                    } else if (line.equals("quit")) {
                        System.exit(0);
                    }
                }
            }
        }
        """;

    private static final java.util.regex.Pattern VALUE = java.util.regex.Pattern.compile("\\bV\\b");

    private record Parts(String members, String call, String hold, String other) {}

    private Parts render(Feature f) {
        int k = f.id();
        int v = f.value();
        String priv = f.open() ? "" : "private ";
        UnaryOperator<String> id = s -> s.replace("_K", "_" + k).replace("@K", Integer.toString(k));
        String members;
        String call;
        String hold = "";
        String other = null;
        switch (f.kind()) {
            case LAMBDA -> {
                String body = switch (f.variant()) {
                    case 0 -> "Supplier<String> s = () -> \"@K\" + V; return s.get();";
                    case 1 -> "int x = V; Function<Integer, String> f = i -> \"@K\" + (i + x); return f.apply(1);";
                    case 2 -> "Supplier<String> s = () -> \"@K\" + name + V; return s.get();";
                    case 3 ->
                        "Function<Integer, Supplier<String>> f = i -> () -> \"@K\" + i * V; return f.apply(2).get();";
                    case 4 ->
                        "return IntStream.range(0, 3).mapToObj(i -> \"@K\" + (i + V)).filter(s -> !s.isEmpty())"
                                + ".collect(Collectors.joining(\",\"));";
                    case 5 ->
                        "List<String> l = new ArrayList<>(List.of(\"b\", \"a\", \"c\"));"
                                + " l.sort((a, b) -> V % 2 == 0 ? a.compareTo(b) : b.compareTo(a));"
                                + " return \"@K\" + l;";
                    case 6 -> "return Stream.of(\"x\", \"y\").map(this::lamRef_K).collect(Collectors.joining());";
                    default ->
                        "return Stream.of(\"1\", \"2\").map(Integer::valueOf).map(App::lamS_K)"
                                + ".map(StringBuilder::new).map(StringBuilder::reverse).collect(Collectors.joining());";
                };
                members = "    " + priv + "String lam_K() { " + body + " }\n";
                if (f.variant() == 6) {
                    members += "    " + priv + "String lamRef_K(String s) { return s + \"@K\" + V; }\n";
                } else if (f.variant() == 7) {
                    members += "    " + priv + "static String lamS_K(Integer i) { return \"@K\" + (i + V); }\n";
                }
                call = "app.lam_K()";
            }
            case HELD -> {
                members = switch (f.variant()) {
                    case 0 -> "    private Supplier<String> mk_K() { int c = V; return () -> \"@K:\" + c + name; }\n";
                    case 1 ->
                        "    private Supplier<String> mk_K() { return this::hv_K; }\n"
                                + "    private String hv_K() { return \"@K:\" + V; }\n";
                    default ->
                        "    private Supplier<String> mk_K() {\n"
                                + "        return new Supplier<String>() {\n"
                                + "            public String get() { return \"@K:\" + V + name; }\n"
                                + "        };\n"
                                + "    }\n";
                };
                call = "app.mk_K().get()";
                hold = "        m.put(\"@K\", app.mk_K());\n";
            }
            case HELD_PAIR -> {
                members = switch (f.variant()) {
                    case 0 ->
                        "    private List<Supplier<String>> mkp_K() {"
                                + " return List.of(() -> \"@K.a:\" + V, () -> \"@K.b:\" + V); }\n";
                    case 1 ->
                        "    private List<Supplier<String>> mkp_K() {"
                                + " Supplier<String> b = () -> \"@K.b:\" + V; Supplier<String> a = () -> \"@K.a:\" + V;"
                                + " return List.of(a, b); }\n";
                    default ->
                        "    private List<Supplier<String>> mkp_K() {"
                                + " return List.of(() -> \"@K.a:\" + name + V, () -> \"@K.b:\" + name + V); }\n";
                };
                call = "app.mkp_K().stream().map(Supplier::get).collect(Collectors.joining(\",\"))";
                hold = "        m.put(\"@K.a\", app.mkp_K().get(0));\n        m.put(\"@K.b\", app.mkp_K().get(1));\n";
            }
            case HELPER -> {
                switch (f.variant()) {
                    case 0 -> {
                        members = "    PRIVString h_K(int i) { return \"@K\" + (i + V); }\n";
                        call = "app.h_K(1)";
                    }
                    case 1 -> {
                        members = "    PRIVstatic String h_K(int i) { return \"@K\" + (i * V); }\n";
                        call = "h_K(2)";
                    }
                    case 2 -> {
                        members = "    PRIVString h_K(int i) { return \"@K\" + (i + V); }\n"
                                + "    PRIVString h_K(String s) { return s + \"@K\" + V; }\n";
                        call = "app.h_K(1) + app.h_K(\"s\")";
                    }
                    case 3 -> {
                        members = "    PRIVstatic String h_K(int... xs) { return \"@K\" + Arrays.stream(xs).sum() + V;"
                                + " }\n";
                        call = "h_K(1, 2, 3)";
                    }
                    case 4 -> {
                        members =
                                "    PRIVstatic String h_K(long a, double b, int c) { return \"@K\" + (a + b + c + V);"
                                        + " }\n";
                        call = "h_K(1L, 2.5, 3)";
                    }
                    case 5 -> {
                        members = "    PRIVstatic <T extends Comparable<T>> String h_K(List<T> l) {"
                                + " return \"@K\" + Collections.max(l) + V; }\n";
                        call = "h_K(List.of(3, 1, 2))";
                    }
                    case 6 -> {
                        members = "    PRIVint h_K(int n) { return n <= 0 ? V : n + h_K(n - 1); }\n";
                        call = "\"@K\" + app.h_K(3)";
                    }
                    case 7 -> {
                        members = "    PRIVString h_K() { synchronized (this) { return \"@K\" + V + name; } }\n";
                        call = "app.h_K()";
                    }
                    case 8 -> {
                        members = "    PRIVString h_K() { return h2_K(name) + \"!\"; }\n"
                                + "    PRIVstatic String h2_K(String s) { return \"@K\" + s + V; }\n";
                        call = "app.h_K()";
                    }
                    case 9 -> {
                        members = "    PRIVstatic String h_K(int i) { if (i > V) throw new"
                                + " IllegalArgumentException(\"@K\" + i); return \"@K-ok\" + i; }\n";
                        call = "h_K(5)";
                    }
                    case 10 -> {
                        members = "    PRIVstatic double h_K(int n) {"
                                + " double s = 0; for (int i = 0; i < n; i++) { s += i * 0.5 + V; } return s; }\n";
                        call = "\"@K\" + h_K(4)";
                    }
                    default -> {
                        members = "    PRIVString h_K() { name = name + V; return \"@K\" + name; }\n";
                        call = "app.h_K()";
                    }
                }
                members = members.replace("PRIV", priv);
            }
            case CONSTANT -> {
                members = f.variant() == 0
                        ? "    static final int C_K = V;\n    static final String S_K = \"s\" + V;\n"
                        : "    static final long C_K = V * 1000L;\n"
                                + "    static final String S_K = \"t\" + (char) ('a' + V);\n";
                call = "\"@K\" + C_K + S_K";
                other = "App.C_K + App.S_K";
            }
            case STATIC_INIT -> {
                switch (f.variant()) {
                    case 0 -> {
                        members = "    private static final List<String> L_K = List.of(\"@K\", String.valueOf(V));\n";
                        call = "\"@K\" + L_K";
                    }
                    case 1 -> {
                        members = "    static final int N_K = Integer.parseInt(\"V\");\n";
                        call = "\"@K\" + N_K";
                    }
                    case 2 -> {
                        members = "    private static final Map<String, Integer> M_K = new TreeMap<>();\n"
                                + "    static { M_K.put(\"@K\", V); }\n";
                        call = "\"@K\" + M_K";
                    }
                    default -> {
                        members = "    static final int N_K = V;\n";
                        call = "\"@K\" + N_K";
                    }
                }
            }
            case ENUM_SWITCH -> {
                StringBuilder cases = new StringBuilder();
                for (int i = 0; i < colors.size(); i++) {
                    String c = colors.get(i);
                    if (c.equals("RED") || ((v >> i) & 1) == 1) {
                        String result = "\"" + c.toLowerCase().charAt(0) + "\" + " + (v + i);
                        cases.append(
                                f.variant() == 0
                                        ? "            case " + c + ": return " + result + ";\n"
                                        : "            case " + c + " -> " + result + ";\n");
                    }
                }
                members = switch (f.variant()) {
                    case 0 ->
                        "    private static String sw_K(Color c) {\n        switch (c) {\n" + cases
                                + "            default: return \"d\";\n        }\n    }\n";
                    case 1 ->
                        "    private static String sw_K(Color c) {\n        return switch (c) {\n" + cases
                                + "            default -> \"d\";\n        };\n    }\n";
                    default ->
                        "    private static String sw_K(Color c) {\n        return switch (c) {\n"
                                + "            case Color x when x.ordinal() > V % 3 -> \"hi\" + x.label;\n"
                                + "            default -> \"lo\";\n        };\n    }\n";
                };
                call = "Arrays.stream(Color.values()).map(App::sw_K).collect(Collectors.joining())";
            }
            case STRING_SWITCH -> {
                members = f.variant() == 0
                        ? "    private static String ss_K(String s) {\n"
                                + "        switch (s) {\n"
                                + "            case \"a\": return \"@K\" + V;\n"
                                + "            case \"bb\": return \"kb\";\n"
                                + "            case \"Aa\": return \"x\";\n"
                                + "            case \"BB\": return \"y\" + V;\n"
                                + "            default: return \"z\";\n"
                                + "        }\n"
                                + "    }\n"
                        : "    private static String ss_K(String s) {\n        return switch (s) {\n"
                                + "            case \"a\", \"Aa\" -> \"@K\" + V;\n"
                                + "            case \"BB\" -> { String t = s + V; yield t; }\n"
                                + "            default -> \"z\";\n        };\n    }\n";
                call = "ss_K(\"a\") + ss_K(\"bb\") + ss_K(\"Aa\") + ss_K(\"BB\") + ss_K(\"q\")";
            }
            case PATTERN_SWITCH -> {
                members = "    private static String pt_K(Object o) {\n        return switch (o) {\n"
                        + "            case Integer i when i > V -> \"big\" + i;\n"
                        + "            case Integer i -> \"int\" + i;\n"
                        + "            case String s -> \"s\" + s;\n"
                        + (f.variant() == 1 ? "            case int[] arr -> \"arr\" + arr.length + V;\n" : "")
                        + "            default -> \"o\";\n        };\n    }\n";
                call = "pt_K(1) + pt_K(50) + pt_K(\"x\") + pt_K(new int[2]) + pt_K(2.0)";
            }
            case ANON -> {
                members = f.variant() == 0
                        ? "    private Supplier<String> an_K() {\n        return new Supplier<String>() {\n"
                                + "            public String get() { return \"@K\" + V + name; }\n        };\n    }\n"
                        : "    private String an_K() {\n"
                                + "        List<Integer> l = new ArrayList<>(List.of(3, 1, 2));\n"
                                + "        l.sort(new Comparator<Integer>() {\n"
                                + "            public int compare(Integer a, Integer b) { return V % 2 == 0 ? a - b : b"
                                + " - a; }\n"
                                + "        });\n"
                                + "        return \"@K\" + l;\n"
                                + "    }\n";
                call = f.variant() == 0 ? "app.an_K().get()" : "app.an_K()";
            }
            case INNER -> {
                members = switch (f.variant()) {
                    case 0 -> "    private class In_K { String go() { return \"@K\" + V + name; } }\n";
                    case 1 ->
                        "    private class In_K { String go() { return ih_K() + V; } }\n"
                                + "    private String ih_K() { return \"@K\" + name; }\n";
                    default ->
                        "    private class In_K { private String p() { return \"@K\" + V; } String go() { return p() +"
                                + " name; } }\n";
                };
                call = v % 3 == 0 ? null : "app.new In_K().go()";
            }
            case NESTED -> {
                switch (f.variant()) {
                    case 0 -> {
                        members = "    static final class Ns_K { private static String p() { return \"@K\" + V; }"
                                + " static String go() { return p(); } }\n";
                        call = "Ns_K.go()";
                    }
                    case 1 -> {
                        members = "    static final class Ns_K { private static String p() { return \"@K\" + V; }"
                            + " private static String q() { return \"q\" + V; } static String go() { return p() + q();"
                            + " } }\n";
                        call = "Ns_K.go()";
                    }
                    case 2 -> {
                        members = "    static final class Ns_K { private static String p() { return \"@K\" + V; }"
                                + " static String go() { return p(); } }\n";
                        call = "Ns_K.p() + Ns_K.go()";
                    }
                    case 3 -> {
                        members = "    static final class Ns_K { private final int x = V; private String p() { return"
                                + " \"@K\" + x; } String go() { return p(); } }\n";
                        call = "new Ns_K().go()";
                    }
                    default -> {
                        members = "    static final class Ns_K { private static String p() { return \"@K\" + V; }"
                                + " private static String r() { return \"r\" + V; } static String go() { return p(); }"
                                + " }\n";
                        call = "Ns_K.r() + Ns_K.go()";
                    }
                }
                if (v % 3 == 0) {
                    call = null; // declared but not used yet: loaded by a later version
                }
            }
            case RECORD -> {
                switch (f.variant()) {
                    case 0 -> {
                        members = "    record R_K(int a, String b) { String show() { return \"@K\" + a + b + V; } }\n";
                        call = "new R_K(1, \"x\").show() + new R_K(1, \"x\") + new R_K(1, \"x\").equals(new R_K(1,"
                                + " \"x\"))";
                    }
                    case 1 -> {
                        members = "    record R_K(int a, String b) {\n"
                                + "        R_K { if (a < 0) throw new IllegalArgumentException(); b = b + V; }\n"
                                + "        String show() { return \"@K\" + a + b; }\n    }\n";
                        call = "new R_K(1, \"x\").show() + new R_K(1, \"x\") + new R_K(1, \"x\").equals(new R_K(1,"
                                + " \"x\"))";
                    }
                    case 3 -> {
                        members = "    record R_K(int a, String b) { public String b() { return b + V; }"
                                + " String show() { return \"@K\" + a + b(); } }\n";
                        call = "new R_K(1, \"x\").show() + new R_K(1, \"x\") + new R_K(1, \"x\").b()";
                    }
                    default -> {
                        members =
                                "    record R_K(int a, String b, long c) { String show() { return \"@K\" + a + b + c +"
                                        + " V; } }\n";
                        call = "new R_K(1, \"x\", 2L).show() + new R_K(1, \"x\", 2L)";
                    }
                }
            }
            case INTERFACE -> {
                String body = switch (f.variant()) {
                    case 0 -> "String nm(); default String show() { return \"@K\" + nm() + V; }";
                    case 1 ->
                        "String nm(); default String show() { Supplier<String> s = () -> \"@K\" + nm() + V; return"
                                + " s.get(); }";
                    case 2 ->
                        "String nm(); static String st() { return \"@K\" + V; } default String show() { return st() +"
                                + " nm(); }";
                    default ->
                        "String nm(); private String pr() { return \"@K\" + V; } default String show() { return pr() +"
                                + " nm(); }";
                };
                members = "    interface Sh_K { " + body + " }\n"
                        + "    static final class ShI_K implements Sh_K { public String nm() { return \"i\"; } }\n";
                call = "new ShI_K().show()";
            }
            case CONCAT -> {
                members = "    private String cc_K(long a, char c, double d, Object o, boolean z) {"
                        + " return \"@K\" + a + c + d + o + z + V + null + name; }\n";
                call = "app.cc_K(5L, 'c', 1.5, List.of(1), true)";
            }
            case TRY -> {
                members = switch (f.variant()) {
                    case 0 ->
                        "    private static String tf_K() {\n"
                            + "        StringBuilder sb = new StringBuilder(\"@K\");\n"
                            + "        try { sb.append(V); if (V % 2 == 0) throw new IllegalStateException(\"e\" + V);"
                            + " }\n"
                            + "        catch (IllegalStateException e) { sb.append(e.getMessage()); }\n"
                            + "        finally { sb.append(\"f\"); }\n"
                            + "        return sb.toString();\n"
                            + "    }\n";
                    case 1 ->
                        "    private static String tf_K() {\n        StringBuilder sb = new StringBuilder(\"@K\");\n"
                                + "        try (AutoCloseable c = () -> sb.append(\"c\")) { sb.append(V); }\n"
                                + "        catch (Exception e) { sb.append(\"e\"); }\n"
                                + "        finally { sb.append(\"f\"); }\n        return sb.toString();\n    }\n";
                    default ->
                        "    @SuppressWarnings(\"finally\")\n    private static String tf_K() {\n"
                                + "        try { try { throw new IllegalStateException(\"@K\"); }"
                                + " finally { if (V % 2 == 0) return \"@K-fin\" + V; } }\n"
                                + "        catch (IllegalStateException e) { return \"@K-caught\" + V; }\n    }\n";
                };
                call = "tf_K()";
            }
            case INIT -> {
                // Instance initialization, seen through kept(), an App created by the version that ran
                // first: an edit only shows there after a restart.
                switch (f.variant()) {
                    case 0 -> {
                        members = "    { log.append(\"@K\").append(V); }\n";
                        call = null;
                    }
                    case 1 -> {
                        members = "    { Supplier<String> s = () -> \"@K\" + V; log.append(s.get()); }\n";
                        call = null;
                    }
                    case 2 -> {
                        members = "    private int fv_K = V;\n";
                        call = "\"@K\" + app.fv_K + \"/\" + kept().fv_K";
                    }
                    case 3 -> {
                        members = "    private final String fh_K = fih_K();\n" + "    " + priv
                                + "String fih_K() { return \"@K\" + V; }\n";
                        call = "app.fh_K + kept().fh_K";
                    }
                    default -> {
                        // Stored in the field and run later: a swap gives the kept object the new body.
                        members = "    private final Supplier<String> fs_K = () -> \"@K\" + V;\n";
                        call = "app.fs_K.get() + kept().fs_K.get()";
                    }
                }
            }
            case BRIDGE -> {
                if (f.variant() == 0) {
                    members = "    static final class Bx_K implements Comparable<Bx_K> {\n"
                            + "        final int x;\n"
                            + "        Bx_K(int x) { this.x = x; }\n"
                            + "        public int compareTo(Bx_K o) { return V % 2 == 0 ? Integer.compare(x, o.x) :"
                            + " Integer.compare(o.x, x); }\n"
                            + "        public String toString() { return \"b\" + x; }\n"
                            + "    }\n";
                    call = "\"@K\" + Stream.of(new Bx_K(2), new Bx_K(1), new Bx_K(3)).sorted().toList()";
                } else {
                    members = "    static class Gx_K<T> { T id(T t) { return t; } }\n"
                        + "    static final class Gs_K extends Gx_K<String> { @Override String id(String t) { return"
                        + " \"@K\" + t + V; } }\n";
                    call = "((Gx_K<String>) new Gs_K()).id(\"x\")";
                }
            }
            case STATIC_LAMBDA -> {
                members = f.variant() == 0
                        ? "    private static final Function<Integer, String> SF_K = i -> \"@K\" + (i + V);\n"
                        : "    private static final Function<Integer, String> SF_K = App::sfh_K;\n"
                                + "    private static String sfh_K(Integer i) { return \"@K\" + i * V; }\n";
                call = "SF_K.apply(1)";
            }
            case LOCAL_CLASS -> {
                members = f.variant() == 0
                        ? "    private String lc_K() {\n"
                              + "        class Loc implements Supplier<String> { public String get() { return \"@K\" +"
                              + " V + name; } }\n"
                              + "        return new Loc().get();\n"
                              + "    }\n"
                        : "    private String lc_K() {\n"
                                + "        int base = V;\n"
                                + "        class Loc { int twice() { return base * 2; } }\n"
                                + "        return \"@K\" + new Loc().twice();\n"
                                + "    }\n";
                call = "app.lc_K()";
            }
            case SUPER -> {
                members = switch (f.variant()) {
                    case 0 -> "    private String su_K() { return super.greet(\"@K\") + V; }\n";
                    case 1 -> "    private String su_K() { count += V; return greet(\"@K\") + count; }\n";
                    default ->
                        "    private String su_K() { Supplier<String> s = super::toString; return \"@K\" +"
                                + " s.get().startsWith(\"fz.App@\") + V; }\n";
                };
                call = "app.su_K()";
            }
            default -> throw new IllegalStateException(f.kind().toString());
        }
        UnaryOperator<String> fill =
                s -> s == null ? null : VALUE.matcher(id.apply(s)).replaceAll(Integer.toString(v));
        return new Parts(fill.apply(members), fill.apply(call), fill.apply(hold), fill.apply(other));
    }
}

package io.github.mmallya775.tamboui.devtools.agent;

import java.lang.classfile.AccessFlags;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.Label;
import java.lang.classfile.MethodElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.PseudoInstruction;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.ExceptionCatch;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LabelTarget;
import java.lang.classfile.instruction.LineNumber;
import java.lang.classfile.instruction.LookupSwitchInstruction;
import java.lang.classfile.instruction.SwitchCase;
import java.lang.classfile.instruction.TableSwitchInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Turns a class change that standard HotSpot would refuse into one it accepts, when the only
 * structural differences are ones that render code typically has: lambdas and private helper
 * methods added or removed, compile-time constants added.
 * <p>
 * The JVM keeps the member set of a class fixed for its lifetime, so every new version is compared
 * with the class as first loaded ("JVM shape"):
 * <ul>
 *   <li>methods in both keep their place and get the new body;</li>
 *   <li>added private methods move into a hidden companion class, a nestmate of the host, and their
 *       call sites become {@code invokedynamic} instructions linked by {@link HotSwapLinker};</li>
 *   <li>removed private methods stay with their last body, because lambda objects created earlier
 *       may still call them;</li>
 *   <li>added compile-time constants are dropped: javac copies their values into the code using
 *       them, which is checked.</li>
 * </ul>
 * Lambda methods are paired with those of the previous version by body, so that javac renumbering
 * them ({@code lambda$render$1} becoming {@code lambda$render$2}) can't make an old lambda object run
 * another lambda's code: the new methods are renamed to the names the JVM knows them by.
 * <p>
 * Anything else throws {@link Refusal}, and the caller restarts the app. Pure class-file work, no
 * JVM state, so it can be tested on bytes.
 */
final class SwapPlanner {

    private static final ClassDesc LINKER = ClassDesc.of(HotSwapLinker.class.getName());
    private static final ClassDesc CD_CALL_SITE = ClassDesc.of("java.lang.invoke.CallSite");
    private static final ClassDesc CD_LOOKUP = ClassDesc.of("java.lang.invoke.MethodHandles$Lookup");
    private static final DirectMethodHandleDesc LINK_CALL = MethodHandleDesc.ofMethod(
            DirectMethodHandleDesc.Kind.STATIC,
            LINKER,
            "call",
            MethodTypeDesc.of(
                    CD_CALL_SITE,
                    CD_LOOKUP,
                    ConstantDescs.CD_String,
                    ConstantDescs.CD_MethodType,
                    ConstantDescs.CD_Class,
                    ConstantDescs.CD_String));
    private static final DirectMethodHandleDesc LINK_LAMBDA = MethodHandleDesc.ofMethod(
            DirectMethodHandleDesc.Kind.STATIC,
            LINKER,
            "lambda",
            MethodTypeDesc.of(
                    CD_CALL_SITE,
                    CD_LOOKUP,
                    ConstantDescs.CD_String,
                    ConstantDescs.CD_MethodType,
                    ConstantDescs.CD_MethodType,
                    ConstantDescs.CD_Class,
                    ConstantDescs.CD_String,
                    ConstantDescs.CD_MethodType));
    private static final MethodTypeDesc RESTORE_FRAME = MethodTypeDesc.of(
            ConstantDescs.CD_Throwable,
            ConstantDescs.CD_Throwable,
            ConstantDescs.CD_String,
            ConstantDescs.CD_String,
            ConstantDescs.CD_String,
            ConstantDescs.CD_int);
    private static final String LMF = "java/lang/invoke/LambdaMetafactory";
    /** The method modifiers class redefinition compares (HotSpot's JVM_RECOGNIZED_METHOD_MODIFIERS). */
    private static final int RECOGNIZED_METHOD_FLAGS = 0x1DFF;

    private SwapPlanner() {}

    /** The change can't be made swappable; the message says why. */
    static final class Refusal extends RuntimeException {
        private final boolean enhancedRedefinitionHelps;

        Refusal(String message) {
            this(message, true);
        }

        /**
         * @param enhancedRedefinitionHelps false if redefining the class as compiled (JetBrains Runtime)
         *                                  would be wrong too, so that only a restart is right
         */
        Refusal(String message, boolean enhancedRedefinitionHelps) {
            super(message, null, false, false);
            this.enhancedRedefinitionHelps = enhancedRedefinitionHelps;
        }

        boolean enhancedRedefinitionHelps() {
            return enhancedRedefinitionHelps;
        }
    }

    /**
     * A method that lives in a companion class instead of its host.
     *
     * @param host     internal name of the class the source declares it in
     * @param name     its name, after lambda renaming
     * @param desc     its descriptor in the source
     * @param isStatic whether the source method is static
     */
    record MovedMethod(String host, String name, String desc, boolean isStatic) {
        /** Identifies the method's call site in {@link HotSwapLinker}; stable across swaps. */
        String key() {
            return name + desc + (isStatic ? "" : "+this");
        }

        /** The descriptor in the companion: static, with the receiver as first parameter. */
        MethodTypeDesc companionType() {
            MethodTypeDesc type = MethodTypeDesc.ofDescriptor(desc);
            return isStatic ? type : type.insertParameterTypes(0, ClassDesc.ofInternalName(host));
        }

        DynamicCallSiteDesc callSite() {
            return DynamicCallSiteDesc.of(LINK_CALL, name, companionType(), ClassDesc.ofInternalName(host), key());
        }
    }

    /** Methods currently moved, for every host; used to rewrite references to them. */
    @FunctionalInterface
    interface MovedIndex {
        MovedMethod find(String owner, String name, String desc);

        MovedIndex EMPTY = (owner, name, desc) -> null;

        static MovedIndex of(Map<String, List<MovedMethod>> byHost) {
            Map<String, MovedMethod> map = new HashMap<>();
            byHost.values().forEach(list -> list.forEach(m -> map.put(m.host() + "." + m.name() + m.desc(), m)));
            return map.isEmpty() ? EMPTY : (owner, name, desc) -> map.get(owner + "." + name + desc);
        }
    }

    /**
     * How a new version of a class relates to the JVM shape of the class.
     *
     * @param host            internal name
     * @param next            the new version, as compiled
     * @param renames         for every lambda method of {@code next}: its name in the JVM
     * @param moved           methods to put into a companion, with their compiled models
     * @param keptMethods     methods the new version lacks, kept from the JVM version
     * @param keptFields      fields the new version lacks, kept from the JVM version
     * @param fieldOrder      name and type of every field of the JVM version, in its order, which
     *                        class redefinition requires
     * @param droppedFields   names of added constant fields that are left out
     * @param lambdaNamesUsed every lambda method name the host has used so far
     * @param jvmFlags        methods (name and descriptor) whose modifiers changed in ways without
     *                        runtime meaning, with the modifiers the JVM has
     */
    record Analysis(
            String host,
            ClassModel next,
            Map<String, String> renames,
            Map<MovedMethod, MethodModel> moved,
            List<MethodModel> keptMethods,
            List<FieldModel> keptFields,
            List<String> fieldOrder,
            Set<String> droppedFields,
            Set<String> lambdaNamesUsed,
            Map<String, Integer> jvmFlags) {

        /** True if the new version has exactly the JVM shape, so it can be redefined as compiled. */
        boolean sameShape() {
            return moved.isEmpty()
                    && jvmFlags.isEmpty()
                    && keptMethods.isEmpty()
                    && keptFields.isEmpty()
                    && droppedFields.isEmpty()
                    && next.fields().stream().map(SwapPlanner::fieldId).toList().equals(fieldOrder)
                    && renames.entrySet().stream().allMatch(e -> e.getKey().equals(e.getValue()));
        }
    }

    /**
     * The classes to install.
     *
     * @param hostBytes      the new version of the host, with the JVM shape
     * @param companionBytes the companion to define first, or null if nothing moved
     * @param implNames      companion method names per moved method: [implementation, lambda bridge]
     */
    record Built(byte[] hostBytes, byte[] companionBytes, Map<MovedMethod, String[]> implNames) {}

    /**
     * What the agent remembers about a loaded class between swaps.
     *
     * @param jvmBytes        the class as the JVM has it now
     * @param lastBytes       the class as last compiled
     * @param renames         JVM names of the lambda methods of {@code lastBytes}; null: their own
     * @param lambdaNamesUsed lambda method names used so far; null: those of {@code jvmBytes}
     */
    record History(byte[] jvmBytes, byte[] lastBytes, Map<String, String> renames, Set<String> lambdaNamesUsed) {
        /** A class as loaded; parsed only if it ever changes, so that loading stays cheap. */
        static History loaded(byte[] bytes) {
            return new History(bytes, bytes, null, null);
        }
    }

    // ------------------------------------------------------------------------------------------
    // Analysis

    static Analysis analyze(History history, byte[] nextBytes) {
        ClassFile cf = ClassFile.of();
        ClassModel jvm = cf.parse(history.jvmBytes());
        ClassModel last = cf.parse(history.lastBytes());
        ClassModel next = cf.parse(nextBytes);
        String host = next.thisClass().asInternalName();

        Set<String> used = new HashSet<>();
        if (history.lambdaNamesUsed() != null) {
            used.addAll(history.lambdaNamesUsed());
        } else {
            jvm.methods().stream().filter(SwapPlanner::isLambda).forEach(m -> used.add(name(m)));
        }
        String declaredIn = enclosingMethod(last);
        if (!Objects.equals(declaredIn, enclosingMethod(next))) {
            // javac numbers anonymous and local classes in source order, so a class file name can stand
            // for another class after an edit; objects created earlier would run the other one's code.
            throw new Refusal(
                    host.replace('/', '.') + " is now declared in " + enclosingMethod(next) + ", was " + declaredIn,
                    false);
        }
        Map<String, String> lastRenames = history.renames() != null ? history.renames() : Map.of();
        Map<String, String> renames = pairLambdas(host, last, lastRenames, next, used);
        if (!staticInitializer(last, host, lastRenames).equals(staticInitializer(next, host, renames))) {
            // The JVM runs it once per class; static fields would keep the values of the old code.
            throw new Refusal("changed static initializer of " + host.replace('/', '.'), false);
        }

        Map<String, MethodModel> jvmMethods = new LinkedHashMap<>();
        jvm.methods().forEach(m -> jvmMethods.put(name(m) + m.methodType().stringValue(), m));
        Map<MovedMethod, MethodModel> moved = new LinkedHashMap<>();
        Map<String, Integer> jvmFlags = new HashMap<>();
        Set<String> present = new HashSet<>();
        for (MethodModel m : next.methods()) {
            String finalName = renames.getOrDefault(name(m), name(m));
            String id = finalName + m.methodType().stringValue();
            MethodModel old = jvmMethods.get(id);
            if (old != null) {
                int was = old.flags().flagsMask();
                int diff = (was ^ m.flags().flagsMask()) & RECOGNIZED_METHOD_FLAGS;
                boolean bothPrivate =
                        old.flags().has(AccessFlag.PRIVATE) && m.flags().has(AccessFlag.PRIVATE);
                if (diff == 0) {
                    present.add(id);
                    continue;
                }
                // The JVM can't change a method's modifiers. Those without runtime meaning (varargs,
                // strictfp, final on a private method) keep the JVM's value; a private method that
                // changed its kind is a new method next to the old one.
                int metadata = ClassFile.ACC_VARARGS | ClassFile.ACC_STRICT | (bothPrivate ? ClassFile.ACC_FINAL : 0);
                if ((diff & ~metadata) == 0) {
                    present.add(id);
                    jvmFlags.put(id, was);
                    continue;
                }
                if (!bothPrivate || (diff & ~(metadata | ClassFile.ACC_STATIC)) != 0) {
                    throw new Refusal("changed modifiers of " + id);
                }
            } else {
                present.add(id);
            }
            String what = "added method " + finalName + m.methodType().stringValue();
            if (!m.flags().has(AccessFlag.PRIVATE)) {
                throw new Refusal(what + " is not private");
            }
            if (finalName.startsWith("<")
                    || m.flags().has(AccessFlag.NATIVE)
                    || m.flags().has(AccessFlag.ABSTRACT)
                    || m.code().isEmpty()) {
                throw new Refusal(what + " has no plain body");
            }
            if (m.flags().has(AccessFlag.SYNCHRONIZED)) {
                throw new Refusal(what + " is synchronized");
            }
            if (next.flags().has(AccessFlag.INTERFACE)) {
                throw new Refusal(what + " is in an interface");
            }
            moved.put(
                    new MovedMethod(
                            host,
                            finalName,
                            m.methodType().stringValue(),
                            m.flags().has(AccessFlag.STATIC)),
                    m);
        }
        List<MethodModel> kept = new ArrayList<>();
        jvmMethods.forEach((id, m) -> {
            if (!present.contains(id)) {
                if (!m.flags().has(AccessFlag.PRIVATE)) {
                    throw new Refusal("removed method " + id + " is not private");
                }
                kept.add(m);
            }
        });

        Map<String, FieldModel> jvmFields = new LinkedHashMap<>();
        jvm.fields().forEach(f -> jvmFields.put(fieldId(f), f));
        Set<String> nextFields = new HashSet<>();
        Set<String> dropped = new HashSet<>();
        for (FieldModel f : next.fields()) {
            String id = fieldId(f);
            nextFields.add(id);
            if (!jvmFields.containsKey(id)) {
                if (!isConstant(f)) {
                    throw new Refusal("added field " + f.fieldName().stringValue());
                }
                dropped.add(f.fieldName().stringValue());
            }
        }
        List<FieldModel> keptFields = new ArrayList<>();
        jvmFields.forEach((id, f) -> {
            if (!nextFields.contains(id)) {
                if (!isConstant(f)) {
                    throw new Refusal("removed field " + f.fieldName().stringValue());
                }
                keptFields.add(f);
            }
        });

        if (!instanceInitializer(last, host, lastRenames).equals(instanceInitializer(next, host, renames))) {
            // Objects that exist (a view created at startup) keep what the old code gave their fields,
            // so the edit wouldn't show; a restart, with the state kept, builds them again.
            throw new Refusal("constructor or field initializer changed in " + host.replace('/', '.'), false);
        }
        boolean lambdasMoved = moved.keySet().stream().anyMatch(m -> m.name().startsWith("lambda$"));
        boolean renamed = renames.entrySet().stream().anyMatch(e -> !e.getKey().equals(e.getValue()));
        if ((lambdasMoved || renamed) && next.methods().stream().anyMatch(m -> name(m).equals("$deserializeLambda$"))) {
            throw new Refusal("serializable lambdas changed");
        }
        return new Analysis(
                host,
                next,
                renames,
                moved,
                kept,
                keptFields,
                List.copyOf(jvmFields.keySet()),
                dropped,
                Set.copyOf(used),
                jvmFlags);
    }

    private static String fieldId(FieldModel f) {
        return f.fieldName().stringValue() + " " + f.fieldType().stringValue();
    }

    /**
     * Where an anonymous or local class is declared ({@code EnclosingMethod} attribute): class, method
     * and descriptor, or null for other classes.
     */
    static String enclosingMethod(ClassModel c) {
        return c.findAttribute(Attributes.enclosingMethod())
                .map(e -> e.enclosingClass().asInternalName()
                        + e.enclosingMethodName()
                                .map(n -> "." + n.stringValue())
                                .orElse("")
                        + e.enclosingMethodType().map(t -> t.stringValue()).orElse(""))
                .orElse(null);
    }

    /** Whether two versions of a class have the same code, apart from line numbers and lambda numbering. */
    static boolean sameCode(ClassModel a, ClassModel b) {
        return code(a).equals(code(b));
    }

    private static Map<String, String> code(ClassModel c) {
        String host = c.thisClass().asInternalName();
        Map<String, String> code = new HashMap<>();
        c.methods().forEach(m -> code.put(name(m) + m.methodType().stringValue(), canonical(m, host)));
        return code;
    }

    private static boolean isConstant(FieldModel f) {
        return f.flags().has(AccessFlag.STATIC)
                && f.flags().has(AccessFlag.FINAL)
                && f.findAttribute(Attributes.constantValue()).isPresent();
    }

    static boolean isLambda(MethodModel m) {
        return m.flags().has(AccessFlag.SYNTHETIC) && name(m).startsWith("lambda$");
    }

    private static String name(MethodModel m) {
        return m.methodName().stringValue();
    }

    /**
     * Matches the lambda methods of {@code next} with those of {@code last}, returning for each new
     * lambda the name the JVM should know it by. Within one enclosing method, lambdas with identical
     * signature and code pair up first; then, if one lambda is left on each side and their signatures
     * match, it is taken as edited.
     * A lambda without a partner gets a name never used before in this class, so no existing lambda
     * object can end up calling it.
     */
    private static Map<String, String> pairLambdas(
            String host, ClassModel last, Map<String, String> lastRenames, ClassModel next, Set<String> used) {
        Map<String, List<MethodModel>> oldGroups = new LinkedHashMap<>();
        Map<String, List<MethodModel>> newGroups = new LinkedHashMap<>();
        for (MethodModel m : last.methods()) {
            if (isLambda(m)) {
                oldGroups.computeIfAbsent(group(m), g -> new ArrayList<>()).add(m);
            }
        }
        for (MethodModel m : next.methods()) {
            if (isLambda(m)) {
                newGroups.computeIfAbsent(group(m), g -> new ArrayList<>()).add(m);
            }
        }
        Map<String, String> renames = new LinkedHashMap<>();
        List<MethodModel> unpaired = new ArrayList<>();
        for (Map.Entry<String, List<MethodModel>> e : newGroups.entrySet()) {
            List<MethodModel> olds = new ArrayList<>(oldGroups.getOrDefault(e.getKey(), List.of()));
            List<MethodModel> news = new ArrayList<>(e.getValue());
            // 1. identical code
            for (var it = news.iterator(); it.hasNext(); ) {
                MethodModel n = it.next();
                String body = signature(n) + canonical(n, host);
                for (var ot = olds.iterator(); ot.hasNext(); ) {
                    MethodModel o = ot.next();
                    if ((signature(o) + canonical(o, host)).equals(body)) {
                        renames.put(name(n), lastRenames.getOrDefault(name(o), name(o)));
                        ot.remove();
                        it.remove();
                        break;
                    }
                }
            }
            // 2. one lambda left on each side: the one that was edited
            if (olds.size() == 1
                    && news.size() == 1
                    && signature(olds.getFirst()).equals(signature(news.getFirst()))) {
                MethodModel o = olds.getFirst();
                renames.put(name(news.getFirst()), lastRenames.getOrDefault(name(o), name(o)));
                news.clear();
            }
            // 3. anything else is ambiguous: javac's numbers can't be trusted, so the new lambdas get
            // fresh names and objects of the old ones keep their old code.
            unpaired.addAll(news);
        }
        for (MethodModel n : unpaired) {
            String candidate = name(n);
            for (int i = 1; used.contains(candidate); i++) {
                candidate = name(n) + "$" + i;
            }
            renames.put(name(n), candidate);
            used.add(candidate);
        }
        used.addAll(renames.values());
        return renames;
    }

    /** The method a lambda is written in, from javac's {@code lambda$<method>$<number>}. */
    private static String group(MethodModel m) {
        String n = name(m);
        return n.substring("lambda$".length(), Math.max("lambda$".length(), n.lastIndexOf('$')));
    }

    /** Lambdas can only be the same lambda if signature and kind match. */
    private static String signature(MethodModel m) {
        return m.methodType().stringValue() + (m.flags().has(AccessFlag.STATIC) ? " static\n" : "\n");
    }

    /**
     * The code a class runs when it is initialized: its static initializer and, transitively, the
     * methods and lambdas of the class it refers to (an enum's constructor, a helper building a
     * constant, a lambda stored in a static field or run while computing one). Lambdas appear under
     * their JVM names, so a lambda that got a new method makes a difference. Calls into other classes
     * are not followed.
     */
    private static String staticInitializer(ClassModel c, String host, Map<String, String> renames) {
        return initialization(c, host, renames, List.of("<clinit>()V"), false);
    }

    /**
     * The code that builds an instance: every constructor (javac compiles field initializers and
     * initializer blocks into each one) and, transitively, the methods and lambdas of the class they
     * use, as for the static initializer. A lambda or method reference stored straight into a field
     * is not followed: it runs later, and then a hot swap gives existing objects its new body.
     */
    private static String instanceInitializer(ClassModel c, String host, Map<String, String> renames) {
        List<String> constructors = c.methods().stream()
                .filter(m -> name(m).equals("<init>"))
                .map(m -> name(m) + m.methodType().stringValue())
                .sorted()
                .toList();
        return initialization(c, host, renames, constructors, true);
    }

    /**
     * The canonical code of {@code roots} and of every method of the class they call or make method
     * handles of, transitively.
     *
     * @param skipStoredLambdas whether lambda factories whose result goes straight into a field are
     *                          not followed
     */
    private static String initialization(
            ClassModel c, String host, Map<String, String> renames, List<String> roots, boolean skipStoredLambdas) {
        Map<String, MethodModel> byId = new HashMap<>();
        c.methods().forEach(m -> byId.put(name(m) + m.methodType().stringValue(), m));
        UnaryOperator<String> jvmName = n -> renames.getOrDefault(n, n);
        ArrayDeque<String> todo = new ArrayDeque<>(roots);
        Set<String> seen = new HashSet<>();
        StringBuilder s = new StringBuilder();
        while (!todo.isEmpty()) {
            String id = todo.poll();
            MethodModel m = byId.get(id);
            if (!seen.add(id) || m == null || m.code().isEmpty()) {
                continue;
            }
            s.append(jvmName.apply(name(m)))
                    .append(m.methodType().stringValue())
                    .append(m.flags().has(AccessFlag.STATIC) ? " static\n" : "\n")
                    .append(canonical(m, host, jvmName));
            List<Instruction> code = new ArrayList<>();
            for (CodeElement e : m.code().get()) {
                if (e instanceof Instruction i) {
                    code.add(i);
                }
            }
            for (int at = 0; at < code.size(); at++) {
                switch (code.get(at)) {
                    case InvokeInstruction i
                    when i.owner().asInternalName().equals(host) ->
                        todo.add(i.name().stringValue() + i.type().stringValue());
                    case InvokeDynamicInstruction d -> {
                        if (skipStoredLambdas
                                && at + 1 < code.size()
                                && code.get(at + 1).opcode() == Opcode.PUTFIELD) {
                            continue;
                        }
                        for (ConstantDesc arg : d.bootstrapArgs()) {
                            if (arg instanceof DirectMethodHandleDesc h
                                    && internalName(h.owner()).equals(host)) {
                                todo.add(h.methodName() + h.lookupDescriptor());
                            }
                        }
                    }
                    case ConstantInstruction k
                    when k.constantValue() instanceof DirectMethodHandleDesc h
                            && internalName(h.owner()).equals(host) -> todo.add(h.methodName() + h.lookupDescriptor());
                    default -> {}
                }
            }
        }
        return s.toString();
    }

    /**
     * The code of a method, without line numbers, other debug information, constant pool positions and
     * lambda method names, so a lambda that only moved or got renumbered compares equal.
     */
    static String canonical(MethodModel m, String host) {
        return canonical(m, host, null);
    }

    /** As {@link #canonical(MethodModel, String)}, with lambda method names mapped by {@code lambdaName}. */
    private static String canonical(MethodModel m, String host, UnaryOperator<String> lambdaName) {
        if (m.code().isEmpty()) {
            return "";
        }
        // Only labels the code jumps to count: debug information (-g) adds others.
        Set<Label> used = Collections.newSetFromMap(new IdentityHashMap<>());
        for (CodeElement e : m.code().get()) {
            switch (e) {
                case BranchInstruction b -> used.add(b.target());
                case TableSwitchInstruction t -> {
                    used.add(t.defaultTarget());
                    t.cases().forEach(c -> used.add(c.target()));
                }
                case LookupSwitchInstruction t -> {
                    used.add(t.defaultTarget());
                    t.cases().forEach(c -> used.add(c.target()));
                }
                case ExceptionCatch c -> used.addAll(List.of(c.tryStart(), c.tryEnd(), c.handler()));
                default -> {}
            }
        }
        StringBuilder s = new StringBuilder();
        Map<Label, Integer> labels = new IdentityHashMap<>();
        for (CodeElement e : m.code().get()) {
            switch (e) {
                case LabelTarget t
                when !used.contains(t.label()) -> {
                    continue;
                }
                case LabelTarget t -> s.append('L').append(labels.computeIfAbsent(t.label(), l -> labels.size()));
                case BranchInstruction b ->
                    s.append(b.opcode()).append(" L").append(labels.computeIfAbsent(b.target(), l -> labels.size()));
                case TableSwitchInstruction t -> {
                    s.append("tableswitch ")
                            .append(t.lowValue())
                            .append(' ')
                            .append(labels.computeIfAbsent(t.defaultTarget(), l -> labels.size()));
                    for (SwitchCase c : t.cases()) {
                        s.append(' ')
                                .append(c.caseValue())
                                .append(':')
                                .append(labels.computeIfAbsent(c.target(), l -> labels.size()));
                    }
                }
                case LookupSwitchInstruction t -> {
                    s.append("lookupswitch ").append(labels.computeIfAbsent(t.defaultTarget(), l -> labels.size()));
                    for (SwitchCase c : t.cases()) {
                        s.append(' ')
                                .append(c.caseValue())
                                .append(':')
                                .append(labels.computeIfAbsent(c.target(), l -> labels.size()));
                    }
                }
                case ExceptionCatch c ->
                    s.append("catch ")
                            .append(labels.computeIfAbsent(c.tryStart(), l -> labels.size()))
                            .append(' ')
                            .append(labels.computeIfAbsent(c.tryEnd(), l -> labels.size()))
                            .append(' ')
                            .append(labels.computeIfAbsent(c.handler(), l -> labels.size()))
                            .append(' ')
                            .append(c.catchType().map(t -> t.asInternalName()).orElse("*"));
                case InvokeDynamicInstruction d -> {
                    s.append("indy ")
                            .append(d.name().stringValue())
                            .append(d.type().stringValue())
                            .append(' ')
                            .append(d.bootstrapMethod());
                    for (ConstantDesc arg : d.bootstrapArgs()) {
                        s.append(' ')
                                .append(
                                        arg instanceof DirectMethodHandleDesc h
                                                        && internalName(h.owner())
                                                                .equals(host)
                                                        && h.methodName().startsWith("lambda$")
                                                ? "lambda"
                                                        + (lambdaName == null
                                                                ? ""
                                                                : " " + lambdaName.apply(h.methodName()))
                                                        + h.lookupDescriptor()
                                                : arg);
                    }
                }
                case PseudoInstruction p -> {
                    continue; // line numbers, local variable names
                }
                case ConstantInstruction.LoadConstantInstruction k ->
                    // ldc or ldc_w only tells where the constant pool put the value
                    s.append("ldc ").append(k.typeKind()).append(' ').append(k.constantValue());
                case Instruction i -> s.append(i);
                default -> {
                    continue;
                }
            }
            s.append('\n');
        }
        return s.toString();
    }

    // ------------------------------------------------------------------------------------------
    // Building

    /**
     * Builds the host version to redefine and, if methods moved, the companion to define first.
     *
     * @param a             the analysis of the host
     * @param index         moved methods of every host, including this one's new set
     * @param access        what the companion may use
     * @param companionName internal name for the companion, in the host's package
     * @param cf            class-file context able to resolve the app's class hierarchy (stack maps)
     */
    static Built build(Analysis a, MovedIndex index, CompanionAccess access, String companionName, ClassFile cf) {
        String host = a.host();
        Rewriter hostRewriter = new Rewriter(host, a.renames(), index, a.droppedFields(), null);
        Set<String> movedIds = new HashSet<>();
        a.moved().keySet().forEach(m -> movedIds.add(m.name() + m.desc()));
        Map<String, FieldModel> nextFields = new HashMap<>();

        byte[] hostBytes = cf.transformClass(a.next(), new ClassTransform() {
            @Override
            public void accept(ClassBuilder cb, ClassElement ce) {
                switch (ce) {
                    case MethodModel m -> {
                        String finalName = a.renames().getOrDefault(name(m), name(m));
                        String id = finalName + m.methodType().stringValue();
                        if (movedIds.contains(id)) {
                            return;
                        }
                        boolean touched = m.code().isPresent()
                                && hostRewriter.touches(m.code().get());
                        Integer flags = a.jvmFlags().get(id);
                        if (finalName.equals(name(m)) && !touched && flags == null) {
                            cb.with(m);
                            return;
                        }
                        cb.withMethod(
                                finalName,
                                m.methodTypeSymbol(),
                                flags != null ? flags : m.flags().flagsMask(),
                                mb -> {
                                    for (MethodElement me : m) {
                                        if (me instanceof CodeModel code && touched) {
                                            mb.transformCode(code, hostRewriter);
                                        } else if (!(me instanceof AccessFlags)) {
                                            mb.with(me);
                                        }
                                    }
                                });
                    }
                    case FieldModel f -> nextFields.put(fieldId(f), f); // added at the end, in the JVM's order
                    default -> cb.with(ce);
                }
            }

            @Override
            public void atEnd(ClassBuilder cb) {
                // Dropped constants are not in the order; kept fields come from the JVM version.
                for (FieldModel f : a.keptFields()) {
                    nextFields.putIfAbsent(fieldId(f), f);
                }
                for (String id : a.fieldOrder()) {
                    cb.with(nextFields.get(id));
                }
                a.keptMethods().forEach(cb::with);
            }
        });

        if (a.moved().isEmpty()) {
            return new Built(hostBytes, null, Map.of());
        }
        Rewriter companionRewriter = new Rewriter(host, a.renames(), index, a.droppedFields(), access);
        Map<MovedMethod, String[]> names = new LinkedHashMap<>();
        Set<String> taken = new HashSet<>();
        String sourceFile = a.next()
                .findAttribute(Attributes.sourceFile())
                .map(f -> f.sourceFile().stringValue())
                .orElse(null);
        byte[] companion = cf.build(ClassDesc.ofInternalName(companionName), cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SYNTHETIC);
            cb.withSuperclass(ConstantDescs.CD_Object);
            a.next().findAttribute(Attributes.sourceFile()).ifPresent(cb::with);
            a.moved().forEach((m, model) -> {
                String impl = unique(m.name(), m.companionType(), taken);
                String bridge = unique(m.name() + "$bridge", m.companionType(), taken);
                names.put(m, new String[] {impl, bridge});
                cb.withMethod(
                        impl,
                        m.companionType(),
                        ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                        mb -> mb.transformCode(
                                model.code().orElseThrow(),
                                companionRewriter.andThen(new FrameRestorer(host, m.name(), sourceFile))));
                cb.withMethod(
                        bridge,
                        m.companionType(),
                        ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_SYNTHETIC,
                        mb -> mb.withCode(code -> bridgeBody(code, m)));
            });
        });
        return new Built(hostBytes, companion, names);
    }

    private static String unique(String base, MethodTypeDesc type, Set<String> taken) {
        String name = base;
        for (int i = 1; !taken.add(name + type.descriptorString()); i++) {
            name = base + "$" + i;
        }
        return name;
    }

    /** Passes its arguments on through the method's shared call site, so lambdas see later bodies. */
    private static void bridgeBody(CodeBuilder code, MovedMethod m) {
        MethodTypeDesc type = m.companionType();
        int slot = 0;
        for (ClassDesc p : type.parameterList()) {
            TypeKind kind = TypeKind.from(p);
            code.loadLocal(kind, slot);
            slot += kind.slotSize();
        }
        code.invokedynamic(m.callSite());
        code.return_(TypeKind.from(type.returnType()));
    }

    /**
     * Gives a moved method its stack frame back. The JVM leaves the frames of hidden classes out of
     * stack traces, so an exception thrown in a moved method would point at its caller instead of
     * the line that threw. Every line of the method gets a catch-all handler (after the method's own
     * handlers, so they keep precedence) that inserts the frame, with that line, into the exception
     * leaving the method and rethrows it.
     */
    private static final class FrameRestorer implements CodeTransform {
        private record Region(Label start, Label end, int line) {}

        private final String className;
        private final String methodName;
        private final String sourceFile;
        private final List<Region> regions = new ArrayList<>();
        private Label start;
        private int line = -1;
        private boolean code;

        FrameRestorer(String host, String methodName, String sourceFile) {
            this.className = host.replace('/', '.');
            this.methodName = methodName;
            this.sourceFile = sourceFile;
        }

        @Override
        public void atStart(CodeBuilder cb) {
            start = cb.newBoundLabel();
        }

        @Override
        public void accept(CodeBuilder cb, CodeElement e) {
            if (e instanceof LineNumber ln) {
                close(cb);
                start = cb.newBoundLabel();
                line = ln.line();
            } else if (e instanceof Instruction) {
                code = true;
            }
            cb.with(e);
        }

        private void close(CodeBuilder cb) {
            if (code) {
                regions.add(new Region(start, cb.newBoundLabel(), line));
                code = false;
            }
        }

        @Override
        public void atEnd(CodeBuilder cb) {
            close(cb);
            for (Region r : regions) {
                Label handler = cb.newBoundLabel();
                cb.ldc(className);
                cb.ldc(methodName);
                if (sourceFile == null) {
                    cb.aconst_null();
                } else {
                    cb.ldc(sourceFile);
                }
                cb.loadConstant(r.line());
                cb.invokestatic(LINKER, "restoreFrame", RESTORE_FRAME);
                cb.athrow();
                cb.exceptionCatchAll(r.start(), r.end(), handler);
            }
        }
    }

    /**
     * Rewrites a class loaded after methods were moved, if it calls one of them (for example an inner
     * class first used after the swap that added its outer class's helper). Returns null if the class
     * doesn't refer to moved methods.
     */
    static byte[] rewriteReferences(byte[] bytes, MovedIndex index, ClassFile cf) {
        ClassModel model = cf.parse(bytes);
        Rewriter r = new Rewriter(model.thisClass().asInternalName(), Map.of(), index, Set.of(), null);
        boolean any = false;
        for (MethodModel m : model.methods()) {
            any |= m.code().isPresent() && r.touches(m.code().get());
        }
        if (!any) {
            return null;
        }
        return cf.transformClass(
                model,
                ClassTransform.transformingMethodBodies(
                        m -> m.code().isPresent() && r.touches(m.code().get()), r));
    }

    /**
     * Rewrites references in code: renamed lambda methods get their JVM names, calls to moved methods
     * and lambdas implemented by them go through {@link HotSwapLinker}. With an access checker, also
     * adapts code moving into a companion: private calls on the host become {@code invokevirtual}
     * (as {@code invokespecial} only works inside the class), super calls are refused, and so is
     * anything the companion couldn't access.
     */
    private static final class Rewriter implements CodeTransform {
        private final String self;
        private final Map<String, String> renames;
        private final MovedIndex index;
        private final Set<String> droppedFields;
        private final CompanionAccess companion;

        Rewriter(
                String self,
                Map<String, String> renames,
                MovedIndex index,
                Set<String> droppedFields,
                CompanionAccess companion) {
            this.self = self;
            this.renames = renames;
            this.index = index;
            this.droppedFields = droppedFields;
            this.companion = companion;
        }

        private String rename(String owner, String name) {
            return owner.equals(self) ? renames.getOrDefault(name, name) : name;
        }

        private MovedMethod moved(String owner, String name, String desc) {
            return index.find(owner, rename(owner, name), desc);
        }

        private boolean mapsHandle(DirectMethodHandleDesc h) {
            String owner = internalName(h.owner());
            return !rename(owner, h.methodName()).equals(h.methodName())
                    || moved(owner, h.methodName(), h.lookupDescriptor()) != null
                    || (companion != null && h.kind() == DirectMethodHandleDesc.Kind.SPECIAL && owner.equals(self));
        }

        /** Whether {@link #accept} would change anything in the code. */
        boolean touches(CodeModel code) {
            for (CodeElement e : code) {
                switch (e) {
                    case InvokeInstruction i -> {
                        String owner = i.owner().asInternalName();
                        if (!rename(owner, i.name().stringValue())
                                        .equals(i.name().stringValue())
                                || moved(owner, i.name().stringValue(), i.type().stringValue()) != null) {
                            return true;
                        }
                    }
                    case InvokeDynamicInstruction d -> {
                        for (ConstantDesc arg : d.bootstrapArgs()) {
                            if (arg instanceof DirectMethodHandleDesc h && mapsHandle(h)) {
                                return true;
                            }
                        }
                    }
                    case ConstantInstruction c
                    when c.constantValue() instanceof DirectMethodHandleDesc h -> {
                        if (mapsHandle(h)) {
                            return true;
                        }
                    }
                    case FieldInstruction f -> {
                        if (f.owner().asInternalName().equals(self)
                                && droppedFields.contains(f.name().stringValue())) {
                            throw new Refusal(
                                    "code uses dropped constant " + f.name().stringValue());
                        }
                    }
                    default -> {}
                }
            }
            return false;
        }

        @Override
        public void accept(CodeBuilder cb, CodeElement e) {
            switch (e) {
                case InvokeInstruction i -> invoke(cb, i);
                case InvokeDynamicInstruction d -> invokeDynamic(cb, d);
                case ConstantInstruction c
                when c.constantValue() instanceof DirectMethodHandleDesc h -> {
                    if (moved(internalName(h.owner()), h.methodName(), h.lookupDescriptor()) != null) {
                        throw new Refusal("method handle constant for moved method " + h.methodName());
                    }
                    cb.ldc(handle(h));
                }
                case FieldInstruction f -> {
                    String owner = f.owner().asInternalName();
                    if (owner.equals(self) && droppedFields.contains(f.name().stringValue())) {
                        throw new Refusal(
                                "code uses dropped constant " + f.name().stringValue());
                    }
                    if (companion != null) {
                        boolean write = f.opcode() == Opcode.PUTFIELD || f.opcode() == Opcode.PUTSTATIC;
                        check(
                                owner,
                                f.name().stringValue(),
                                f.type().stringValue(),
                                write ? CompanionAccess.Use.WRITE : CompanionAccess.Use.READ);
                    }
                    cb.with(e);
                }
                default -> cb.with(e);
            }
        }

        private void invoke(CodeBuilder cb, InvokeInstruction i) {
            String owner = i.owner().asInternalName();
            String name = i.name().stringValue();
            String desc = i.type().stringValue();
            MovedMethod m = moved(owner, name, desc);
            if (m != null) {
                if (m.isStatic() != (i.opcode() == Opcode.INVOKESTATIC)) {
                    throw new Refusal("call to " + name + " doesn't match its kind");
                }
                cb.invokedynamic(m.callSite());
                return;
            }
            String finalName = rename(owner, name);
            Opcode op = i.opcode();
            if (companion != null) {
                if (op == Opcode.INVOKESPECIAL && !name.equals(ConstantDescs.INIT_NAME)) {
                    if (!owner.equals(self)) {
                        throw new Refusal("moved method calls super." + name);
                    }
                    op = Opcode.INVOKEVIRTUAL;
                }
                check(owner, finalName, desc, CompanionAccess.Use.INVOKE);
            }
            if (op == i.opcode() && finalName.equals(name)) {
                cb.with(i);
            } else {
                cb.invoke(op, i.owner().asSymbol(), finalName, i.typeSymbol(), i.isInterface());
            }
        }

        private void invokeDynamic(CodeBuilder cb, InvokeDynamicInstruction d) {
            DirectMethodHandleDesc bsm = d.bootstrapMethod();
            List<ConstantDesc> args = d.bootstrapArgs();
            boolean lmf = internalName(bsm.owner()).equals(LMF);
            if (lmf
                    && bsm.methodName().equals("metafactory")
                    && args.size() == 3
                    && args.get(1) instanceof DirectMethodHandleDesc impl) {
                MovedMethod m = moved(internalName(impl.owner()), impl.methodName(), impl.lookupDescriptor());
                if (m != null) {
                    cb.invokedynamic(DynamicCallSiteDesc.of(
                            LINK_LAMBDA,
                            d.name().stringValue(),
                            d.typeSymbol(),
                            args.get(0),
                            ClassDesc.ofInternalName(m.host()),
                            m.key(),
                            args.get(2)));
                    return;
                }
            }
            boolean changed = false;
            ConstantDesc[] newArgs = args.toArray(ConstantDesc[]::new);
            for (int k = 0; k < newArgs.length; k++) {
                if (newArgs[k] instanceof DirectMethodHandleDesc h) {
                    if (moved(internalName(h.owner()), h.methodName(), h.lookupDescriptor()) != null) {
                        throw new Refusal("bootstrap argument refers to moved method " + h.methodName());
                    }
                    DirectMethodHandleDesc mapped = handle(h);
                    changed |= mapped != h;
                    newArgs[k] = mapped;
                }
            }
            if (!changed) {
                cb.with(d);
                return;
            }
            cb.invokedynamic(DynamicCallSiteDesc.of(bsm, d.name().stringValue(), d.typeSymbol(), newArgs));
        }

        /** A method handle constant with renames and companion adaptation applied. */
        private DirectMethodHandleDesc handle(DirectMethodHandleDesc h) {
            String owner = internalName(h.owner());
            String name = h.methodName();
            DirectMethodHandleDesc.Kind kind = h.kind();
            switch (kind) {
                case GETTER, SETTER, STATIC_GETTER, STATIC_SETTER -> {
                    if (companion != null) {
                        boolean write = kind == DirectMethodHandleDesc.Kind.SETTER
                                || kind == DirectMethodHandleDesc.Kind.STATIC_SETTER;
                        check(
                                owner,
                                name,
                                h.lookupDescriptor(),
                                write ? CompanionAccess.Use.WRITE : CompanionAccess.Use.READ);
                    }
                    return h;
                }
                default -> {}
            }
            String finalName = rename(owner, name);
            if (companion != null) {
                if (kind == DirectMethodHandleDesc.Kind.SPECIAL
                        || kind == DirectMethodHandleDesc.Kind.INTERFACE_SPECIAL) {
                    if (!owner.equals(self)) {
                        throw new Refusal("moved method refers to super." + name);
                    }
                    kind = DirectMethodHandleDesc.Kind.VIRTUAL;
                }
                check(owner, finalName, h.lookupDescriptor(), CompanionAccess.Use.INVOKE);
            }
            if (kind == h.kind() && finalName.equals(name)) {
                return h;
            }
            return MethodHandleDesc.ofMethod(
                    kind, h.owner(), finalName, MethodTypeDesc.ofDescriptor(h.lookupDescriptor()));
        }

        private void check(String owner, String name, String desc, CompanionAccess.Use use) {
            if (owner.equals(self) && index.find(owner, name, desc) != null) {
                return;
            }
            String problem = companion.check(owner, name, desc, use);
            if (problem != null) {
                throw new Refusal("moved method " + problem);
            }
        }
    }

    static String internalName(ClassDesc desc) {
        String d = desc.descriptorString();
        return d.startsWith("L") ? d.substring(1, d.length() - 1) : d;
    }
}

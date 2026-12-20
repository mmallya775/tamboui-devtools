package io.github.mmallya775.tamboui.devtools.agent;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

/**
 * Makes every {@code dev.tamboui.tui.TuiRunner} announce itself to {@link RunnerRegistry} at the end
 * of its constructor (which also keeps its post-render processors in a modifiable list), so the agent can repaint the UI after a hot swap and quit it before a restart.
 * Works for plain {@code TuiRunner} apps and for the Toolkit, which runs on a {@code TuiRunner}.
 * Uses the JDK's own class-file API, so the agent has no dependencies.
 */
final class TuiRunnerTransformer implements ClassFileTransformer {

    static final String TARGET = "dev/tamboui/tui/TuiRunner";

    private static final ClassDesc REGISTRY = ClassDesc.of(RunnerRegistry.class.getName());
    private static final MethodTypeDesc REGISTER = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object);
    private static final ClassDesc CD_LIST = ClassDesc.of("java.util.List");
    private static final MethodTypeDesc MODIFIABLE = MethodTypeDesc.of(CD_LIST, CD_LIST);

    /** The private final field holding the runner's post-render processors (see {@code StatusOverlay}). */
    static final String PROCESSORS_FIELD = "postRenderProcessors";

    private final AgentLogger log;

    TuiRunnerTransformer(AgentLogger log) {
        this.log = log;
    }

    @Override
    public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (!TARGET.equals(className) || classBeingRedefined != null) {
            return null;
        }
        try {
            return instrument(classfileBuffer, loader);
        } catch (Throwable t) {
            log.info("could not instrument TuiRunner (repaint after hot swap disabled): " + t);
            return null;
        }
    }

    /**
     * Calls {@link AutoRestore#runStarting} at the start of {@code run(EventHandler, Renderer)}, so the
     * app's state can be restored before the first frame, and {@link AutoRestore#runEnded} before each
     * of its returns, so a restart saves the state as the loop left it.
     */
    static final class RunEntryHook {

        static final String METHOD = "run";
        static final MethodTypeDesc RUN = MethodTypeDesc.of(
                ConstantDescs.CD_void,
                ClassDesc.of("dev.tamboui.tui.EventHandler"),
                ClassDesc.of("dev.tamboui.tui.Renderer"));
        private static final MethodTypeDesc STARTING = MethodTypeDesc.of(
                ConstantDescs.CD_void, ConstantDescs.CD_Object, ConstantDescs.CD_Object, ConstantDescs.CD_Object);
        private static final MethodTypeDesc ENDED = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object);

        static final ClassTransform TRANSFORM = ClassTransform.transformingMethodBodies(
                method -> method.methodName().equalsString(METHOD)
                        && method.methodTypeSymbol().equals(RUN),
                new CodeTransform() {
                    @Override
                    public void atStart(CodeBuilder code) {
                        code.aload(0);
                        code.aload(1);
                        code.aload(2);
                        code.invokestatic(ClassDesc.of(AutoRestore.class.getName()), "runStarting", STARTING);
                    }

                    @Override
                    public void accept(CodeBuilder code, CodeElement element) {
                        if (element instanceof ReturnInstruction) {
                            code.aload(0);
                            code.invokestatic(ClassDesc.of(AutoRestore.class.getName()), "runEnded", ENDED);
                        }
                        code.with(element);
                    }
                });

        private RunEntryHook() {}
    }

    static byte[] instrument(byte[] bytes, ClassLoader loader) {
        ClassHierarchyResolver resolver = ClassHierarchyResolver.defaultResolver()
                .orElse(ClassHierarchyResolver.ofResourceParsing(
                        loader != null ? loader : ClassLoader.getSystemClassLoader()));
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
        ClassModel model = cf.parse(bytes);
        byte[] registering = cf.transformClass(
                model,
                ClassTransform.transformingMethodBodies(
                        method -> method.methodName().equalsString(ConstantDescs.INIT_NAME), (code, element) -> {
                            if (element instanceof ReturnInstruction) {
                                code.aload(0);
                                code.invokestatic(REGISTRY, "register", REGISTER);
                            } else if (element instanceof FieldInstruction f
                                    && f.opcode() == Opcode.PUTFIELD
                                    && f.owner().asInternalName().equals(TARGET)
                                    && f.name().equalsString(PROCESSORS_FIELD)
                                    && f.typeSymbol().equals(CD_LIST)) {
                                code.invokestatic(REGISTRY, "modifiableProcessors", MODIFIABLE);
                            }
                            code.with(element);
                        }));
        return cf.transformClass(cf.parse(registering), RunEntryHook.TRANSFORM);
    }
}

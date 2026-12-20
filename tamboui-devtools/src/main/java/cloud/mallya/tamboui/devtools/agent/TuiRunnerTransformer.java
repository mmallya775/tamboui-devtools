package cloud.mallya.tamboui.devtools.agent;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

/**
 * Makes every {@code dev.tamboui.tui.TuiRunner} announce itself to {@link RunnerRegistry} at the end
 * of its constructor, so the agent can repaint the UI after a hot swap and quit it before a restart.
 * Works for plain {@code TuiRunner} apps and for the Toolkit, which runs on a {@code TuiRunner}.
 * Uses the JDK's own class-file API, so the agent has no dependencies.
 */
final class TuiRunnerTransformer implements ClassFileTransformer {

    static final String TARGET = "dev/tamboui/tui/TuiRunner";

    private static final ClassDesc REGISTRY = ClassDesc.of(RunnerRegistry.class.getName());
    private static final MethodTypeDesc REGISTER = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object);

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

    static byte[] instrument(byte[] bytes, ClassLoader loader) {
        ClassHierarchyResolver resolver = ClassHierarchyResolver.defaultResolver()
                .orElse(ClassHierarchyResolver.ofResourceParsing(
                        loader != null ? loader : ClassLoader.getSystemClassLoader()));
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
        ClassModel model = cf.parse(bytes);
        return cf.transformClass(
                model,
                ClassTransform.transformingMethodBodies(
                        method -> method.methodName().equalsString(ConstantDescs.INIT_NAME), (code, element) -> {
                            if (element instanceof ReturnInstruction) {
                                code.aload(0);
                                code.invokestatic(REGISTRY, "register", REGISTER);
                            }
                            code.with(element);
                        }));
    }
}

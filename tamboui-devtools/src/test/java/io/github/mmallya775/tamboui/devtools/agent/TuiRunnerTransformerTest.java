package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TuiRunnerTransformerTest {

    @Test
    void everyConstructorReturnRegistersTheRunner() throws Exception {
        byte[] original;
        try (InputStream in = ClassLoader.getSystemResourceAsStream(TuiRunnerTransformer.TARGET + ".class")) {
            assertNotNull(in, "TuiRunner not on the test classpath");
            original = in.readAllBytes();
        }

        byte[] transformed =
                TuiRunnerTransformer.instrument(original, getClass().getClassLoader());

        ClassModel model = ClassFile.of().parse(transformed);
        List<MethodModel> constructors = model.methods().stream()
                .filter(m -> m.methodName().equalsString("<init>"))
                .toList();
        assertFalse(constructors.isEmpty());
        for (MethodModel ctor : constructors) {
            CodeModel code = ctor.code().orElseThrow();
            List<Object> elements = new ArrayList<>();
            code.forEach(elements::add);
            int returns = 0;
            for (int i = 0; i < elements.size(); i++) {
                if (elements.get(i) instanceof ReturnInstruction) {
                    returns++;
                    InvokeInstruction call = (InvokeInstruction) elements.get(i - 1);
                    assertEquals(
                            RunnerRegistry.class.getName().replace('.', '/'),
                            call.owner().asInternalName());
                    assertEquals("register", call.name().stringValue());
                }
            }
            assertTrue(returns > 0);
        }
        // The post-render processors are stored as a modifiable list, so the badge can be added
        // without writing the final field.
        int wrapped = 0;
        for (MethodModel ctor : constructors) {
            List<Object> elements = new ArrayList<>();
            ctor.code().orElseThrow().forEach(elements::add);
            for (int i = 0; i < elements.size(); i++) {
                if (elements.get(i) instanceof FieldInstruction f
                        && f.name().equalsString(TuiRunnerTransformer.PROCESSORS_FIELD)
                        && f.opcode() == Opcode.PUTFIELD) {
                    wrapped++;
                    InvokeInstruction call = (InvokeInstruction) elements.get(i - 1);
                    assertEquals("modifiableProcessors", call.name().stringValue());
                }
            }
        }
        assertTrue(wrapped > 0);
        // The transformed class must still pass the verifier's structural checks.
        assertTrue(
                ClassFile.of().verify(transformed).isEmpty(),
                () -> ClassFile.of().verify(transformed).toString());
    }

    @Test
    void runHandsHandlerAndRendererToAutoRestoreBeforeAnythingElse() throws Exception {
        byte[] original;
        try (InputStream in = ClassLoader.getSystemResourceAsStream(TuiRunnerTransformer.TARGET + ".class")) {
            original = in.readAllBytes();
        }
        byte[] transformed =
                TuiRunnerTransformer.instrument(original, getClass().getClassLoader());

        MethodModel run = ClassFile.of().parse(transformed).methods().stream()
                .filter(m -> m.methodName().equalsString("run")
                        && m.methodTypeSymbol().equals(TuiRunnerTransformer.RunEntryHook.RUN))
                .findFirst()
                .orElseThrow();
        List<Object> instructions = new ArrayList<>();
        run.code().orElseThrow().forEach(e -> {
            if (e instanceof java.lang.classfile.Instruction) {
                instructions.add(e);
            }
        });
        InvokeInstruction call = (InvokeInstruction) instructions.get(3);
        assertEquals(AutoRestore.class.getName().replace('.', '/'), call.owner().asInternalName());
        assertEquals("runStarting", call.name().stringValue());
        int returns = 0;
        for (int i = 0; i < instructions.size(); i++) {
            if (instructions.get(i) instanceof ReturnInstruction) {
                returns++;
                InvokeInstruction ended = (InvokeInstruction) instructions.get(i - 1);
                assertEquals(
                        AutoRestore.class.getName().replace('.', '/'),
                        ended.owner().asInternalName());
                assertEquals("runEnded", ended.name().stringValue());
            }
        }
        assertTrue(returns > 0);
        assertTrue(ClassFile.of().verify(transformed).isEmpty());
    }

    @Test
    void modifiableProcessorsKeepsTheListAndAcceptsMore() {
        List<Object> copy = RunnerRegistry.modifiableProcessors(List.of("a"));
        copy.add("b");
        assertEquals(List.of("a", "b"), copy);
        assertNull(RunnerRegistry.modifiableProcessors(null));
    }

    @Test
    void otherClassesAreLeftAlone() {
        TuiRunnerTransformer transformer = new TuiRunnerTransformer(m -> {});
        assertNull(transformer.transform(null, "com/acme/App", null, null, new byte[0]));
    }
}

package io.github.mmallya775.tamboui.devtools.launcher;

import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.reflect.AccessFlag;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * What other classes can see of a compiled class, read with the JDK class-file API.
 */
final class ClassApi {

    private ClassApi() {}

    /**
     * A string that changes whenever a change to the class can affect code compiled against it:
     * supertypes, non-private members and their signatures, and compile-time constant values
     * (which javac copies into the classes that use them).
     */
    static String fingerprint(byte[] bytes) {
        ClassModel model = ClassFile.of().parse(bytes);
        Set<String> parts = new TreeSet<>();
        parts.add("flags " + model.flags().flagsMask());
        parts.add("super " + model.superclass().map(ClassEntry::asInternalName).orElse("-"));
        model.interfaces().forEach(i -> parts.add("implements " + i.asInternalName()));
        model.findAttribute(Attributes.signature()).ifPresent(s -> parts.add("signature " + s.signature()));
        model.findAttribute(Attributes.permittedSubclasses())
                .ifPresent(p -> p.permittedSubclasses().forEach(c -> parts.add("permits " + c.asInternalName())));
        model.findAttribute(Attributes.record())
                .ifPresent(r -> r.components().forEach(c -> parts.add("component " + c.name() + c.descriptor())));
        for (FieldModel f : model.fields()) {
            if (f.flags().has(AccessFlag.PRIVATE)) {
                continue;
            }
            StringBuilder s = new StringBuilder("field ")
                    .append(f.flags().flagsMask())
                    .append(' ')
                    .append(f.fieldName())
                    .append(' ')
                    .append(f.fieldType());
            f.findAttribute(Attributes.signature()).ifPresent(a -> s.append(' ').append(a.signature()));
            f.findAttribute(Attributes.constantValue())
                    .ifPresent(a -> s.append(" = ").append(a.constant().constantValue()));
            parts.add(s.toString());
        }
        for (MethodModel m : model.methods()) {
            if (m.flags().has(AccessFlag.PRIVATE)) {
                continue;
            }
            StringBuilder s = new StringBuilder("method ")
                    .append(m.flags().flagsMask())
                    .append(' ')
                    .append(m.methodName())
                    .append(m.methodType());
            m.findAttribute(Attributes.signature()).ifPresent(a -> s.append(' ').append(a.signature()));
            m.findAttribute(Attributes.exceptions())
                    .ifPresent(a ->
                            a.exceptions().forEach(e -> s.append(" throws ").append(e.asInternalName())));
            parts.add(s.toString());
        }
        return String.join("\n", parts);
    }

    /** Internal names of all classes the class refers to through its constant pool. */
    static Set<String> referencedClasses(byte[] bytes) {
        ClassModel model = ClassFile.of().parse(bytes);
        Set<String> names = new HashSet<>();
        for (PoolEntry entry : model.constantPool()) {
            if (entry instanceof ClassEntry c) {
                names.add(c.asInternalName());
            }
        }
        return names;
    }

    /** The source file name recorded by javac (e.g. "View.java"), if present. */
    static Optional<String> sourceFile(byte[] bytes) {
        return ClassFile.of()
                .parse(bytes)
                .findAttribute(Attributes.sourceFile())
                .map(a -> a.sourceFile().stringValue());
    }
}

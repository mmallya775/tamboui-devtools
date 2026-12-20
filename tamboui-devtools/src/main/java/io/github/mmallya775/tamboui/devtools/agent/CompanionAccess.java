package io.github.mmallya775.tamboui.devtools.agent;

import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Decides whether code moved out of a host class into its companion can still reach a member. The
 * companion is a hidden nestmate of the host in the same package and class loader, so it can use
 * everything the host can, except protected members inherited from a class in another package (it
 * isn't a subclass) and final fields (only the declaring class may write them).
 */
interface CompanionAccess {

    /** What an instruction does with a member. */
    enum Use {
        READ,
        WRITE,
        INVOKE
    }

    /**
     * @param owner internal name of the referenced class
     * @param name  member name ({@code <init>} for constructors)
     * @param desc  field or method descriptor
     * @return null if the companion may use the member, else why not
     */
    String check(String owner, String name, String desc, Use use);

    /** Allows everything; for tests that only look at the class-file shape. */
    CompanionAccess ANY = (owner, name, desc, use) -> null;

    /** Checks against the classes loaded in the JVM, through reflection on the host's class loader. */
    static CompanionAccess reflective(Class<?> host) {
        return new Reflective(host);
    }

    final class Reflective implements CompanionAccess {
        private static final Set<String> SIGNATURE_POLYMORPHIC =
                Set.of("java/lang/invoke/MethodHandle", "java/lang/invoke/VarHandle");

        private final Class<?> host;
        private final Map<String, String> cache = new HashMap<>();

        Reflective(Class<?> host) {
            this.host = host;
        }

        @Override
        public String check(String owner, String name, String desc, Use use) {
            return cache.computeIfAbsent(owner + "." + name + desc + use, k -> compute(owner, name, desc, use));
        }

        private String compute(String owner, String name, String desc, Use use) {
            if (owner.startsWith("[")) {
                return null; // clone() and length on arrays
            }
            if (use == Use.INVOKE && SIGNATURE_POLYMORPHIC.contains(owner)) {
                return null;
            }
            Class<?> ref;
            try {
                ref = Class.forName(owner.replace('/', '.'), false, host.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                return "cannot load " + owner;
            }
            Member member = use == Use.INVOKE ? findMethod(ref, name, desc) : findField(ref, name, desc);
            if (member == null) {
                return "cannot find " + owner + "." + name + desc;
            }
            if (use == Use.WRITE && Modifier.isFinal(member.getModifiers())) {
                return "writes final field " + owner + "." + name;
            }
            if (!Modifier.isPublic(ref.getModifiers()) && !samePackage(ref)) {
                return owner + " is not accessible";
            }
            int mods = member.getModifiers();
            Class<?> declaring = member.getDeclaringClass();
            boolean ok;
            if (Modifier.isPublic(mods)) {
                ok = true;
            } else if (Modifier.isPrivate(mods)) {
                ok = declaring.getNestHost() == host.getNestHost();
            } else {
                // Package access and protected: the companion is in the host's package, but it is not a
                // subclass, so protected members only work when declared in that package.
                ok = samePackage(declaring);
            }
            return ok ? null : "uses " + describe(mods) + " member " + declaring.getName() + "." + name;
        }

        private boolean samePackage(Class<?> c) {
            return c.getClassLoader() == host.getClassLoader()
                    && c.getPackageName().equals(host.getPackageName());
        }

        private static String describe(int mods) {
            return Modifier.isProtected(mods) ? "protected" : Modifier.isPrivate(mods) ? "private" : "package-private";
        }

        private static Field findField(Class<?> start, String name, String desc) {
            Deque<Class<?>> todo = new ArrayDeque<>();
            Set<Class<?>> seen = new HashSet<>();
            todo.add(start);
            while (!todo.isEmpty()) {
                Class<?> c = todo.poll();
                if (!seen.add(c)) {
                    continue;
                }
                for (Field f : c.getDeclaredFields()) {
                    if (f.getName().equals(name)
                            && f.getType().descriptorString().equals(desc)) {
                        return f;
                    }
                }
                todo.addAll(java.util.List.of(c.getInterfaces()));
                if (c.getSuperclass() != null) {
                    todo.add(c.getSuperclass());
                }
            }
            return null;
        }

        private static Member findMethod(Class<?> start, String name, String desc) {
            if (name.equals("<init>")) {
                for (Constructor<?> k : start.getDeclaredConstructors()) {
                    if (MethodType.methodType(void.class, k.getParameterTypes())
                            .descriptorString()
                            .equals(desc)) {
                        return k;
                    }
                }
                return null;
            }
            Deque<Class<?>> todo = new ArrayDeque<>();
            Set<Class<?>> seen = new HashSet<>();
            todo.add(start);
            while (!todo.isEmpty()) {
                Class<?> c = todo.poll();
                if (!seen.add(c)) {
                    continue;
                }
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name)
                            && MethodType.methodType(m.getReturnType(), m.getParameterTypes())
                                    .descriptorString()
                                    .equals(desc)) {
                        return m;
                    }
                }
                if (c.getSuperclass() != null) {
                    todo.add(c.getSuperclass());
                }
                todo.addAll(java.util.List.of(c.getInterfaces()));
            }
            if (start.isInterface()) {
                return findMethod(Object.class, name, desc);
            }
            return null;
        }
    }
}

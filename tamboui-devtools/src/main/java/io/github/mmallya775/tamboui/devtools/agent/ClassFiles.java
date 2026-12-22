package io.github.mmallya775.tamboui.devtools.agent;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * Tells whether a class file is only partly there. Compilers write class files in place, so one can be
 * seen while it is being written.
 */
final class ClassFiles {

    private static final int MAGIC = 0xCAFEBABE;

    private ClassFiles() {}

    /**
     * Follows the lengths in the file, without judging its content.
     *
     * @return whether the file ends too early; false if it isn't a class file or has a constant pool
     *     entry of an unknown kind
     */
    static boolean isTruncated(byte[] bytes) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != MAGIC) {
                return false;
            }
            in.skipNBytes(4); // version
            int constants = in.readUnsignedShort();
            for (int i = 1; i < constants; i++) {
                switch (in.readUnsignedByte()) {
                    case 1 -> in.skipNBytes(in.readUnsignedShort()); // text
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                    case 5, 6 -> { // long and double count twice
                        in.skipNBytes(8);
                        i++;
                    }
                    case 7, 8, 16, 19, 20 -> in.skipNBytes(2);
                    case 15 -> in.skipNBytes(3);
                    default -> {
                        return false;
                    }
                }
            }
            in.skipNBytes(6); // flags, this class, superclass
            in.skipNBytes(2L * in.readUnsignedShort()); // interfaces
            for (int fieldsThenMethods = 0; fieldsThenMethods < 2; fieldsThenMethods++) {
                int members = in.readUnsignedShort();
                for (int i = 0; i < members; i++) {
                    in.skipNBytes(6);
                    skipAttributes(in);
                }
            }
            skipAttributes(in);
            return false;
        } catch (EOFException e) {
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException(e); // not from an array
        }
    }

    private static void skipAttributes(DataInputStream in) throws IOException {
        int attributes = in.readUnsignedShort();
        for (int i = 0; i < attributes; i++) {
            in.skipNBytes(2);
            in.skipNBytes(Integer.toUnsignedLong(in.readInt()));
        }
    }
}

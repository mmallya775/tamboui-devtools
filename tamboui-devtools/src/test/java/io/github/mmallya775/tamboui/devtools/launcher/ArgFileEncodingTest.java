package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The JVM argument file is read in the platform's command-line encoding, not in UTF-8. */
class ArgFileEncodingTest {

    private static final String PATH = "\"-classpath\"\n\"C:\\\\Users\\\\José\\\\app\\\\classes\"\n";

    @Test
    void windowsCodePageWhereItCanHoldTheArguments() {
        assertEquals(Charset.forName("windows-1252"), DevSession.argFileCharset(PATH, "Cp1252"));
        // é is the single byte 0xE9 there, as the launcher on such a system expects.
        assertEquals(1, "é".getBytes(DevSession.argFileCharset(PATH, "Cp1252")).length);
    }

    @Test
    void utf8WhereThePlatformEncodingCantHoldThemOrIsUnknown() {
        String chinese = "\"-Dname=名前\"\n";
        assertEquals(StandardCharsets.UTF_8, DevSession.argFileCharset(chinese, "Cp1252"));
        assertEquals(StandardCharsets.UTF_8, DevSession.argFileCharset(PATH, null));
        assertEquals(StandardCharsets.UTF_8, DevSession.argFileCharset(PATH, "no-such-charset"));
        assertEquals(StandardCharsets.UTF_8, DevSession.argFileCharset(PATH, "UTF-8"));
    }
}

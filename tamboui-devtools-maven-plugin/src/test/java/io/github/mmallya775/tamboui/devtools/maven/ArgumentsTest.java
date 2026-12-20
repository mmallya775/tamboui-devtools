package io.github.mmallya775.tamboui.devtools.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class ArgumentsTest {

    @Test
    void splitsOnWhitespace() {
        assertEquals(List.of("--demo", "x", "-v"), Arguments.split("  --demo   x\t-v "));
    }

    @Test
    void emptyOrNullGivesNoArguments() {
        assertEquals(List.of(), Arguments.split(null));
        assertEquals(List.of(), Arguments.split("   "));
    }

    @Test
    void quotesKeepSpaces() {
        assertEquals(
                List.of("--name", "hello world", "it's", "-Dk=a b"),
                Arguments.split("--name \"hello world\" \"it's\" '-Dk=a b'"));
    }

    @Test
    void emptyQuotedArgumentIsKept() {
        assertEquals(List.of("--title", ""), Arguments.split("--title \"\""));
    }

    @Test
    void escapedQuoteInsideDoubleQuotes() {
        assertEquals(List.of("say \"hi\""), Arguments.split("\"say \\\"hi\\\"\""));
    }

    @Test
    void backslashesOutsideQuotesStayLiteral() {
        // Windows paths must survive unchanged
        assertEquals(List.of("C:\\work\\app", "--x"), Arguments.split("C:\\work\\app --x"));
    }

    @Test
    void unbalancedQuoteIsAnError() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> Arguments.split("--name \"hello"));
        assertEquals("Unbalanced \" in: --name \"hello", e.getMessage());
    }
}

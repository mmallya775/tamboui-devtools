package io.github.mmallya775.tamboui.devtools.maven;

import java.util.ArrayList;
import java.util.List;

/** Splits a command line given as one property value, such as {@code -Dtamboui.args="..."}. */
final class Arguments {

    private Arguments() {}

    /**
     * Splits at whitespace. Single or double quotes keep spaces inside one argument; inside double
     * quotes, {@code \"} is a literal quote. Other backslashes are kept as they are, so Windows paths
     * work unquoted.
     *
     * @param line the command line, or null
     * @return the arguments
     * @throws IllegalArgumentException if a quote is not closed
     */
    static List<String> split(String line) {
        List<String> result = new ArrayList<>();
        if (line == null) {
            return result;
        }
        StringBuilder current = new StringBuilder();
        boolean inArgument = false;
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else if (quote == '"' && c == '\\' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    current.append('"');
                    i++;
                } else {
                    current.append(c);
                }
            } else if (Character.isWhitespace(c)) {
                if (inArgument) {
                    result.add(current.toString());
                    current.setLength(0);
                    inArgument = false;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
                inArgument = true;
            } else {
                current.append(c);
                inArgument = true;
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("Unbalanced " + quote + " in: " + line);
        }
        if (inArgument) {
            result.add(current.toString());
        }
        return result;
    }
}

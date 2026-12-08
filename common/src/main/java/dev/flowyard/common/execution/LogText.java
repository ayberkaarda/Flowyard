package dev.flowyard.common.execution;

/**
 * Makes untrusted text safe to put on a single log line or into a text column. Handler errors, HTTP responses
 * and task log messages come from task authors and remote servers; written as they are, a CR or LF would let them
 * forge extra lines in the worker log or the task log, and a NUL cannot be stored by PostgreSQL at all.
 *
 * <p>Every control character is replaced by a visible escape: CR, LF and tab as {@code \r}, {@code \n} and
 * {@code \t}, everything else in C0 and C1, DEL and the Unicode line and paragraph separators as {@code \}{@code
 * uXXXX}. Lone surrogates (not encodable as UTF-8) become {@code \}{@code uXXXX} as well. Other text is unchanged.
 */
public final class LogText {

    private LogText() {
    }

    /** The text with every control character escaped; {@code null} stays {@code null}. */
    public static String clean(String text) {
        if (text == null) {
            return null;
        }
        int first = firstUnsafe(text);
        if (first < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length() + 16).append(text, 0, first);
        for (int i = first; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                out.append(c).append(text.charAt(++i));
            } else if (c == '\r') {
                out.append("\\r");
            } else if (c == '\n') {
                out.append("\\n");
            } else if (c == '\t') {
                out.append("\\t");
            } else if (unsafe(c)) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static int firstUnsafe(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
            } else if (unsafe(c) || c == '\r' || c == '\n' || c == '\t') {
                return i;
            }
        }
        return -1;
    }

    private static boolean unsafe(char c) {
        return c < 0x20 || (c >= 0x7f && c <= 0x9f) || c == ' ' || c == ' ' || Character.isSurrogate(c);
    }
}

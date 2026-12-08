package dev.flowyard.common.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

class LogTextTest {

    @Test
    void escapesLineBreaksAndControlCharacters() {
        assertEquals("a\\r\\nINFO forged", LogText.clean("a\r\nINFO forged"));
        assertEquals("nul\\u0000bell\\u0007del\\u007fc1\\u0085tab\\t",
                LogText.clean("nul\u0000bell\u0007del\u007fc1\u0085tab\t"));
        assertEquals("ls\\u2028ps\\u2029", LogText.clean("ls ps "));
        assertEquals("lone\\ud800", LogText.clean("lone\ud800"));
    }

    @Test
    void leavesOrdinaryTextAlone() {
        String text = "GET https://example.org/path?q=1 çğü 🚀";
        assertSame(text, LogText.clean(text));
        assertNull(LogText.clean(null));
    }

    @Test
    void storableTextIsCleanedAndTruncated() {
        String stored = AttemptFailures.storable("x\n".repeat(5000));
        assertEquals(AttemptFailures.MAX_ERROR_CHARS, stored.length());
        assertFalse(stored.contains("\n"));
    }
}

package dev.flowyard.api.schema;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.common.workflow.FanOutTemplate;
import dev.flowyard.common.workflow.IdempotencyKeys;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The schema's patterns against the Java rules they stand for (ADR 0011, test 5), with JSON Schema's search semantics
 * ({@code find}). Exhaustive over short token sequences, then a fixed-seed random sample of longer ones.
 */
class SchemaPatternsTest {

    private static final String[] TOKENS = {"$", "$$", "${", "{", "}", "item", ".a", "index", "runId", "taskKey", "x",
            "\n"};

    /** Exhaustive length; 7 tokens took longer than the test budget, see the ADR's deviations. */
    private static final int EXHAUSTIVE = 6;
    private static final int RANDOM = 200_000;
    private static final int RANDOM_MAX = 12;

    private static final Pattern NON_BLANK = Pattern.compile(DefinitionSchemaGenerator.nonBlank());
    private static final Pattern TEMPLATE = Pattern.compile(DefinitionSchemaGenerator.template());
    private static final Pattern KEY = Pattern.compile(DefinitionSchemaGenerator.placeholders(
            IdempotencyKeys.PLACEHOLDERS));
    private static final Pattern FAN_OUT_KEY = Pattern.compile(DefinitionSchemaGenerator.fanOutKey());

    private static boolean templateAccepts(String s) {
        try {
            FanOutTemplate.parse(s);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static List<String> check(String s) {
        List<String> failures = new ArrayList<>();
        if (TEMPLATE.matcher(s).find() != templateAccepts(s)) {
            failures.add("template " + s.replace("\n", "\\n"));
        }
        boolean key = IdempotencyKeys.unknownPlaceholders(s, IdempotencyKeys.PLACEHOLDERS).isEmpty();
        if (KEY.matcher(s).find() != key) {
            failures.add("key " + s.replace("\n", "\\n"));
        }
        boolean fanOutKey = IdempotencyKeys.unknownPlaceholders(s, IdempotencyKeys.FAN_OUT_PLACEHOLDERS).isEmpty()
                && (s.contains("{taskKey}") || s.contains("{index}"));
        if (FAN_OUT_KEY.matcher(s).find() != fanOutKey) {
            failures.add("fan-out key " + s.replace("\n", "\\n"));
        }
        return failures;
    }

    @Test
    void thePatternsAgreeWithTheJavaParsers() {
        long started = System.nanoTime();
        List<String> failures = new ArrayList<>();
        long count = 0;
        int[] digits = new int[EXHAUSTIVE];
        StringBuilder s = new StringBuilder();
        for (int length = 0; length <= EXHAUSTIVE; length++) {
            java.util.Arrays.fill(digits, 0);
            while (true) {
                s.setLength(0);
                for (int i = 0; i < length; i++) {
                    s.append(TOKENS[digits[i]]);
                }
                failures.addAll(check(s.toString()));
                count++;
                int i = length - 1;
                while (i >= 0 && ++digits[i] == TOKENS.length) {
                    digits[i--] = 0;
                }
                if (i < 0) {
                    break;
                }
            }
        }
        Random random = new Random(11);
        for (int n = 0; n < RANDOM; n++) {
            s.setLength(0);
            int length = 1 + random.nextInt(RANDOM_MAX);
            for (int i = 0; i < length; i++) {
                s.append(TOKENS[random.nextInt(TOKENS.length)]);
            }
            failures.addAll(check(s.toString()));
            count++;
        }
        long millis = (System.nanoTime() - started) / 1_000_000;
        System.out.println("schema patterns: " + count + " strings in " + millis + " ms");
        assertThat(failures).as(count + " strings").isEmpty();
        assertThat(millis).as("runtime budget").isLessThan(60_000);
    }

    @Test
    void nonBlankIsStringIsBlankForEveryBmpCodePoint() {
        for (int c = 0; c < 0x10000; c++) {
            String s = String.valueOf((char) c);
            assertThat(NON_BLANK.matcher(s).find()).as("U+%04X", c).isEqualTo(!s.isBlank());
        }
        assertThat(NON_BLANK.matcher(" \t\u2003").find()).isFalse();
        assertThat(NON_BLANK.matcher(" a ").find()).isTrue();
    }
}

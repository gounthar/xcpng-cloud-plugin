package io.jenkins.plugins.xcpng;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

/** The reaper command as banners and log lines print it (#394). */
class ReaperCommandTest {

    @Test
    void theCommandRunsThroughPython3WithTheCloudQuoted() {
        assertEquals("python3 tools/reaper.py --cloud='xcpng'", ReaperCommand.forCloud("xcpng"));
        assertEquals(
                "python3 tools/reaper.py --cloud='xcpng lab' --dom0-check",
                ReaperCommand.forCloud("xcpng lab", "--dom0-check"));
    }

    /**
     * What a shell makes of the quoted word is the claim, so a shell checks it: each name must come back as exactly
     * one argument, unchanged. Covers a space, a quote, a leading dash, option-looking text and metacharacters.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aShellReadsEachQuotedNameBackUnchanged() throws Exception {
        for (String name : new String[] {
            "xcpng",
            "xcpng lab",
            "it's",
            "--apply",
            "lab --apply --include-live",
            "x; touch /tmp/p",
            "$(id)`id`",
            "a'b\"c\\d",
            ""
        }) {
            assertEquals("[" + name + "]", shellEcho(ReaperCommand.quote(name)), name);
        }
    }

    /** Run {@code printf '[%s]' WORD} with WORD as written, and return what it printed. */
    private static String shellEcho(String word) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("sh", "-c", "printf '[%s]' " + word + " 'extra-arg-guard'")
                .redirectErrorStream(true)
                .start();
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("sh did not return for " + word);
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        // printf repeats its format for every extra argument, so the guard word shows up second if, and only if, the
        // quoted word stayed one argument. Strip it to compare the first.
        String guard = "[extra-arg-guard]";
        if (!out.endsWith(guard)) {
            throw new AssertionError("the guard word did not come last, so the name split: " + out);
        }
        return out.substring(0, out.length() - guard.length());
    }
}

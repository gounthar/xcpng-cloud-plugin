package io.jenkins.plugins.xcpng;

import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;

/** Temporary: fails on purpose so the upload step in ci.yml runs once. Removed in the next commit. */
class DeliberateFailureTest {

    @Test
    void failsSoTheReportsAreUploaded() {
        System.out.println("a line only the redirected test output holds");
        fail("deliberate, to exercise the artifact upload");
    }
}

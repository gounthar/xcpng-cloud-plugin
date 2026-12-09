package io.jenkins.plugins.xcpng;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/**
 * The startup warning about a cloud still configured for the removed XAPI backend (#392).
 *
 * <p>Each test restarts a controller whose {@code config.xml} holds an XAPI-era cloud, which is what an upgrade from
 * a release that spoke XAPI loads. The log is captured across the whole second start, so a warning written while that
 * file is being read is caught too, not only one written after the test body begins.
 */
class XcpngRemovedBackendWarningTest {

    private static final String CLOUD = "old-pool";
    private static final String WARNING = "is still configured for it";

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @TempDir
    private File tmp;

    /** Without configuration as code the cloud stays on XAPI after the restart, so the warning names it once. */
    @Test
    void aCloudStillOnXapiAfterStartupIsWarnedAboutOnce() throws Throwable {
        sessions.then(r -> {
            XcpngCloud old = new XcpngCloud(CLOUD, "https://pool.example.test", "cred", null, 2, List.of());
            old.setBackend(XcpngBackend.XAPI);
            r.jenkins.clouds.add(old);
            r.jenkins.save();
        });
        List<String> warnings = warningsDuring(() -> sessions.then(r -> {}));
        assertEquals(1, warnings.size(), "one warning, naming the cloud: " + warnings);
        assertEquals(true, warnings.get(0).contains("cloud '" + CLOUD + "'"), warnings.get(0));
    }

    /**
     * Configuration as code replaces the XAPI-era cloud with a Xen Orchestra one during startup, the casc-managed
     * upgrade. Nothing is wrong once startup is over, so nothing may be logged. The test above is the control.
     */
    @Test
    void aCloudThatConfigurationAsCodeMovesToXoIsNotWarnedAbout() throws Throwable {
        sessions.then(r -> {
            XcpngCloud old = new XcpngCloud(CLOUD, "https://pool.example.test", "cred", null, 2, List.of());
            old.setBackend(XcpngBackend.XAPI);
            r.jenkins.clouds.add(old);
            r.jenkins.save();
        });
        File casc = new File(tmp, "jenkins.yaml");
        Files.writeString(casc.toPath(), """
                jenkins:
                  clouds:
                    - xcpng:
                        name: "old-pool"
                        poolUrl: "https://xo.example.test"
                        credentialsId: "xo-token"
                        maxInstances: 2
                """, StandardCharsets.UTF_8);
        System.setProperty("casc.jenkins.config", casc.getAbsolutePath());
        List<String> warnings;
        try {
            warnings = warningsDuring(() -> sessions.then(r -> assertEquals(
                    XcpngBackend.XO,
                    ((XcpngCloud) r.jenkins.clouds.getByName(CLOUD)).getBackend(),
                    "the fixture must end on XO, or this test proves nothing")));
        } finally {
            System.clearProperty("casc.jenkins.config");
        }
        assertEquals(List.of(), warnings);
    }

    private interface Session {
        void run() throws Throwable;
    }

    /** The removed-backend warnings the cloud's logger wrote while {@code session} ran, startup included. */
    private static List<String> warningsDuring(Session session) throws Throwable {
        List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel() == Level.WARNING
                        && record.getMessage() != null
                        && record.getMessage().contains(WARNING)) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        Logger logger = Logger.getLogger(XcpngCloud.class.getName());
        logger.addHandler(handler);
        try {
            session.run();
        } finally {
            logger.removeHandler(handler);
        }
        return List.copyOf(warnings);
    }
}

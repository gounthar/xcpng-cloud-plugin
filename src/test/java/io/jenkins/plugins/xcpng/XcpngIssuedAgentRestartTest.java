package io.jenkins.plugins.xcpng;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.slaves.SlaveComputer;
import io.jenkins.plugins.xcpng.client.FakeHypervisorClient;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/**
 * The issued-agent record across a controller restart.
 *
 * <p>A reloaded agent is reclaimed within a moment of startup, so these tests read what its teardown leaves
 * behind rather than asking the agent afterwards. In the second session the cloud has no fake behind it and
 * no credential, so a teardown the guard lets through fails its destroy and records the VM as leaked; one
 * the guard refuses records nothing. Each test carries two nodes: the agent the plugin provisioned, and a
 * second written straight into {@code nodes/} with a VM handle of its own, which the plugin never issued.
 */
class XcpngIssuedAgentRestartTest {

    private static final XcpngTemplate TEMPLATE = new XcpngTemplate("jenkins-golden-debian", "xcpng-linux", 2, 2048);
    private static final String NAME = "xcpng-agent-1";
    private static final String FOREIGN = "xcpng-foreign";
    private static final String FOREIGN_VM = "vm/foreign/1";
    private static final String EDITED_VM = "vm/edited/1";

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void anUnissuedNodeStaysRefusedAcrossARestart() throws Throwable {
        String[] vmRef = new String[1];
        sessions.then(r -> vmRef[0] = provisionAndWriteForeign(r));
        sessions.then(r -> {
            assertEquals(
                    Set.of(vmRef[0]),
                    leaksOnceReclaimed(r),
                    "only the provisioned agent's"
                            + " teardown may reach the pool; the foreign node's must be refused");
            // The refusal is listed for an administrator (#365), as the node claimed it.
            assertEquals(List.of(FOREIGN + " " + FOREIGN_VM + " false"), refusedTeardowns());
        });
    }

    @Test
    void anUpgradeTrustsWhatIsAlreadyOnDisk() throws Throwable {
        String[] vmRef = new String[1];
        sessions.then(r -> {
            vmRef[0] = provisionAndWriteForeign(r);
            // What a controller upgrading from a version without the store has: nodes, and no store file.
            File store = new File(r.jenkins.getRootDir(), XcpngIssuedAgentStore.class.getName() + ".xml");
            assertTrue(store.delete(), "the store file existed and is gone");
        });
        // The documented residual: the first start with the store cannot tell a node written before the upgrade
        // from one the plugin wrote, and trusts both, as every earlier version did.
        sessions.then(r -> assertEquals(Set.of(vmRef[0], FOREIGN_VM), leaksOnceReclaimed(r)));
    }

    @Test
    void anUnreadableStoreTrustsNothing() throws Throwable {
        sessions.then(r -> {
            provisionAndWriteForeign(r);
            File store = new File(r.jenkins.getRootDir(), XcpngIssuedAgentStore.class.getName() + ".xml");
            assertTrue(store.isFile(), "the store file exists before it is damaged");
            Files.writeString(
                    store.toPath(),
                    "<io.jenkins.plugins.xcpng.XcpngIssuedAgentStore><issuedByNode",
                    StandardCharsets.UTF_8);
        });
        // Unlike a missing store, a damaged one is not a first start: neither teardown may reach the pool.
        // anUnissuedNodeStaysRefusedAcrossARestart is the control, where the provisioned agent's does.
        sessions.then(r -> {
            assertEquals(Set.of(), leaksOnceReclaimed(r));
            // Both are listed, each saying the store could not be read: that is one cause with many rows (#365).
            assertEquals(
                    List.of(NAME + " vm/" + NAME + "/1 true", FOREIGN + " " + FOREIGN_VM + " true"),
                    refusedTeardowns().stream().sorted().toList());
        });
    }

    /** A listed row, and a Forget, both survive a restart, with every field the banner shows (#365). */
    @Test
    void refusedTeardownsAndForgetSurviveARestart() throws Throwable {
        sessions.then(r -> {
            XcpngRefusedTeardownMonitor monitor = XcpngRefusedTeardownMonitor.get();
            monitor.record("node-a", "vm-a", "xcpng", false);
            monitor.record("node-b", "vm-b", null, true);
            monitor.record("node-c", "vm-c", "other", false);
            monitor.doForget("node-c", "vm-c");
        });
        sessions.then(r -> assertEquals(
                List.of("node-a vm-a xcpng false", "node-b vm-b null true"),
                XcpngRefusedTeardownMonitor.get().getRefused().stream()
                        .map(e -> e.getNodeName() + " " + e.getVmRef() + " " + e.getCloudName() + " "
                                + e.isStoreUnreadable())
                        .toList()));
    }

    private static List<String> refusedTeardowns() {
        return XcpngRefusedTeardownMonitor.get().getRefused().stream()
                .map(e -> e.getNodeName() + " " + e.getVmRef() + " " + e.isStoreUnreadable())
                .toList();
    }

    @Test
    void aReseedRecordsANodeTheStoreNeverSaw() throws Throwable {
        String[] vmRef = new String[1];
        sessions.then(r -> vmRef[0] = provisionAndWriteForeign(r));
        // What a downgrade leaves: a node written while the store was not being kept, after it was seeded.
        // anUnissuedNodeStaysRefusedAcrossARestart is the control, without the property.
        reseeding(() -> sessions.then(r -> assertEquals(Set.of(vmRef[0], FOREIGN_VM), leaksOnceReclaimed(r))));
    }

    @Test
    void aReseedRecoversFromAnUnreadableStore() throws Throwable {
        String[] vmRef = new String[1];
        sessions.then(r -> {
            vmRef[0] = provisionAndWriteForeign(r);
            File store = new File(r.jenkins.getRootDir(), XcpngIssuedAgentStore.class.getName() + ".xml");
            Files.writeString(
                    store.toPath(),
                    "<io.jenkins.plugins.xcpng.XcpngIssuedAgentStore><issuedByNode",
                    StandardCharsets.UTF_8);
        });
        // anUnreadableStoreTrustsNothing is the control, without the property.
        reseeding(() -> sessions.then(r -> assertEquals(Set.of(vmRef[0], FOREIGN_VM), leaksOnceReclaimed(r))));
    }

    @Test
    void aReseedKeepsTheRecordOfAnEditedNode() throws Throwable {
        sessions.then(r -> {
            String vmRef = provisionAndWriteForeign(r);
            File config = new File(r.jenkins.getRootDir(), "nodes/" + NAME + "/config.xml");
            String xml = Files.readString(config.toPath(), StandardCharsets.UTF_8);
            assertTrue(xml.contains("<vmRef>" + vmRef + "</vmRef>"), "the agent's definition names its VM");
            Files.writeString(
                    config.toPath(),
                    xml.replace("<vmRef>" + vmRef + "</vmRef>", "<vmRef>" + EDITED_VM + "</vmRef>"),
                    StandardCharsets.UTF_8);
        });
        // The edited agent has a record, so the reseed leaves it alone and its teardown stays refused; only the
        // foreign node, which had none, is recorded.
        reseeding(() -> sessions.then(r -> assertEquals(Set.of(FOREIGN_VM), leaksOnceReclaimed(r))));
    }

    private interface Session {
        void run() throws Throwable;
    }

    /** Run a session with the reseed property set for its startup, and clear it afterwards. */
    private static void reseeding(Session session) throws Throwable {
        System.setProperty(XcpngIssuedAgentStore.RESEED_PROPERTY, "true");
        try {
            session.run();
        } finally {
            System.clearProperty(XcpngIssuedAgentStore.RESEED_PROPERTY);
        }
    }

    /** Provision one agent, then write a second, unissued node next to it on disk. Returns the agent's VM handle. */
    private static String provisionAndWriteForeign(JenkinsRule r) throws Exception {
        FakeHypervisorClient fake = new FakeHypervisorClient("jenkins-golden-debian");
        XcpngCloud cloud = new XcpngCloud("xcpng", "https://pool.example.test", "cred", null, 2, List.of(TEMPLATE));
        cloud.setClientFactory(c -> fake);
        cloud.setWaitForOnline(false);
        r.jenkins.clouds.add(cloud);
        r.jenkins.save();
        XcpngAgent agent = cloud.createAgent(
                TEMPLATE, NAME, new ProvisioningActivity.Id("xcpng", "jenkins-golden-debian", NAME), false);
        r.jenkins.addNode(agent);
        long deadline = System.currentTimeMillis() + 30_000;
        while (agent.getVmRef() == null || agent.toComputer() instanceof SlaveComputer c && c.isConnecting()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("the launcher never provisioned " + NAME);
            }
            Thread.sleep(50);
        }
        // The next session sees only what is on disk. addNode's own save returned before the wait above, and the
        // launcher's save is part of the launch it waited out, so both writes are over. If the file still lacks the
        // handle, addNode's write landed last with a copy taken before the clone (#385), and the agent would reload
        // as never having had a VM. Fail here, saying so, rather than as a missing leak in the next session.
        String saved = Files.readString(
                new File(r.jenkins.getRootDir(), "nodes/" + NAME + "/config.xml").toPath(), StandardCharsets.UTF_8);
        assertTrue(
                saved.contains("<vmRef>" + agent.getVmRef() + "</vmRef>"),
                "the launch is over but " + NAME + "'s config.xml does not hold its VM handle (#385): " + saved);
        String foreign = Jenkins.XSTREAM2
                .toXML(agent)
                .replace("<name>" + NAME + "</name>", "<name>" + FOREIGN + "</name>")
                .replace("<vmRef>" + agent.getVmRef() + "</vmRef>", "<vmRef>" + FOREIGN_VM + "</vmRef>");
        assertTrue(foreign.contains(FOREIGN_VM), "the foreign node names its own VM");
        File dir = new File(r.jenkins.getRootDir(), "nodes/" + FOREIGN);
        assertTrue(dir.mkdirs());
        Files.writeString(new File(dir, "config.xml").toPath(), foreign, StandardCharsets.UTF_8);
        return agent.getVmRef();
    }

    /** Wait for the restart's reclaim of both nodes, then read which of their VMs were recorded as leaked. */
    private static Set<String> leaksOnceReclaimed(JenkinsRule r) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 60_000;
        while (r.jenkins.getNode(NAME) != null || r.jenkins.getNode(FOREIGN) != null) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("the reloaded nodes were never reclaimed: " + r.jenkins.getNodes());
            }
            Thread.sleep(50);
        }
        return XcpngLeakedVmStore.get().refs("xcpng");
    }
}

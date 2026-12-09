package io.jenkins.plugins.xcpng;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.slaves.SlaveComputer;
import io.jenkins.plugins.xcpng.client.FakeHypervisorClient;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.Jenkins;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.util.NameValuePair;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.access.AccessDeniedException;

/**
 * The banner listing agents whose teardown was refused as not issued (#365). It must name what the node claimed and
 * hand none of it to anything that reaches the pool.
 */
@WithJenkins
class XcpngRefusedTeardownMonitorTest {

    private static final XcpngTemplate TEMPLATE = new XcpngTemplate("jenkins-golden-debian", "xcpng-linux", 2, 2048);

    /** Core may still be launching an agent this test added; see {@link AgentLaunches}. */
    @AfterEach
    void awaitAgentLaunches() throws InterruptedException {
        AgentLaunches.awaitAll();
    }

    private static XcpngRefusedTeardownMonitor monitor() {
        return XcpngRefusedTeardownMonitor.get();
    }

    private static XcpngCloud cloudBackedBy(FakeHypervisorClient fake) {
        XcpngCloud cloud = new XcpngCloud("xcpng", "https://pool.example.test", "cred", null, 2, List.of(TEMPLATE));
        cloud.setClientFactory(c -> fake);
        cloud.setWaitForOnline(false);
        return cloud;
    }

    private static XcpngAgent provisioned(JenkinsRule r, XcpngCloud cloud, String name) throws Exception {
        XcpngAgent agent = cloud.createAgent(
                TEMPLATE, name, new ProvisioningActivity.Id("xcpng", "jenkins-golden-debian", name), false);
        r.jenkins.addNode(agent);
        long deadline = System.currentTimeMillis() + 30_000;
        while (agent.getVmRef() == null || agent.toComputer() instanceof SlaveComputer c && c.isConnecting()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("the launcher never provisioned " + name);
            }
            Thread.sleep(50);
        }
        return agent;
    }

    private static long destroys(FakeHypervisorClient fake) {
        return fake.calls().stream()
                .filter(c -> c.startsWith("destroyWithDisks:"))
                .count();
    }

    @Test
    void aRefusedTeardownIsListedAndReachesNothing(JenkinsRule r) throws Exception {
        FakeHypervisorClient fake = new FakeHypervisorClient("jenkins-golden-debian");
        XcpngCloud cloud = cloudBackedBy(fake);
        r.jenkins.clouds.add(cloud);
        XcpngAgent original = provisioned(r, cloud, "xcpng-agent-1");
        XcpngAgent copy = (XcpngAgent) Jenkins.XSTREAM2.fromXML(Jenkins.XSTREAM2
                .toXML(original)
                .replace("<name>xcpng-agent-1</name>", "<name>xcpng-agent-copy</name>"));
        assertFalse(monitor().isActivated(), "nothing is listed before any teardown");

        copy.terminate();

        List<XcpngRefusedTeardownMonitor.Refused> listed = monitor().getRefused();
        assertEquals(1, listed.size(), "the refused teardown is listed: " + listed);
        XcpngRefusedTeardownMonitor.Refused entry = listed.get(0);
        assertEquals("xcpng-agent-copy", entry.getNodeName());
        assertEquals(original.getVmRef(), entry.getVmRef());
        assertEquals("xcpng", entry.getCloudName());
        assertFalse(entry.isStoreUnreadable());
        assertEquals(0, destroys(fake), "listing it must not reach the pool: " + fake.calls());
        assertTrue(XcpngLeakedVmStore.get().entries("xcpng").isEmpty(), "nor feed the leaked-VM sweep");

        // Control: the issued agent's teardown destroys its VM and adds no row.
        original.terminate();
        assertEquals(1, destroys(fake), "the control destroy did not run: " + fake.calls());
        assertEquals(1, monitor().getRefused().size(), "an issued teardown must not be listed");
    }

    @Test
    void aSecondTeardownOfTheSameNodeIsNotListed(JenkinsRule r) throws Exception {
        FakeHypervisorClient fake = new FakeHypervisorClient("jenkins-golden-debian");
        XcpngCloud cloud = cloudBackedBy(fake);
        r.jenkins.clouds.add(cloud);
        XcpngAgent agent = provisioned(r, cloud, "xcpng-agent-1");

        agent.terminate();
        assertEquals(1, destroys(fake), "the first teardown destroys the VM: " + fake.calls());
        assertFalse(agent.isIssued(), "the first teardown forgot the record, so the second reads as not issued");

        agent.terminate();

        assertEquals(1, destroys(fake), "the second teardown must not reach the pool: " + fake.calls());
        assertEquals(List.of(), monitor().getRefused(), "a VM already destroyed must not be listed");
    }

    @Test
    void recordingTheSameNodeAndVmTwiceKeepsOneRow(JenkinsRule r) {
        monitor().record("node-a", "vm-a", "xcpng", false);
        monitor().record("node-a", "vm-a", "xcpng", false);
        monitor().record("node-a", "vm-b", "xcpng", false);

        assertEquals(
                List.of("vm-a", "vm-b"),
                monitor().getRefused().stream()
                        .map(XcpngRefusedTeardownMonitor.Refused::getVmRef)
                        .toList());
    }

    @Test
    void theBannerNamesTheClaimAndTheDryRun(JenkinsRule r) throws Exception {
        r.jenkins.clouds.add(cloudBackedBy(new FakeHypervisorClient("jenkins-golden-debian")));
        monitor().record("node-365", "vm-365", "xcpng", false);
        monitor().record("node-nocloud", "vm-nocloud", null, false);

        String text = r.createWebClient().goTo("manage/").asNormalizedText();

        assertTrue(text.contains("Agent node-365 named VM vm-365 of cloud xcpng"), text);
        assertTrue(text.contains("python3 tools/reaper.py --cloud='xcpng'"), text);
        assertTrue(text.contains("Agent node-nocloud named VM vm-nocloud, with no cloud"), text);
        assertFalse(text.contains("could not be read when Jenkins started"), "control for the test below: " + text);
    }

    /**
     * The claimed cloud name is the node's, and the node is the untrusted part. A name that is no configured cloud is
     * shown as data and never inside the command an administrator copies into a shell.
     */
    @Test
    void anUnconfiguredCloudNameGetsNoCommand(JenkinsRule r) throws Exception {
        r.jenkins.clouds.add(cloudBackedBy(new FakeHypervisorClient("jenkins-golden-debian")));
        monitor().record("node-evil", "vm-evil", "x; touch /tmp/p", false);
        monitor().record("node-ok", "vm-ok", "xcpng", false);

        String text = r.createWebClient().goTo("manage/").asNormalizedText();

        assertTrue(text.contains("Agent node-evil named VM vm-evil of cloud x; touch /tmp/p"), text);
        assertEquals(
                null,
                monitor().getRefused().stream()
                        .filter(e -> e.getNodeName().equals("node-evil"))
                        .findFirst()
                        .orElseThrow()
                        .getReaperCommand(),
                "a claimed name must never reach the command");
        assertFalse(text.contains("--cloud='x; touch"), "nor the page: " + text);
        assertTrue(
                text.contains("python3 tools/reaper.py --cloud='xcpng'"),
                "control: a configured cloud gets one: " + text);
    }

    /**
     * A configured name is chosen by an administrator, but it still goes into a shell. Quoted and passed with
     * {@code --cloud=}, a space, a quote or a would-be option stays part of the name.
     */
    @Test
    void aConfiguredNameIsQuotedInTheCommand(JenkinsRule r) throws Exception {
        String hostile = "it's lab --apply --include-live";
        XcpngCloud cloud = new XcpngCloud(hostile, "https://pool.example.test", "cred", null, 2, List.of(TEMPLATE));
        r.jenkins.clouds.add(cloud);
        monitor().record("node-q", "vm-q", hostile, false);

        assertEquals(
                "python3 tools/reaper.py --cloud='it'\\''s lab --apply --include-live'",
                monitor().getRefused().get(0).getReaperCommand());
        String text = r.createWebClient().goTo("manage/").asNormalizedText();
        assertTrue(text.contains("python3 tools/reaper.py --cloud='it'\\''s lab --apply --include-live'"), text);
    }

    @Test
    void theBannerSaysWhenTheStoreWasUnreadable(JenkinsRule r) throws Exception {
        monitor().record("node-365", "vm-365", "xcpng-lab", true);
        monitor().record("node-other", "vm-other", "xcpng-lab", false);

        String text = r.createWebClient().goTo("manage/").asNormalizedText();

        assertTrue(text.contains("could not be read when Jenkins started"), text);
        // Marked per row, so a list mixing both causes says which is which; the second row is the control.
        assertTrue(text.contains("Agent node-365 named VM vm-365 of cloud xcpng-lab (store unreadable)"), text);
        assertFalse(text.contains("vm-other of cloud xcpng-lab (store unreadable)"), text);
    }

    @Test
    void forgetRemovesExactlyTheNamedEntry(JenkinsRule r) throws Exception {
        lockDown(r);
        monitor().record("node-a", "vm-a", "xcpng", false);
        monitor().record("node-a", "vm-b", "xcpng", false);
        monitor().record("node-b", "vm-a", "xcpng", false);
        JenkinsRule.WebClient alice = r.createWebClient().login("alice");

        forget(r, alice, "node-a", "vm-a");
        forget(r, alice, "node-unknown", "vm-b");
        assertEquals(
                200,
                post(r, alice, new NameValuePair("vmRef", "vm-b")).getStatusCode(),
                "a POST missing a field is not a server error");

        assertEquals(
                List.of("node-a vm-b", "node-b vm-a"),
                monitor().getRefused().stream()
                        .map(e -> e.getNodeName() + " " + e.getVmRef())
                        .toList());
    }

    @Test
    void forgetTakesAnAdministratorsPostOnly(JenkinsRule r) throws Exception {
        lockDown(r);
        monitor().record("node-a", "vm-a", "xcpng", false);

        r.createWebClient().login("alice").assertFails(monitor().getUrl() + "/forget?node=node-a&vmRef=vm-a", 405);
        JenkinsRule.WebClient bob = r.createWebClient().login("bob");
        bob.setThrowExceptionOnFailingStatusCode(false);
        assertEquals(403, forget(r, bob, "node-a", "vm-a").getStatusCode());
        try (ACLContext ignored = ACL.as2(User.getById("bob", true).impersonate2())) {
            assertThrows(AccessDeniedException.class, () -> monitor().doForget("node-a", "vm-a"));
        }

        assertEquals(1, monitor().getRefused().size());
    }

    @Test
    void theBannerButtonForgetsTheEntry(JenkinsRule r) throws Exception {
        lockDown(r);
        monitor().record("node-a", "vm-a", "xcpng", false);
        HtmlPage page = r.createWebClient().login("alice").goTo("manage/");
        List<HtmlForm> forms = page.getByXPath("//form[contains(@class, 'xcpng-forget')]");
        assertEquals(1, forms.size(), page.asNormalizedText());

        r.submit(forms.get(0));

        assertFalse(monitor().isActivated(), "the entry survived its own Forget button");
    }

    private static void lockDown(JenkinsRule r) {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("alice")
                .grant(Jenkins.READ)
                .everywhere()
                .to("bob"));
    }

    private static WebResponse forget(JenkinsRule r, JenkinsRule.WebClient wc, String node, String vmRef)
            throws Exception {
        return post(r, wc, new NameValuePair("node", node), new NameValuePair("vmRef", vmRef));
    }

    private static WebResponse post(JenkinsRule r, JenkinsRule.WebClient wc, NameValuePair... fields) throws Exception {
        WebRequest req =
                new WebRequest(new java.net.URI(r.getURL() + monitor().getUrl() + "/forget").toURL(), HttpMethod.POST);
        wc.addCrumb(req);
        List<NameValuePair> params = new ArrayList<>(req.getRequestParameters());
        params.addAll(List.of(fields));
        req.setRequestParameters(params);
        return wc.getPage(req).getWebResponse();
    }
}

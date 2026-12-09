package io.jenkins.plugins.xcpng;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.XmlFile;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.model.Node;
import hudson.model.Saveable;
import hudson.model.listeners.SaveableListener;
import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.util.SystemProperties;

/**
 * What this plugin itself gave each of its agents to connect with, held outside the agents.
 *
 * <p>Every session an agent opens to the pool, and every VM it destroys, is decided by fields persisted in
 * that agent's node definition. This store keeps the plugin's own copy of those fields, so that the
 * definition is never the only source of them. {@link XcpngAgent}'s constructor, which only plugin code
 * calls, issues the snapshot it took from its cloud; {@link XcpngAgent#setVmRef} adds the VM handle. Before
 * an agent opens a session it checks that its fields are still exactly what was issued under its name, and
 * an agent that does not match is given no session at all. The fields are compared rather than replaced by
 * the issued copy so that every existing reader of them stays correct without being rewritten.
 *
 * <p>A plain {@link Saveable} in its own file under {@code JENKINS_HOME}, for the reasons given on
 * {@link XcpngLeakedVmStore}: runtime state, not configuration, and kept out of configuration-as-code.
 *
 * <p>Agents that existed before this store did are seeded from their own definitions once, at the first
 * start that has the store, by {@link #seedAtStartup}. That runs before any request is served, so what is on
 * disk then is trusted exactly as it was before the upgrade. Until the seed has run, {@link #matches} answers
 * true for everything, which is the earlier behaviour and lasts only for that part of the first startup.
 *
 * <p>The seed runs once. An agent written while that had already happened but this store was not being kept, by
 * an older plugin version after a downgrade, or one left behind by a store file that could not be read, is not
 * in the record and is refused. An administrator who has reviewed the XCP-ng agent definitions on disk can set
 * {@link #RESEED_PROPERTY} for one start to record those agents too; see {@link #seedAndPrune(Iterable, boolean)}.
 */
@Extension
public class XcpngIssuedAgentStore implements Saveable {

    private static final Logger LOGGER = Logger.getLogger(XcpngIssuedAgentStore.class.getName());

    /** Guards the file write; see {@link XcpngLeakedVmStore} for why the whole write is serialized. */
    private static final Object SAVE_LOCK = new Object();

    /**
     * System property that seeds the store again at startup, read once by {@link #seedAtStartup}. It records the
     * XCP-ng agents on disk that the store does not know, and changes no record it already holds.
     */
    static final String RESEED_PROPERTY = XcpngIssuedAgentStore.class.getName() + ".reseed";

    /**
     * Node name to what was issued under it. Not final: {@link XmlFile#unmarshal} writes whatever map XStream
     * built straight into the field, and {@link #load} swaps it for a concurrent one.
     */
    private Map<String, Issued> issuedByNode = new ConcurrentHashMap<>();

    /**
     * Whether the agents on disk at the first start with this store have been seeded into it. Volatile because
     * {@link #matches} reads it from request threads without the lock the seed holds, and a stale {@code false}
     * there would answer true for every agent.
     */
    private volatile boolean seeded;

    /**
     * Whether the store file existed at startup and could not be read, in which case no existing agent is trusted.
     * Not persisted: it describes this start, and the next successful write replaces the damaged file.
     */
    private transient volatile boolean unreadable;

    public XcpngIssuedAgentStore() {
        load();
    }

    static XcpngIssuedAgentStore get() {
        return ExtensionList.lookupSingleton(XcpngIssuedAgentStore.class);
    }

    /**
     * Seed the agents already on disk, once, then drop any entry whose node is gone.
     *
     * <p>{@code JOB_LOADED} is after nodes are loaded and before the controller serves requests. The prune
     * runs on every start: an entry whose node did not survive a restart has nothing left to describe.
     */
    @Initializer(after = InitMilestone.JOB_LOADED)
    public static void seedAtStartup() {
        get().seedAndPrune(Jenkins.get().getNodes(), SystemProperties.getBoolean(RESEED_PROPERTY));
    }

    void seedAndPrune(@NonNull Iterable<Node> nodes) {
        seedAndPrune(nodes, false);
    }

    /**
     * Seed, then prune. With {@code reseed}, every XCP-ng agent on disk that has no record is recorded from its own
     * definition, as at the first start, even though the store was seeded before.
     *
     * <p>A reseed only adds. An agent that already has a record keeps it, so a definition rewritten since the
     * plugin issued it is still refused: the property is for agents the store never saw, not for overriding the
     * check on ones it did.
     */
    synchronized void seedAndPrune(@NonNull Iterable<Node> nodes, boolean reseed) {
        boolean seeding = !seeded || reseed;
        Set<String> present = new HashSet<>();
        int added = 0;
        for (Node node : nodes) {
            if (node instanceof XcpngAgent agent) {
                present.add(agent.getNodeName());
                if (seeding && issuedByNode.putIfAbsent(agent.getNodeName(), Issued.of(agent)) == null) {
                    added++;
                }
            }
        }
        if (!seeded) {
            LOGGER.log(Level.INFO, () -> "Recorded " + present.size() + " existing XCP-ng agent(s) as issued");
        }
        // Whenever the property is set, first seed or not: left set, it trusts every unrecorded node on every start.
        if (reseed) {
            int count = added;
            LOGGER.log(
                    Level.WARNING,
                    () -> RESEED_PROPERTY + " is set: recorded " + count + " XCP-ng agent(s) on disk that were not"
                            + " in the issued-agent store as issued. Remove the property before the next restart.");
        }
        boolean pruned = issuedByNode.keySet().retainAll(present);
        if (!seeded || added > 0 || pruned) {
            seeded = true;
            saveQuietly();
        }
    }

    /** Whether the store file could not be read at this start, so that every existing agent is refused. */
    boolean isUnreadable() {
        return unreadable;
    }

    /** Record the snapshot an agent was built with. Called from its constructor and nowhere else. */
    void issue(@NonNull XcpngAgent agent) throws IOException {
        Issued issued = Issued.of(agent);
        issuedByNode.put(agent.getNodeName(), issued);
        try {
            save();
        } catch (IOException e) {
            // Fail the agent build while no VM exists yet. Kept only in memory, the record would be gone after a
            // restart, and the agent's teardown would then be refused with its VM left on the pool.
            issuedByNode.remove(agent.getNodeName(), issued);
            throw e;
        }
    }

    /** Record the VM handle the plugin stamped onto an agent it issued. A name it never issued is ignored. */
    void issueVmRef(@NonNull String nodeName, @CheckForNull String vmRef) {
        if (recordVmRef(nodeName, vmRef)) {
            saveVmRef(nodeName, vmRef);
        }
    }

    /**
     * The in-memory half of {@link #issueVmRef}, for a caller that must update the record under its own monitor:
     * {@link #save} writes a file and fires save listeners, which may take core's locks. Returns whether a record
     * changed, in which case the caller owes a {@link #saveVmRef} once it has let go of that monitor.
     */
    boolean recordVmRef(@NonNull String nodeName, @CheckForNull String vmRef) {
        return issuedByNode.computeIfPresent(nodeName, (k, issued) -> issued.withVmRef(vmRef)) != null;
    }

    void saveVmRef(@NonNull String nodeName, @CheckForNull String vmRef) {
        try {
            save();
        } catch (IOException e) {
            // The clone already exists, so this cannot fail the launch. Until the next successful write the
            // handle is trusted in memory only: a restart before then refuses this agent's teardown.
            LOGGER.log(
                    Level.SEVERE,
                    e,
                    () -> "Could not record VM " + vmRef + " for XCP-ng agent " + nodeName + "; if the controller"
                            + " restarts before its teardown, reclaim the VM with tools/reaper.py");
        }
    }

    /**
     * Whether this agent's fields are exactly what the plugin issued under its name. False for a node the
     * plugin never issued and for one whose file was rewritten since.
     */
    boolean matches(@NonNull XcpngAgent agent) {
        if (!seeded) {
            return true;
        }
        Issued issued = issuedByNode.get(agent.getNodeName());
        return issued != null && issued.equals(Issued.of(agent));
    }

    /**
     * Forget an agent once its teardown is over, but only if the record under its name is this agent's: tearing
     * down a node the plugin did not issue must not drop the record of the one it did.
     */
    void forget(@NonNull XcpngAgent agent) {
        if (issuedByNode.remove(agent.getNodeName(), Issued.of(agent))) {
            saveQuietly();
        }
    }

    private void saveQuietly() {
        try {
            save();
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, e, () -> "Could not write the XCP-ng issued-agent store");
        }
    }

    @Override
    public void save() throws IOException {
        XmlFile file = configFile();
        synchronized (SAVE_LOCK) {
            file.write(this);
        }
        SaveableListener.fireOnChange(this, file);
    }

    private void load() {
        XmlFile file = configFile();
        if (file.exists()) {
            try {
                file.unmarshal(this);
            } catch (IOException e) {
                // An unreadable store is not a first start: the agents on disk were issued against a record that
                // can no longer be checked, so none of them is trusted. Their teardown is refused and their VMs
                // are left for tools/reaper.py, which is the loud failure; re-seeding here would be the silent one.
                LOGGER.log(
                        Level.SEVERE,
                        e,
                        () -> "Could not read the XCP-ng issued-agent store; no existing XCP-ng agent is trusted, and"
                                + " their VMs must be reclaimed with tools/reaper.py");
                issuedByNode = new ConcurrentHashMap<>();
                seeded = true;
                unreadable = true;
            }
        }
        Map<String, Issued> concurrent = new ConcurrentHashMap<>();
        if (issuedByNode != null) {
            issuedByNode.forEach((name, issued) -> {
                if (name != null && issued != null) {
                    concurrent.put(name, issued);
                }
            });
        }
        issuedByNode = concurrent;
    }

    private static XmlFile configFile() {
        return new XmlFile(
                Jenkins.XSTREAM, new File(Jenkins.get().getRootDir(), XcpngIssuedAgentStore.class.getName() + ".xml"));
    }

    /** One agent's issued snapshot: every field its sessions and its teardown read. */
    static final class Issued {
        private final String cloudName;
        private final String vmRef;
        private final String poolUrl;
        private final String credentialsId;
        private final String certificateFingerprint;
        private final String caCertificates;
        private final XcpngBackend backend;
        private final String poolId;

        private Issued(
                String cloudName,
                String vmRef,
                String poolUrl,
                String credentialsId,
                String certificateFingerprint,
                String caCertificates,
                XcpngBackend backend,
                String poolId) {
            this.cloudName = cloudName;
            this.vmRef = vmRef;
            this.poolUrl = poolUrl;
            this.credentialsId = credentialsId;
            this.certificateFingerprint = certificateFingerprint;
            this.caCertificates = caCertificates;
            this.backend = backend;
            this.poolId = poolId;
        }

        static Issued of(@NonNull XcpngAgent agent) {
            return new Issued(
                    agent.getCloudName(),
                    agent.getVmRef(),
                    agent.getPoolUrl(),
                    agent.getCredentialsId(),
                    agent.getCertificateFingerprint(),
                    agent.getCaCertificates(),
                    agent.getBackend(),
                    agent.getPoolId());
        }

        Issued withVmRef(@CheckForNull String ref) {
            return new Issued(
                    cloudName, ref, poolUrl, credentialsId, certificateFingerprint, caCertificates, backend, poolId);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Issued that
                    && Objects.equals(cloudName, that.cloudName)
                    && Objects.equals(vmRef, that.vmRef)
                    && Objects.equals(poolUrl, that.poolUrl)
                    && Objects.equals(credentialsId, that.credentialsId)
                    && Objects.equals(certificateFingerprint, that.certificateFingerprint)
                    && Objects.equals(caCertificates, that.caCertificates)
                    && backend == that.backend
                    && Objects.equals(poolId, that.poolId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    cloudName, vmRef, poolUrl, credentialsId, certificateFingerprint, caCertificates, backend, poolId);
        }
    }
}

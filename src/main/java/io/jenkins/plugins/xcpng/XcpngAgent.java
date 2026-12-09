package io.jenkins.plugins.xcpng;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.Computer;
import hudson.model.Descriptor;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.remoting.Channel;
import hudson.remoting.VirtualChannel;
import hudson.slaves.AbstractCloudComputer;
import hudson.slaves.AbstractCloudSlave;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProperty;
import io.jenkins.plugins.xcpng.client.HypervisorClient;
import io.jenkins.plugins.xcpng.client.HypervisorException;
import io.jenkins.plugins.xcpng.client.PoolTrust;
import io.jenkins.plugins.xcpng.client.VmRef;
import io.jenkins.plugins.xcpng.client.VmState;
import java.io.IOException;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.cloudstats.TrackedItem;
import org.kohsuke.stapler.StaplerRequest2;

/**
 * An ephemeral inbound agent backed by one cloned XCP-ng VM.
 *
 * <p>Inbound/JNLP by design: the agent dials out to the controller, so the plugin needs no IP
 * discovery and no controller-to-agent reachability. The clone's {@link VmRef} value is held here so
 * that terminating the node destroys the VM and its disks; the reference back to the owning cloud is
 * by name, since the {@link XcpngCloud} instance is not serialised with the node. Because a name can
 * stop resolving — the cloud deleted, or renamed out from under a running agent — the node also carries
 * a snapshot of that cloud's non-secret connection parameters, so teardown can still reach the pool and
 * destroy the VM rather than strand it.
 *
 * <p>Implements {@link TrackedItem} so cloud-stats can tie this node, and its {@link XcpngComputer}, back
 * to the provisioning activity the {@link XcpngCloud} started for it.
 */
public class XcpngAgent extends AbstractCloudSlave implements TrackedItem {

    private static final Logger LOGGER = Logger.getLogger(XcpngAgent.class.getName());

    private static final long serialVersionUID = 1L;

    /**
     * Working directory for the agent on the golden image. Must match the {@code -workDir} the golden
     * image's {@code jenkins-agent} systemd unit passes to the agent, which runs as the {@code debian}
     * user: Jenkins runs builds under {@code REMOTE_FS/workspace}, so a mismatch here would send builds
     * to a path the agent user cannot write.
     */
    private static final String REMOTE_FS = "/home/debian/agent";

    /**
     * Executors per agent, fixed at one and deliberately not configurable.
     *
     * <p>Single-use is the whole design: one build, one pristine VM, then the VM and its disks are
     * destroyed. That is incompatible with a second executor. The reap fires when a build completes
     * (see {@link XcpngRetentionStrategy#taskCompleted}), so on a two-executor agent the first build to
     * finish would hard-destroy the VM out from under the second, which dies with a channel loss and no
     * way for the operator to tell why. Throughput comes from more clones, not more executors per clone.
     */
    static final int EXECUTORS_PER_AGENT = 1;

    /**
     * Node usage mode, fixed at {@link Node.Mode#EXCLUSIVE} and deliberately not configurable.
     *
     * <p>{@code NORMAL} means "use this node as much as possible", which makes builds carrying no label
     * expression eligible for these VMs. On a single-use agent that is not a scheduling nicety. A warm
     * spare held hot for a template's labels can be taken by the first unlabeled job to queue, and since
     * the agent is destroyed when that build finishes, the labeled build the pool exists for then waits
     * for a cold clone — the exact latency the warm pool was configured to remove. On a controller whose
     * built-in executors are busy or set to 0, it also turns ordinary unlabeled load into one
     * clone-boot-destroy cycle per build, against a pool the administrator never routed those jobs to.
     *
     * <p>{@code EXCLUSIVE} restricts these agents to builds whose label expression matches the template's
     * labels. {@link XcpngCloud} declines to provision for a null label for the same reason, and the two
     * halves have to stay agreed: core's {@code UnlabeledLoadStatistics} counts only {@code NORMAL} nodes,
     * so an EXCLUSIVE agent contributes no unlabeled capacity. A cloud that still answered unlabeled
     * demand would clone VMs that could never run the build that asked for them, and keep doing it.
     */
    static final Node.Mode USAGE_MODE = Node.Mode.EXCLUSIVE;

    private final String cloudName;

    /**
     * The clone's opaque backend handle, or null while this agent has no VM behind it yet.
     *
     * <p>Null is an ordinary state, not a defect: an agent is registered before its VM exists, so that the
     * inbound agent has a node to dial in to, and {@link XcpngLauncher} clones the VM and sets this field once
     * core connects the computer. Between those two moments — and forever, for an agent whose launch failed
     * before the clone — there is genuinely nothing to destroy, which is what {@link #_terminate} keys off.
     *
     * <p>Not final, and not transient. It is written once by the launcher and persisted with the node, because
     * a controller restart in the middle of a build must not lose the handle to the VM that build is running
     * on. A node persisted with it still null is a node whose VM was never built; {@link #readResolve} raises
     * {@link #reloaded} for it exactly as for any other, and the retention strategy reclaims it on the first
     * check, with a teardown that has nothing to do.
     *
     * <p>Volatile because the launcher writes it on the connect thread and the retention and teardown threads
     * read it.
     */
    @CheckForNull
    private volatile String vmRef;

    /**
     * Raised by the teardown in the same step as it reads {@link #vmRef}, so a clone that comes back after the
     * teardown has run is refused by {@link #adoptVmRef} rather than stamped onto a node that is gone (#305).
     * Both are read and written under this agent's monitor; that is the whole handoff. Transient because a
     * torn-down node is never saved again.
     */
    private transient boolean tornDown;

    /**
     * Connection parameters copied off the owning cloud at provision time, so this agent can still reach the
     * pool to destroy its VM when {@link #getCloud()} no longer resolves — the cloud deleted from the
     * configuration, or renamed, which is the same thing to an agent holding a name.
     *
     * <p>Non-secret by construction, and deliberately the same three values the cloud persists: the pool URL,
     * the <em>ID</em> of the Xen Orchestra token credential, and the pinned certificate fingerprint, if there
     * is one. The credential itself is still resolved from the store at point of use, so nothing secret reaches
     * the node's {@code config.xml}. Null on an agent persisted before this snapshot existed; {@link
     * #_terminate} treats that absence as "no fallback available" rather than normalising it, since there is
     * nothing to normalise it to.
     */
    @CheckForNull
    private final String poolUrl;

    @CheckForNull
    private final String credentialsId;

    /**
     * The pinned certificate fingerprint from the cloud that provisioned this agent, or null for ordinary
     * verification. Snapshotted for the same reason as the two fields above: teardown must still reach the
     * pool when the owning cloud has been deleted or renamed. An agent persisted before this field existed
     * reloads with null and connects with ordinary verification, which fails closed against a self-signed
     * pool rather than falling back to trusting it -- there is no longer a setting that could.
     */
    @CheckForNull
    private final String certificateFingerprint;

    /**
     * The CA certificates the owning cloud verified the appliance against, in PEM, or null (#172). Snapshotted
     * beside {@link #certificateFingerprint} for the same reason: a teardown after the cloud is deleted has to
     * trust the appliance the way provisioning did. An agent persisted before this field existed reloads with
     * null, which is correct for every such agent: none of their clouds could have set one.
     */
    @CheckForNull
    private final String caCertificates;

    /**
     * Which API the owning cloud spoke, snapshotted for the same reason as the three fields above: an
     * agent whose cloud has been deleted or renamed still has to tear its VM down, and it cannot ask the
     * cloud which backend to use.
     *
     * <p>This is the field that makes the snapshot correct rather than merely present. Without it a clone
     * provisioned by an XO-backed cloud would be torn down over XAPI once the cloud was gone -- against an
     * appliance URL, with a token credential that XAPI cannot authenticate with -- and the VM would leak.
     *
     * <p>Null on an agent persisted before this field existed, which {@link XcpngBackend#resolve} reads as
     * XAPI. That is the right default and not merely a convenient one: every agent that predates this
     * field was provisioned by the only backend there was.
     */
    @CheckForNull
    private final XcpngBackend backend;

    /**
     * The pool the owning cloud resolves templates in (#247), snapshotted with the rest of the connection
     * because provisioning opens its client from this snapshot, not from the cloud (#282). Before it was here
     * the setting never reached the clone: a cloud scoped to one pool resolved its template in every pool
     * the token can see. Null for a cloud that names no pool, and on an agent persisted before this field,
     * both of which resolve everywhere as they always did.
     */
    @CheckForNull
    private final String poolId;

    /** See {@link #getNetworkName()}. Persisted with the node; an agent saved before #243 reads null, i.e. inherit. */
    @CheckForNull
    private String networkName;

    /**
     * The cloud-stats provisioning activity this agent belongs to. Serialisable and persisted with the
     * node so a controller restart keeps the correlation; {@link #getId()} hands it to cloud-stats.
     */
    private final ProvisioningActivity.Id activityId;

    /**
     * True while this is an unused warm-pool spare: pre-booted and idle, waiting for its first build.
     * The retention strategy leaves such an agent alone instead of idle-reaping it (that is the point of
     * a warm pool). Cleared the moment it accepts work, after which it behaves like any single-use agent.
     *
     * <p>Transient: it lives only for this controller session. On a restart a reloaded agent comes back
     * not-warm by default, which is deliberate. It guarantees a <em>used</em> agent can never be revived
     * as a spare and run a second build on a no-longer-pristine VM, so single-use holds by construction;
     * the only cost is that genuine unused spares are reaped and re-booted after a restart (see
     * {@link #reloaded}, which is what carries out that reap). Volatile because the retention thread reads
     * it while the executor thread clears it.
     */
    private transient volatile boolean warm;

    /**
     * True on an agent restored from disk by a controller restart. Set in {@link #readResolve} and nowhere
     * else, which is what makes it exact: {@code readResolve} runs on deserialization only, so this marks
     * precisely the agents that outlived a restart and no others.
     *
     * <p>The retention strategy reclaims such an agent rather than waiting out {@code idleMinutes} (see
     * {@link XcpngRetentionStrategy#check}). Both reasons for that are about a restart erasing the state
     * single-use relies on. {@link #warm} is transient, so a spare and a spent agent are indistinguishable
     * once reloaded; and {@code SlaveComputer.acceptingTasks} is transient too, defaulting to {@code true}
     * in its constructor, so the {@code setAcceptingTasks(false)} that {@link
     * XcpngRetentionStrategy#taskAccepted} applied to a used agent does not survive either. An agent whose
     * build finished just before the controller died therefore comes back accepting work on a VM that is no
     * longer pristine. Reaping every reloaded agent is what closes that, and it cannot be narrowed to
     * warm-only spares without persisting the very distinction {@link #warm}'s javadoc says must not exist.
     *
     * <p>Volatile for the same reason as {@link #warm}: the retention thread reads it off a different thread
     * from the one that deserialized the node.
     */
    private transient volatile boolean reloaded;

    /**
     * How a client is opened from the {@link #poolUrl} snapshot. Null in production, where
     * {@link #openClientFromSnapshot(boolean)} builds the client this agent's backend names through
     * {@link XcpngCloud#openClient(String, String, String, XcpngBackend, String)}; a test injects an
     * in-memory fake and asserts the snapshot it was handed. Transient: behaviour, not configuration,
     * and never persisted.
     */
    private transient ConnectionClientFactory connectionClientFactory;

    /**
     * How long teardown keeps re-reading a {@code Halted} it has reason to disbelieve before it gives up on
     * this attempt (#48). The one disagreement measured, right after a host reboot, cleared by itself within
     * about 30 s (n=1), so this is that window doubled rather than a figure with a distribution behind it.
     */
    static final Duration HALTED_WHILE_CONNECTED_WAIT = Duration.ofSeconds(60);

    /** Interval between those re-reads. */
    static final Duration HALTED_WHILE_CONNECTED_POLL = Duration.ofSeconds(5);

    /**
     * Whether this agent's channel is open, as teardown sees it. Null in production, which asks the computer;
     * a test supplies the answer, because an agent backed by the in-memory client never connects. Transient
     * for the same reason as {@link #connectionClientFactory}.
     */
    private transient BooleanSupplier channelProbe;

    /** How teardown waits between those re-reads. Null in production, which sleeps; a test records instead. */
    private transient Sleeper sleeper;

    /**
     * Build a single-use inbound agent for a VM that does not exist yet. Called from
     * {@link XcpngCloud#createAgent}, which is the only site that builds one.
     *
     * <p>The VM comes later, from {@link XcpngLauncher}, once Jenkins has registered this node and starts
     * connecting its computer. That ordering is the whole point: an inbound agent cannot dial in to a node
     * Jenkins does not have, and having the cloud register the node itself is what let core register it a
     * second time (see {@link XcpngLauncher}'s class javadoc).
     *
     * @param name the node name, which is also the clone's VM name and the identity its inbound agent
     *     presents to the controller.
     * @param cloud the cloud provisioning this agent. Passed whole rather than by name so the connection
     *     snapshot cannot drift from the name it is recorded against; the agent keeps only the name and the
     *     three non-secret connection parameters, never a reference to the cloud itself, which is not
     *     serialised with the node.
     * @param template the template this agent is cloned from, which supplies its labels and, through the
     *     launcher this constructor builds, the clone's size and golden image.
     * @param idleMinutes the timeout handed to this agent's {@link XcpngRetentionStrategy}.
     * @param activityId the cloud-stats activity to correlate this agent's phases against. The same
     *     instance the planned node carries, since cloud-stats matches ids per instance.
     * @param warm whether this is a warm-pool spare, exempt from the idle reap until it takes its first
     *     build.
     */
    public XcpngAgent(
            @NonNull String name,
            @NonNull XcpngCloud cloud,
            @NonNull XcpngTemplate template,
            int idleMinutes,
            @NonNull ProvisioningActivity.Id activityId,
            boolean warm)
            throws Descriptor.FormException, IOException {
        // The three-argument constructor plus setters, not the deprecated all-in-one one: that one reads the
        // assigned labels before computing them, which trips core's "overrides readResolve() without calling
        // super" warning on every provision (#58).
        super(name, REMOTE_FS, new XcpngLauncher(template));
        setNodeDescription("XCP-ng ephemeral agent");
        setNumExecutors(EXECUTORS_PER_AGENT);
        setMode(USAGE_MODE);
        setLabelString(template.getLabelString());
        setRetentionStrategy(new XcpngRetentionStrategy(idleMinutes));
        this.cloudName = cloud.name;
        this.activityId = activityId;
        this.warm = warm;
        this.poolUrl = cloud.getPoolUrl();
        this.credentialsId = cloud.getCredentialsId();
        this.certificateFingerprint = cloud.getCertificateFingerprint();
        this.caCertificates = cloud.getCaCertificates();
        this.backend = cloud.getBackend();
        this.poolId = cloud.getPoolId();
        this.networkName = template.getNetworkName();
        // Last, once every field the record copies is set. See XcpngIssuedAgentStore for why the node's own
        // file is not trusted on its own.
        XcpngIssuedAgentStore.get().issue(this);
    }

    /**
     * The network this agent's clone is cabled to, by name, or null for the template's own NIC. Read from the
     * template when the agent is built and never again: the launcher holds the cloud's template object
     * itself, which a setter can change under a running spare, and the warm pool decides whether a spare is
     * stale by comparing this against the template's current value (#243).
     */
    @CheckForNull
    public String getNetworkName() {
        return networkName;
    }

    /** The VM this agent runs on, as an opaque backend handle, or null while it has none yet. */
    @CheckForNull
    public String getVmRef() {
        return vmRef;
    }

    /**
     * Record the VM this agent runs on, and persist it.
     *
     * <p>Called by {@link XcpngLauncher} the moment the clone exists — before the VM is started, deliberately.
     * Everything after the clone can fail, and the teardown that failure runs can only destroy a handle it can
     * see, so the window in which a clone exists and no node knows about it is kept to nothing.
     *
     * <p>Persisted rather than kept in memory because a controller restart mid-build must not lose the handle
     * to the VM that build is on. {@link Node#save()} writes this node's own {@code config.xml} and nothing
     * else; it is a no-op before the node is registered, which is why the launcher is the only caller.
     */
    /**
     * Record a freshly cloned VM as this agent's, unless the teardown has already run.
     *
     * <p>The teardown reads {@link #vmRef} once and never again, so a clone stamped after that read would be
     * started on a node nothing tracks: not the node, which is gone, not the leaked-VM set, and not
     * {@code maxInstances}. Returns false in that case, and the caller destroys the clone itself.
     */
    boolean adoptVmRef(@NonNull String vmRef) {
        XcpngIssuedAgentStore store = XcpngIssuedAgentStore.get();
        boolean recorded;
        synchronized (this) {
            if (tornDown) {
                return false;
            }
            // The field and the issued record move together. A teardown that saw the new field against the old
            // record would read this agent as not issued and skip the destroy, leaking the clone.
            this.vmRef = vmRef;
            recorded = store.recordVmRef(getNodeName(), vmRef);
        }
        // Both saves outside the monitor: each writes a file and fires save listeners, which may take core's
        // locks, and the teardown only needs the field and the in-memory record.
        if (recorded) {
            store.saveVmRef(getNodeName(), vmRef);
        }
        saveVmRef();
        return true;
    }

    void setVmRef(@CheckForNull String vmRef) {
        this.vmRef = vmRef;
        XcpngIssuedAgentStore.get().issueVmRef(getNodeName(), vmRef);
        saveVmRef();
    }

    private void saveVmRef() {
        try {
            save();
        } catch (IOException e) {
            // The field is set in memory either way, so this agent still destroys its own VM on teardown. What
            // is lost is only the record surviving a restart, and the durable leaked-VM set and tools/reaper.py
            // both find such a VM by its owner marker. Not worth failing a launch over.
            LOGGER.log(
                    Level.WARNING,
                    e,
                    () -> "Could not persist the VM reference for agent " + getNodeName()
                            + "; a controller restart before its teardown would leave the VM to the owner-marker sweep");
        }
    }

    /** Name of the cloud that provisioned this agent, used to attribute it against that cloud's cap. */
    @NonNull
    public String getCloudName() {
        return cloudName;
    }

    /** Pool URL snapshotted from the owning cloud; null on an agent persisted before the snapshot existed. */
    @CheckForNull
    public String getPoolUrl() {
        return poolUrl;
    }

    /** ID of the credential snapshotted from the owning cloud, never the credential itself. */
    @CheckForNull
    public String getCredentialsId() {
        return credentialsId;
    }

    /**
     * The certificate fingerprint the owning cloud pinned, or null if that cloud verified the pool against
     * the JVM trust store instead. Part of the connection snapshot, not a live read of the cloud.
     */
    @CheckForNull
    public String getCertificateFingerprint() {
        return certificateFingerprint;
    }

    /** The CA certificates the owning cloud trusted, or null. Part of the connection snapshot, like the fingerprint. */
    @CheckForNull
    public String getCaCertificates() {
        return caCertificates;
    }

    /** The snapshotted fingerprint and CA certificates, together. */
    @NonNull
    PoolTrust getTrust() {
        return new PoolTrust(certificateFingerprint, caCertificates);
    }

    /** The pool snapshotted from the owning cloud, or null if that cloud resolved templates in every pool. */
    @CheckForNull
    public String getPoolId() {
        return poolId;
    }

    /** The cloud that provisioned this agent, or null if it has since been removed from the config. */
    @CheckForNull
    public XcpngCloud getCloud() {
        Cloud cloud = Jenkins.get().clouds.getByName(cloudName);
        return cloud instanceof XcpngCloud xcpng ? xcpng : null;
    }

    /** The cloud-stats activity this agent was provisioned under; never null in practice. */
    @Override
    @CheckForNull
    public ProvisioningActivity.Id getId() {
        return activityId;
    }

    /** True while this is an unused warm-pool spare the retention strategy should not idle-reap. */
    public boolean isWarm() {
        return warm;
    }

    /** True on an agent restored from disk by a controller restart, which the retention strategy reclaims. */
    public boolean isReloaded() {
        return reloaded;
    }

    /**
     * Mark this spare as used, so it is no longer exempt from idle-reaping and reverts to single-use
     * behaviour. Called when the agent accepts its first build. Idempotent, and a plain field write:
     * {@link #warm} is transient, so there is nothing to persist and a restart resets every agent to
     * not-warm regardless.
     */
    public void markUsed() {
        warm = false;
    }

    /**
     * On reload, force {@link #warm} back to not-warm. The field is transient runtime state, so a reloaded
     * agent must never come back as a spare: that guarantees a used agent cannot be revived and run a
     * second build on a dirty VM. Reassigning the transient field here (rather than relying on the default)
     * also keeps serialization analysis satisfied that it is handled, matching {@link XcpngCloud#readResolve}.
     *
     * <p>{@link #reloaded} is raised for the other half of the same problem. Clearing {@code warm} stops a
     * spent agent being kept hot, but on its own it leaves that agent sitting there as an ordinary idle node,
     * accepting work again (the computer's accepting-tasks flag does not survive a restart either) until
     * {@code idleMinutes} expires. The flag tells the retention strategy to reclaim it now instead.
     *
     * <p>The usage mode is re-applied for a different reason. {@code Slave.mode} is a persisted field, not a
     * transient one, and the constructor does not run on deserialization: an agent whose {@code config.xml}
     * was written before {@link #USAGE_MODE} became {@code EXCLUSIVE} carries {@code NORMAL} and would come
     * back able to accept unlabeled builds. That is exactly the bug the mode exists to prevent, surviving a
     * controller restart, so the mode is asserted here rather than trusted from the file.
     */
    protected Object readResolve() {
        warm = false;
        reloaded = true;
        setMode(USAGE_MODE);
        return super.readResolve();
    }

    /**
     * Apply an operator's edits to this node, instead of rebuilding the node from the submitted form.
     *
     * <p>The inherited implementation ends in {@code getDescriptor().newInstance(req, form)}, which
     * constructs a fresh node out of the form fields alone and hands it to {@code Nodes.replaceNode},
     * which discards the old one. That cannot work here, and the failure would be silent rather than
     * loud. Everything this agent needs in order to find and destroy its VM — {@link #cloudName},
     * {@link #vmRef}, {@link #activityId} and the three connection parameters — is final, is absent
     * from the form, and is not derivable from it. The replacement node would come back with a null
     * VM reference, so the only record of which clone belongs to this node would go into the bin with
     * the node it was replacing: {@link #_terminate} would find nothing to destroy, and the VM and its
     * disks would run until an operator noticed them by hand. A 500 on Save is a much smaller bug than
     * a leaked VM, which is why this is not a matter of getting the constructor annotated.
     *
     * <p>So the three genuinely editable fields are applied to this instance and this instance is
     * returned. The executor count and the usage mode are re-asserted afterwards rather than read back,
     * because a submitted form is a request and not an authority: {@code readonly} on an input keeps an
     * operator from changing a value in a browser, and says nothing about what an arbitrary POST carries.
     *
     * <p>{@code numExecutors} still has to be <em>on</em> the form even though nothing here reads it.
     * {@code Computer.doConfigSubmit} reads it out of the submitted JSON before it ever calls this
     * method, and reads it with {@code getString}, which throws on an absent key rather than returning
     * null — so a form without the field fails with a stack trace two frames above this one (#185).
     */
    @Override
    public Node reconfigure(@NonNull StaplerRequest2 req, JSONObject form) throws Descriptor.FormException {
        if (form == null) {
            return null;
        }

        setNodeDescription(form.optString("nodeDescription", getNodeDescription()));

        // An absent nodeProperties key means the form carried no properties, which is how core reads it
        // too: its rebuild binds the field from the same JSON and leaves an unbound list empty. Passing
        // an empty object rather than null keeps that behaviour and keeps rebuild off a null reference.
        JSONObject properties = form.optJSONObject("nodeProperties");
        try {
            setLabelString(form.optString("labelString", getLabelString()));
            getNodeProperties().rebuild(req, properties == null ? new JSONObject() : properties, NodeProperty.all());
        } catch (IOException e) {
            // Both of these persist as they go, so an IOException here is the node's own config.xml
            // failing to write. Surfacing it on the field keeps the operator on the form with a message
            // rather than dropping them on a stack trace.
            throw new Descriptor.FormException(e, "labelString");
        }

        // Neither of the next two is read from the form, for the same reason and with the same ordering
        // requirement: they come after the assignments above, so a future blanket bind cannot beat them.
        //
        // The mode is the one with teeth. NORMAL means "use this node as much as possible", which makes any
        // unlabeled build eligible for a single-use VM: it takes a warm spare held for a label, and the VM is
        // destroyed when that build finishes, so the labeled build the pool exists for waits for a cold clone
        // instead. readResolve already re-asserts USAGE_MODE, but that covers a controller restart and
        // nothing else. Binding the submitted value here would have made the invariant editable at runtime,
        // which it was not before, because Save did not work at all.
        setMode(USAGE_MODE);

        // #23 pins this at one because a second executor would have the VM destroyed under it the moment the
        // first build finished.
        //
        // Deliberately kept even though nothing above binds numExecutors, which makes this a no-op as the
        // method stands -- deleting it was measured against XcpngAgentReconfigureTest and changed no result.
        // It is here for the refactor that replaces the assignments above with a blanket
        // req.bindJSON(this, form): that binds every setter Slave exposes, numExecutors among them, and the
        // submitted form does carry whatever a caller chose to put there. Position matters more than the
        // call -- it has to stay after the field assignments, not before them.
        setNumExecutors(EXECUTORS_PER_AGENT);

        return this;
    }

    @Override
    public AbstractCloudComputer<XcpngAgent> createComputer() {
        return new XcpngComputer(this);
    }

    /**
     * Destroy the backing VM and its disks. Called by the base class when the node is removed, so all
     * teardown paths (single-use completion, idle timeout, manual delete) converge here. Failures are
     * logged rather than thrown: the node is going away regardless, and a thrown exception would only
     * leave it half-removed.
     *
     * <p>Three cases, decided by whether this agent carries a connection snapshot and whether the owning
     * cloud still resolves. The snapshot supplies the client whenever it exists; the cloud supplies only
     * the durable leaked-VM set, and only when it is still there. An agent with neither is the one case
     * nothing can reclaim, and it is named on the build log rather than passed over quietly.
     *
     * <p>An agent predating the snapshot has no parameters of its own, so it falls back to the live cloud.
     * That is the pre-#149 behaviour, kept because for such an agent it is the only thing available, not
     * because it is right.
     */
    @Override
    protected void _terminate(TaskListener listener) {
        try {
            terminateVm(listener);
        } finally {
            XcpngIssuedAgentStore.get().forget(this);
        }
    }

    /**
     * Whether this node's connection details and VM handle are still exactly what the plugin issued it.
     * False for a node the plugin did not build and for one whose definition has changed since; such a node
     * is never given a session to the pool. See {@link XcpngIssuedAgentStore}.
     */
    boolean isIssued() {
        return XcpngIssuedAgentStore.get().matches(this);
    }

    private void terminateVm(TaskListener listener) {
        // Read the field once. Everything below branches on it, and the launcher writes it from another
        // thread, so re-reading could take the destroy branch on a reference that has since gone. Read under
        // the monitor together with raising tornDown, so a clone still in flight is refused by adoptVmRef
        // rather than adopted after this read has missed it (#305).
        final String vmRef;
        final boolean secondTeardown;
        synchronized (this) {
            secondTeardown = tornDown;
            tornDown = true;
            vmRef = this.vmRef;
        }
        if (vmRef == null) {
            // No VM was ever built for this node: the launch failed before the clone, or the node was removed
            // before its computer was ever connected. Distinct from a lost handle, and deliberately said out
            // loud, because "nothing to destroy" and "something to destroy that we can no longer reach" want
            // opposite responses from whoever reads this log.
            LOGGER.log(
                    Level.FINE,
                    () -> "Agent " + getNodeName() + " never had a VM behind it; nothing to destroy on teardown");
            listener.getLogger().println("No XCP-ng VM was ever created for this agent; nothing to destroy.");
            return;
        }
        if (!isIssued()) {
            // Nothing is contacted and nothing is recorded as leaked: the connection and the handle are exactly
            // the fields that cannot be trusted. A VM the plugin really did make still carries its owner marker,
            // which is what tools/reaper.py selects on.
            LOGGER.log(
                    Level.WARNING,
                    () -> "Agent " + getNodeName() + " names VM " + vmRef + ", but its connection details or VM"
                            + " are not what this plugin issued it, or its teardown already ran; not contacting"
                            + " the pool. If the VM is this plugin's, reclaim it with tools/reaper.py");
            listener.getLogger()
                    .println("This agent's connection details are not the ones the XCP-ng plugin issued it;"
                            + " not destroying VM " + vmRef + ". Reclaim it with tools/reaper.py if it is ours.");
            // Listed for an administrator (#365), as the node claims it and for nothing else to act on. Not on a
            // second teardown of the same node: the first one forgot its record, which is why it reads as not
            // issued now, and its VM was already destroyed or listed then.
            if (!secondTeardown) {
                XcpngRefusedTeardownMonitor.get()
                        .record(
                                getNodeName(),
                                vmRef,
                                getCloudName(),
                                XcpngIssuedAgentStore.get().isUnreadable());
            }
            return;
        }
        XcpngCloud cloud = getCloud();
        // The connection snapshot, not the live cloud, decides how this VM is reached. The two agree in the
        // ordinary case and the snapshot is right whenever they do not: a VM belongs to the configuration it
        // was created under, and an administrator editing a running cloud does not move it. The backend was
        // where that mattered most while both existed, because the handle itself is backend-shaped --
        // XapiClient's refs were OpaqueRef strings and XoRestClient's are uuids -- so a cloud flipped from XO to
        // XAPI mid-build would have handed an XO handle to XAPI, failed, and stranded the VM. The same reasoning
        // still covers poolUrl and credentialsId: a cloud repointed at another pool must not have this VM's
        // destroy aimed at it.
        //
        // The cloud is still consulted for one thing, and only when it exists: recording the leak. When it is gone
        // the leak is recorded under its name all the same, for the orphan sweep (#314).
        boolean fromSnapshot = poolUrl != null;
        if (!fromSnapshot && cloud == null) {
            LOGGER.log(
                    Level.SEVERE,
                    () -> "Cloud '" + cloudName + "' is gone and agent " + getNodeName()
                            + " predates the connection snapshot, so VM " + vmRef
                            + " cannot be destroyed; reclaim it with tools/reaper.py");
            listener.getLogger()
                    .println("XCP-ng cloud '" + cloudName + "' not found and this agent holds no connection"
                            + " details; VM " + vmRef + " is orphaned. Reclaim it with tools/reaper.py.");
            return;
        }
        if (cloud == null) {
            LOGGER.log(
                    Level.WARNING,
                    () -> "Cloud '" + cloudName + "' is gone; destroying VM " + vmRef + " for agent "
                            + getNodeName()
                            + " from the connection snapshot taken when it was provisioned");
            listener.getLogger()
                    .println("XCP-ng cloud '" + cloudName + "' not found; destroying VM " + vmRef
                            + " from this agent's connection snapshot.");
        } else {
            listener.getLogger().println("Destroying XCP-ng VM " + vmRef + " and its disks.");
        }
        try (HypervisorClient client = openClientForVm(cloud)) {
            refuseIfHaltedWhileConnected(
                    client,
                    new VmRef(vmRef),
                    agentChannelOpen(),
                    sleeper != null ? sleeper : Sleeper.REAL,
                    HALTED_WHILE_CONNECTED_WAIT,
                    HALTED_WHILE_CONNECTED_POLL);
            client.destroyWithDisks(new VmRef(vmRef), cloudName);
        } catch (RuntimeException e) {
            // With this agent's connection, not the cloud's: the sweep must reach the VM the way it was made,
            // even after the cloud is edited (#223). An agent predating the snapshot records none. Named, so a
            // VM no sweep can reach is still one a person can find on the pool (#330).
            XcpngLeakedVm leaked = XcpngLeakedVm.of(
                            vmRef, getBackend(), poolUrl, credentialsId, certificateFingerprint, caCertificates)
                    .named(getNodeName());
            // Held when the #48 guard is what refused (#306): the sweep would otherwise send the very delete
            // the guard just refused, on the same Halted reading, a minute later at most.
            if (e instanceof HaltedWhileConnectedException) {
                leaked = leaked.asHeld();
            }
            if (cloud == null) {
                // Recorded under the gone cloud's name (#314). The store is global, so the entry outlives the
                // cloud, and XcpngCloud.sweepOrphanedLeaks retries it over the connection snapshot above, which
                // is the only connection a gone cloud leaves. Reaching here means there is one: an agent
                // without a snapshot and without a cloud returned before the destroy was attempted.
                XcpngLeakedVmStore.get().record(cloudName, leaked);
                LOGGER.log(
                        Level.SEVERE,
                        e,
                        () -> "Failed to destroy VM " + vmRef + " for agent " + getNodeName() + " after cloud '"
                                + cloudName + "' was removed; recorded it as a leaked VM, to be retried over"
                                + " this agent's connection details");
                listener.getLogger()
                        .println("Failed to destroy VM " + vmRef + " and cloud '" + cloudName
                                + "' is gone; recorded for later cleanup: " + e.getMessage());
                return;
            }
            // The base class removes this node in a finally regardless of what happens here, so once we
            // return nothing in Jenkins references vmRef any more: a swallowed failure would leak the VM
            // and its disks for the controller's whole life. Hand the ref to the cloud's durable orphan set
            // instead, so XcpngWarmPoolMaintainer can reissue the destroy on a later tick, across a restart.
            // Logged at SEVERE, not WARNING: a leaked VM holds real pool storage until reclaimed.
            LOGGER.log(
                    Level.SEVERE,
                    e,
                    () -> "Failed to destroy VM " + vmRef + " for agent " + getNodeName()
                            + "; recorded it as a leaked VM for the warm-pool maintainer to reclaim");
            listener.getLogger()
                    .println("Failed to destroy VM " + vmRef + "; recorded for later cleanup: " + e.getMessage());
            cloud.recordLeakedVm(leaked);
        }
    }

    /**
     * Open a session to the pool from this agent's connection snapshot. Production resolves the credential
     * from the store and builds the client this agent's snapshotted backend names, through the same helper
     * {@link XcpngCloud#openClient()} uses, so the two paths cannot differ on TLS trust or credential
     * scoping; a test injects a fake through {@link #setConnectionClientFactory} and asserts the snapshot it
     * receives. The caller owns the returned client and must close it.
     *
     * <p>This is now every teardown's client, not only the one for a cloud that has gone away. See
     * {@link #_terminate} for why the snapshot outranks the live cloud.
     */
    /**
     * Open a session to the pool this agent's VM lives on, from the connection snapshot whenever there is
     * one and from {@code fallback} only when there is not.
     *
     * <p>The single place this decision is made, deliberately. Provisioning and teardown both need it and
     * they have to agree: the VM is created through one client and destroyed through another, minutes or
     * hours apart, and an administrator editing the cloud in between must not be able to make the two
     * disagree about which pool, backend or credential the VM belongs to. Written out twice, the two copies
     * drift, which is the defect this method was extracted to fix.
     *
     * @param fallback the owning cloud if it still resolves, for an agent whose snapshot predates #149 and
     *     has nothing of its own to connect with. Null when the cloud is gone; passing null for an agent
     *     that also has no snapshot is a programming error and throws, so a caller that can be in that
     *     state checks for it first and says something more useful.
     */
    @NonNull
    HypervisorClient openClientForVm(@CheckForNull XcpngCloud fallback) {
        if (!isIssued()) {
            throw new IllegalStateException("Agent " + getNodeName() + " carries connection details this plugin did"
                    + " not issue it; refusing to open a session with them.");
        }
        if (poolUrl != null) {
            return openClientFromSnapshot(fallback == null);
        }
        if (fallback == null) {
            throw new IllegalStateException("Agent " + getNodeName() + " has no connection snapshot and cloud '"
                    + cloudName + "' is gone, so there is nothing to open a session with.");
        }
        return fallback.openClient();
    }

    /**
     * Whether this agent carries its own connection details, so {@link #openClientForVm} can reach its VM
     * without the owning cloud. False only for an agent persisted before the snapshot existed (#149).
     */
    boolean hasConnectionSnapshot() {
        return poolUrl != null;
    }

    @NonNull
    private HypervisorClient openClientFromSnapshot(boolean cloudIsGone) {
        if (connectionClientFactory != null) {
            return connectionClientFactory.open(poolUrl, credentialsId, getTrust(), getBackend());
        }
        // The label reaches an administrator in the failure message, so it has to be true. This method used
        // to run only when the cloud had been deleted and said so unconditionally; it runs on every teardown
        // now, and a live cloud reported as removed sends whoever reads that log looking for a configuration
        // change that never happened.
        // The pool too (#282): provisioning clones through this client, and without it the template resolves in
        // every pool the token can see, so a cloud scoped to one pool is refused as ambiguous or, with the name
        // on one other pool only, clones there. Teardown is unaffected either way: a VM handle carries its pool.
        return XcpngCloud.openClient(
                poolUrl,
                credentialsId,
                getTrust(),
                poolId,
                getBackend(),
                (cloudIsGone ? "the removed cloud '" : "cloud '") + cloudName + "'");
    }

    /**
     * The backend this agent's VM was provisioned over. Never null: an agent persisted before the
     * snapshot carried a backend reads as XAPI, which is the only one that existed then.
     */
    @NonNull
    public XcpngBackend getBackend() {
        return XcpngBackend.resolve(backend);
    }

    /**
     * Refuse to destroy a VM the pool reports {@code Halted} while its agent is still connected (#48).
     *
     * <p>{@code DELETE /vms/{id}} ends in Xen Orchestra's {@code VM_destroy}, which runs {@code hard_shutdown}
     * only when XAPI's {@code power_state} is not {@code Halted} and then destroys the disks. That field has
     * been seen reading {@code Halted} for a running domain, and a destroy that trusted it took a live disk.
     * The gate is in Xen Orchestra, out of this plugin's reach, and asking for a stop first does not help:
     * XAPI decides whether to allow {@code hard_shutdown} from the same record.
     *
     * <p>What the plugin has that the pool cannot give it is a second opinion. An open channel means the
     * agent JVM inside the VM is talking to the controller, so the VM is running whatever the record says.
     * When the two disagree this re-reads for up to {@code wait}. If the disagreement outlasts that, it
     * throws {@link HaltedWhileConnectedException}, and the caller records the VM as leaked and held. The
     * maintainer's sweep then reads the state again on every tick, about once a minute, and reissues the
     * destroy only once the pool reads the VM in a state Xen Orchestra shuts down before deleting (#306).
     * There is no age-out: a VM the pool reads {@code Halted} for good stays recorded, and is reported once at
     * SEVERE with the tool that can check it from dom0.
     *
     * <p>No channel means no second opinion, and neither does a first read that fails, so both fall through
     * to the destroy exactly as before: this must never make an ordinary teardown fail. Once a contradiction
     * has been seen, though, only a clean read that is not {@code Halted} releases the destroy, so a re-read
     * that fails keeps waiting rather than letting the delete through.
     *
     * <p>A channel that is open on the controller's side but whose VM really did stop (a guest crash the
     * pinger has not noticed yet) costs one delayed teardown and a held entry that stays until the VM is
     * gone, since a VM that is really halted keeps reading {@code Halted}. The sweep's SEVERE names
     * {@code tools/reaper.py}, whose dom0 check tells the two cases apart.
     *
     * @throws HaltedWhileConnectedException when the contradiction outlasts {@code wait}, or the wait is
     *     interrupted after it has been seen
     */
    static void refuseIfHaltedWhileConnected(
            @NonNull HypervisorClient client,
            @NonNull VmRef vm,
            boolean agentConnected,
            @NonNull Sleeper sleeper,
            @NonNull Duration wait,
            @NonNull Duration poll) {
        if (!agentConnected) {
            return;
        }
        VmState state;
        try {
            state = client.state(vm);
        } catch (HypervisorException e) {
            LOGGER.log(
                    Level.FINE,
                    e,
                    () -> "Could not read the power state of VM " + vm.value() + " before destroying it; going ahead");
            return;
        }
        if (state != VmState.HALTED) {
            return;
        }
        LOGGER.log(
                Level.WARNING,
                () -> "VM " + vm.value() + " reads Halted while its agent is still connected; waiting up to "
                        + wait.toSeconds() + " s for the pool to agree before destroying it (#48)");
        // Bounded by elapsed time, not by a count of reads: each read can take up to the client's own read
        // timeout against a pool that hangs, and a count of twelve would then hold this thread for minutes.
        long start = sleeper.nanoTime();
        long deadline = start + wait.toNanos();
        while (sleeper.nanoTime() - deadline < 0) {
            try {
                sleeper.sleep(poll);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new HaltedWhileConnectedException(
                        "Interrupted while VM " + vm.value()
                                + " read Halted under a connected agent; not destroying it now (#48)",
                        e);
            }
            try {
                state = client.state(vm);
            } catch (HypervisorException e) {
                continue;
            }
            if (state != VmState.HALTED) {
                long waited = Duration.ofNanos(sleeper.nanoTime() - start).toSeconds();
                VmState settled = state;
                LOGGER.log(
                        Level.INFO,
                        () -> "VM " + vm.value() + " read " + settled + " after " + waited
                                + " s; the earlier Halted was stale, destroying it now");
                return;
            }
        }
        throw new HaltedWhileConnectedException("VM " + vm.value() + " still reads Halted after " + wait.toSeconds()
                + " s while its agent is connected. Destroying it now would skip the shutdown and remove a"
                + " running domain's disks (#48), so the destroy is left for a later retry.");
    }

    /**
     * The #48 guard refusing a destroy, as distinct from a destroy that failed. The teardown records a VM
     * refused this way as held, so the sweep does not send the same delete on the same reading (#306).
     */
    static final class HaltedWhileConnectedException extends HypervisorException {

        private static final long serialVersionUID = 1L;

        HaltedWhileConnectedException(String message) {
            super(message);
        }

        HaltedWhileConnectedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Whether this agent's channel to the controller is open right now. */
    private boolean agentChannelOpen() {
        if (channelProbe != null) {
            return channelProbe.getAsBoolean();
        }
        Computer computer = toComputer();
        VirtualChannel channel = computer == null ? null : computer.getChannel();
        if (channel instanceof Channel c) {
            return !c.isClosingOrClosed();
        }
        return channel != null;
    }

    /** Test seam: answer whether the channel is open, since an agent backed by the fake never connects. */
    void setChannelProbe(BooleanSupplier channelProbe) {
        this.channelProbe = channelProbe;
    }

    /** Test seam: record the waits between power-state reads instead of sleeping through them. */
    void setSleeper(Sleeper sleeper) {
        this.sleeper = sleeper;
    }

    /**
     * How {@link #refuseIfHaltedWhileConnected} waits between reads and measures how long it has waited. One
     * seam for both, so a test's fake time moves the clock when it "sleeps" and a slow read can move it too.
     */
    interface Sleeper {
        void sleep(@NonNull Duration duration) throws InterruptedException;

        /** A monotonic reading in nanoseconds, compared only with other readings from the same sleeper. */
        long nanoTime();

        Sleeper REAL = new Sleeper() {
            @Override
            public void sleep(@NonNull Duration duration) throws InterruptedException {
                Thread.sleep(duration.toMillis());
            }

            @Override
            public long nanoTime() {
                return System.nanoTime();
            }
        };
    }

    /** Test seam: replace how the cloud-gone fallback opens a client with an in-memory fake. */
    void setConnectionClientFactory(ConnectionClientFactory connectionClientFactory) {
        this.connectionClientFactory = connectionClientFactory;
    }

    /**
     * How {@link #openClientFromSnapshot(boolean)} obtains a client. Production leaves this null; a test supplies an
     * in-memory fake, which is handed the snapshot itself rather than this agent, so a test can assert the
     * three parameters actually survived provisioning. Not {@code Serializable} on purpose: it is held only in
     * the transient {@link #connectionClientFactory} field and never reaches the node's {@code config.xml}.
     */
    @FunctionalInterface
    interface ConnectionClientFactory {

        /**
         * Open a session to the pool these parameters describe. The caller owns the returned client and
         * closes it; an implementation that cannot open one throws, and the cloud-gone teardown treats
         * that as the unrecoverable case rather than a retryable one.
         *
         * @param poolUrl the snapshotted pool URL, null on an agent predating the snapshot.
         * @param credentialsId the snapshotted credential ID, resolved against the store by the caller.
         * @param trust the fingerprint and CA certificates the cloud verified the appliance with, both null
         *     for ordinary verification against the JVM trust store.
         * @param backend which API the removed cloud spoke. Resolved before it gets here, so it is never
         *     null: a test asserting the snapshot survived provisioning can compare it directly.
         */
        @NonNull
        HypervisorClient open(
                @CheckForNull String poolUrl,
                @CheckForNull String credentialsId,
                @NonNull PoolTrust trust,
                @NonNull XcpngBackend backend);
    }

    @Extension
    public static class DescriptorImpl extends SlaveDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.XcpngAgent_DisplayName();
        }

        /** Provisioned only by {@link XcpngCloud}, never created by hand from the New Node form. */
        @Override
        public boolean isInstantiable() {
            return false;
        }
    }
}

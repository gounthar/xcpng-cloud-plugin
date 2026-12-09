package io.jenkins.plugins.xcpng;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.XmlFile;
import hudson.model.AdministrativeMonitor;
import hudson.model.Saveable;
import hudson.model.listeners.SaveableListener;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

/**
 * Lists the agents whose teardown was refused because they were not what this plugin issued (#365).
 *
 * <p>Such a teardown contacts nothing and destroys nothing, which is right: the node's connection details and VM
 * handle are exactly the fields that cannot be trusted. Before this monitor it also recorded nothing, so a VM
 * behind that node was named only by one WARNING in the controller log. This keeps the node's own claims where an
 * administrator looks, with the {@code tools/reaper.py} command that finds the plugin's VMs by owner marker
 * whatever a node claims.
 *
 * <p>Deliberately not part of {@link XcpngLeakedVmStore}. Every entry there is something a sweep or a button may
 * destroy; every entry here is a claim nobody has checked. Keeping them in a separate list, with no method that
 * hands an entry to anything else, means no destroy path can read one by mistake. The only action is Forget.
 *
 * <p>Persisted in its own file, like {@link XcpngLeakedVmStore} and for the same reasons: an entry describes a VM
 * that may still be on the pool, and a restart does not make it any less so.
 */
@Extension
@Symbol("xcpngRefusedTeardown")
public class XcpngRefusedTeardownMonitor extends AdministrativeMonitor implements Saveable {

    private static final Logger LOGGER = Logger.getLogger(XcpngRefusedTeardownMonitor.class.getName());

    private static final Object SAVE_LOCK = new Object();

    /** Not final: {@link XmlFile#unmarshal} writes whatever list XStream built straight into the field. */
    private List<Refused> refused = new ArrayList<>();

    public XcpngRefusedTeardownMonitor() {
        load();
    }

    static XcpngRefusedTeardownMonitor get() {
        return Jenkins.get().getExtensionList(AdministrativeMonitor.class).get(XcpngRefusedTeardownMonitor.class);
    }

    @NonNull
    @Override
    public String getDisplayName() {
        return Messages.XcpngRefusedTeardownMonitor_DisplayName();
    }

    @Override
    public boolean isActivated() {
        return !getRefused().isEmpty();
    }

    /** The listed teardowns, oldest first. */
    @NonNull
    public synchronized List<Refused> getRefused() {
        return List.copyOf(refused);
    }

    /** Whether any listed teardown was refused because the issued-agent store could not be read at startup. */
    public boolean isStoreUnreadable() {
        return getRefused().stream().anyMatch(Refused::isStoreUnreadable);
    }

    /**
     * List a refused teardown. A second refusal naming the same node and VM changes nothing. Never throws: this runs
     * inside a teardown, and losing the row is better than leaving the node half-removed.
     */
    void record(
            @NonNull String nodeName, @NonNull String vmRef, @CheckForNull String cloudName, boolean storeUnreadable) {
        Refused entry = new Refused(nodeName, vmRef, cloudName, storeUnreadable, System.currentTimeMillis());
        synchronized (this) {
            if (refused.stream().anyMatch(entry::sameVm)) {
                return;
            }
            refused.add(entry);
        }
        saveQuietly();
    }

    /**
     * Stop listing the entry for {@code node} and {@code vmRef}. Touches nothing else: the VM, if there is one, stays
     * where it is. A pair that no longer matches, a second click say, changes nothing and lands on the same page.
     */
    @RequirePOST
    public HttpResponse doForget(@QueryParameter String node, @QueryParameter String vmRef) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        boolean removed;
        synchronized (this) {
            removed = node != null
                    && vmRef != null
                    && refused.removeIf(r -> r.nodeName.equals(node) && r.vmRef.equals(vmRef));
        }
        if (removed) {
            String user = Jenkins.getAuthentication2().getName();
            LOGGER.log(
                    Level.INFO,
                    () -> "Forgot the refused teardown of XCP-ng agent " + node + " (VM " + vmRef
                            + ") at the request of " + user);
            saveQuietly();
        }
        return HttpResponses.redirectViaContextPath("/manage");
    }

    private void saveQuietly() {
        try {
            save();
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, e, () -> "Could not write the list of refused XCP-ng teardowns");
        }
    }

    @Override
    public void save() throws IOException {
        XmlFile file = configFile();
        synchronized (SAVE_LOCK) {
            synchronized (this) {
                file.write(this);
            }
        }
        SaveableListener.fireOnChange(this, file);
    }

    private synchronized void load() {
        XmlFile file = configFile();
        if (file.exists()) {
            try {
                file.unmarshal(this);
            } catch (IOException e) {
                LOGGER.log(
                        Level.WARNING, e, () -> "Could not read the list of refused XCP-ng teardowns; starting empty");
            }
        }
        List<Refused> loaded = new ArrayList<>();
        if (refused != null) {
            refused.stream()
                    .filter(Objects::nonNull)
                    .filter(Refused::isComplete)
                    .forEach(loaded::add);
        }
        refused = loaded;
    }

    private static XmlFile configFile() {
        return new XmlFile(
                Jenkins.XSTREAM,
                new File(Jenkins.get().getRootDir(), XcpngRefusedTeardownMonitor.class.getName() + ".xml"));
    }

    /** One refused teardown: what the node claimed, as it claimed it. None of it has been checked against the pool. */
    public static final class Refused {
        private final String nodeName;
        private final String vmRef;
        private final String cloudName;
        private final boolean storeUnreadable;
        private final long refusedAt;

        Refused(String nodeName, String vmRef, String cloudName, boolean storeUnreadable, long refusedAt) {
            this.nodeName = nodeName;
            this.vmRef = vmRef;
            this.cloudName = cloudName;
            this.storeUnreadable = storeUnreadable;
            this.refusedAt = refusedAt;
        }

        @NonNull
        public String getNodeName() {
            return nodeName;
        }

        @NonNull
        public String getVmRef() {
            return vmRef;
        }

        @CheckForNull
        public String getCloudName() {
            return cloudName;
        }

        /**
         * The cloud name to put in the reaper command, or null to show none. The claimed name is the node's, which
         * is exactly what cannot be trusted here, and the view prints it inside a command an administrator is told
         * to copy into a shell. So only a name that is exactly a cloud configured on this controller, which an
         * administrator chose, is offered as a command; anything else is shown as data only.
         */
        @CheckForNull
        public String getReaperCloud() {
            return cloudName != null && Jenkins.get().clouds.getByName(cloudName) instanceof XcpngCloud
                    ? cloudName
                    : null;
        }

        /**
         * The reaper dry run for this row's cloud, or null when {@link #getReaperCloud} offers none. The name is
         * single-quoted for a POSIX shell and passed as {@code --cloud=}, so neither a space, a metacharacter nor a
         * leading dash in an administrator's cloud name can change what the command does.
         */
        @CheckForNull
        public String getReaperCommand() {
            String cloud = getReaperCloud();
            return cloud == null ? null : "python3 tools/reaper.py --cloud=" + shellQuote(cloud);
        }

        static String shellQuote(String s) {
            return "'" + s.replace("'", "'\\''") + "'";
        }

        public boolean isStoreUnreadable() {
            return storeUnreadable;
        }

        public long getRefusedAt() {
            return refusedAt;
        }

        private boolean isComplete() {
            return nodeName != null && vmRef != null;
        }

        private boolean sameVm(Refused other) {
            return nodeName.equals(other.nodeName) && vmRef.equals(other.vmRef);
        }
    }
}

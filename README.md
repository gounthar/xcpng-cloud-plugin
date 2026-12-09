# XCP-ng Cloud

A Jenkins [Cloud](https://www.jenkins.io/doc/book/using/using-agents/) plugin that provisions
ephemeral build agents on an [XCP-ng](https://xcp-ng.org/) pool, through the
[Xen Orchestra](https://xen-orchestra.com/) appliance in front of it. When the build queue needs
capacity, the plugin fast-clones a golden-image VM, the agent connects back to the controller,
one build runs on a pristine machine, and the VM and its disks are destroyed when it goes idle.

## Why this exists

XCP-ng users already have a declarative provisioning path through
[Terraform](https://registry.terraform.io/providers/vatesfr/xenorchestra/latest). Terraform
describes a desired state and reconciles to it. It cannot watch a Jenkins build queue, scale agents
to match the pending workload, and tear them down when the work drains. That feedback loop, from
queue depth to running VMs and back to zero, is what a Jenkins `Cloud` plugin does and what a
desired-state tool structurally cannot. This plugin fills that one gap.

## Status

This is an early spike, developed and proven against a single-host lab pool. The full loop works
end to end: `provision()` clones the golden image, seeds the agent secret over xenstore, the agent
boots and connects over an inbound WebSocket, a build runs, and the VM is reaped with its disks.
Provisioning is reported to the [cloud-stats](https://plugins.jenkins.io/cloud-stats/) plugin, and
the whole cloud can be configured through the UI or
[Configuration as Code](https://plugins.jenkins.io/configuration-as-code/).

It has not been run at scale, on multiple hosts, or against a shared production pool. Treat it as a
working proof of concept, not a supported plugin. See [Not in this version](#not-in-this-version)
for the deliberate scope cuts.

## How it works

1. A build enters the queue with a label that matches a configured template.
2. `XcpngCloud.provision()` clones the named golden image on the pool. On a file-backed storage
   repository the clone is copy-on-write and returns in under a second; no disk is copied up front.
3. Before the clone starts, the plugin writes the agent name and the JNLP connection secret into the
   VM record's `xenstore-data`, then starts it; the guest reads them at boot. This keeps the secret off any
   command line and out of the golden image, but `xenstore-data` is part of the VM record: until the
   agent connects, the secret is readable by anyone with read access to the VM record. The plugin
   removes it as soon as the agent comes online. See [Security notes](#security-notes) for the
   scoping of that window.
4. A systemd unit baked into the golden image reads the secret from xenstore and launches the
   Jenkins agent, which dials out to the controller over an inbound WebSocket. No inbound
   reachability to the agent, and no SSH credential, is required.
5. The build runs on the fresh VM. When the agent finishes its build or sits idle past the timeout,
   the VM and its disks are destroyed on a background thread.

Single-use is intentional: every build gets a clean machine, and nothing survives between builds.

Agents serve only builds whose label expression matches their template's labels. A build with no label
expression is never routed here, and never causes a clone: these VMs are single-use, so an unlabeled
job landing on one would consume and destroy it, and a warm spare taken that way sends the labeled
build it was held for back to a cold clone. That is also why a template must carry at least one label
— a template with none could never be reached at all.

Each agent therefore runs exactly one executor, and this is not configurable. A second executor would
put two builds on one VM, and the reap fires when a build completes, so the first to finish would
destroy the VM under the other. Scale throughput with `maxInstances` (more clones), not with executors
per clone.

### When provisioning starts

A clone is requested as soon as a build is waiting for one of the cloud's labels and nothing can take
it: no free executor, no agent already booting for it, no clone already planned. Jenkins' default
provisioning waits instead. It averages the queue length and the free executors over time, in the hope
that a busy executor frees up first, and only asks a cloud for a node once the averaged demand crosses a
threshold. It skips that wait when a label has no executors at all, so the first build is served at
once, but a build queued behind one that is already running can wait well over a minute. Here that bet
never pays off, because an agent that is running a build is single-use and will never take the next one.

An agent that is still booting counts as capacity, warm spares included, whichever cloud it belongs to.
A build that arrives while one is booting for its template gets its own clone only if there are more
waiting builds than booting agents. Every clone still counts against `maxInstances`; once the cloud is at
its cap, a waiting build is served when a slot frees up.

An agent running its build refuses new work at once, so it is never counted as a free executor. An agent
reloaded after a controller restart is told to refuse new work at its first retention check, which can
come up to 60 seconds after startup (the default interval). Until then it can still take a queued build.
An idle reloaded agent keeps its `maxInstances` slot until that check reclaims it.

If a label is also served by another kind of cloud, the XCP-ng cloud is asked first, whatever the order
of the clouds in the configuration, and the other cloud only gets the builds XCP-ng cannot cover, for
example once it is at `maxInstances`.

To go back to Jenkins' default behaviour, start the controller with
`-Dio.jenkins.plugins.xcpng.XcpngNoDelayProvisionerStrategy.disabled=true`. The property is read on every
provisioning round, so setting it from the script console also takes effect without a restart:

```groovy
System.setProperty('io.jenkins.plugins.xcpng.XcpngNoDelayProvisionerStrategy.disabled', 'true')
```

### Warm pool

A template with a **Warm pool size** above 0 keeps that many pre-booted, idle agents ready, so a queued
build lands on a live executor instead of waiting for a cold clone. Without a spare, a waiting build still gets
its clone straight away (see [When provisioning starts](#when-provisioning-starts)), so what a spare saves
is the time the clone takes to boot and connect. A build that arrives while a spare is still booting waits
for that spare rather than getting a second clone. A background task reconciles the pool
roughly once a minute, so a spare appears up to a minute after you save the configuration, and after a
spare is consumed by a build its replacement is cloned within about a minute. Warm agents are still
single-use and count against `maxInstances`. A spare that boots but never connects is still reclaimed by
the idle timeout.

The "warm" marker is intentionally not persisted, so a controller restart costs every existing spare its
exemption. That churn is deliberate: it guarantees a VM that has already run a build can never be revived
as a spare. Every agent the controller reloads, spare or not, is therefore reclaimed at its first
retention check instead of being kept: from that check on it refuses new work, and if it is idle its VM
is destroyed. A build from the restored queue that reached it first keeps it, and the agent is destroyed
when that build completes. The maintainer clones replacement spares on its first pass, about 10 seconds
after startup, and again as soon as a reclaimed agent frees a slot. The old agent counts against
`maxInstances` until it is gone, so a cloud at its cap waits for it instead of going over, and a cloud
with room can briefly hold both.

Measured on the lab pool across four restarts (#115): the reloaded agent reappeared 12 to 15 s after the
restart, and its VM was destroyed 3 to 5 s after that. The retention check can come later than that, up to
a minute after startup at the default interval. Before #115 the same spare was kept for the whole idle
timeout, 10 min 45 s with `idleMinutes` 10.

## Requirements

- An XCP-ng pool with a **Xen Orchestra** appliance in front of it (developed against XCP-ng 8.3 and
  xo-server 5.208.3). The plugin speaks only the Xen Orchestra REST API, never XAPI directly, so a pool
  without an appliance is not supported. The appliance must route `PATCH /rest/v0/vms/{id}`, which the
  plugin uses to seed each clone. That route first shipped in Xen Orchestra 6.5.0 (xo-server 5.202.1,
  2026-05-28), so a freshly deployed appliance may need updating first. **Test connection** checks for
  it, and when it is missing says which REST API version the appliance reports and whether the appliance
  itself lacks the route or something in front of it is not forwarding it.
- A golden-image VM on that pool, prepared as described below.
- A Jenkins controller on the 2.555.x line or newer. The agent needs at least Java 21 to load
  core's class files, and must run a Java version Jenkins supports for agents: 21 or 25 today (see
  the [Java support policy](https://www.jenkins.io/doc/book/platform-information/support-policy-java/)).
  The golden image ships Temurin 25. A Java 25 agent has run a build against a Java 21
  controller once on the lab (2.580.1, a freestyle job); a controller on 21 that you would rather
  not mix with can use a 21 image (`PKR_VAR_java_major=21`).
- The Jenkins root URL (**Manage Jenkins** then **System**) must be set and reachable over HTTP(S) from
  the network the clones boot on. Agents dial out to it over an inbound WebSocket; if it is unset or
  unreachable, a clone never connects and is destroyed after the connect timeout.
- A Xen Orchestra authentication token stored in Jenkins as a **secret-text** credential. An admin
  user's token works; a dedicated user with only the permissions the plugin needs is better, see
  [A least-privilege Xen Orchestra user](#a-least-privilege-xen-orchestra-user).

## Configuration

### Through the UI

1. **Manage Jenkins** then **Clouds**, and add a new **XCP-ng Cloud**.
2. Set the **Xen Orchestra URL** to the appliance (for example `https://xo.example.com`) and select
   the secret-text **Credentials** holding its token.
3. Leave **Certificate fingerprint** empty and press **Test connection**. If the appliance's certificate
   is signed by a CA the controller already trusts, it connects and there is nothing more to do. An
   appliance still on the certificate it generated for itself is not, so the usual answer is that the
   result shows you the SHA-256 fingerprint it presented. Check it against the appliance, then paste it
   into the field. If your organisation's own CA issued the appliance's certificate, paste that CA's
   certificate into **CA certificate** instead, and the appliance stays trusted when its certificate is
   renewed. See [Security notes](#security-notes).
4. Add one or more **Templates**. Each template names a golden image, the labels its agents serve, and
   the shape of the agents cloned from it. At least one label is required, and labels are how builds
   reach these agents: give the jobs you want on XCP-ng a matching label expression.
5. Use **Test connection** to confirm the controller can authenticate against the appliance.

### A least-privilege Xen Orchestra user

The token can do whatever the user it belongs to can do, so an admin token lets the plugin reach every
VM the appliance manages. Xen Orchestra's ACL roles can do better: a user with `permission: none` and
a role holding the privileges below can run the plugin's provisioning cycle. The VM privileges can be
limited to the VMs that user created, and the right to create VMs to the pool and golden image the
plugin uses.

| Resource | Actions | Scope |
|---|---|---|
| `pool` | `read` | all |
| `pool` | `create:vm` | selector `id:<pool id>` |
| `vm-template` | `read` | all |
| `vm-template` | `instantiate` | selector `id:<template id>`, one privilege per golden image |
| `network` | `read` | all |
| `vif` | `read` | all |
| `vif` | `create` | all; only needed when a template has **Network** set |
| `vm` | `read`, `update:tags`, `update:cpus`, `update:memory`, `update:xenStoreData`, `update:memoryMin`, `start`, `shutdown:clean`, `delete` | selector `creation:user:<user id>` |

Each row is one privilege per action, created with `POST /rest/v0/acl-privileges` and a body such as:

```json
{ "action": "delete", "resource": "vm", "roleId": "<role id>", "effect": "allow",
  "selector": "creation:user:<user id>" }
```

Take the pool and template ids from the `id` field of `GET /rest/v0/pools` and
`GET /rest/v0/vm-templates`. A template's `id` is not always its UUID: on the lab appliance, a golden
image's `id` was its UUID, but a built-in template's was `<pool id>-<uuid>`.

Without those two selectors, a leaked token could still clone any template onto any pool the appliance
manages, which is enough to fill a pool's memory and storage even though it cannot touch existing VMs.

Create the user with `POST /rest/v0/users` (`"permission": "none"`), the role with
`POST /rest/v0/acl-roles`, attach one to the other with `PUT /rest/v0/acl-roles/<role id>/users/<user id>`,
and add the privileges as that admin. The token has to be minted by the user itself, logged in with its
own password: `POST /rest/v0/users/<user id>/authentication_tokens`.

**Tokens expire, and nothing warns you.** Read in Xen Orchestra's source, not measured: a token minted
without `expiresIn` lasts the appliance's `defaultTokenValidity` (30 days in the shipped configuration),
`expiresIn` may ask for up to `maxTokenValidity` (half a year), both are appliance settings, and using
a token does not extend it. So mint the plugin's token on purpose, for example with
`{"client": {"id": "jenkins-xcpng-cloud"}, "expiresIn": "0.5 year"}`, and note when it runs out.
Posting the same body again while the token is still valid extends that same token, so the Jenkins
credential does not have to change. An expired token stops provisioning, and also teardown: a VM the
plugin cannot delete goes on the cloud's leaked-VM list, which is retried every minute, so it is
reclaimed once a valid token is back, but it holds memory and storage until then.

What this does and does not cover:

- **Measured** on the lab appliance (Xen Orchestra REST API 0.40.2, 2026-10-04). A replay of the
  plugin's calls as such a user, run twice: it cloned the golden image, seeded, started, shut down and
  destroyed the clone. With the selectors in place it listed none of the other VMs; tagging a VM it had
  not created was refused with `403 not enough privileges`, and so was creating a VM from another
  template on the same pool, or from a template on the other pool.
- **Measured with the plugin itself**, once, with the lab controller's cloud pointed at such a user's
  token: **Test connection** passed, a build ran on an agent cloned for it and the VM was destroyed
  afterwards, and a warm spare was cloned, came online and was destroyed when the pool was set back to
  zero. Nothing was left in the leaked-VM list.
- **The Network field** needs `vif:create` on top. Measured in the replay: the create call is refused
  without it, and with it the clone came up with a single network card, on the chosen network. The
  plugin itself was not run with **Network** set.
- **The three `read` privileges never show up as a refusal.** Listing pools, templates or networks
  without them answers with an empty list, so the plugin reports the template or network as not found
  rather than as a permission problem. Check them first when a dedicated user cannot find a template
  that an admin can.
- **Xen Orchestra edition**, read in the appliance's source rather than measured: an XOA appliance
  needs the Essential+, Pro or Enterprise bundle to create ACL roles (Essential and X1 are refused), and
  Xen Orchestra built from sources has no such check. Creating roles worked on the lab appliance.
- The selector matches the user recorded in the VM's `creation` field, which Xen Orchestra set to the
  creating user on every clone in that run. Going by the appliance's source, a VM created by any other
  user carries that user instead, and falls outside the selector.

**Switching an existing cloud to such a user can strand its running agents.** Their VMs were created
by the previous user, so the selector puts them outside the new one's reach. Each agent keeps the
credential ID it was provisioned with and looks the token up at teardown, which gives two outcomes:

- Store the new user's token as a **new** credential and point the cloud at it, keeping the old
  credential until the old agents are gone. They tear down with the token that created them.
- Replace the token **inside** the existing credential, or delete the old credential early, and every
  running agent, warm spares included, is refused at teardown; its VM and disks stay behind.
  `tools/reaper.py` works on the pool directly over XAPI rather than through Xen Orchestra, so it can
  still remove them.

This follows from the snapshot and the selector; neither path has been tried. The same applies when
one scoped user is later replaced by another.

### Upgrading from a release that spoke XAPI

Earlier releases could talk to a pool master directly over XAPI, and that was the default. **This
release removed the XAPI backend.** A cloud configured for it, including one saved before the backend
field existed, still loads with its settings intact, but it provisions nothing, keeps no warm pool,
and says why on its configuration page and in a banner under **Manage Jenkins**. To move it:

1. Open the cloud. Set **Xen Orchestra URL** to the appliance in front of the same pool.
2. Select a secret-text credential holding a Xen Orchestra token. The username/password credential it
   used before cannot authenticate against the appliance.
3. Press **Test connection** and pin the appliance's certificate if it asks.
4. Save. Saving is what moves the cloud to Xen Orchestra; nothing is migrated behind your back.

**Drain XAPI-provisioned agents before upgrading.** An agent provisioned over XAPI keeps the
connection it was provisioned with, and this release cannot open it. An agent still running at the
upgrade is torn down during startup, its VM is left running on the pool, and about ten seconds later
the plugin stops tracking it, so neither the banner nor the node list mentions it. If you could not
drain, find such VMs with a dry run of `tools/reaper.py`, which selects on the `xcpng-cloud` owner
marker without needing Jenkins.

The full procedure, including backup, rollback and the reaper commands, is in
[docs/upgrading-from-xapi.md](docs/upgrading-from-xapi.md).

Under configuration as code, point `poolUrl` and `credentialsId` at the appliance and its token, and
delete `backend: XAPI` if the document has it. A document written for XAPI usually names no backend at
all, since XAPI was the default, so after the upgrade its cloud comes up as Xen Orchestra while still
selecting the old username/password credential. The plugin treats that the same way: Xen Orchestra
cannot use a username and password, so such a cloud is listed in the banner and provisions nothing
until the document is fixed.

### Through Configuration as Code

Every field binds reflectively, so the plugin needs no extra glue for JCasC. A minimal
configuration:

```yaml
jenkins:
  clouds:
    - xcpng:
        name: "xcpng-lab"
        poolUrl: "https://xo.example.com"
        credentialsId: "xo-token"
        certificateFingerprint: ""
        maxInstances: 3
        idleMinutes: 10
        templates:
          - templateName: "jenkins-agent-debian13"
            labelString: "xcpng-linux"
            numCpus: 4
            memoryMb: 8192
            sshAuthorizedKey: "ssh-ed25519 AAAA...replace-with-your-public-key you@example"
```

**Upgrading from a version with "Trust self-signed certificate":** that option is gone, and there is
no automatic replacement for it. A cloud carrying it and no fingerprint logs a warning naming the
cloud at startup and then fails to connect, so provisioning stops until its fingerprint is set. That
is deliberate rather than a migration oversight: the old setting accepted any certificate from any
host, and silently carrying that forward would have preserved the exact weakness this replaces.

How to repair it depends on where the cloud is configured, and doing it in the wrong place does not
stick:

- **Configured through the UI:** open the cloud, press **Test connection**, and save the fingerprint
  it reports.
- **Configured as code:** replace `trustSelfSigned` with `certificateFingerprint` in the YAML. The
  retired key is still accepted so the document keeps loading, but it does nothing, and an edit made
  through the UI would be overwritten on the next reload.

Leave `certificateFingerprint` empty when the certificate chains to a CA the controller trusts.
Otherwise set it to the SHA-256 fingerprint of the appliance's certificate; **Test connection**
reports whatever the appliance actually presented. Colons are optional and case does not matter.

For an appliance whose certificate comes from your own CA, set `caCertificates` to that CA's PEM
certificate instead, as a block scalar (`caCertificates: |`). Set one of the two, never both: a cloud
with both refuses to connect. See [Security notes](#security-notes).

The `backend` key is optional and defaults to `XO`, the only value that works. It exists so a document
exported from an older release still loads; see
[Upgrading from a release that spoke XAPI](#upgrading-from-a-release-that-spoke-xapi).

The exported configuration never contains the token; it holds only the credential ID, which the
controller resolves at the point of use.

### Configuration reference

Cloud fields:

| Field | Symbol | Description |
| --- | --- | --- |
| Name | `name` | Display name for this cloud. |
| Xen Orchestra URL | `poolUrl` | Base URL of the Xen Orchestra appliance, for example `https://xo.example.com`. Must be https; see [Security notes](#security-notes) for the lab exception. The symbol keeps its old name so existing configurations bind. Do not embed credentials in the URL. |
| Credentials | `credentialsId` | ID of a secret-text credential holding a Xen Orchestra authentication token. |
| Certificate fingerprint | `certificateFingerprint` | SHA-256 fingerprint of the certificate the appliance is expected to present, with or without colons. Empty means ordinary verification against the controller's JVM trust store, which is right for a CA-signed certificate; an appliance on its self-generated certificate needs its fingerprint here. Once set, only that exact certificate is accepted. |
| CA certificate | `caCertificates` | Optional. PEM certificate of the CA that issued the appliance's certificate; several blocks trust several CAs. The appliance is accepted when its certificate chains to one of them and names the host in the URL, and only these CAs are trusted for this cloud, not the JVM's. Survives the appliance's certificate being renewed. Each block must be a CA certificate, and the form refuses a private key. An alternative to the fingerprint: set one or the other. |
| Backend | `backend` | Optional, and `XO` is the only value that works; it defaults to that. `XAPI` still loads, so a document from an older release does not fail, but a cloud carrying it provisions nothing. |
| Max instances | `maxInstances` | Upper bound on agents this cloud provisions at once. |
| Idle minutes | `idleMinutes` | Minutes before an agent that has not completed a build is reclaimed. Optional; defaults to 10. A build normally reaps its agent on completion (single-use), so this covers the clones that never get that far: one that connects but is never given work, and one that stopped connecting. The clock starts when the agent connects, and an agent still booting is left to the launcher, which gives up on it after 5 minutes offline; so the value does not need to exceed boot time. A launch still running after the larger of this value and 60 minutes is reclaimed anyway. A non-positive value is clamped to the default. Does not apply to online warm-pool spares that have not yet run a build; those are held ready regardless (see [How it works](#how-it-works)). |
| Templates | `templates` | One or more agent templates (see below). |

Template fields:

| Field | Symbol | Description |
| --- | --- | --- |
| Template name | `templateName` | Name of the golden-image VM or template on the pool to clone. |
| Network | `networkName` | Optional. Name of the network each clone's interface is connected to, looked up in the template's own pool, so one name works on every pool the golden image is copied to. Blank keeps the template's own network. Selects an existing network; it does not create one or add a VLAN tag. The template must have at most one network interface. The configuration page checks the name against the template's pool when Xen Orchestra answers. Changing it replaces the warm-pool spares built on the old network. Needs the Xen Orchestra token to be allowed to create VIFs when the network differs from the template's. |
| Labels | `labelString` | Space-separated labels the agents cloned from this template will carry. A build is matched to this template when its label expression is satisfied by them. Required: agents are exclusive to their labels, so a template without any is unreachable. |
| vCPUs | `numCpus` | Virtual CPUs for the cloned VM. Defaults to 2. |
| Memory (MiB) | `memoryMb` | Memory for the cloned VM in mebibytes (MiB). Defaults to 2048. |
| Warm pool size | `minInstances` | Pre-booted idle agents of this template to keep hot, so a queued build connects to a ready executor instead of waiting for a cold clone. Defaults to 0 (off). Warm agents are still single-use (one build each) and count against `maxInstances`. See [Warm pool](#warm-pool). |
| SSH authorized key | `sshAuthorizedKey` | A public key seeded into the clone over xenstore. Paste a public key only; a pasted private key is rejected. |

System property:

| Property | Description |
| --- | --- |
| `io.jenkins.plugins.xcpng.XcpngNoDelayProvisionerStrategy.disabled` | `true` goes back to Jenkins' default provisioning, which waits for its load averages before requesting a clone. Defaults to `false`. See [When provisioning starts](#when-provisioning-starts). |

## Preparing a golden image

The plugin clones an existing VM or template on the pool. That image must be able to run a Jenkins
agent on first boot with no manual steps. It needs, at minimum:

- The XCP-ng guest tools, so the guest can read xenstore.
- Java 21 or 25, the versions Jenkins supports. The recipe installs Temurin 25; `JAVA_MAJOR=21`
  (or `PKR_VAR_java_major=21` for a Packer build) installs 21 for a controller that stays on 21.
- A systemd unit that reads the agent name and secret from xenstore and launches the agent over an
  inbound WebSocket.

The `image/` directory holds the recipe used for the lab image: `image/provision.sh` installs and
enables the units, and `image/xcpng-jenkins-agent.pkr.hcl` is a Packer template for building the
image from scratch. Adapt these to your own distribution. The image is controller-agnostic by design,
which is a feature: the launcher reads the controller URL, agent name, and secret per clone from
xenstore at boot, so one golden image serves any controller and there is nothing controller-specific to
bake in.

[`docs/golden-image.md`](docs/golden-image.md) is the authoritative guide, with the full requirements
table, the Packer workflow and its honest status, and the produced template name
(`jenkins-agent-debian13`, matching the Configuration as Code example above).

## Security notes

- **Credentials are never stored in the plugin configuration.** Only the credential ID is persisted;
  the token is resolved from the Jenkins credentials store when a connection is opened.
- **The owner marker is a convention, not an authorisation boundary.** The plugin tags each clone
  it sets up with the `xcpng-cloud` owner tag. (A clone whose create call is refused while still in
  flight can be left untagged; the error says so and names the VM, which then has to be removed by
  hand.) The plugin destroys only the VMs it recorded creating, and `tools/reaper.py` selects on the
  tag. Both decide what this project's own code chooses to touch,
  not what the token can reach: the token can do whatever the Xen Orchestra user it belongs to can do,
  and nothing in the plugin narrows that. An admin token, or a user granted VM privileges without a
  selector, reaches every VM the appliance manages. Keep that in mind before pointing the plugin at a
  pool that also runs production VMs. Xen Orchestra itself can enforce the boundary the marker cannot:
  an ACL privilege selector can confine a dedicated user to the VMs it created. The permissions the
  plugin needs, and how to scope them, are tracked in #136.
- **The JNLP secret is delivered through the VM record's `xenstore-data`.** It is not hidden from the
  pool: until the agent connects, anyone with read access to the VM record (an XAPI read-only role, a
  Xen Orchestra user who can see the VM, a metadata export or a backup) can read it through `xe vm-param-get param-name=xenstore-data` or the
  XO advanced tab. The plugin scrubs the secret from the VM record the moment the agent comes online,
  so the exposure runs from just before the VM starts until the agent connects (seconds on the lab
  pool), not the life of the build. The secret is an HMAC bound to a single node name on a short-lived, single-use VM, so reading
  it in that window lets an attacker impersonate that one agent, not the controller. The optional SSH
  key is seeded the same way and is not scrubbed; because it is a public key, its presence in the VM
  record is not a secret disclosure.
- **The appliance's certificate is trusted by the JVM, pinned by fingerprint, or issued by a CA you
  configure on the cloud.** There is no
  setting that accepts an unrecognised certificate, because every request over that connection carries
  the token. A pinned connection succeeds only against the exact certificate whose fingerprint
  was confirmed, and it does not also require that certificate to name the host being dialled: the
  certificate a Xen Orchestra appliance generates for itself names no host at all, and pinning is how
  such a certificate is trusted. Without a pin, the JVM trust store and the ordinary hostname check
  both apply. If the appliance's certificate is later replaced, connections fail until an administrator
  confirms the new fingerprint — that failure is the feature, since a replaced certificate is either
  routine maintenance or an interception and only a human can tell which. With **CA certificate** set,
  the certificate must chain to one of those CAs and name the host, and the JVM's own CAs are not
  consulted; a renewed certificate from the same CA is accepted without any change, which is the
  reason to prefer it over a fingerprint when you run a CA.
- **A plain `http://` Xen Orchestra URL is refused.** The form rejects one, and since #309 so does the
  plugin when it opens a connection, so a URL written by Configuration as Code or into `config.xml`
  by hand provisions nothing and names the URL in the error. Over http the token travels in cleartext
  on every request. For a lab appliance with no certificate, start the controller with
  `-Dio.jenkins.plugins.xcpng.client.XoRestClient.allowHttp=true`; the plugin then connects and logs a
  warning each time. Before #309 such a URL only produced the warning, so check `poolUrl` before
  upgrading a controller configured outside the form.
- **Reading a fingerprint does not trust it.** `Test connection` inspects the certificate an unknown
  appliance presents and then refuses the connection, so the token is never offered to a host nobody
  has confirmed. Check the fingerprint it reports against the appliance before pasting it in.
- **Only public SSH keys belong in `sshAuthorizedKey`.** The field seeds a public key into each
  clone; the form rejects anything that looks like a private key. The private half must never reach
  an agent.
- **`Test connection` requires the overall administer permission**, so a lower-privileged user
  cannot use it to probe arbitrary hosts.

## Troubleshooting

**An agent is provisioned but never connects.** This is the most common first-run failure, and the VM
is destroyed after the connect timeout (five minutes), so the evidence is gone unless you look while it
is up.

- Confirm the Jenkins root URL is set (**Manage Jenkins** then **System**) and is reachable over
  HTTP(S) from the network the clone booted on. The launcher fetches `agent.jar` from that URL and
  opens the WebSocket back to it; if it is unset or wrong, the clone boots, finds no controller, and is
  reaped.
- On the clone, check the launcher: `journalctl -u jenkins-agent`. The unit reads the agent name and
  secret from xenstore and starts the agent; its log shows whether it got them and what the connection
  attempt did.
- If the agent logs `Connected` and then drops into a silent reconnect loop, suspect the agent's Java:
  an agent JRE older than 21 cannot load core's class files. It throws
  `UnsupportedClassVersionError` and the agent never stays up, without ever reporting a useful
  offline cause in the UI.
- **If the clone has no address at all, none of the above is reachable** and there is nothing to read
  with `journalctl`, because you cannot log in. Check `networks` on the VM record
  (`xe vm-param-get uuid=<vm> param-name=networks`, or the guest metrics in Xen Orchestra). An empty
  `networks={}` while the guest tools report `PV_drivers_detected: True` and `live: True` means the
  guest booted, the tools are running over xenstore, and the interface never came up. Confirm from
  dom0 with `tcpdump -i vifN.0 -e 'ether src <clone MAC>'`: no packets at all, not even a DHCP
  `DISCOVER`, points at the image rather than at the network. The usual cause is a network config in
  the image pinned to a MAC, which `VM.clone` regenerates; see
  [`docs/golden-image.md`](docs/golden-image.md).

**A build never starts and agents are provisioned in a loop.** Check the Jenkins log for `Launch of
agent ... failed` caused by `did not come online within 300000 ms`. The launcher waits 5 minutes for a clone
to connect and then destroys it, node included, so a template that boots slower than that or never dials
back (no controller root URL, a guest with no network) loops. Earlier releases also looped when
`idleMinutes` was shorter than boot time, by reclaiming agents mid-boot; the idle timeout no longer applies
to an agent that has not connected yet.

**A build waits in the queue and no agent is requested.** Check, in order: that the build's label
expression matches a template's labels; that the cloud is not already at `maxInstances` (a reloaded agent
holds its slot until the next retention check); and that
`io.jenkins.plugins.xcpng.XcpngNoDelayProvisionerStrategy.disabled` is not set. To see each provisioning
decision, add a logger for `io.jenkins.plugins.xcpng.XcpngNoDelayProvisionerStrategy` at `FINE` under
**Manage Jenkins** then **System Log**; each round in which a build waits with no free executor logs the
number of waiting builds and what was planned for them.

**After a downgrade and upgrade, agents are refused at launch and their VMs are left on teardown.** The
plugin keeps a record of the agents it built, in `io.jenkins.plugins.xcpng.XcpngIssuedAgentStore.xml`
under `JENKINS_HOME`, and refuses any XCP-ng agent that is not in it: the agent is not launched, and its
teardown leaves the pool alone and lists the agent on the refused-teardown banner described below. A release without that
record writes agents into the node list but not into the record, so after downgrading and upgrading again
those agents are refused. The same happens to every existing agent if the record file cannot be read,
which is logged at SEVERE. Once you have checked that the XCP-ng agent definitions under `nodes/` are
ones this controller created, start Jenkins once with
`-Dio.jenkins.plugins.xcpng.XcpngIssuedAgentStore.reseed=true`, then remove it. That start records every
XCP-ng agent on disk that has no record, and logs how many at WARNING. It changes no record that already
exists, so an agent whose definition was edited after the plugin created it stays refused. If you would
rather not trust the definitions, leave the property unset, find those VMs with a dry run of
`python3 tools/reaper.py` once their agents are gone, and reclaim them with its `--apply` procedure (see Known limitations below).

**A banner lists agents whose teardown was refused because the plugin did not issue them.** The plugin
keeps a record of the connection details and VM it gave each agent, and an agent that no longer matches it
(a `config.xml` edited or copied by hand, a node restored from another controller's backup, or every agent
when that record could not be read at startup) is never given a session to the pool. Its teardown destroys
nothing, and the banner under **Manage Jenkins** names the node, the VM it claimed and its cloud. None of
that has been checked against the pool, and nothing on the list is ever deleted automatically. Find the
plugin's VMs by owner marker with a dry run of `python3 tools/reaper.py --cloud=<cloud>`, reclaim the ones that
belong to no running agent, then press **Forget** on the row.

## Known limitations

- **Teardown trusts XAPI's `power_state` unless the agent is still connected.** The plugin destroys a
  VM with Xen Orchestra's `DELETE /rest/v0/vms/{id}`, which shuts the domain down only if XAPI does not
  already report it `Halted` (`@xen-orchestra/xapi/vm.mjs`, read at `master` on 2026-10-01), then
  destroys the VM and its disks. XAPI has twice been seen on the lab pool reporting `Halted` (with
  `domid -1`) for a domain still running on dom0; the second time, the record corrected itself within
  about 30 seconds. Trusting that record skips the shutdown and destroys a live domain's disk. When the
  agent's channel is still open at teardown, the plugin takes that as evidence the VM is running: if the
  pool reports `Halted` anyway, it re-reads every 5 seconds for up to a minute, and if the record never
  agrees it does not send the delete, logs the VM at SEVERE and records it as leaked. The leaked-VM
  sweep retries the destroy on its next pass, which can be anywhere from at once to a minute later, and
  without this check, since the node and its channel are gone by then; the minute of re-reads is the
  only hold that is guaranteed. An agent that was not connected gives no such evidence, so its VM is
  destroyed on XAPI's word as before. The root cause and frequency are unknown. The operator-side safety net is
  `tools/reaper.py --dom0-check`, which reads `xl list` directly from the dom0 of every host in the pool
  and refuses to reap any VM that XAPI reports `Halted` while Xen still has a live domain for it; run it
  before and after a batch of provisioning on a shared pool. It connects as root over ssh and refuses a
  host whose key is not in your `known_hosts`, so ssh to each host once first and check the fingerprint.

- **Deleting a cloud whose credential is also gone leaves its VMs to the reaper.** An agent snapshots
  its cloud's appliance URL, credential ID and TLS-trust setting when it is provisioned, so deleting or
  renaming a cloud while its agents run no longer strands their VMs: teardown resolves the credential
  from the store and destroys the VM anyway. A destroy that fails then, because the appliance is
  unreachable for instance, is kept on the leaked-VM list under the removed cloud's name and retried
  every minute over the agent's own connection details. Two cases still cannot be recovered
  automatically, and both are logged at SEVERE with the VM reference. If the referenced credential has
  itself been deleted, the retry cannot connect and gives up, except on a VM listed as held (one the
  plugin refused to destroy because it may still be running): that entry stays listed, and it stays even
  after the VM is removed by hand, since nothing can reach the pool to see that it is gone. And an agent
  provisioned by a version of the plugin older than the snapshot reloads with no connection details at
  all. In both cases
  `tools/reaper.py` is the recovery path: it selects on the
  `xcpng-cloud` owner marker stamped into each clone, so it finds these VMs without needing Jenkins to
  still know about them. The marker is on every live agent and warm spare too, so `--apply` refuses to
  run until it is given the controller's node list with `--keep-nodes`, whose VMs it keeps, or told
  with `--include-live` that none is to be kept. The list is a snapshot: an agent the controller
  adds after it was taken can be reaped, so pipe it straight in and run while the cloud is not
  provisioning. A saved list file older than 5 minutes is refused (`--keep-nodes-max-age`).

## Not in this version

Deliberately out of scope for the spike: multiple templates matched by a single build, Windows
agents, pinning agents to specific hosts, per-label instance accounting, and controller-initiated
SSH launching. These are cuts, not dead ends.

## Building and testing

```sh
mvn -B -ntp verify
```

`verify` compiles the plugin, runs the test suite, runs SpotBugs, and packages the `.hpi`. The
tests use an in-memory fake of the hypervisor client and recorded Xen Orchestra responses, so they
need no live appliance. To run a local Jenkins with the plugin loaded:

```sh
mvn hpi:run
```

Jenkins is then available at `http://localhost:8080/jenkins`. That binds loopback. To exercise
provisioning you need the controller reachable from the VM, since the agent connects inbound, so
add `-Dhost=0.0.0.0` — bearing in mind a development Jenkins has no authentication in front of it.

## Dependency updates

[Dependabot](.github/dependabot.yml) owns everything it can read: `pom.xml`, and the `uses:` lines
in the workflows. Two versions have no manifest behind them — the Packer and actionlint releases
that [`ci.yml`](.github/workflows/ci.yml) downloads in `run:` steps, and the builder plugin pinned
inside the Packer template. Those are bumped weekly by
[updatecli](.github/workflows/updatecli.yaml), which opens a pull request per manifest in
[`updatecli/updatecli.d/`](updatecli/updatecli.d).

**updatecli needs a repository secret named `UPDATECLI_TOKEN`, and fails with a named error
without one.** The built-in `GITHUB_TOKEN` cannot do the job: it is a GitHub App installation
token, and GitHub refuses any push from one that touches `.github/workflows/`, which is where
`PACKER_VERSION` and `ACTIONLINT_VERSION` live. No workflow `permissions:` setting changes that —
there is no `workflows` scope to grant, and `contents: write` does not cover workflow files.

Create it as a classic personal access token with the `repo` and `workflow` scopes, or a
fine-grained token with Contents, Pull requests, and Workflows all set to read and write. Give it
the shortest expiry you are willing to renew: it can rewrite this repository's CI, which is the
most valuable thing in it.

Two consequences of using a token that belongs to a person rather than to the Actions app. Its
pull requests do trigger CI, where `GITHUB_TOKEN` ones would arrive unchecked. And the pushes are
attributed to the token's owner, while the commits themselves stay authored as `GitHub Actions`
per [`updatecli/values.github-action.yaml`](updatecli/values.github-action.yaml).

Forks skip the job entirely, so a fork needs no secret and will never try to open pull requests
against this repository.

## Releases

The plugin is not in the Jenkins update centre, which only distributes plugins hosted in the
`jenkinsci` organisation. A release here is a [GitHub release](../../releases) carrying an `.hpi`.
Install it through *Manage Jenkins → Plugins → Advanced settings → Deploy Plugin*; updates are
manual, and the update centre will not offer them.

Releases are cut when the shipped `.hpi` would behave differently for someone running it — a new
capability, or a correctness fix on the provision and teardown paths. Dependency bumps and
test-only changes ride along with the next such release rather than earning one.

Mechanically, [Release Drafter](.github/release-drafter.yml) keeps a draft release open on `main`,
sorting merged pull requests into notes and deriving the next version from their labels: `major`
or `breaking`, `minor` or `enhancement`, and everything else a patch. Publishing that draft is a
human decision. Publishing creates the tag, which fires
[`release.yml`](.github/workflows/release.yml) to build the `.hpi` at exactly that version and
attach it.

If the plugin is donated to `jenkinsci`, this is replaced by
[JEP-229 continuous delivery](https://www.jenkins.io/redirect/continuous-delivery-of-plugins): a
`cd.yaml` calling `jenkins-infra/github-reusable-workflows`, which publishes to
`repo.jenkins-ci.org` and needs organisation secrets. It reads the same labels, so only the
publishing half changes. The `.mvn/` incrementals wiring that donation requires is already here.

## Contributing

Reports from a pool that does not look like the single-host lab this was written against are the
most useful thing anyone can send. [`CONTRIBUTING.md`](CONTRIBUTING.md) covers the build (JDK 21
or 25, spotless enforced), how the tests avoid needing a hypervisor, the design constraints worth
arguing about before writing code, and what a pull request is expected to say about testing.
[`SECURITY.md`](SECURITY.md) covers vulnerability reporting and what is already known.
Participation is governed by the [Jenkins Code of Conduct](CODE_OF_CONDUCT.md).

## License

MIT. See [`LICENSE`](LICENSE); it is also declared in `pom.xml`.

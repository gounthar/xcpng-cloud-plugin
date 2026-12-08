package io.jenkins.plugins.xcpng.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;

/**
 * {@link HypervisorClient} over Xen Orchestra's REST API, the plugin's only backend since #89 removed the
 * XAPI client it was first written beside.
 *
 * <p>What changed relative to the XAPI backend, all of it measured on the lab appliance or read from
 * {@code vatesfr/xen-orchestra} rather than assumed:
 *
 * <ul>
 *   <li><b>Never pass {@code vifs} without a {@code device}.</b> {@code create_vm} over REST inherits the
 *       template's VIFs, and an entry with no device is <em>additive</em>: handing the route the template's
 *       own network produced a clone with two NICs rather than an error. An entry naming a device the clone
 *       already has replaces that NIC instead (xo-server's {@code createVm}, #8137), which is how
 *       {@link ProvisionSpec#networkName()} recables a clone; measured both ways on the lab appliance for
 *       #243. (JSON-RPC {@code vm.create} is the opposite and needs them passed, which is exactly the code
 *       that gets broken by porting a call from one to the other.) A VIF-less clone is the worst shape this
 *       project knows, because it boots: guest tools report healthy on every field and the only one
 *       telling the truth is the address that never arrives.
 *   <li><b>The owner marker is a tag.</b> {@code XoVm} carries no {@code other_config} and neither does
 *       the PATCH body type, so {@link OwnerMarker#OWNER_KEY} has no {@code other_config} key to sit in here. The equivalent is
 *       {@code PUT /vms/{id}/tags/{tag}}, which bottoms out on XAPI {@code add_tags}. Tags are visible in
 *       the XO UI where {@code other_config} effectively is not, so an operator will see
 *       {@code xcpng-cloud:<cloud>} on every clone. <b>A sweep still has to read both markers</b>, because
 *       VMs the XAPI backend leaked carry only the {@code other_config} one: {@code tools/reaper.py} read
 *       only {@code other_config} until #231, and {@code tools/owner.py} now reads either.
 *   <li><b>Teardown captures no disks.</b> {@code DELETE /vms/{id}} deletes them unconditionally and
 *       offers no way to ask it not to, so the capture-before-destroy ordering this interface documents
 *       is XO's problem now rather than ours. It gets it right ({@code VM_getDisks} before
 *       {@code VM.destroy}). It also carries #48 verbatim: it gates {@code hard_shutdown} on
 *       {@code power_state !== 'Halted'}, the one field we have observed lying. Migrating does not retire
 *       that issue, it moves it into a codebase we cannot patch; the plugin's side of it is the check in
 *       {@code XcpngAgent.refuseIfHaltedWhileConnected}, which holds the delete while a connected agent's
 *       VM reads {@code Halted}.
 *   <li><b>{@code primaryIpAddress} needs a link-local filter.</b> {@code mainIpAddress} is computed for
 *       us, so the {@code guest_metrics} round trip and the stale-husk check go away -- but it can carry
 *       an address nothing can connect to. Measured n=3 and not deterministic: {@code fe80::} at 25.3s;
 *       None until 85.1s then IPv4; {@code fe80::} for about 15s then IPv4 at 85.4s. A caller taking the
 *       first non-empty value gets the link-local.
 * </ul>
 *
 * <p>Not thread-safe: one client per operation.
 */
public final class XoRestClient implements HypervisorClient, XapiEraVms {

    private static final Logger LOGGER = Logger.getLogger(XoRestClient.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String API = "/rest/v0";

    /**
     * System property that lets a plain {@code http://} base URL through (#309), for a lab appliance with no
     * certificate. Without it such a URL is refused when the client is built, before any request carries the
     * token. Read with {@link Boolean#getBoolean} on every construction, so it can be set from the script
     * console; this package does not depend on Jenkins, so not through the core {@code SystemProperties} helper.
     */
    public static final String ALLOW_HTTP_PROPERTY = XoRestClient.class.getName() + ".allowHttp";

    /** A VM id no VM can have, so {@link #probePatchRoute()} can address the route and touch nothing. */
    static final String PROBE_ID = "00000000-0000-0000-0000-000000000000";

    /**
     * The appliance's own description of its REST API, served without a token. Its {@code info.version} is
     * the {@code @xen-orchestra/rest-api} package version, not xo-server's: no REST route reports xo-server's
     * version, only the JSON-RPC {@code system.getServerVersion}, which is reachable over a WebSocket alone
     * ({@code xo-server/src/index.mjs}, read at {@code db8fe8d47}). Measured on the lab appliance (Xen
     * Orchestra 6.8.2, xo-server 5.208.3) 2026-09-30: {@code 0.39.0}, which the release notes pair with it.
     */
    static final String SPEC_PATH = API + "/docs/swagger.json";

    /**
     * Where {@code PATCH /vms/{id}} first shipped, looked up rather than observed: vatesfr/xen-orchestra
     * #9835 ({@code 5089be9998}) is listed under Xen Orchestra 6.5.0 in its CHANGELOG, beside xo-server
     * 5.202.1 and {@code @xen-orchestra/rest-api} 0.33.0.
     */
    private static final String PATCH_FLOOR = "Xen Orchestra 6.5.0 (2026-05-28: xo-server 5.202.1, REST API 0.33.0)";

    /**
     * Reads answer in well under a second; the lifecycle verbs are minutes. Two constants rather than one
     * because a single timeout that suits both is either too short to clone or too long to notice an
     * appliance that has gone away. The long one kept the removed XAPI client's task deadline, so a slow
     * clone fails where it always has.
     */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(30);

    private static final Duration ACTION_TIMEOUT = Duration.ofMinutes(15);

    /**
     * Tag prefix stamped on every clone this plugin provisions, with the owning cloud's name after it. The
     * tag-shaped form of {@link OwnerMarker#OWNER_KEY}, and deliberately built from that constant: the
     * two markers have to be recognisable as the same thing by whatever sweeps for either.
     *
     * <p>Inheritable, exactly as the XAPI marker is: {@code VM.clone} copies {@code tags} as well as
     * {@code other_config}, so a hand-made clone of a marked agent carries this tag too. {@link
     * #SELF_TAG_PREFIX} is what separates a clone this plugin made from a copy of one.
     */
    public static final String OWNER_TAG_PREFIX = OwnerMarker.OWNER_KEY + ":";

    /**
     * Tag prefix holding the uuid of the VM the record belongs to, stamped beside the owner tag. The XO-side
     * tag-shaped form of {@link OwnerMarker#SELF_KEY}, built from that constant for the same reason, and note it
     * does not collide with {@link #OWNER_TAG_PREFIX}: {@code xcpng-cloud-uuid:} does not start with
     * {@code xcpng-cloud:}, so a sweep reading owner tags never mistakes one for the other.
     *
     * <p>Unlike the XAPI side, which wrote both keys in one {@code set_other_config}, tags go in one PUT
     * each, so a clone can exist carrying the owner tag and not yet this one. That ordering is deliberate
     * and is the safe direction: such a survivor reads as an older-plugin clone and stays reapable, whereas
     * stamping the uuid first would leave a survivor carrying neither an owner tag nor anything a sweep
     * selects on.
     */
    public static final String SELF_TAG_PREFIX = OwnerMarker.SELF_KEY + ":";

    /** Xenstore path the guest agent reads its seed from. Only {@code vm-data/*} keys reach the guest. */
    private static final String GUEST_DATA_PREFIX = "vm-data/jenkins/";

    /**
     * How many times {@code markOwner} reads the clone's tags looking for a clean set before it gives up, with
     * {@link #STRIP_POLL} between reads: about ten seconds. XO's cache showed a deleted tag for about half a
     * second on the lab appliance (one measurement, #255), and two added ones after up to 0.22 s (n=3, #357),
     * so this is generous on purpose.
     */
    static final int STRIP_READS = 20;

    static final Duration STRIP_POLL = Duration.ofMillis(500);

    /** Reads of the VM list when a create's answer was lost (#311): one minute at {@link #LEFT_BEHIND_POLL}. */
    static final int LEFT_BEHIND_READS = 12;

    static final Duration LEFT_BEHIND_POLL = Duration.ofSeconds(5);

    /**
     * The create statuses that mean XO refused the request before doing any work, so there is no clone to
     * look for: bad parameters, and no or not enough authority.
     */
    private static final Set<Integer> REFUSED_BEFORE_WORK = Set.of(400, 401, 403, 422);

    /**
     * How far before the request a found VM's XO creation date may fall: the controller's clock and the
     * appliance's are not the same clock. Generous, since the other checks carry the weight.
     */
    static final Duration CREATION_SKEW = Duration.ofMinutes(5);

    /** A wait between two reads. A seam so tests do not sleep; production is {@link Thread#sleep}. */
    @FunctionalInterface
    interface Pause {
        void pause(Duration duration) throws InterruptedException;
    }

    private final RestTransport transport;

    private final Pause pause;

    /**
     * The pool templates are resolved in, or null for every pool the token can see (#247). One appliance
     * fronts several pools, so the same image name in two of them is ambiguous unless the cloud names one.
     * Only {@link #resolveTemplate} and {@link #ping} read it: every other verb takes a handle that already
     * carries its pool.
     */
    @CheckForNull
    private final String poolId;

    /**
     * @param baseUrl base URL of the appliance, e.g. {@code https://192.168.1.5}
     * @param token XO authentication token (a credential the plugin resolves at point of use, never
     *     stored here)
     * @param trust how the appliance's certificate is verified: a pinned fingerprint, CA certificates (#172),
     *     or {@link PoolTrust#JVM_DEFAULT} for the JVM trust store.
     * @param poolId uuid of the pool to resolve templates in, or null for any pool the token can see
     * @throws HypervisorException when {@code trust} cannot be honoured, e.g. both modes set or a malformed
     *     CA certificate, or when {@code baseUrl} is plain http and {@link #ALLOW_HTTP_PROPERTY} is not set.
     */
    public XoRestClient(
            @NonNull String baseUrl, @NonNull String token, @NonNull PoolTrust trust, @CheckForNull String poolId) {
        this(new HttpRestTransport(requireHttps(baseUrl), token, trust), d -> Thread.sleep(d.toMillis()), poolId);
    }

    /**
     * Refuses a plain http base URL unless {@link #ALLOW_HTTP_PROPERTY} is set (#309).
     *
     * <p>The form validator rejects http, but it is advisory: a JCasC document or a hand-edited config.xml
     * can still persist an http base URL, and a warning in the log was all that used to stand in the way. It
     * matters more than it did for XAPI: the token is sent on every single request as a cookie, so one
     * plaintext round trip hands it over, and it does not expire on its own. Checked here, before the
     * transport exists, so no request is ever built with it.
     */
    private static String requireHttps(@NonNull String baseUrl) {
        if (!baseUrl.regionMatches(true, 0, "http://", 0, "http://".length())) {
            return baseUrl;
        }
        if (!Boolean.getBoolean(ALLOW_HTTP_PROPERTY)) {
            throw new HypervisorException("Xen Orchestra URL " + baseUrl + " uses plain http, which would send the"
                    + " authentication token in cleartext on every request. Use https://, or start the controller"
                    + " with -D" + ALLOW_HTTP_PROPERTY + "=true for a lab appliance with no certificate.");
        }
        LOGGER.warning("Xen Orchestra URL " + baseUrl + " uses plain http, allowed by " + ALLOW_HTTP_PROPERTY
                + "; the authentication token is sent in cleartext on every request, and no certificate setting"
                + " is consulted.");
        return baseUrl;
    }

    /** For tests: inject a transport that replays recorded responses. */
    XoRestClient(@NonNull RestTransport transport) {
        this(transport, d -> Thread.sleep(d.toMillis()));
    }

    /** For tests: as above, with the wait between tag reads replaced. */
    XoRestClient(@NonNull RestTransport transport, @NonNull Pause pause) {
        this(transport, pause, null);
    }

    /** For tests: as above, scoped to one pool. */
    XoRestClient(@NonNull RestTransport transport, @NonNull Pause pause, @CheckForNull String poolId) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.pause = Objects.requireNonNull(pause, "pause");
        this.poolId = poolId == null || poolId.isBlank() ? null : poolId;
    }

    // -- plumbing ---------------------------------------------------------

    /**
     * One call, with the failure envelope turned into a {@link HypervisorException} that carries XO's own
     * error code structurally.
     *
     * <p>XO's failure body is {@code {"error": <message>, "data"?: {...}, "info"?: ...}} (read from
     * {@code generic-error-handler.middleware.mts}). When the underlying failure came from XAPI rather
     * than from XO, {@code error} <em>is</em> the XAPI code -- {@code HANDLE_INVALID} and the rest -- and
     * {@code info} says so, which is what lets a caller branch on a code on this backend too.
     */
    @NonNull
    private JsonNode call(String method, String path, @CheckForNull ObjectNode body, Duration timeout) {
        RestTransport.RestResponse resp;
        try {
            resp = transport.send(method, path, body == null ? null : body.toString(), timeout);
        } catch (IOException e) {
            throw new HypervisorException(method + " " + path + ": transport error: " + e.getMessage(), e);
        }
        // Status first, body second. A failure body is not always JSON -- a reverse proxy's 502 page and a
        // login redirect's HTML both arrive here -- and parsing before branching turned those into
        // "malformed response", which reads as our bug and drops the one fact the operator needs. Only a
        // 2xx is required to be JSON.
        if (!resp.isSuccess()) {
            throw failure(method, path, resp.status(), resp.body());
        }
        refuseAsyncAccepted(method, path, resp);
        return parse(method + " " + path, resp.body());
    }

    /**
     * Refuse a 202, which is XO saying it started a task rather than doing the work.
     *
     * <p>Every lifecycle call here asks for {@code ?sync=true}, but that is a request and not a guarantee:
     * an appliance that does not know the parameter ignores it, the way any HTTP API ignores an unknown
     * query parameter, and the only runtime check of the appliance's age is {@link #probePatchRoute()},
     * which asks about a different route. {@code RestResponse.isSuccess} is {@code status / 100 == 2}, so a
     * 202 was passing as a synchronous answer.
     *
     * <p>What that costs is worth spelling out, because it is silent. {@code cloneFromTemplate} reads
     * {@code id} off the body, so a 202 carrying a <em>task</em> id makes the task id the VM ref. The
     * sizing PATCH then 404s against it, the cleanup DELETE addresses the task, and the clone that was
     * really created is left running with no owner tag and no ref recorded anywhere. The existing test
     * asserting {@code sync=true} is on the URL pins the request and says nothing about the response.
     *
     * <p>Refusing beats waiting on the task. Teaching this client XO's task-polling protocol would be a
     * second code path exercised only against appliances the backend does not claim to support, and an
     * operator is better served by being told their appliance is too old than by the plugin quietly
     * working one way here and another way there.
     */
    private static void refuseAsyncAccepted(String method, String path, RestTransport.RestResponse resp) {
        if (resp.status() != 202) {
            return;
        }
        throw asyncAccepted(method, path);
    }

    private static HypervisorException asyncAccepted(String method, String path) {
        return new HypervisorException(method + " " + path + ": the appliance answered 202 Accepted, so it started"
                + " a background task instead of doing the work. This backend asks every call for"
                + " ?sync=true and needs Xen Orchestra 6.5.0 or newer; an older appliance ignores the"
                + " parameter. Upgrade Xen Orchestra.");
    }

    @NonNull
    private JsonNode get(String path) {
        return call("GET", path, null, READ_TIMEOUT);
    }

    /**
     * A response body as JSON, or a missing node when there was no body.
     *
     * <p>A 204 carries none, and both the seed PATCH and the tag PUT answer 204, so this must not treat an
     * empty body as malformed. A bare JSON scalar ({@code 5}, {@code null}, {@code true}) is a valid
     * document and is not an object; it is returned as-is and the callers that need a field ask through
     * {@code path()}, which answers a missing node rather than throwing. Same guard {@code tools/xapi.py}
     * and {@code tools/xo_rest.py} both had to learn.
     */
    @NonNull
    private static JsonNode parse(String what, String body) {
        if (body == null || body.isBlank()) {
            return MAPPER.missingNode();
        }
        try {
            JsonNode parsed = MAPPER.readTree(body);
            return parsed == null ? MAPPER.missingNode() : parsed;
        } catch (IOException e) {
            // A proxy error page or a login redirect is HTML, not JSON. Keep the first of it in the
            // message so the operator sees what answered rather than a bare parse error.
            throw new HypervisorException(
                    what + ": malformed response: " + e.getMessage() + ": "
                            + body.substring(0, Math.min(body.length(), 200)),
                    e);
        }
    }

    /**
     * A failure envelope, or whatever the far end sent instead of one.
     *
     * <p>Takes the raw body rather than a parsed node, because the body of a failure is exactly where
     * non-JSON turns up. An unparseable one is reported as an excerpt beside the status, which is what an
     * operator needs to tell a proxy in the way from an appliance that said no.
     */
    @NonNull
    private static HypervisorException failure(String method, String path, int status, String body) {
        JsonNode payload;
        try {
            // Any valid JSON is kept, object or not. The "collapse a non-object" guard that was here is a
            // port of tools/xapi.py's, where `"error" in payload` raises TypeError on a bare scalar. Java
            // does not need it: JsonNode.path answers a missing node for a field on an array or a scalar.
            // It cost the diagnostic instead, turning a 502 body of ["Bad Gateway"] into "HTTP 502: {}".
            JsonNode read = MAPPER.readTree(body == null || body.isBlank() ? "{}" : body);
            payload = read == null ? MAPPER.createObjectNode() : read;
        } catch (IOException e) {
            // The hint belongs here too, and this is the branch that needs it most: a 401 whose body is
            // HTML is the login-redirect case, where the excerpt on its own tells an operator nothing.
            String excerpt = body == null ? "" : body.substring(0, Math.min(body.length(), 200));
            return new HypervisorException(
                    method + " " + path + ": HTTP " + status + ": " + excerpt + hintFor(method, path, status, body));
        }
        String error = payload.path("error").asText("");
        String code = error.isBlank() ? null : error;
        String detail = error.isBlank() ? payload.toString() : error;
        List<String> params = new ArrayList<>();
        JsonNode data = payload.path("data");
        if (data.isArray()) {
            for (JsonNode element : data) {
                params.add(element.asText());
            }
        } else if (data.isObject()) {
            data.fields()
                    .forEachRemaining(
                            e -> params.add(e.getKey() + "=" + e.getValue().asText()));
        }
        return new HypervisorException(
                method + " " + path + ": HTTP " + status + ": " + detail + hintFor(method, path, status, body),
                code,
                params);
    }

    /**
     * What an authentication or authorisation status means on this backend, appended to the failure it
     * explains.
     *
     * <p>This is where the two backends were least alike, and the XO side was the poorer of the two. XAPI
     * answers a bad credential with a named code ({@code SESSION_AUTHENTICATION_FAILED}), and the removed
     * XAPI backend re-logged in by itself when a session merely went stale, so neither case reached an
     * operator as a bare number. XO has
     * no session to refresh -- the token is the credential -- and it answers every one of its distinct
     * causes with the same status and, per {@link HttpRestTransport}'s own note, the same body. An operator
     * reading "HTTP 401" off the Test Connection button has no way to tell a revoked token from a token
     * sent as {@code Authorization: Bearer} instead of as a cookie.
     *
     * <p>403 is worth its own sentence because it is not an authentication problem at all and reads like
     * one. Measured on the lab appliance: at plan 1 the ACL routes answer 403 while every route this client
     * uses answers 200, with the same token. So a 403 here points at the account's plan or role, never at
     * the token being wrong.
     *
     * <p>404 gets a hint only when the body is not XO's own envelope, because the two 404s mean opposite
     * things. Measured on the lab appliance (xo-server 5.208.3) 2026-09-25: a routed {@code PATCH} on an
     * unknown id answers JSON, {@code {"error":"no such VM ..."}}, while a method the appliance does not
     * route ({@code PUT} on the same path) answers an HTML page reading {@code Cannot PUT ...}. The first is
     * about the object and needs no help. The second is the appliance not serving the route at all, which is
     * what an xo-server too old for this backend looks like: {@code PATCH /vms/{id}} answered 404 on 5.192.1
     * and 204 on 5.208.3 (#254), and first shipped in xo-server 5.202.1 (#258). Without the hint that reaches an operator as a bare 404 at the first
     * provision, naming nothing.
     *
     * <p>The hint is appended rather than substituted. XO's own message is the more specific of the two
     * whenever it says anything, and dropping it to print our guess would be the worse trade.
     */
    @NonNull
    private static String hintFor(String method, String path, int status, @CheckForNull String body) {
        if (status == 404 && !isNoSuchObject(body, null)) {
            return routeMissingHint(method, path);
        }
        return switch (status) {
            case 401 ->
                ". The appliance did not accept the token. It may be wrong, revoked or expired;"
                        + " note that XO expires tokens and does not renew them. A token that is otherwise"
                        + " valid also reads as 401 if it is sent as an Authorization header rather than as"
                        + " the authenticationToken cookie, which this client sends.";
            case 403 ->
                ". The token authenticated but is not allowed this route, so this is the account's"
                        + " role or the appliance's plan rather than the credential.";
            default -> "";
        };
    }

    /**
     * The 404 that is not XO's: the appliance, or something in front of it, does not serve this route.
     *
     * <p>The version sentence is limited to the one route whose absence has been measured, rather than
     * attached to every unrouted call, so it never claims a floor for a route nobody has checked.
     */
    @NonNull
    private static String routeMissingHint(String method, String path) {
        String hint = ". The appliance does not serve " + method + " on this route: the reply is not XO's own,"
                + " which would name a missing object. Either xo-server is too old for this backend, or a"
                + " proxy in front of it does not forward " + API + ".";
        if ("PATCH".equals(method) && path.startsWith(API + "/vms/")) {
            hint += " PATCH " + API + "/vms/{id} first shipped in " + PATCH_FLOOR
                    + "; upgrading an XOA needs it to be registered.";
        }
        return hint;
    }

    /**
     * Percent-encode one path segment, slash included.
     *
     * <p>The tag carries an operator-supplied cloud name, and a space or a slash in that name walks
     * straight into the URL: a slash makes the request address a different route entirely, which answers
     * something rather than erroring, and a sweep then finds no tag on a VM the plugin believes it
     * tagged. Object ids come from XO rather than from an operator and are single segments, so they are
     * deliberately not passed through here -- encoding operator input and leaving server output alone is
     * the line, and it is worth keeping visible. A VM id that is not a single segment is refused instead,
     * by {@link #vmPath}: encoding it would address some VM rather than fail.
     */
    @NonNull
    static String encodeSegment(@NonNull String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            boolean unreserved = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '.'
                    || c == '_'
                    || c == '~';
            if (unreserved) {
                out.append((char) c);
            } else {
                out.append('%').append(String.format(Locale.ROOT, "%02X", c));
            }
        }
        return out.toString();
    }

    // -- template handles -------------------------------------------------

    /**
     * How a template's handle is spelled on this backend: {@code <poolId>/<bare template uuid>}.
     *
     * <p>Both halves are needed and neither route will take the other's form. Creation hangs off
     * <b>/pools</b>, not /vms, so the pool id is not optional; and that route wants a <b>bare</b> uuid,
     * where the pool-prefixed id XO hands you nearly everywhere else answers 404 "no such object", which
     * reads exactly like the capability being missing. That mistake has been made twice on this project,
     * once in the tools and once in the issue that concluded REST could not instantiate a template at all.
     *
     * <p>{@link VmRef} is documented as opaque precisely so a backend can do this; nothing outside this
     * class parses it.
     */
    private record TemplateHandle(String poolId, String templateUuid) {

        static TemplateHandle parse(VmRef ref) {
            int slash = ref.value().indexOf('/');
            if (slash <= 0 || slash == ref.value().length() - 1) {
                throw new HypervisorException("not a template handle from this backend: " + ref.value()
                        + ". Templates must be resolved through resolveTemplate on the same client;"
                        + " a handle from the XAPI backend cannot be used here.");
            }
            return new TemplateHandle(
                    ref.value().substring(0, slash), ref.value().substring(slash + 1));
        }

        VmRef toRef() {
            return new VmRef(poolId + "/" + templateUuid);
        }
    }

    // -- the verbs --------------------------------------------------------

    @Override
    @NonNull
    public VmRef resolveTemplate(@NonNull String name) {
        // Listed and matched here rather than pushed into the route's `filter=` parameter. That parameter
        // takes complex-matcher syntax, and a mistyped filter matches nothing and is indistinguishable
        // from the template being absent -- the exact failure shape this project keeps paying for. A pool
        // holds a few dozen templates, so listing them costs one request either way.
        JsonNode templates = get(API + "/vm-templates?fields=id,uuid,name_label,$pool");
        if (!templates.isArray()) {
            throw new HypervisorException(
                    "GET " + API + "/vm-templates: expected a list of templates, got " + templates.getNodeType());
        }
        List<TemplateHandle> matches = new ArrayList<>();
        for (JsonNode template : templates) {
            if (!name.equals(template.path("name_label").asText(null))) {
                continue;
            }
            String uuid = template.path("uuid").asText("");
            String pool = template.path("$pool").asText("");
            if (uuid.isBlank() || pool.isBlank()) {
                // Refuse rather than fall back to `id`: the pool-prefixed id is the value that answers 404
                // on the create route, so a silent substitution here is the twice-made mistake all over
                // again, arriving as a missing capability at clone time instead of as a bad read now.
                throw new HypervisorException("template '" + name + "' reports no uuid or no pool (" + template
                        + "); this appliance is not answering the shape this backend needs");
            }
            matches.add(new TemplateHandle(pool, uuid));
        }
        if (poolId != null) {
            List<TemplateHandle> inPool = new ArrayList<>();
            for (TemplateHandle match : matches) {
                if (match.poolId().equals(poolId)) {
                    inPool.add(match);
                }
            }
            if (inPool.isEmpty()) {
                // Name the pools that do carry it: a template built on the other pool is the likely story, and
                // "no template named" alone would send the operator to check a spelling that is right.
                throw new HypervisorException("no template named '" + name + "' in pool " + poolId
                        + (matches.isEmpty()
                                ? " (" + templates.size() + " template(s) visible to this token, none by that name)"
                                : "; the name is carried by " + countByPool(matches) + ". Change this cloud's"
                                        + " pool, or copy the image to pool " + poolId));
            }
            matches = inPool;
        }
        if (matches.isEmpty()) {
            throw new HypervisorException("no template named '" + name + "' on this appliance" + " (" + templates.size()
                    + " template(s) visible to this token)");
        }
        if (matches.size() > 1) {
            // First-match would be non-deterministic and could clone the wrong image.
            throw new HypervisorException(ambiguousMessage(name, matches));
        }
        return matches.get(0).toRef();
    }

    /**
     * Why a template name matched more than once, in terms an operator can act on.
     *
     * <p>Two different situations reach this line and the message used to give one answer to both.
     * Several templates in <em>one</em> pool really are duplicates, and renaming one of them is the fix.
     * The same name in <em>two</em> pools is not a mistake at all: it is the ordinary outcome of building
     * a golden image twice from the same Packer recipe, and that estate provisioned fine on the removed XAPI
     * client, which was connected to a single pool master and so never saw the second copy. This backend
     * refuses it, because one XO appliance fronts every pool its token can see. Telling that operator to
     * rename a correctly named image sends them to fix the wrong thing.
     *
     * <p>So the pools are named -- {@link TemplateHandle} already carries the id -- and the advice is
     * assembled from the two facts that are actually true of this estate rather than picked from a
     * branch. A mixed case (two in one pool, one in another) gets both halves, which is the shape a
     * three-way branch would have quietly dropped.
     *
     * <p>The cross-pool advice is to name the pool on the cloud (#247). It can only reach this line with no
     * pool set, since a set pool has already narrowed the matches to one pool.
     */
    @NonNull
    private static String ambiguousMessage(@NonNull String name, @NonNull List<TemplateHandle> matches) {
        Map<String, Integer> byPool = new LinkedHashMap<>();
        for (TemplateHandle match : matches) {
            byPool.merge(match.poolId(), 1, Integer::sum);
        }
        String where = countByPool(matches);
        List<String> advice = new ArrayList<>();
        if (byPool.size() < matches.size()) {
            advice.add("at least one pool holds more than one, so rename those until the name is unique"
                    + " within its pool");
        }
        if (byPool.size() > 1) {
            advice.add("the name is also carried by more than one pool, and this appliance fronts all of"
                    + " them, so set this cloud's pool to the one it should provision into");
        }
        return matches.size() + " templates are named '" + name + "' (" + where + "); " + String.join("; ", advice);
    }

    /** {@code "2 in pool a, 1 in pool b"}, in the order the appliance listed them. */
    @NonNull
    private static String countByPool(@NonNull List<TemplateHandle> matches) {
        Map<String, Integer> byPool = new LinkedHashMap<>();
        for (TemplateHandle match : matches) {
            byPool.merge(match.poolId(), 1, Integer::sum);
        }
        StringBuilder where = new StringBuilder();
        byPool.forEach((pool, count) -> {
            if (where.length() > 0) {
                where.append(", ");
            }
            where.append(count).append(" in pool ").append(pool);
        });
        return where.toString();
    }

    @Override
    @NonNull
    public VmRef cloneFromTemplate(@NonNull VmRef template, @NonNull ProvisionSpec spec) {
        if (spec.placementHint() != null) {
            // Rejected before anything is created, so a bad spec fails with this local message rather than
            // as a connection or auth error, and leaves no VM behind. Same rule the XAPI backend had:
            // reject rather than silently ignore, so a caller cannot believe it placed a VM when it did not.
            throw new HypervisorException("placementHint is not honoured in v0 (single-host pool); leave it null");
        }
        if (spec.diskBytes() != null) {
            // A gap in this backend rather than in the interface, and said out loud for the same reason.
            // The XO REST surface has no VDI resize route at all; the way to grow a clone's root disk is
            // to pass `vdis: [{userdevice, size}]` to the create route, which needs the template's root
            // userdevice read first and refuses to shrink. The plugin passes null here on every path, so
            // this is unreached today; wiring it blind and untested would be worse than refusing it.
            throw new HypervisorException("diskBytes is not honoured by the Xen Orchestra backend yet;"
                    + " size the golden image's disk instead");
        }
        if (spec.userData() != null) {
            // The agent's seed travels in guestData, as xenstore data; nothing here would deliver a
            // cloud-init payload, and every caller passes null today (#321).
            throw new HypervisorException(
                    "userData is not honoured by the Xen Orchestra backend;" + " pass the guest seed as guestData");
        }
        TemplateHandle handle = TemplateHandle.parse(template);
        // Resolved before anything is created, so a network the pool lacks fails with no VM behind it.
        String networkName = spec.networkName();
        ObjectNode recable = networkName == null ? null : recableEntry(handle, networkName);

        ObjectNode create = MAPPER.createObjectNode();
        create.put("name_label", spec.name());
        create.put("template", handle.templateUuid());
        create.put("clone", true); // copy-on-write; bottoms out on VM.clone, the 0.56s call
        create.put("boot", false); // the caller starts it, after the seed is written
        // No "vifs" unless the clone is being recabled, and then only the one entry that names the device
        // it replaces. See the class javadoc: this route inherits the template's, and an entry without a
        // device adds a second NIC.
        if (recable != null) {
            create.putArray("vifs").add(recable);
        }
        JsonNode created = createVm(handle, create, spec);
        String vm = created.path("id").asText("");
        if (vm.isBlank()) {
            throw new HypervisorException("create_vm answered success but named no VM: " + created);
        }
        String refused = unaddressable(vm);
        if (refused != null) {
            // Before configure, so nothing addresses it; the self-cleanup below could not either.
            throw new HypervisorException("create_vm answered with '" + vm + "', " + refused + " A VM named '"
                    + spec.name() + "' may now exist carrying no owner tag, which no sweep will find; remove it"
                    + " by hand.");
        }

        // The clone exists now, so anything past this point that throws would leave a VM and its disks
        // behind. Destroy it on any such failure before rethrowing, the same self-cleanup the XAPI backend
        // did for its own partial clones.
        try {
            configure(vm, spec);
        } catch (RuntimeException e) {
            // Clear the interrupt flag for the duration of the cleanup and restore it afterwards: a
            // teardown blocks on HTTP, which fails immediately on an already-interrupted thread, so an
            // interrupt mid-configure would otherwise leak the very clone this cleanup exists to reclaim.
            boolean interrupted = Thread.interrupted();
            try {
                throw reclaim(new VmRef(vm), spec, e);
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return new VmRef(vm);
    }

    /**
     * {@code POST create_vm}, and the search for the clone when the answer never arrived (#311).
     *
     * <p>XO finishes the create after the client has gone. Measured on the lab appliance 2026-10-20: the
     * socket closed 0.05 s after the request was sent, before XO had sent a byte, and the clone was listed
     * by name about 5 s later, 3 runs of 3. A timeout, a reset connection, a proxy's 504 or an interrupt
     * all reach that state, and so does a refused 202, which is XO saying it started the work. Jenkins
     * retries provisioning, so without this each such failure left one more VM carrying no owner tag,
     * which no sweep selects. Only the statuses in {@link #REFUSED_BEFORE_WORK} are taken to mean nothing
     * was made; any other status, a 404 or 409 included, may come from a step after the clone.
     *
     * <p>The clone is found by its exact name, and then only taken if XO's own record of it says this create
     * could have made it ({@link #findLeftBehind}). The caller names every clone {@code xcpng-<template>-}
     * plus eight random hex characters, so the name is this agent's, though not necessarily this attempt's:
     * a node reloaded with no VM recorded clones again under the same name, and two matches are left alone.
     * The search gives up after {@link #LEFT_BEHIND_READS} reads, about a minute: a create that has not
     * finished by then is still running on an appliance slow enough to have timed us out, and nothing short
     * of waiting for it would find it. The destroy that follows does not wait for XO's create to settle; what
     * a DELETE does to a create still running is not measured.
     */
    @NonNull
    private JsonNode createVm(TemplateHandle handle, ObjectNode create, ProvisionSpec spec) {
        String path = API + "/pools/" + handle.poolId() + "/actions/create_vm?sync=true";
        HypervisorException failure;
        Instant sent = Instant.now();
        try {
            RestTransport.RestResponse resp = transport.send("POST", path, create.toString(), ACTION_TIMEOUT);
            if (resp.isSuccess() && resp.status() != 202) {
                try {
                    return parse("POST " + path, resp.body());
                } catch (HypervisorException e) {
                    // A 2xx that is not JSON is a proxy's page, not XO's answer; the create may have run.
                    failure = e;
                }
            } else if (REFUSED_BEFORE_WORK.contains(resp.status())) {
                throw failure("POST", path, resp.status(), resp.body());
            } else {
                failure = resp.isSuccess()
                        ? asyncAccepted("POST", path)
                        : failure("POST", path, resp.status(), resp.body());
            }
        } catch (IOException e) {
            failure = new HypervisorException("POST " + path + ": transport error: " + e.getMessage(), e);
        }
        // Cleared for the search and the cleanup, restored after: both block on HTTP, which fails at once
        // on an interrupted thread, and an interrupt is one of the ways the answer gets lost.
        boolean interrupted = Thread.interrupted();
        try {
            LeftBehind search = findLeftBehind(spec.name(), handle, sent.minus(CREATION_SKEW));
            if (search.vm() == null) {
                throw new HypervisorException(
                        failure.getMessage() + " " + search.outcome() + "; if a VM named '" + spec.name()
                                + "' appears later it carries no owner tag, which no sweep will find, so remove it"
                                + " by hand.",
                        failure);
            }
            throw reclaim(search.vm(), spec, failure);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The clone a search found, or null with what the search saw instead, for the operator's message. */
    private record LeftBehind(
            @CheckForNull VmRef vm, @NonNull String outcome) {}

    /**
     * The one VM named {@code name} that this create could have made, polling until it appears.
     *
     * <p>A name alone does not license a DELETE that takes the disks, nor a stamp that makes the VM ours for
     * good: anyone who can see the VM list can read the name while the create runs and rename another VM to
     * it. So a match must also be what XO records for a VM its create route made from this template, now:
     * on the template's pool, {@code creation.template} the template this call cloned, {@code creation.date}
     * no earlier than {@code notBefore}, and no owner marker of any cloud. Read on the lab appliance
     * 2026-10-20, a fresh clone carries {@code creation} with the template's bare id and the date; a VM not
     * made by that route (10 of the pool's 14) carries no {@code creation} and is never taken. A match that
     * fails these is reported and left alone, and the search goes on, since the real clone may still come.
     */
    private LeftBehind findLeftBehind(String name, TemplateHandle handle, Instant notBefore) {
        Set<String> refusedMatches = new LinkedHashSet<>();
        for (int read = 1; read <= LEFT_BEHIND_READS; read++) {
            List<String> ids = new ArrayList<>();
            try {
                for (JsonNode vm : get(API + "/vms?fields=id,name_label,$pool,creation,tags")) {
                    if (!name.equals(vm.path("name_label").asText(null))) {
                        continue;
                    }
                    String id = vm.path("id").asText("");
                    String why = notThisCreate(vm, handle, notBefore);
                    if (why == null) {
                        ids.add(id);
                    } else if (refusedMatches.add(id + " (" + why + ")")) {
                        LOGGER.warning("VM " + id + " is named '" + name + "' but " + why + "; leaving it alone");
                    }
                }
            } catch (RuntimeException e) {
                LOGGER.warning("could not list VMs while looking for clone '" + name + "': " + e.getMessage());
            }
            if (ids.size() == 1) {
                String refused = unaddressable(ids.get(0));
                if (refused == null) {
                    return new LeftBehind(new VmRef(ids.get(0)), "found");
                }
                return new LeftBehind(null, "A VM named '" + name + "' exists as '" + ids.get(0) + "', " + refused);
            }
            if (ids.size() > 1) {
                // Possible when a node reloaded with no VM recorded clones again under its own name: both are
                // then ours, but which one this call made cannot be told apart, so neither is touched.
                return new LeftBehind(
                        null, ids.size() + " VMs are named '" + name + "' " + ids + ", so none was" + " destroyed");
            }
            if (read < LEFT_BEHIND_READS) {
                try {
                    pause.pause(LEFT_BEHIND_POLL);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return new LeftBehind(null, "The search for a VM named '" + name + "' was interrupted");
                }
            }
        }
        String refused = refusedMatches.isEmpty()
                ? ""
                : " (left alone as not made by this create: " + String.join(", ", refusedMatches) + ")";
        return new LeftBehind(
                null,
                "No VM named '" + name + "' that this create made appeared within " + LEFT_BEHIND_READS + " reads"
                        + refused);
    }

    /** Why {@code vm} cannot be the clone this create made, or null if it can be. */
    @CheckForNull
    private static String notThisCreate(JsonNode vm, TemplateHandle handle, Instant notBefore) {
        if (!handle.poolId().equals(vm.path("$pool").asText(null))) {
            return "it is on another pool";
        }
        JsonNode creation = vm.path("creation");
        if (!handle.templateUuid().equals(creation.path("template").asText(null))) {
            return "XO does not record it as created from template " + handle.templateUuid();
        }
        try {
            if (Instant.parse(creation.path("date").asText("")).isBefore(notBefore)) {
                return "it was created before this request";
            }
        } catch (DateTimeParseException e) {
            return "its creation date cannot be read";
        }
        for (JsonNode tag : vm.path("tags")) {
            String t = tag.asText("");
            if (t.startsWith(OWNER_TAG_PREFIX) || t.startsWith(SELF_TAG_PREFIX)) {
                return "it already carries owner marker '" + t + "'";
            }
        }
        return null;
    }

    /**
     * Get rid of a clone this call made and could not finish: destroy it, and if that fails, stamp it as
     * ours so something else can.
     *
     * <p>The public destroy and the leaked-VM sweep both refuse a VM that does not carry both markers, so a
     * clone left behind untagged used to need an operator. Stamped, the teardown the caller runs next, or the
     * sweep after it, can reclaim it. The stamp comes only after a failed destroy because a destroy that
     * works makes it pointless, and a stamp before it would repeat whatever {@link #configure} already spent
     * on the same tags. It skips the inherited-marker strip: the plugin's ownership check needs both markers
     * present, not the foreign ones gone. {@code tools/reaper.py --cloud} is stricter and refuses a VM with two
     * owner markers, so a clone of a marked golden image stays the plugin's to reclaim. Only both failing
     * leaves a VM for an operator.
     *
     * @return the exception to throw: {@code cause} once the clone is gone, else a {@link
     *     CloneLeftBehindException} naming it
     */
    private HypervisorException reclaim(VmRef clone, ProvisionSpec spec, RuntimeException cause) {
        try {
            // Not the public verb: this call made the clone, which is the proof of ownership the tags stand
            // in for everywhere else.
            deleteVm(clone);
            return cause instanceof HypervisorException h ? h : new HypervisorException(cause.getMessage(), cause);
        } catch (RuntimeException cleanup) {
            // The clone is still there, and this is the last place that knows its id: hand it to the caller
            // rather than only logging it (#310). The original failure stays the cause.
            LOGGER.warning("could not clean up clone " + clone.value() + ": " + cleanup.getMessage());
            RuntimeException stampFailure = null;
            String owner = spec.owner();
            String state;
            if (owner == null || owner.isBlank()) {
                state = "no owning cloud was named, so it carries no owner tag and no sweep will find it; remove"
                        + " it by hand";
            } else {
                try {
                    stampMarkers(clone.value(), OWNER_TAG_PREFIX + owner);
                    state = "it now carries this cloud's owner markers, so a later teardown or sweep can remove it";
                } catch (RuntimeException e) {
                    stampFailure = e;
                    state = "it could not be stamped either (" + e.getMessage() + "), so it carries no owner tag"
                            + " and no sweep will find it; remove it by hand";
                }
            }
            CloneLeftBehindException left = new CloneLeftBehindException(
                    cause.getMessage() + "; clone " + clone.value() + " was left behind because its cleanup failed"
                            + " too: " + cleanup.getMessage() + "; " + state,
                    clone,
                    cause);
            left.addSuppressed(cleanup);
            if (stampFailure != null) {
                left.addSuppressed(stampFailure);
            }
            return left;
        }
    }

    /**
     * Runs the same lookups {@link #cloneFromTemplate} runs before it creates anything, and discards the
     * entry. Sharing {@link #recableEntry} is the point: a form check with its own copy of these rules would
     * drift from the clone's, and then pass a name the clone refuses.
     */
    @Override
    public void checkNetwork(@NonNull VmRef template, @NonNull String networkName) {
        recableEntry(TemplateHandle.parse(template), networkName);
    }

    /**
     * The {@code vifs} entry that cables a clone of {@code handle} to the network named {@code networkName},
     * or null when the template's NIC is already on it and the clone needs nothing passed.
     *
     * <p>The entry names the device of the template's own NIC, which is what makes {@code create_vm} replace
     * that NIC rather than add a second one. A NIC moved this way is a new VIF: it gets a fresh MAC, which is
     * no change in practice, because {@code VM.clone} gives every VIF of a non-snapshot clone a new MAC anyway,
     * pinned or autogenerated. Skipping the entry when the network already matches keeps the common case
     * exactly what it was before #243, and leaves the clone with no VIF the token had to create.
     *
     * <p>A template with no NIC gets one, at device 0. A template with several is refused: which of them the
     * operator meant cannot be read off a name, and guessing would cable the wrong one silently.
     */
    @CheckForNull
    private ObjectNode recableEntry(@NonNull TemplateHandle handle, @NonNull String networkName) {
        String network = resolveNetwork(handle.poolId(), networkName);
        String path = API + "/vm-templates/" + encodeSegment(handle.templateUuid());
        JsonNode vifs = get(path).path("VIFs");
        if (!vifs.isArray()) {
            throw new HypervisorException(
                    "GET " + path + ": expected the template's VIFs as a list, got " + vifs.getNodeType());
        }
        if (vifs.size() > 1) {
            throw new HypervisorException("the template has " + vifs.size() + " network interfaces, and a network"
                    + " name recables exactly one; clear the network on this agent template, or give the golden"
                    + " image a single interface");
        }
        String device = "0";
        if (vifs.size() == 1) {
            JsonNode vif = get(API + "/vifs/" + encodeSegment(vifs.get(0).asText("")));
            device = vif.path("device").asText("");
            if (device.isBlank()) {
                throw new HypervisorException("the template's network interface reports no device (" + vif
                        + "); this appliance is not answering the shape this backend needs");
            }
            if (network.equals(vif.path("$network").asText(""))) {
                return null;
            }
        }
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("network", network);
        entry.put("device", device);
        return entry;
    }

    /**
     * The id of the network named {@code name} in {@code pool}.
     *
     * <p>Only the template's own pool is searched, and that is the point of the field rather than a limit on
     * it: a pool's default networks carry the same name-label on every pool ("Pool-wide network associated
     * with eth0" exists on both lab pools), so one name resolves to each pool's own network, which is what
     * makes a template portable. Listed and matched here, like templates, rather than through {@code filter=},
     * whose mistyped matcher is indistinguishable from an absent network.
     */
    @NonNull
    private String resolveNetwork(@NonNull String pool, @NonNull String name) {
        JsonNode networks = get(API + "/networks?fields=id,name_label,$pool");
        if (!networks.isArray()) {
            throw new HypervisorException(
                    "GET " + API + "/networks: expected a list of networks, got " + networks.getNodeType());
        }
        List<String> matches = new ArrayList<>();
        List<String> inPool = new ArrayList<>();
        Set<String> elsewhere = new LinkedHashSet<>();
        for (JsonNode network : networks) {
            String label = network.path("name_label").asText("");
            if (!pool.equals(network.path("$pool").asText(""))) {
                if (name.equals(label)) {
                    elsewhere.add(network.path("$pool").asText("?"));
                }
                continue;
            }
            inPool.add(label);
            if (name.equals(label)) {
                String id = network.path("id").asText("");
                if (id.isBlank()) {
                    throw new HypervisorException("network '" + name + "' reports no id (" + network
                            + "); this appliance is not answering the shape this backend needs");
                }
                matches.add(id);
            }
        }
        if (matches.size() == 1) {
            return matches.get(0);
        }
        if (matches.size() > 1) {
            throw new HypervisorException(matches.size() + " networks are named '" + name + "' in pool " + pool
                    + "; rename them until the name is unique within the pool");
        }
        // Name what the pool does have: a network named after the pool it was built on is the likely story,
        // and the list is what the operator needs to pick the right one without leaving the build log.
        throw new HypervisorException("no network named '" + name + "' in pool " + pool + ", the template's pool"
                + (inPool.isEmpty() ? " (it lists none)" : "; it has: " + String.join(", ", inPool))
                + (elsewhere.isEmpty() ? "" : ". Pool " + String.join(", ", elsewhere) + " has one by that name"));
    }

    /**
     * Stamp the owner tag, then size the clone and write its seed in one PATCH.
     *
     * <p><b>The tag goes first, and that is a trade rather than an accident.</b> It makes the tag PUT the
     * first thing that can fail once the clone exists, so a failure there now costs a provision that would
     * otherwise have succeeded. What it buys is that every clone surviving past this point carries the
     * marker, whenever the spec names an owner at all: a null or blank owner is untaggable by design and
     * {@code markOwner} returns early on it. This backend destroys a partly configured clone on the way
     * out, as the XAPI one did, so the ordinary failure is covered either way; the window this closes is the
     * one where that cleanup <em>also</em> fails -- an appliance blip, an interrupted thread, a 500 on the
     * DELETE. A survivor stamped last carries no tag, {@code provisionVm} has not recorded a ref for it
     * either, and both sweeps select on the marker, so nothing finds it but an operator's eye in the XO UI.
     * The XAPI backend had already made this trade, and stamped second, right after the template flag.
     *
     * <p>Sizing goes through {@code PATCH /vms/{id}} rather than through the create body because that is
     * the surface with a declared type ({@code EditVmProps}); the create route's own body is the
     * loosely-typed rest of a JavaScript signature, and this project has already paid once for guessing at
     * what an untyped surface accepts.
     *
     * <p><b>{@code cpus} is sent and {@code cpusStaticMax} is not, and that is not an omission.</b> XAPI
     * enforces {@code 0 < VCPUs_at_startup <= VCPUs_max} on every write, which is why the XAPI backend
     * hand-ordered the pair. XO's edit machinery already does that: {@code cpus} declares a
     * {@code cpusStaticMax: gte} constraint, and when the current max does not satisfy it the max is
     * raised first. Sending both instead would fire two setters <em>concurrently</em> ({@code
     * Promise.all} over the values), so shrinking would race a {@code VCPUs_max} write against a still
     * higher {@code VCPUs_at_startup} and XAPI would reject it.
     *
     * <p><b>{@code memory} sizes the clone, and on its own it does not do what the XAPI backend's {@code
     * VM.set_memory_limits(m, m, m, m)} did</b> (#242). XO dispatches it on the VM's current limits ({@code vm.mjs} in
     * xo-server). When dynamic min, dynamic max and static max are equal (static min is not compared), it calls {@code
     * set_memory_limits(static_min, m, m, m)}: the static max moves with the request, but the static min stays where
     * the template left it. What happens below the static min depends on the appliance. Since xen-orchestra {@code
     * 13480c345} (#10285, 2026-09-18; first released in XO 6.9.0 by date, the changelog does not list it) XO treats the
     * static min as read-only and refuses such a request with a 422 naming it, whatever the template's shape. Before
     * that (read at {@code db8fe8d47}, not measured), a fixed-size template sends XAPI a static min above the static
     * max, which it should refuse, and a dynamic-range one has its static min lowered to the request. Either way the
     * REST API has no field that sets it directly. For a dynamic-range template XO otherwise sets the dynamic max to
     * the request, raises the static max to fit, and lowers the dynamic min only if it is above the request; if XAPI
     * refuses that, XO falls back to pinning all three at {@code m}. Measured on the lab pool on 2026-10-01 (XO
     * rest-api 0.40.2, which has the guard; a 2 GiB fixed-size template; limits as static min, dynamic min, dynamic
     * max, static max): 4 GiB gave (2, 4, 4, 4) GiB, 1 GiB was refused with the VM unchanged, and 4 GiB on a 1/1/2/2
     * GiB range gave (1, 1, 4, 4) GiB. The lowering and the fallback are read from the source, not measured.
     *
     * <p><b>So a second PATCH pins the dynamic min at the request</b>, which gives a clone of a
     * dynamic-range template the fixed allocation the XAPI backend gave it, rather than letting the host
     * balloon it down to the template's floor. It is a second call, not a second field in the first body,
     * because XO applies one body's fields concurrently ({@code makeEditObject} in xo-server's
     * {@code xapi/utils.mjs}). In one body, the {@code memory} setter and the {@code memoryMin} write (chained
     * behind a {@code memoryMax} update when its {@code gte} constraint fails, otherwise on its own) run side by
     * side, and the {@code memory} setter writes a dynamic min computed from the VM record read before either
     * write. Whichever lands last wins, so the template's floor can come back. By the second call the dynamic
     * max already equals the request, so normally the constraint holds and only {@code memory_dynamic_min} is
     * written. XO checks it against its object cache, though, which can lag a write by about half a second (the
     * same lag the tag handling below works around); if it still shows the old max, XO repeats the max update
     * and then sets the min, in sequence, which ends in the same limits. On a fixed-size template it rewrites the value the
     * first call already set. Measured the same day with both calls: the 1/1/2/2 GiB range asked for 4 GiB
     * ended at (1, 4, 4, 4) GiB and started, and the fixed-size template answered the pin with 204 and kept
     * (2, 4, 4, 4) GiB. {@code memoryMin} has been in the body type since the route shipped, so it
     * needs no newer appliance than the PATCH itself.
     */
    private void configure(String vm, ProvisionSpec spec) {
        markOwner(vm, spec.owner());
        ObjectNode patch = MAPPER.createObjectNode();
        patch.put("cpus", spec.vcpus());
        patch.put("memory", spec.memoryBytes());
        if (!spec.guestData().isEmpty()) {
            ObjectNode xenstore = patch.putObject("xenStoreData");
            for (Map.Entry<String, String> e : spec.guestData().entrySet()) {
                xenstore.put(GUEST_DATA_PREFIX + e.getKey(), e.getValue());
            }
        }
        // The seed rides in this one call: it has to be in the VM record before the VM starts,
        // because in one lab run (2026-12-08) a PATCH of xenStoreData through XO on a running VM
        // updated the VM record but not the guest's xenstore tree.
        call("PATCH", vmPath(vm), patch, READ_TIMEOUT);
        // Separate, and after: see the javadoc for why the dynamic min cannot ride in the body above.
        ObjectNode pin = MAPPER.createObjectNode();
        pin.put("memoryMin", spec.memoryBytes());
        call("PATCH", vmPath(vm), pin, READ_TIMEOUT);
    }

    /**
     * Record the owning cloud, and this VM's own uuid, on the VM so an out-of-band sweep can find this clone
     * later and tell it from a copy of it. A per-tag PUT rather than the PATCH body's {@code tags} array,
     * which is a whole-list replace and would drop whatever the template carried.
     *
     * <p>The uuid is read back from the VM record rather than taken from {@code vm}, which is XO's object
     * id. The two are widely the same string on a XAPI-backed appliance, and this code does not depend on
     * that: the tools compare the stamp against the {@code uuid} field of the <em>XAPI</em> record, and an
     * id that turned out to be anything else would stamp a value that matches nothing and quietly refuse
     * every clone this backend makes. One GET buys not having to be right about it.
     *
     * <p><b>Inherited markers are stripped once this clone's own are on (#255).</b> Tags are a set: {@code
     * VM.clone} copies the source's, and the PUT adds rather than replaces, so a clone of a marked source
     * used to carry two owner tags and two uuid stamps. {@code tools/owner.py} refuses to attribute such a
     * VM (#251), so a sweep narrowed to one cloud skips it. The strip comes <em>after</em> both stamps,
     * never before: deleting first opens a window where the clone carries no marker, and a crash there
     * leaves a VM no sweep selects on. Stamping first means that at every point it carries at least one.
     * A failed DELETE fails the provision like a failed PUT does, and the clone is destroyed on the way out.
     *
     * <p><b>A strip is only done once a read shows it done.</b> One read cannot be trusted either way: a
     * DELETE answers 204 while XO's cache still lists the tag for about half a second, and a first read that
     * came back stale would list nothing to delete at all. So after the first pass the tags are read again,
     * every {@link #STRIP_POLL}, until a read carries no foreign marker. Any marker a later read turns up is
     * deleted then; one already deleted is not deleted again, since a stale read still showing it is the
     * lag. After {@link #STRIP_READS} reads the provision fails and the clone is destroyed, rather than a
     * VM the narrowed sweeps skip being handed to Jenkins.
     *
     * <p>A clean read must also show both of this clone's own markers (#357). The two PUTs answer 204 while
     * XO still reads {@code []} or one of the two: 0.11 to 0.22 s on the lab appliance, back to back (n=3,
     * an existing VM, not a fresh clone). A start that fails takes about 30 ms, so the launcher's teardown
     * used to read that stale list, and {@code refuseUnlessOwned} refused the plugin's own clone, leaving it
     * running until the leak sweep. Confirming here, once, means no later read has to wait for it.
     *
     * <p>What a clean read proves depends on whether anything was deleted. Where something was, it is
     * sound: a stale read would still show the deleted tag, so a read without it is a read that has caught
     * up. Where nothing was, a read showing both stamps has at least caught up with those two writes; XO
     * offers no read that proves its tag list complete. On a clean template whose stamps already show, that
     * second read is the whole cost: one GET, no wait.
     *
     * <p>A template is normally clean, so where do inherited markers come from? A golden image made from a
     * marked agent, or a hand-made copy of one used as the source (#246 measured the latter). Rare, not
     * impossible, which is why this is code and not a comment saying it cannot happen.
     *
     * <p>The inherited set is read off the same GET as the uuid. Whatever this clone was just stamped with
     * is kept by value, so the strip does not depend on whether XO has caught up with that PUT yet; only
     * tags that differ from this clone's own two are deleted.
     *
     * <p><b>The read-back is immediate, measured rather than assumed.</b> The worry was that XO might answer
     * this GET before its object cache holds the clone, since the appliance is known to lag elsewhere:
     * {@code tools/xo_compare.py} polls for a tag it has just written rather than reading it once. Run
     * against a freshly deployed appliance on 2026-09-24, the GET issued straight after {@code create_vm}
     * answered <b>200 with the uuid on the first attempt, in 0.01s</b>, with a polling loop standing by that
     * was never needed. If a slower appliance ever does lag, the symptom is loud rather than silent, a
     * provision failing on the refusal below with the clone cleaned up, and the repair is to poll here the
     * way xo_compare.py polls for its tag.
     *
     * <p>On that appliance XO's object id and the XAPI uuid were in fact the same string. This code still
     * does not rely on it: one measurement on one appliance is not a guarantee about the id's provenance,
     * and the cost of reading the record is a single GET.
     */
    private void markOwner(String vm, @CheckForNull String owner) {
        if (owner == null || owner.isBlank()) {
            return;
        }
        String ownerTag = OWNER_TAG_PREFIX + owner;
        JsonNode record = stampMarkers(vm, ownerTag);
        stripInheritedMarkers(
                vm, ownerTag, SELF_TAG_PREFIX + record.path("uuid").asText(), record.path("tags"));
    }

    /** Both markers, without the strip; returns the record read between the two PUTs. */
    private JsonNode stampMarkers(String vm, String ownerTag) {
        call("PUT", vmPath(vm) + "/tags/" + encodeSegment(ownerTag), null, READ_TIMEOUT);
        JsonNode record = get(vmPath(vm));
        String uuid = record.path("uuid").asText("");
        if (uuid.isBlank()) {
            throw new HypervisorException("clone " + vm + " reports no uuid, so it cannot be stamped as this"
                    + " plugin's own; refusing rather than leaving a marker a hand-made copy would inherit");
        }
        call("PUT", vmPath(vm) + "/tags/" + encodeSegment(SELF_TAG_PREFIX + uuid), null, READ_TIMEOUT);
        return record;
    }

    /**
     * Delete every marker in {@code tags} that is not this clone's own, then read until none is left and
     * both of its own show.
     */
    private void stripInheritedMarkers(String vm, String ownerTag, String selfTag, JsonNode tags) {
        Set<String> deleted = new HashSet<>();
        for (int read = 1; ; read++) {
            List<String> foreign = new ArrayList<>();
            Set<String> missing = new LinkedHashSet<>(List.of(ownerTag, selfTag));
            for (JsonNode node : tags) {
                String tag = node.asText("");
                missing.remove(tag);
                boolean marker = tag.startsWith(OWNER_TAG_PREFIX) || tag.startsWith(SELF_TAG_PREFIX);
                if (marker && !tag.equals(ownerTag) && !tag.equals(selfTag)) {
                    foreign.add(tag);
                }
            }
            // The first pass has only deleted; nothing has confirmed anything yet.
            if (read > 1 && foreign.isEmpty() && missing.isEmpty()) {
                return;
            }
            if (read >= STRIP_READS) {
                if (!foreign.isEmpty()) {
                    throw new HypervisorException("clone " + vm + " still carries inherited owner markers "
                            + foreign + " after " + read + " reads; refusing it rather than handing Jenkins a VM"
                            + " that a sweep narrowed to one cloud would skip");
                }
                throw new HypervisorException("clone " + vm + " still does not show its own markers " + missing
                        + " after " + read + " reads; refusing it rather than handing Jenkins a VM that every"
                        + " teardown would refuse as not this cloud's");
            }
            for (String tag : foreign) {
                if (deleted.add(tag)) {
                    call("DELETE", vmPath(vm) + "/tags/" + encodeSegment(tag), null, READ_TIMEOUT);
                }
            }
            if (read > 1) {
                try {
                    pause.pause(STRIP_POLL);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new HypervisorException("interrupted while confirming the owner markers on clone " + vm, e);
                }
            }
            tags = get(vmPath(vm)).path("tags");
        }
    }

    @Override
    public void start(@NonNull VmRef vm) {
        call("POST", vmPath(vm.value()) + "/actions/start?sync=true", null, ACTION_TIMEOUT);
    }

    @Override
    public void stop(@NonNull VmRef vm) {
        call("POST", vmPath(vm.value()) + "/actions/clean_shutdown?sync=true", null, ACTION_TIMEOUT);
    }

    /**
     * {@inheritDoc}
     *
     * <p>A null value in {@code xenStoreData} is a per-key delete ({@code remove_from_xenstore_data}), so
     * this needs no read-merge-write and leaves url and name alone. An <em>omitted</em> key is a silent
     * no-op rather than a delete, which is why the null is written explicitly rather than the map being
     * rebuilt without it.
     */
    @Override
    public void clearGuestSecret(@NonNull VmRef vm) {
        ObjectNode patch = MAPPER.createObjectNode();
        patch.putObject("xenStoreData").putNull(GUEST_DATA_PREFIX + "secret");
        call("PATCH", vmPath(vm.value()), patch, READ_TIMEOUT);
    }

    @Override
    @NonNull
    public Optional<String> primaryIpAddress(@NonNull VmRef vm) {
        JsonNode read = get(vmPath(vm.value()) + "?fields=power_state,mainIpAddress");
        if (!"Running".equals(read.path("power_state").asText(""))) {
            return Optional.empty();
        }
        String candidate = read.path("mainIpAddress").asText("");
        if (candidate.isBlank() || !isRoutable(candidate)) {
            return Optional.empty();
        }
        return Optional.of(candidate);
    }

    /**
     * Whether XO handed back an address a controller could actually be reached from.
     *
     * <p>Two ways this answers no, and both were observed: a value that is not an address at all, and a
     * link-local one. {@code mainIpAddress} carried {@code fe80::} at 25.3s on one clone and again for
     * about 15s on another before IPv4 arrived, so a caller taking the first non-empty value gets an
     * address nothing can connect to.
     *
     * <p>Decided by {@link InetAddress#isLinkLocalAddress()} rather than by a prefix test, because the
     * prefix test in the Python side of this project was wrong in the way its own comment made hardest to
     * see: it said {@code fe80::/10} and matched {@code fe80:}, which is /16, so {@code fe90::} through
     * {@code febf::} read as routable. The stdlib checks the real ten bits. A scope id is stripped first,
     * since {@code fe80::1%eth0} is a shape XO can return.
     *
     * <p>{@link #isAddressLiteral} before it is load-bearing, and a character class alone is not enough:
     * {@code getByName} resolves anything that is not a literal, and {@code cafe}, {@code abc.def} and
     * {@code dead.beef} are spelled entirely in hex digits and dots. Measured on this JVM, each costs a
     * real DNS round trip (53.3ms, 27.9ms, 26.3ms) on a provisioning thread, for a string the appliance
     * supplied. A colon-carrying value that is not a valid literal is refused by the resolver without a
     * lookup (0.3ms), so the shape test only has to catch the hostname-shaped ones.
     */
    private static boolean isRoutable(String address) {
        String literal = address.split("%", 2)[0].trim();
        if (literal.isEmpty()) {
            return false;
        }
        if (!isAddressLiteral(literal)) {
            LOGGER.fine(() -> "ignoring mainIpAddress " + address + ", which is not an address literal");
            return false;
        }
        InetAddress parsed;
        try {
            parsed = InetAddress.getByName(literal);
        } catch (UnknownHostException e) {
            LOGGER.fine(() -> "ignoring unparseable mainIpAddress " + address);
            return false;
        }
        if (parsed.isLinkLocalAddress()) {
            LOGGER.fine(() -> "ignoring link-local " + address + "; nothing can connect to it");
            return false;
        }
        return true;
    }

    /**
     * Whether this string can only be an address literal, checked before it is handed to a resolver.
     *
     * <p>Two conditions, and both are needed. The character class rules out what a hostname may contain
     * and an address may not. The shape rules out the hostnames spelled entirely within that class:
     * {@code cafe} passes a hex-only test and then resolves. Only a colon, which no hostname carries, or
     * four dot-separated decimal groups can follow.
     *
     * <p>The range check on those groups is not pedantry. {@code 999.999.999.999} is four groups of
     * digits, fails {@code InetAddress}'s own literal parse, and falls through to a 29.6ms DNS lookup.
     * Measured, and the reason this does not stop at counting groups.
     */
    // Package-private for the test, deliberately. Its whole job is to stop a value reaching the resolver,
    // and that is invisible from primaryIpAddress: with the range check removed, 999.999.999.999 still
    // ends as Optional.empty, just 29.6ms later and via the network. An outcome assertion cannot see a
    // guard against a side effect, so this one is asserted where it can fail.
    static boolean isAddressLiteral(String literal) {
        boolean colon = false;
        for (int i = 0; i < literal.length(); i++) {
            char c = literal.charAt(i);
            if (c == ':') {
                colon = true;
            } else if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == '.')) {
                return false;
            }
        }
        return colon || isDottedQuad(literal);
    }

    /** Four dot-separated decimal groups, each in 0-255. Nothing else is an IPv4 literal. */
    private static boolean isDottedQuad(String literal) {
        String[] groups = literal.split("\\.", -1);
        if (groups.length != 4) {
            return false;
        }
        for (String group : groups) {
            if (group.isEmpty() || group.length() > 3) {
                return false;
            }
            for (int i = 0; i < group.length(); i++) {
                if (group.charAt(i) < '0' || group.charAt(i) > '9') {
                    return false;
                }
            }
            if (Integer.parseInt(group) > 255) {
                return false;
            }
        }
        return true;
    }

    @Override
    @NonNull
    public VmState state(@NonNull VmRef vm) {
        // Not through get(): a 404 here has to stay distinguishable. XO's own "no such VM" about this id is
        // the VM being gone, which the leaked-VM sweep treats as done, and any other 404 is a read that failed.
        String path = vmPath(vm.value()) + "?fields=power_state";
        RestTransport.RestResponse resp;
        try {
            resp = transport.send("GET", path, null, READ_TIMEOUT);
        } catch (IOException e) {
            throw new HypervisorException("GET " + path + ": transport error: " + e.getMessage(), e);
        }
        if (resp.status() == 404 && isNoSuchObject(resp.body(), vm.value())) {
            throw new VmGoneException("Xen Orchestra has no VM " + vm.value());
        }
        if (!resp.isSuccess()) {
            throw failure("GET", path, resp.status(), resp.body());
        }
        refuseAsyncAccepted("GET", path, resp);
        return powerState(parse("GET " + path, resp.body()).path("power_state").asText(""));
    }

    @NonNull
    private static VmState powerState(@NonNull String reported) {
        return switch (reported) {
            case "Halted" -> VmState.HALTED;
            case "Running" -> VmState.RUNNING;
            case "Paused" -> VmState.PAUSED;
            case "Suspended" -> VmState.SUSPENDED;
            default -> VmState.UNKNOWN;
        };
    }

    /**
     * Look up the VM a XAPI ref names, by a GET and nothing else (#364). The one call in this class that puts a
     * XAPI handle into a path, and the reason it may: XO resolves a ref wherever it takes a VM id, which is the
     * hazard {@link #unaddressable} refuses on every other verb, and a read is the one verb where resolving to the
     * wrong VM costs nothing. Whatever acts on the answer afterwards goes through {@link XapiEraVm#id()}.
     *
     * <p>The ref is the path segment, not a {@code filter=_xapiRef:"..."} query. Measured on the lab appliance
     * 2026-10-28, a quoted filter value matches as a case-insensitive substring: {@code "OpaqueRef:f0"} matched a
     * VM whose ref only starts that way. The path lookup is XO's own by-ref index, an exact key.
     *
     * <p>Empty only when XO answers its own no-such-VM 404 naming this ref, measured the same day on an all-zero
     * ref. That means no pool this appliance currently sees holds a VM with this ref, which is not the same as
     * the VM being gone: XO drops every object of a pool it is not connected to. Every other failure throws.
     *
     * @throws HypervisorException when {@code xapiRef} is not a XAPI ref, would address another route, or the
     *     read fails or answers a record missing an identifying field
     */
    @Override
    @NonNull
    public Optional<XapiEraVm> lookUpXapiEraVm(@NonNull String xapiRef) {
        if (!xapiRef.startsWith(VmRef.XAPI_REF_PREFIX)) {
            throw new HypervisorException("refusing to look up '" + xapiRef + "' as a XAPI ref: it does not start with "
                    + VmRef.XAPI_REF_PREFIX);
        }
        String refused = routeChange(xapiRef);
        if (refused != null) {
            throw new HypervisorException("refusing to address '" + xapiRef + "': " + refused);
        }
        String path = API + "/vms/" + xapiRef;
        RestTransport.RestResponse resp;
        try {
            resp = transport.send("GET", path, null, READ_TIMEOUT);
        } catch (IOException e) {
            throw new HypervisorException("GET " + path + ": transport error: " + e.getMessage(), e);
        }
        if (resp.status() == 404 && isNoSuchObject(resp.body(), xapiRef)) {
            return Optional.empty();
        }
        if (!resp.isSuccess()) {
            throw failure("GET", path, resp.status(), resp.body());
        }
        refuseAsyncAccepted("GET", path, resp);
        JsonNode record = parse("GET " + path, resp.body());
        String id = record.path("id").asText("");
        String uuid = record.path("uuid").asText("");
        String ref = record.path("_xapiRef").asText("");
        String pool = record.path("$pool").asText("");
        // Checked here so a malformed answer is a failed read, not a record whose blanks a caller compares. The
        // id through unaddressable too: it is what a caller will address afterwards, so it must not be a ref.
        if (id.isBlank() || uuid.isBlank() || ref.isBlank() || pool.isBlank() || unaddressable(id) != null) {
            throw new HypervisorException("GET " + path + ": the answer does not identify a VM: id '" + id + "', uuid '"
                    + uuid + "', _xapiRef '" + ref + "', $pool '" + pool + "'");
        }
        JsonNode owner = record.path("other").path(OwnerMarker.OWNER_KEY);
        List<String> tags = new ArrayList<>();
        for (JsonNode tag : record.path("tags")) {
            tags.add(tag.asText(""));
        }
        return Optional.of(new XapiEraVm(
                new VmRef(id),
                uuid,
                ref,
                record.path("name_label").asText(""),
                pool,
                powerState(record.path("power_state").asText("")),
                owner.isTextual() ? owner.asText() : null,
                tags));
    }

    /**
     * Stamp this backend's owner markers for {@code owner} on a VM {@link #lookUpXapiEraVm} found (#364), so the
     * ordinary teardown, and its {@code refuseUnlessOwned} gate, can take it from here. Answers the handle that
     * teardown addresses it by. The caller decides beforehand that this is the VM to take over; this method makes
     * sure it still is at the moment of writing, and never takes over someone else's.
     *
     * <p>The VM is read again by its id first, because a preview and its confirmation are separate requests:
     * its uuid and {@code _xapiRef} must still be the ones found, and it must carry no marker of another cloud or
     * another VM. Otherwise nothing is written. Unlike {@code markOwner}, which strips markers a clone inherited
     * from its template, a foreign marker here is never removed. On a clone it can only be inherited; on a VM
     * found by ref it may be someone else's claim, and removing it would be deciding a dispute this plugin cannot
     * see the other side of.
     *
     * <p>Then the two PUTs, each only for a marker the VM does not already carry, and reads until both show,
     * the way {@code markOwner} confirms its own (#357). A foreign marker turning up in one of those reads
     * aborts, and the markers this call added are deleted again: they were written on the strength of a read
     * that turned out not to be the whole story. Markers that never show also abort, and stay where they are,
     * since a DELETE would be as unconfirmable as the PUT was.
     *
     * @throws NotOwnedException when the VM changed since it was found, or carries another cloud's or VM's marker
     * @throws HypervisorException when a read or a write fails, or the markers do not show
     */
    @Override
    @NonNull
    public VmRef adoptXapiEraVm(@NonNull XapiEraVm found, @NonNull String owner) {
        if (owner.isBlank()) {
            throw new HypervisorException(
                    "refusing to take over " + found.id().value() + ": no owning cloud was named");
        }
        String vm = found.id().value();
        String path = vmPath(vm);
        JsonNode record = get(path);
        String uuid = record.path("uuid").asText("");
        String ref = record.path("_xapiRef").asText("");
        if (!uuid.equals(found.uuid()) || !ref.equals(found.xapiRef())) {
            throw new NotOwnedException("refusing to take over VM " + vm + ": it now reads uuid '" + uuid
                    + "' and ref '" + ref + "', not the '" + found.uuid() + "' and '" + found.xapiRef()
                    + "' it was found with. Nothing was written.");
        }
        String ownerTag = OWNER_TAG_PREFIX + owner;
        String selfTag = SELF_TAG_PREFIX + uuid;
        Set<String> present = tagSet(record.path("tags"));
        List<String> foreign = foreignMarkers(present, ownerTag, selfTag);
        if (!foreign.isEmpty()) {
            throw new NotOwnedException("refusing to take over VM " + vm + ": it carries " + foreign
                    + ", which names another cloud or another VM. Nothing was written.");
        }
        List<String> added = new ArrayList<>();
        for (String tag : List.of(ownerTag, selfTag)) {
            if (!present.contains(tag)) {
                call("PUT", path + "/tags/" + encodeSegment(tag), null, READ_TIMEOUT);
                added.add(tag);
            }
        }
        for (int read = 1; ; read++) {
            Set<String> tags = tagSet(get(path).path("tags"));
            foreign = foreignMarkers(tags, ownerTag, selfTag);
            if (!foreign.isEmpty()) {
                NotOwnedException refused = new NotOwnedException("refusing to take over VM " + vm + ": it now carries "
                        + foreign + ", which names another cloud or another VM. Removing the markers this attempt"
                        + " added: " + added + ".");
                for (String tag : added) {
                    try {
                        call("DELETE", path + "/tags/" + encodeSegment(tag), null, READ_TIMEOUT);
                    } catch (HypervisorException e) {
                        refused.addSuppressed(e);
                    }
                }
                throw refused;
            }
            if (tags.contains(ownerTag) && tags.contains(selfTag)) {
                return found.id();
            }
            if (read >= STRIP_READS) {
                throw new HypervisorException("VM " + vm + " still does not show " + ownerTag + " and " + selfTag
                        + " after " + read + " reads; it is not taken over, and the entry stays as it was");
            }
            try {
                pause.pause(STRIP_POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new HypervisorException("interrupted while confirming the owner markers on VM " + vm, e);
            }
        }
    }

    @NonNull
    private static Set<String> tagSet(@NonNull JsonNode tags) {
        Set<String> set = new LinkedHashSet<>();
        for (JsonNode tag : tags) {
            set.add(tag.asText(""));
        }
        return set;
    }

    /** Owner markers and uuid stamps in {@code tags} other than {@code ownerTag} and {@code selfTag}. */
    @NonNull
    private static List<String> foreignMarkers(@NonNull Set<String> tags, String ownerTag, String selfTag) {
        List<String> foreign = new ArrayList<>();
        for (String tag : tags) {
            boolean marker = tag.startsWith(OWNER_TAG_PREFIX) || tag.startsWith(SELF_TAG_PREFIX);
            if (marker && !tag.equals(ownerTag) && !tag.equals(selfTag)) {
                foreign.add(tag);
            }
        }
        return foreign;
    }

    /**
     * {@inheritDoc}
     *
     * <p>No disks are captured first, because there is nothing to capture: this route deletes them
     * unconditionally and offers no way to opt out. That happens to be exactly what the plugin wants, but
     * it is a capability lost rather than a setting chosen, and the ordering trap this interface warns
     * about is now XO's to get right.
     *
     * <p>The already-gone rule is the one the XAPI backend had, and exists for the same race (#145): two
     * teardowns can reach one VM, and an operator deleting it by hand beats both. XO answers a request for
     * an object it cannot resolve with <b>404</b>, which reports this method's goal state rather than a
     * failure. The status is what is matched, not the message, so a 404 quoted inside some other failure
     * cannot swallow a real one.
     */
    @Override
    public void destroyWithDisks(@NonNull VmRef vm, @NonNull String owner) {
        refuseForeignHandle(vm);
        if (!refuseUnlessOwned(vm, owner)) {
            return;
        }
        deleteVm(vm);
    }

    /**
     * Refuse to destroy a VM that does not carry both of this plugin's markers for {@code owner}: the owner
     * tag naming that cloud, and the uuid stamp naming the VM's own uuid. Answers false when XO says the VM
     * is already gone, which is the destroy's goal state.
     *
     * <p>The handle alone is not proof of ownership. It is persisted with the node and read back on every
     * teardown, so whatever produced the wrong handle -- a misrouted ref, a node file restored from the wrong
     * backup -- would otherwise reach a DELETE that, on this backend, also takes every disk. The two markers
     * are what {@code markOwner} stamps on every clone since 1.0.0, the first release with this backend.
     *
     * <p>Both tags, matched exactly. The owner tag alone is inherited by a hand-made copy of an agent (#249),
     * and a prefix match would let cloud {@code lab} claim a VM of cloud {@code lab-2}. The uuid stamp is
     * compared against the record's own uuid, not the XO id, for the reason {@code markOwner} gives.
     */
    private boolean refuseUnlessOwned(@NonNull VmRef vm, @NonNull String owner) {
        if (owner.isBlank()) {
            throw new HypervisorException("refusing to destroy " + vm.value() + ": no owning cloud was named");
        }
        String path = vmPath(vm.value()) + "?fields=uuid,tags";
        RestTransport.RestResponse resp;
        try {
            resp = transport.send("GET", path, null, READ_TIMEOUT);
        } catch (IOException e) {
            throw new HypervisorException("GET " + path + ": transport error: " + e.getMessage(), e);
        }
        if (resp.status() == 404 && isNoSuchObject(resp.body(), vm.value())) {
            LOGGER.info(() ->
                    "VM " + vm.value() + " was already gone when teardown reached it;" + " treating that as destroyed");
            return false;
        }
        if (!resp.isSuccess()) {
            throw failure("GET", path, resp.status(), resp.body());
        }
        JsonNode record = parse("GET " + path, resp.body());
        String uuid = record.path("uuid").asText("");
        Set<String> tags = new HashSet<>();
        for (JsonNode tag : record.path("tags")) {
            tags.add(tag.asText(""));
        }
        String ownerTag = OWNER_TAG_PREFIX + owner;
        String selfTag = SELF_TAG_PREFIX + uuid;
        if (uuid.isBlank() || !tags.contains(ownerTag) || !tags.contains(selfTag)) {
            throw new NotOwnedException("refusing to destroy VM " + vm.value() + ": it does not carry both '"
                    + ownerTag + "' and '" + SELF_TAG_PREFIX + "<its own uuid>', so it is not a VM cloud '" + owner
                    + "' provisioned. Its tags are " + tags + ".");
        }
        return true;
    }

    /** {@code DELETE /vms/{id}}, which on this backend takes the disks too. No ownership check: see the callers. */
    private void deleteVm(@NonNull VmRef vm) {
        String path = vmPath(vm.value());
        RestTransport.RestResponse resp;
        try {
            resp = transport.send("DELETE", path, null, ACTION_TIMEOUT);
        } catch (IOException e) {
            throw new HypervisorException("DELETE " + path + ": transport error: " + e.getMessage(), e);
        }
        // Checked here too, not only in call(): this verb talks to the transport directly, so it would
        // otherwise read a 202 as a completed teardown and drop the leaked-VM entry for a VM still running.
        refuseAsyncAccepted("DELETE", path, resp);
        if (resp.isSuccess()) {
            return;
        }
        if (resp.status() == 404 && isNoSuchObject(resp.body(), vm.value())) {
            LOGGER.info(() ->
                    "VM " + vm.value() + " was already gone when teardown reached it;" + " treating that as destroyed");
            return;
        }
        throw failure("DELETE", path, resp.status(), resp.body());
    }

    /**
     * Refuse a handle this backend never minted (#223). The removed XAPI client had the mirror of this check.
     *
     * <p>The XAPI side refused a foreign handle because XAPI answers one with {@code HANDLE_INVALID}, which
     * its already-gone rule read as "destroyed". This direction is worse, and the measurement is the reason
     * the guard is here rather than left to the appliance: <b>XO resolves a XAPI {@code OpaqueRef} wherever
     * it takes a VM id</b>. Measured on the lab pool 2026-09-20, {@code GET /rest/v0/vms/<OpaqueRef>}
     * returned the VM and {@code DELETE} answered 204. So a ref misrouted into an XO client does not
     * harmlessly 404; against the same pool it can destroy the VM the caller did not name.
     *
     * <p>The punctuation check is not decoration. Object ids come from XO and are deliberately not
     * percent-encoded on the way into the path ({@link #encodeSegment}'s contract), so a value carrying a
     * slash, a query or a fragment addresses a different route entirely. That route answers 404, and a bare
     * status check would have read it as a clean teardown. Both checks live in {@link #vmPath}, which every
     * verb now goes through; this method stays so destroy runs them before its ownership read.
     */
    private static void refuseForeignHandle(@NonNull VmRef vm) {
        vmPath(vm.value());
    }

    /**
     * {@code /rest/v0/vms/{id}}, refusing an id that would address anything else (#308). Every path that
     * takes a VM id is built here, so the check below cannot again end up on one verb only.
     */
    @NonNull
    private static String vmPath(@NonNull String id) {
        String refused = unaddressable(id);
        if (refused != null) {
            throw new HypervisorException("refusing to address '" + id + "': " + refused);
        }
        return API + "/vms/" + id;
    }

    /**
     * Why {@code id} cannot go into a path as one segment, or null when it can.
     *
     * <p>A deny-list of what changes the route, not an allow-list of what an id has looked like so far. A
     * slash, a query or a fragment addresses another route outright; a percent-escape or a dot segment can
     * be decoded or normalised into one on the way; a backslash is a slash to some proxies; whitespace and
     * control characters are not legal in a path at all. Anything else, {@code :} or {@code @} included, is
     * a legal path character and goes through. The width matters because of where the clone's id is
     * checked: after create_vm has made the VM, so every id refused there is a VM left behind, once per
     * provisioning retry. Every id measured so far was a plain UUID; this does not bet on that.
     */
    @CheckForNull
    private static String unaddressable(@NonNull String id) {
        // Here and not in vmPath, so the clone's preflight refuses a handle too, with its manual-removal message.
        if (id.startsWith(VmRef.XAPI_REF_PREFIX)) {
            return "that is a XAPI handle, and this is the Xen Orchestra backend. A VM is only addressable through"
                    + " the backend that created it; this appliance would resolve it and act on whatever it names.";
        }
        return routeChange(id);
    }

    /**
     * Why {@code id} would address a route other than {@code /vms/{id}}, or null when it would not. The half of
     * {@link #unaddressable} that is about the path's shape; {@link #lookUpXapiEraVm} runs only this half.
     */
    @CheckForNull
    private static String routeChange(@NonNull String id) {
        // Blank is deliberately not checked on its own: VmRef's constructor refuses it, and the raw ids read
        // here, create_vm's and the by-ref lookup's, are checked for blank before they get this far.
        boolean bad = id.equals(".") || id.equals("..");
        for (int i = 0; i < id.length() && !bad; i++) {
            char c = id.charAt(i);
            bad = c == '/' || c == '?' || c == '#' || c == '%' || c == '\\' || c <= ' ' || c == 0x7F;
        }
        // Then the parser the transport itself uses. A bracket, a brace, a pipe or a non-ASCII space passes the
        // list above and makes URI.create throw an unchecked exception at send time; measured on JDK 21, the
        // ASCII ones are " < > [ \ ] ^ ` { | }. Asking the parser keeps this in step with it rather than with
        // a list of what it was once seen to reject.
        if (!bad) {
            try {
                String path = API + "/vms/" + id;
                bad = !URI.create("https://xo" + path).getRawPath().equals(path);
            } catch (IllegalArgumentException e) {
                bad = true;
            }
        }
        return bad
                ? "not a VM id from this backend. It would address a different route, whose 404 reads as a VM"
                        + " already gone."
                : null;
    }

    /**
     * Whether a 404 body is XO saying it has no such object, rather than something else that answered.
     *
     * <p>Used to qualify the 404 that teardown treats as its goal state. The bare status check this
     * replaced was weaker than that: an appliance too old to route the call, a reverse proxy that does not
     * map {@code /rest/v0}, or a renamed route all answer 404, and every one of them was being recorded as a
     * clean teardown. The caller then stops retrying, so the VM becomes invisible to the plugin rather than
     * merely un-destroyed.
     *
     * <p>Checking only for an {@code error} field separated those today and would stop separating them the
     * day XO adds a catch-all handler answering unknown routes in JSON. Today it has none: the REST API
     * mounts no not-found handler, so an unrouted call falls through to Express's HTML page, measured on the
     * lab appliance (xo-server 5.208.3) as {@code Cannot PUT ...}. So this checks the shape XO's own 404
     * actually has. Every 404 its REST error handler produces comes from {@code noSuchObject(id, type)}
     * ({@code @xen-orchestra/rest-api} {@code generic-error-handler.middleware.mts}), which carries
     * {@code data: {id, type}}; measured the same way, {@code {"error":"no such VM <id>","data":{"id":
     * "<id>","type":"VM"}}}. {@code type} is not required, because {@code noSuchObject} is also called with
     * an id alone.
     *
     * <p>With an {@code expectedId}, the object must also be the one asked about. That was the XAPI
     * backend's already-gone rule too, which checked the error parameters name the very ref being destroyed, on
     * the stated grounds that the code alone is not enough: a generic handler cannot echo back an id it never parsed.
     * The message must also be the one XO's formatter builds from that id, {@code no such ${type || 'object'}
     * ${id}} ({@code xo-common/api-errors.js}), so a JSON 404 that happens to carry the id in {@code data}
     * is not taken for XO's. The cost is a dependency on that wording: were XO to change it, teardown would
     * stop recognising an already-deleted VM and report it as a failure, loudly, rather than pass something
     * it should not.
     *
     * <p>Without one, only the shape is asked about. That is the 404 hint's question: it has no object in
     * mind, only whether XO routed the call at all.
     */
    private static boolean isNoSuchObject(@CheckForNull String body, @CheckForNull String expectedId) {
        if (body == null || body.isBlank()) {
            return false;
        }
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(body);
        } catch (IOException notJson) {
            return false;
        }
        if (parsed == null || !parsed.path("error").isTextual()) {
            return false;
        }
        // No separate blank check: VmRef refuses a blank value, so when an id is expected, equality
        // already rules a blank one out.
        JsonNode id = parsed.path("data").path("id");
        if (!id.isTextual()) {
            return false;
        }
        if (expectedId == null) {
            return true;
        }
        JsonNode type = parsed.path("data").path("type");
        String named = type.isTextual() && !type.asText().isEmpty() ? type.asText() : "object";
        return expectedId.equals(id.asText())
                && ("no such " + named + " " + expectedId)
                        .equals(parsed.path("error").asText());
    }

    /**
     * {@inheritDoc}
     *
     * <p>Deliberately not {@code GET /rest/v0/ping}: that route is declared {@code @Security('none')}, so
     * it answers pong to an unauthenticated caller and would report a working connection for a token that
     * is wrong, missing, or expired. Listing pools is the cheap authenticated round trip, the same
     * reasoning that had the XAPI backend call {@code pool.get_all}.
     *
     * <p>Then one route probe, because authenticating proves nothing about whether the appliance serves the
     * call provisioning needs. {@code PATCH /vms/{id}} carries the sizing and the guest-data seed, and an xo-server too old
     * to route it (absent on 5.192.1, present on 5.208.3, #254) passes the pools read and fails only at the
     * first provision. See {@link #probePatchRoute()}.
     *
     * <p>The template-name field check also calls this and stays quiet when it throws, so on a too-old
     * appliance that field says nothing; Test Connection on the same form is what reports it.
     */
    @Override
    public void ping() {
        Map<String, String> pools = visiblePools();
        probePatchRoute();
        if (poolId != null && !pools.containsKey(poolId)) {
            // Checked here so Test Connection reports it. A typo in the pool would otherwise surface only as
            // every template name being absent, which blames the template field for the pool field's mistake.
            throw new HypervisorException("pool " + poolId + " is not visible to this token; it sees "
                    + describePools(pools) + ". Pick one of those, or leave the pool empty to use any of them.");
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>{@code GET /pools}, which is also the cheap authenticated round trip {@link #ping} needs. A pool's
     * {@code id} is its uuid on this route, and it is the same value a template reports as {@code $pool}
     * (read on the lab appliance, 2026-09-27), which is what makes a pool read here usable as the filter
     * {@link #resolveTemplate} applies.
     */
    @Override
    @NonNull
    public Map<String, String> visiblePools() {
        JsonNode pools = get(API + "/pools?fields=id,name_label");
        if (!pools.isArray()) {
            throw new HypervisorException(
                    "GET " + API + "/pools: expected a list of pools, got " + pools.getNodeType());
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (JsonNode pool : pools) {
            String id = pool.path("id").asText("");
            if (!id.isBlank()) {
                out.put(id, pool.path("name_label").asText(""));
            }
        }
        return out;
    }

    /** {@code "lab (23ac...), other (36f8...)"}, or {@code "no pools"}. */
    @NonNull
    public static String describePools(@NonNull Map<String, String> pools) {
        if (pools.isEmpty()) {
            return "no pools";
        }
        List<String> parts = new ArrayList<>();
        pools.forEach((id, label) -> parts.add(label.isBlank() ? id : label + " (" + id + ")"));
        return String.join(", ", parts);
    }

    /**
     * Ask whether the appliance routes {@code PATCH /vms/{id}}, without being able to change anything.
     *
     * <p>The target is the all-zero uuid, which no VM has, and the body is empty. Measured on the lab
     * appliance (xo-server 5.208.3) 2026-09-25: that request answers XO's own 404,
     * {@code {"error":"no such VM 0000...","data":{"id":"0000...","type":"VM"}}}, while a method the
     * appliance does not route on the same path answers Express's HTML page instead. The first means the
     * route exists and only the object is missing; the second is the too-old appliance.
     *
     * <p>Only the first answer passes, and it has to name the zero id. Everything else is a failure, 2xx
     * included: no real appliance can patch an object that does not exist, so a success means something
     * other than XO answered, and saying OK on that would be the green Test Connection this probe exists to
     * prevent. Any other failure goes through {@link #failure} and keeps its usual hint.
     *
     * <p>This checks the route, not the token's right to use it, and cannot be made to. XO's {@code acl}
     * middleware resolves the object before it checks any privilege ({@code acl.middleware.mts}, read at
     * {@code db8fe8d47}), so a missing VM is a 404 whatever the token may do; and the VM {@code PATCH} derives
     * the privileges it asks for from the fields present in the body ({@code actionsFromBody}), so
     * {@code {}} asks for none. A token that can list pools and may not update VMs therefore passes here and
     * meets its 403 at the first provision, which is where that is reported.
     */
    private void probePatchRoute() {
        String path = API + "/vms/" + PROBE_ID;
        RestTransport.RestResponse resp;
        try {
            resp = transport.send("PATCH", path, "{}", READ_TIMEOUT);
        } catch (IOException e) {
            throw new HypervisorException("PATCH " + path + ": transport error: " + e.getMessage(), e);
        }
        if (resp.status() == 404 && isNoSuchObject(resp.body(), PROBE_ID)) {
            return;
        }
        if (resp.isSuccess()) {
            throw new HypervisorException("PATCH " + path + ": HTTP " + resp.status() + " for a VM id that cannot"
                    + " exist. Xen Orchestra answers that with 404 naming the id, so something other than"
                    + " xo-server answered, and whether it can provision is unknown.");
        }
        HypervisorException refused = failure("PATCH", path, resp.status(), resp.body());
        if (resp.status() == 404 && !isNoSuchObject(resp.body(), null)) {
            throw new HypervisorException(
                    refused.getMessage() + specVerdict(), refused.getErrorCode(), refused.getErrorParams());
        }
        throw refused;
    }

    /**
     * Once the probe has found {@code PATCH} unrouted, say which appliance answered and why, from its own API
     * description (#258).
     *
     * <p>The version alone cannot say which of the two causes it is, because a proxy in front of a current
     * appliance and an old appliance give the probe the same answer. The spec can: it lists the routes this
     * appliance serves. If it lists {@code patch} on {@code /vms/{id}}, xo-server has the route and the
     * request was lost on the way. If it does not, the appliance predates the floor. That verdict does not
     * depend on comparing version strings, so a rest-api version we have never seen cannot mislead it.
     *
     * <p>Best effort. The probe has already failed and says why; a spec that cannot be read only costs the
     * extra sentence, and says so rather than leaving the reader to wonder whether it was looked for.
     */
    @NonNull
    private String specVerdict() {
        RestTransport.RestResponse resp;
        try {
            resp = transport.send("GET", SPEC_PATH, null, READ_TIMEOUT);
        } catch (IOException e) {
            return " Its API description could not be read either (" + SPEC_PATH + ": " + e.getMessage() + ").";
        }
        if (!resp.isSuccess()) {
            return " Its API description could not be read either (" + SPEC_PATH + ": HTTP " + resp.status() + ").";
        }
        JsonNode spec;
        try {
            spec = MAPPER.readTree(resp.body());
        } catch (IOException e) {
            spec = null;
        }
        if (spec == null || !spec.path("paths").isObject()) {
            return " Its API description at " + SPEC_PATH + " is not one this client can read.";
        }
        String version = spec.path("info").path("version").asText("");
        String reports = version.isBlank()
                ? "The appliance's API description names no version"
                : "The appliance reports REST API " + version;
        if (spec.path("paths").path("/vms/{id}").has("patch")) {
            return " " + reports + " and lists PATCH on /vms/{id}, so xo-server has the route: the likelier"
                    + " cause is a proxy between here and the appliance that does not forward PATCH.";
        }
        return " " + reports + " and does not list PATCH on /vms/{id}, so it predates " + PATCH_FLOOR
                + " and needs upgrading.";
    }

    /**
     * {@inheritDoc}
     *
     * <p>Nothing to release. Unlike XAPI, where a login allocates a session that has to be logged out, the
     * XO token is minted by an operator out of band and is what every request carries; there is no
     * per-client state on the appliance and closing must not revoke the operator's token.
     */
    @Override
    public void close() {
        // no session to release
    }
}

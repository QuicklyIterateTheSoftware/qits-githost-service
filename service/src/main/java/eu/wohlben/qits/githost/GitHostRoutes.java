package eu.wohlben.qits.githost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.eventstream.CausationHeader;
import eu.wohlben.qits.eventstream.CausationScope;
import eu.wohlben.qits.githost.persistence.RepositoryNameStore;
import io.quarkus.runtime.configuration.MemorySize;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.security.QuarkusHttpUser;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import org.eclipse.jgit.errors.IncorrectObjectTypeException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.errors.PackProtocolException;
import org.eclipse.jgit.errors.RevisionSyntaxException;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.pack.PackConfig;
import org.eclipse.jgit.transport.PacketLineOut;
import org.eclipse.jgit.transport.PreReceiveHook;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.jgit.transport.ReceivePack;
import org.eclipse.jgit.transport.RefAdvertiser.PacketLineOutRefAdvertiser;
import org.eclipse.jgit.transport.ServiceMayNotContinueException;
import org.eclipse.jgit.transport.TransferConfig;
import org.eclipse.jgit.transport.UploadPack;
import org.eclipse.jgit.transport.UploadPack.RequestPolicy;
import org.eclipse.jgit.transport.UploadPackInternalServerErrorException;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The in-process git smart-HTTP server, mounted at {@code /git/*} so workspace containers
 * can clone and push over {@code http://<qits-host>:<port>/git/<repoId>}.
 *
 * <p>Implemented as plain Vert.x routes driving JGit's {@link UploadPack}/{@link ReceivePack}
 * directly — deliberately NOT as a servlet. qits used to host this with JGit's {@code GitServlet}
 * on {@code quarkus-undertow}; that dependency broke the SPA the host used to share a process with,
 * and it has stayed out since. Raw routes are also what keeps the wire protocol the whole of what
 * this class does.
 *
 * <p>Every Git route requires {@code qits:admin} from an authenticated browser session, {@code
 * qits:system} from a machine token, {@code qits:git:external} from a workstation token, or {@code
 * qits:agent} / {@code qits:ci-run} from a commissioned agent or CI run. The role only opens the
 * door; what a push may touch is {@link RefScopeHook}'s. Repository ids remain identifiers, not
 * capabilities.
 * JGit here speaks the wire protocol and nothing else, and receive-pack is the
 * only writer this host has — a repository has no directory anyone could run git in.
 *
 * <p>Three things a push is checked against, in this order:
 *
 * <ul>
 *   <li>{@link RefScopeHook}: which refs this credential may push. A credential with a {@code
 *       git_refs} list pushes only those refs; a workstation token and a person push only {@code
 *       refs/heads/external/*}; a client token without a scope pushes nothing unless it holds
 *       {@code qits:system}, and then it is not restricted. Roles do not widen a scope. Before all
 *       of that, {@code refs/heads/maintenance/*} belongs to qits-maintenance, and only the {@code
 *       refs/heads/maintenance/automations/*} slice of it is reachable at all (qits-1133): only its
 *       bump runs (a {@code qits:ci-run} JWT with {@code context_kind} {@code ci-run} whose list
 *       names the branch exactly) may create, update or delete one of those, and every other
 *       credential is refused there, {@code qits:system} included. A {@code maintenance/<group>}
 *       branch — anything else under the owned prefix, the shape qits-maintenance pushed before
 *       qits-1133 — is refused outright for every credential, bump runs included: nothing composes
 *       such a push any more, and the retirement is enforced here rather than merely followed.
 *       Deleting one that already exists goes through a door this hook does not sit in front of —
 *       qits-githost's {@code DELETE /githost/api/repositories/{repoId}/branches/{name}}, which
 *       qits-maintenance's {@code AutomationBranchSweep} calls with its own {@code qits:system}
 *       bearer. The scope is captured on the event loop ({@link #snapshotPushScope}).
 *   <li>{@link ProtectedRefHook}, the default branch's seatbelt. It is not an authorization system
 *       — it guards exactly one ref per repo (the bare's {@code HEAD}) against a reflex {@code git
 *       push … main}, and it ships inert. See that class for the mechanism, the two push-option
 *       bypasses and why they are options rather than headers.
 *   <li>{@link CommitMessageHook}: every commit new to the repository must have a message one of
 *       {@link CommitMessageVariants} accepts, on every repository and for every pusher. Only the
 *       first push into a repository with no ref at all is not checked — it adopts its history.
 * </ul>
 *
 * <p>Two addressing schemes, and they are not two ways of saying the same thing:
 *
 * <ul>
 *   <li><b>name-addressed</b> {@code /git/:projectId/:repoName} — <b>the public clone url</b>, and
 *       the only address anything above the projects↔githost seam ever holds: CI, the daemons, a
 *       deploy push, a human. {@code repoName} is resolved through the {@link
 *       RepositoryNameResolver} port to a storage id — answered from this host's own name index
 *       alone ({@link StoredRepositoryNameResolver}), which qits-projects keeps current by pushing
 *       every repository's names through the name door below. The first segment may be the
 *       project's id or its slug. {@code (projectId, repoName)} is what a push then ECHOES onto its
 *       events, as the pusher spelled them. It is also what lets committed relative submodule urls
 *       ({@code ../<name>.git}) resolve natively against a sibling, with no {@code
 *       submodule.<name>.url} override. A name the index does not hold is a 404.
 *   <li><b>id-addressed</b> {@code /git/:repoId} — the opaque storage id, handed straight to the
 *       store. <b>Internal plumbing for qits-projects</b>, which mints that id and is the one
 *       service that may speak it; a UUID clone url is never published and never leaks upward. When
 *       {@code qits.githost.storage-client} names the projects service's client, every route of this
 *       scheme demands the role {@code clients/<that client>} and nothing else opens it — see
 *       {@link #storageSchemeRefused}. The two <b>content reads</b> take one further list, {@code
 *       qits.githost.content-readers}, and nothing else does — see {@link #contentReaders}.
 * </ul>
 *
 * <p>The three smart-HTTP endpoints hang off each scheme:
 *
 * <ul>
 *   <li>{@code GET …/info/refs?service=git-(upload|receive)-pack} — the ref advertisement.
 *   <li>{@code POST …/git-upload-pack} — fetch/clone negotiation + packfile.
 *   <li>{@code POST …/git-receive-pack} — push.
 * </ul>
 *
 * <p>Beside those, four lifecycle routes on the id-addressed base only — not served
 * name-addressed, since a name is an alias for an id that has to already exist:
 *
 * <ul>
 *   <li>{@code PUT …/:repoId} {@code {"defaultBranch": "main"}} — create, idempotently: 201 when
 *       this call created the repository, 200 when one was already there.
 *   <li>{@code GET …/:repoId} — {@code {"repoId", "defaultBranch"}} for a repository that exists,
 *       404 otherwise.
 *   <li>{@code HEAD …/:repoId} — the same existence question with no body.
 *   <li>{@code DELETE …/:repoId} — delete the repository: 204 when it existed and its rows are
 *       gone, 404 when this host holds no such repository. No body either way.
 * </ul>
 *
 * <p>And the <b>name door</b>, on the same base and behind the same guard — qits-projects telling
 * this host what a repository is called, so the public scheme answers from this host's own index
 * ({@link StoredRepositoryNameResolver}) and never has to ask qits-projects:
 *
 * <ul>
 *   <li>{@code PUT …/:repoId/names} {@code {"projectId", "projectSlug", "names": [...],
 *       "revision"}} — replace the repository's whole name set, if {@code revision} is newer than
 *       the one held: 200 {@code {"repoId", "projectId", "projectSlug", "names", "revision",
 *       "applied"}}, where a stale statement is {@code "applied": false} and answers the held set.
 *       400 for a malformed statement, 404 for a repository this host does not hold — and nothing
 *       written either way. A name another repository of the project held moves to this one.
 *   <li>{@code GET …/:repoId/names} — the held set, the same shape without {@code applied}; a
 *       repository whose names were never stated answers {@code "names": []} at revision {@code -1}
 *       with a null project. 404 for a repository this host does not hold.
 * </ul>
 *
 * <p>These give a caller (qits-projects) a way to provision a repository over the wire instead of
 * {@code git init --bare} on the shared volume — see {@code projects-volume-decoupling-plan.md}
 * §2. The delete verb, withheld while the plan was written, is the same argument run the other way:
 * qits-projects deletes repository rows, and without a verb here every one of them left a bare
 * behind at an id nobody holds any more.
 *
 * <p>And one route on the bare collection:
 *
 * <ul>
 *   <li>{@code GET /git} — {@code {"repositories": ["<repoId>", …]}}, every repository
 *       this host serves, sorted lexicographically.
 * </ul>
 *
 * <p>That listing was withheld on purpose while nothing needed it (the same plan's §2.1, "no
 * enumerate verb"); the decision is reversed rather than left standing, because a caller that cannot
 * ask has to be told out of band by whoever creates a repository. It answers STORAGE ids, so it is
 * part of the id-addressed scheme and guarded with it — a caller enumerating repositories to act on
 * them wants qits-projects' listing, which answers names. It is one segment shorter than every route
 * above it, so it shadows none of them.
 *
 * <p>And two <b>content reads</b>, served on <b>both</b> schemes:
 *
 * <ul>
 *   <li>{@code GET …/:repoId/blob/:rev/<path>} and {@code GET …/:projectId/:repoName/blob/:rev/
 *       <path>} — the raw bytes at that path in that revision.
 *   <li>{@code GET …/:repoId/tree/:rev[/<path>]} and {@code GET …/:projectId/:repoName/tree/:rev[/
 *       <path>]} — {@code {"entries":[{"name","type"}]}} for the directory there; no path is the
 *       root tree. A submodule gitlink is typed {@code commit} and carries the {@code sha} it pins.
 *       {@code ?recursive=true} walks every blob and gitlink beneath the directory in one answer
 *       instead — trees are not listed and a gitlink is not descended into — with each entry
 *       carrying its {@code path} relative to the listed directory alongside {@code name}. See
 *       {@link #serveTree(RoutingContext, OpenedRepo, String, String)}.
 * </ul>
 *
 * <p>The wire protocol has no blob-at-path verb, so a consumer that wanted one file had to keep a
 * local clone and re-fetch it. Both routes answer at any revision the repository holds — a full sha
 * as readily as a branch name — which is what lets a post-receive consumer read the exact pushed
 * commit instead of racing the branch, and both carry the resolved commit in {@value
 * #COMMIT_SHA_HEADER}. They are reads, but follow the same Git HTTP authentication policy as every
 * other route here. The name-addressed pair is what lets qits-ci read a pipeline config and
 * qits-deployments read a deploy spec without ever holding a storage id.
 */
@ApplicationScoped
public class GitHostRoutes {

  private static final Logger LOG = Logger.getLogger(GitHostRoutes.class);

  /**
   * Repo ids are UUIDs; allow only their character set, no path separators or leading dash — so a
   * traversal-shaped id ({@code ..}, a slash, a dotted name) is refused rather than looked up.
   */
  private static final String REPO_ID_PATTERN = "[A-Za-z0-9][A-Za-z0-9-]{0,63}";

  /**
   * The mount point. It was {@code /artifacts/git} while the host lived inside qits-artifacts;
   * standing alone it drops the borrowed prefix, because qits-gateway routes VERBATIM by prefix.
   *
   * <p><b>It is not this service's segment.</b> The segment is {@code /githost} — the REST API and the
   * non-application root are both under it — and {@code /git} is an EXTRA prefix on the
   * same gateway entry, carried because git owns this spelling and no config key can move it.
   *
   * <p>Git treats whatever comes before the suffixes as an opaque base and appends {@code
   * /info/refs}, {@code /git-upload-pack} and {@code /git-receive-pack} itself, so a base of any
   * depth works. This one is a cross-repo contract — qits-ci's pipeline-config fetch and the
   * workspace daemon's provisioner both clone from it — so moving it is a cutover, not an edit.
   */
  private static final String BASE = "/git";
  private static final String BOOTSTRAP_BASE = "/bootstrap-git";

  private static final String UPLOAD = "git-upload-pack";
  private static final String RECEIVE = "git-receive-pack";

  /** Where {@link #snapshotPushScope} leaves the push's {@link RefScopeHook.Scope} for the worker. */
  private static final String PUSH_SCOPE_KEY = GitHostRoutes.class.getName() + ".pushScope";

  /**
   * The namespace qits-idp mints a client's SELF-ROLE into: every bearer it issues carries {@code
   * clients/<its own client id>} beside whatever roles that client is configured with. Nobody grants
   * it, nobody can ask for someone else's, and it names exactly one client — which is what makes it
   * usable as "this caller IS qits-projects" rather than as another privilege to hand out.
   */
  private static final String CLIENT_ROLE_PREFIX = "clients/";

  /**
   * The resolved commit, on every content response. <b>Not</b> an {@code X-Qits-} name: qits-gateway
   * strips that whole prefix unconditionally, so a header spelled that way would reach a caller
   * through qits-net and vanish through the gateway — the same trap that makes the push bypasses
   * push options rather than headers.
   *
   * <p>It is what makes a read at a branch name useful: the caller learns which commit it actually
   * got, so a later read can be pinned to that sha rather than to a ref that has since moved.
   */
  static final String COMMIT_SHA_HEADER = "Git-Commit-Sha";

  /**
   * The largest blob {@link #serveBlob} hands back; anything larger is a {@code 413} naming this
   * number. Sized for source files — a pipeline config, a lockfile, a Dockerfile — because that is
   * what a content read is for; a consumer that wants a repository's bytes in bulk clones it.
   *
   * <p>Stated as a constant rather than a config key on purpose: it is a property of what this route
   * is for, not a deployment's choice, and a knob would invite raising it until the read is a
   * memory allocation on an authenticated route. The whole blob is held in memory —
   * the same reason {@link #maxNegotiationSize} sits far below the wire ceiling.
   */
  private static final int MAX_BLOB_BYTES = 8 * 1024 * 1024;

  /**
   * What a {@code :rev} may look like: a full sha or a ref name. No leading dash or dot, no {@code
   * ..}, no whitespace — the argv-safety discipline every user-supplied ref gets — and no {@code
   * ^~@{}:}, which keeps a rev a NAME rather than a revision expression. {@code HEAD@{2}} and
   * {@code main^{tree}} are things {@link Repository#resolve} would happily answer; refusing them
   * keeps this route's contract to "a sha or a ref" instead of to whatever JGit's parser accepts.
   *
   * <p>Slashes are allowed, because {@code feature/x} is a branch name. They cannot arrive as path
   * separators — {@code :rev} is one path segment — so a slashy ref is written {@code %2F}, decoded
   * by {@link #decodePercent} before this check runs.
   */
  private static final String REV_PATTERN = "[A-Za-z0-9][A-Za-z0-9._/-]{0,254}";

  /** The longest repository-relative path a content read will look up. */
  private static final int MAX_PATH_LENGTH = 1024;

  /**
   * The JSON body limit for the lifecycle {@code PUT} — a {@code {"defaultBranch": "…"}} document,
   * nowhere near what a negotiation needs. Stated explicitly rather than inherited, for the same
   * reason {@link #maxNegotiationSize} is: {@code BodyHandler.create()} defaults to 10 MiB, and a bound this far
   * under that is what keeps a stray large body a 413 instead of a memory allocation.
   */
  private static final long LIFECYCLE_BODY_LIMIT = 4096;

  /**
   * The JSON body limit for {@code PUT …/:repoId/names}. Larger than {@link #LIFECYCLE_BODY_LIMIT}
   * because a name set is a list, and still a document rather than a payload: a repository has a
   * handful of names, and 64 KiB is hundreds of them at their longest.
   */
  private static final long NAMES_BODY_LIMIT = 64 * 1024;

  /** The longest project id the name door accepts — the column it lands in. */
  private static final int MAX_PROJECT_ID_LENGTH = 64;

  /** The longest project slug or repository name the name door accepts — the column it lands in. */
  private static final int MAX_NAME_LENGTH = 255;

  /**
   * The largest {@code git-upload-pack} REQUEST this host buffers — a fetch's negotiation, its
   * {@code want}/{@code have} lines — and the reason it is spelled out rather than inherited.
   *
   * <p><b>It bounds no push, and no pack.</b> It was {@code qits.repositories.git.max-pack-size}
   * until qits-2512, when receive-pack stopped buffering: a push is now streamed into JGit through a
   * {@link RequestInputStream} with no size limit at all, because the 64M that used to bind every
   * push was a property of holding the pack in heap, not of anything a push should be refused for
   * (the screenshot-baselines automation's ~6400-file commit was its first casualty). The
   * negotiation is the one body still buffered, and it is small: a want line per ref fetched and a
   * have line per commit the client offers. 64M — the old pack number, kept — leaves a fetch of a
   * very large repository's history every margin it could need.
   *
   * <p>Stated, because {@code BodyHandler.create()} is <em>not</em> unlimited: vertx-web's {@code
   * BodyHandlerImpl} defaults its {@code bodyLimit} to 10 MiB, and before the limit was explicit
   * every push over 10 MB was silently 413'd. It must also stay well below {@code
   * quarkus.http.limits.max-body-size}: a body behind a {@link BodyHandler} lands in heap, so
   * inheriting a ceiling sized for streaming would turn a large request into a large allocation on
   * an authenticated route.
   */
  @ConfigProperty(name = "qits.repositories.git.max-negotiation-size", defaultValue = "64M")
  MemorySize maxNegotiationSize;

  /**
   * Where {@link #holdRequestBody} leaves the request's event-loop {@link io.vertx.core.Context},
   * for the worker to hand {@link RequestInputStream} — every call on the request has to go back to
   * that context, and the worker cannot be relied on to name it.
   */
  private static final String REQUEST_CONTEXT_KEY = "qits.githost.request-context";

  /**
   * The client id whose SELF-ROLE opens the id-addressed scheme — qits-projects' service client, the
   * one caller with a legitimate reason to speak storage ids. Set it and every id-addressed route
   * demands {@code clients/<value>} EXCLUSIVELY: {@code qits:admin} and {@code qits:system} do not
   * open them, so a caller that "just uses the storage url" meets a 403 naming the design instead of
   * quietly building on an internal address.
   *
   * <p><b>Unset is the compat arm and the shipped default</b>: the routes then behave exactly as
   * they always did, under the class-wide role policy alone. That is what lets the guard land before
   * qits-idp mints the claim (WP-J) and before a bootstrap wires the key, and it is the kill switch
   * if the claim ever stops arriving — a live platform is one env removal away from serving again.
   *
   * <p>An {@code Optional}, never a {@code String} with an empty default: SmallRye reads a
   * configured-empty value as <em>absent</em>, so a {@code String} injection of an unset key kills
   * the packaged binary at boot with "Failed to load config value of type java.lang.String" — the
   * trap {@code MirrorUpstream.endpointOverride} documents and {@code PackagedProcessIT} caught.
   */
  @ConfigProperty(name = "qits.githost.storage-client")
  Optional<String> storageClient;

  /**
   * TEMPORARY (qits-3140, removed in qits-3158): the service client whose commissioned {@code
   * githost-sync} token is the githost sync credential ({@link SyncCredential}). Unset, no token is.
   */
  @ConfigProperty(name = "qits.githost.sync-client")
  Optional<String> syncClient;

  /**
   * The roles admitted to the id-addressed <b>content reads</b> — {@code blob} and {@code tree} —
   * <b>beside</b> {@link #storageClient}'s self-role, and to nothing else on that scheme. A list,
   * because it is a set of sanctioned identities rather than one caller: {@code
   * clients/<some client>} for a peer that presents its own bearer, a platform role such as {@code
   * qits:system} for one that reaches this host through the forwarded-header pair.
   *
   * <p><b>Why the content reads and not the scheme</b>, which is the whole of the reasoning
   * {@link #storageSchemeRefused} makes one paragraph further down. That guard's argument is about
   * an ADDRESS: {@code /git/<repoId>} is storage plumbing, so speaking it must mean "the caller IS
   * qits-projects" rather than "the caller is privileged", and every route that CLONES, PUSHES,
   * CREATES, DELETES or ENUMERATES stays exactly that closed. A blob read is a different act. It
   * takes no ref, moves no byte into this host, and answers only what the same caller may already
   * read name-addressed — the file, at the revision, of a repository it was told about. What it
   * needs the id for is that the caller was handed an id and no name: qits-deployments reads a
   * released repository's {@code .config/qits/deployments.yml} out of a {@code SoftwareRelease},
   * whose repository coordinate is the storage id (the name pair is newer than the event and still
   * absent from the ones already in the log). Refusing that read is the platform's own deployer
   * being told to stop holding an address nothing else offered it — measured on 2026-09-04 as
   * thirteen {@code deployment spec unreadable … the git host answered 403} rows, one per release,
   * each one a deployment that had to be replayed by hand.
   *
   * <p><b>The 403 was also the wrong SHAPE of answer</b>, which is why this is a fix rather than a
   * grant. The deployer reads name-addressed first and falls back to the id url on a 404, so a
   * refusal here surfaced as a 403 on a read whose real story was "there is no such name" — a
   * status a caller cannot act on, in place of one it can.
   *
   * <p><b>Unset is today's behaviour, byte for byte</b>, and an empty value is unset: the content
   * reads then demand the storage client's self-role like every other id-addressed route. A value
   * naming a role broader than one client — {@code qits:system} is the live one — is a deliberate
   * widening and should be read as such: it says every machine on the platform may read a blob by
   * storage id, and still nothing more.
   *
   * <p>An {@code Optional}, never a {@code List} with an empty default, for the reason
   * {@link #storageClient} states: SmallRye reads a configured-empty value as absent, and a
   * non-optional injection of an unset key kills the packaged binary at boot.
   */
  @ConfigProperty(name = "qits.githost.content-readers")
  Optional<List<String>> contentReaders;

  @ConfigProperty(name = "qits.bootstrap.ingress.git.enabled", defaultValue = "false")
  boolean bootstrapIngressEnabled;

  @ConfigProperty(name = "qits.bootstrap.ingress.git.secret-hash", defaultValue = "disabled")
  String bootstrapIngressSecretHash;

  @ConfigProperty(name = "qits.bootstrap.ingress.git.repository", defaultValue = "disabled")
  String bootstrapIngressRepository;

  @ConfigProperty(
      name = "qits.bootstrap.ingress.git.ref-pattern", defaultValue = "refs/heads/disabled")
  String bootstrapIngressRefPattern;

  @ConfigProperty(name = "qits.bootstrap.ingress.git.expires-at", defaultValue = "1970-01-01T00:00:00Z")
  Instant bootstrapIngressExpiresAt;

  @Inject Instance<RepositoryNameResolver> repositoryNames;

  /**
   * Who is told about a push. A port with any number of implementations, {@code 0} included: the
   * shipped one turns the receive commands into {@code SCMPublish*}/{@code SCMDelete*} events and
   * hands them to the platform bus, and a deployment without it serves git and announces nothing.
   */
  @Inject Instance<ScmAnnouncer> announcers;

  @Inject ProtectedRefHook protectedRefs;

  @Inject CommitMessageHook commitMessages;

  /**
   * Where repositories live: packs, pack indexes and refs as blobs in this service's own store. The
   * one seam between these routes and the bytes, and the only class here that knows there is one.
   */
  @Inject GitRepositoryProvider provider;

  /** The name index the name door writes and the shipped resolver reads. */
  @Inject RepositoryNameStore repositoryNameStore;

  /** Parses the name door's body: a {@link JsonNode}, never a bound DTO (the native-image rule). */
  @Inject ObjectMapper objectMapper;

  /**
   * A resolved repository plus <b>the address it was reached by</b>: the storage id the post-receive
   * hook needs, and the {@code (projectId, repoName)} the request carried when it used the public
   * scheme.
   *
   * <p>The two name fields are {@code null} on the id-addressed scheme, and a push there therefore
   * announces without them. That is correct rather than a gap: the id scheme is qits-projects'
   * mirror syncing history the platform has already announced under its public name.
   */
  private record OpenedRepo(String repoId, String projectId, String repoName, Repository repo) {}

  /**
   * Register the routes on the main Vert.x router (root path — NOT under {@code
   * quarkus.rest.path}). Blocking: JGit's UploadPack/ReceivePack do synchronous stream I/O against
   * whatever storage backs the repository, so they run on a worker thread.
   *
   * <p><b>The two POST bodies are read differently</b> (qits-2512). An upload-pack request — a
   * fetch's negotiation, small — is buffered by a {@link BodyHandler} bounded by {@link
   * #maxNegotiationSize}. A receive-pack request is the pack itself, of any size, and is never
   * buffered: its chain opens with {@link #holdRequestBody}, which keeps the request paused through
   * the auth and scope handlers and the hop to the worker, and the worker then streams it into
   * JGit through a {@link RequestInputStream} with backpressure. There is no pack-size limit.
   *
   * <p>{@link #BASE} is spelled out here as a literal because these are raw Vert.x routes: no
   * config key moves them, and there is nothing else in this process for them to be relative to.
   * The gateway routes {@code /git/*} verbatim, so the segment has to be in the route.
   *
   * <p>The two-segment name-addressed routes and the one-segment id-addressed routes never collide:
   * they differ in path length, so Vert.x dispatches each unambiguously. Prefixing both with the
   * same fixed segment preserves that — four path segments against five — and every handler reads
   * its parameters {@link RoutingContext#pathParam(String) by name}, never by position, so nothing
   * here depends on where in the path a parameter happens to sit.
   *
   * <p><b>The content reads are the exception, and their order here is load-bearing.</b> They carry
   * a literal segment ({@code blob}, {@code tree}) and a tail that may hold slashes, so path length
   * decides nothing: {@code /git/A/blob/B/C…} and {@code /git/P/N/blob/R/C…} are the same shape
   * whenever the segment that has to be the literal happens to hold it. Exactly two families
   * overlap, both requiring the literal TWICE — {@code /git/A/blob/blob/…} and {@code
   * /git/A/tree/tree/…} — plus the clone shape {@code /git/P/<blob|tree>/info/refs}, which is a
   * repository CALLED blob or tree. So the name-addressed pair is registered FIRST, the public
   * reading is tried first, and each handler hands the request back to the router when its own
   * reading finds nothing: the name routes on a resolver MISS (never on an outage), the id routes on
   * the clone shape ({@link #contentReadIsNotAClone}). Nothing is unreachable because of what it is
   * called, and no shape is answered by two routes.
   */
  void init(@Observes Router router) {
    // The collection, on the base itself: one segment shorter than every route below, so Vert.x can
    // never dispatch a per-repo request here or a collection request there — the same path-length
    // argument the two addressing schemes rest on. Blocking like the rest, because enumerating is
    // a query against the pack catalog.
    router.get(BASE).handler(this::requireStorageClient).blockingHandler(this::listRepositories);

    router
        .get(BASE + "/:repoId/info/refs")
        .handler(this::requireStorageClient)
        .blockingHandler(rc -> infoRefs(rc, open(rc, "repoId")));
    router
        .post(BASE + "/:repoId/git-upload-pack")
        .handler(negotiationBodyHandler())
        .handler(this::requireStorageClient)
        .blockingHandler(rc -> service(rc, UPLOAD, open(rc, "repoId")));
    router
        .post(BASE + "/:repoId/git-receive-pack")
        .handler(this::holdRequestBody)
        .handler(this::requireStorageClient)
        .handler(this::snapshotPushScope)
        .blockingHandler(rc -> service(rc, RECEIVE, open(rc, "repoId")));

    router
        .put(BASE + "/:repoId")
        .handler(lifecycleBodyHandler())
        .handler(this::requireStorageClient)
        .blockingHandler(this::createRepository);
    router
        .get(BASE + "/:repoId")
        .handler(this::requireStorageClient)
        .blockingHandler(this::describeRepository);
    router
        .head(BASE + "/:repoId")
        .handler(this::requireStorageClient)
        .blockingHandler(this::headRepository);
    router
        .delete(BASE + "/:repoId")
        .handler(this::requireStorageClient)
        .blockingHandler(this::deleteRepository);

    // The name door: two segments, so it shadows nothing. The lifecycle verbs are one segment, and
    // every name-addressed route is three or more (`/git/<project>/names/info/refs` is a clone of a
    // repository CALLED names, and still reaches its route). The content-read regexes demand a
    // literal blob/tree segment plus a rev, so they cannot match it either.
    router
        .put(BASE + "/:repoId/names")
        .handler(namesBodyHandler())
        .handler(this::requireStorageClient)
        .blockingHandler(this::putRepositoryNames);
    router
        .get(BASE + "/:repoId/names")
        .handler(this::requireStorageClient)
        .blockingHandler(this::getRepositoryNames);

    // The content reads. Registered with regexes so the tail can hold slashes, the
    // MavenPaths/NpmPaths shape: every group is (?<named>…) or (?:…), because vertx-web silently
    // falls back to positional param0…N when the count disagrees. The rev group is deliberately
    // LOOSE here and validated in the handler — a malformed rev is a 400 that says so, not a 404
    // that sends the caller looking for a repository.
    //
    // NAME-ADDRESSED FIRST: it is the public scheme, and a miss hands the request on rather than
    // answering it (see the init javadoc for the two shapes that overlap and why length settles
    // nothing here). The storage-scheme guard is deliberately NOT a route handler on the two
    // id-addressed content routes: they carry the clone hand-off, and a guard in front of it would
    // 403 a name-addressed clone of a repository called `blob` before the hand-off ever ran. It is
    // checked inside those handlers instead, after the hand-off — and it is the CONTENT reading of
    // it there (contentReadRefused), which is the one place qits.githost.content-readers applies.
    router.getWithRegex(namedBlobRoute()).blockingHandler(this::serveBlobByName);
    router.getWithRegex(namedTreeRoute("")).blockingHandler(this::serveTreeByName);
    router.getWithRegex(namedTreeRoute("/(?<path>.*)")).blockingHandler(this::serveTreeByName);

    router.getWithRegex(blobRoute()).blockingHandler(this::serveBlob);
    router.getWithRegex(treeRoute("")).blockingHandler(this::serveTree);
    router.getWithRegex(treeRoute("/(?<path>.*)")).blockingHandler(this::serveTree);

    router
        .get(BASE + "/:projectId/:repoName/info/refs")
        .blockingHandler(rc -> byName(rc, opened -> infoRefs(rc, opened)));
    router
        .post(BASE + "/:projectId/:repoName/git-upload-pack")
        .handler(negotiationBodyHandler())
        .blockingHandler(rc -> byName(rc, opened -> service(rc, UPLOAD, opened)));
    router
        .post(BASE + "/:projectId/:repoName/git-receive-pack")
        .handler(this::holdRequestBody)
        .handler(this::snapshotPushScope)
        .blockingHandler(rc -> byName(rc, opened -> service(rc, RECEIVE, opened)));

    // No normal deployment enables these routes.  The short-lived bootstrap ingress rewrites only
    // the three smart-HTTP shapes here and carries an opaque capability whose hash, repository,
    // ref namespace and deadline exist solely in the seed compose environment.
    if (bootstrapIngressEnabled) {
      BootstrapIngressCredential credential = new BootstrapIngressCredential(
          new BootstrapIngressCredential.Config(true, bootstrapIngressSecretHash,
              bootstrapIngressRepository, bootstrapIngressRefPattern, bootstrapIngressExpiresAt));
      router.get(BOOTSTRAP_BASE + "/:repoId/info/refs")
          .handler(rc -> bootstrapPermit(rc, credential))
          .blockingHandler(rc -> infoRefs(rc, open(rc, "repoId")));
      router.post(BOOTSTRAP_BASE + "/:repoId/git-upload-pack")
          .handler(negotiationBodyHandler())
          .handler(rc -> bootstrapPermit(rc, credential))
          .blockingHandler(rc -> service(rc, UPLOAD, open(rc, "repoId")));
      router.post(BOOTSTRAP_BASE + "/:repoId/git-receive-pack")
          .handler(this::holdRequestBody)
          .handler(rc -> bootstrapPermit(rc, credential))
          .handler(rc -> snapshotBootstrapPushScope(rc, credential))
          .blockingHandler(rc -> service(rc, RECEIVE, open(rc, "repoId")));
    }
  }

  /**
   * The id-addressed scheme's guard, as a route handler: it either passes the request on or ends it
   * with a 403 that names the design. Used on every id-addressed route except the two content ones,
   * which check the same thing inside their handler so the clone hand-off keeps its precedence.
   */
  private void requireStorageClient(RoutingContext rc) {
    if (!storageSchemeRefused(rc)) {
      rc.next();
    }
  }

  /**
   * Whether this request must be refused because the id-addressed scheme is closed to it, ending the
   * response with a 403 when it is.
   *
   * <p><b>Unset {@code qits.githost.storage-client} means no</b>, always: the scheme then behaves
   * exactly as it did before this guard existed, which is the arm a live platform runs on until the
   * cutover.
   *
   * <p>Set, it demands the configured client's SELF-ROLE — {@code clients/<value>}, which qits-idp
   * mints into that client's bearers and nobody else's — and <b>nothing else opens the scheme</b>.
   * {@code qits:admin} and {@code qits:system} are deliberately not enough: the point is not that
   * the caller is privileged, it is that the caller IS qits-projects. A storage id is not an address
   * anything else may hold, and a 403 here is how that stops being advice.
   *
   * <p>The role arrives through the ordinary quarkus-oidc groups plumbing, so there is nothing to
   * parse: the identity either carries it or it does not.
   *
   * <p><b>The two CONTENT reads ask a wider question</b>, {@link #contentReadRefused}, and they are
   * the only routes that do: reading one path at one revision is not the same act as cloning,
   * pushing or provisioning by storage id. Everything else on the scheme comes here.
   */
  private boolean storageSchemeRefused(RoutingContext rc) {
    return refusedUnlessAdmitted(rc, List.of());
  }

  /**
   * The same guard as {@link #storageSchemeRefused}, with {@link #contentReaders} admitted too — the
   * id-addressed {@code blob} and {@code tree} handlers' spelling of it and the only one.
   *
   * <p>Kept as a second method rather than a flag on the first, because the difference is the whole
   * decision: a route that clones, pushes, provisions, deletes or enumerates asks the scheme
   * question, and a route that hands back the bytes of one path at one revision asks this one. A
   * route added to this scheme takes {@link #storageSchemeRefused} unless somebody argues it into
   * the content family, and that argument is in {@link #contentReaders}.
   */
  private boolean contentReadRefused(RoutingContext rc) {
    return refusedUnlessAdmitted(rc, contentReaderRoles());
  }

  /**
   * Whether the id-addressed scheme is closed to this request, ending the response with the 403 when
   * it is. {@code alsoAdmitted} is the extra roles this particular route opens to — empty for the
   * scheme, {@link #contentReaders} for the two content reads.
   */
  private boolean refusedUnlessAdmitted(RoutingContext rc, List<String> alsoAdmitted) {
    String client = storageClient.map(String::trim).filter(value -> !value.isEmpty()).orElse(null);
    if (client == null) {
      return false;
    }
    SecurityIdentity identity =
        rc.user() instanceof QuarkusHttpUser user ? user.getSecurityIdentity() : null;
    if (identity == null) {
      // No identity at all is the class-wide policy's business, not this guard's; it cannot hold a
      // role, so it is refused here exactly as it was before the list existed.
      return refuse(rc, client);
    }
    if (identity.hasRole(CLIENT_ROLE_PREFIX + client)) {
      return false;
    }
    if (SyncCredential.of(identity, syncClient.orElse(null)) == SyncCredential.Verdict.SYNC
        && !"DELETE".equals(rc.request().method().name())) {
      // TEMPORARY (qits-3140, removed in qits-3158): the githost sync lists, creates, names, reads
      // and pushes repositories by storage id on both hosts. It never deletes a repository.
      return false;
    }
    for (String role : alsoAdmitted) {
      if (identity.hasRole(role)) {
        return false;
      }
    }
    return refuse(rc, client);
  }

  /** The one 403, so both readings of the guard refuse in the same words. */
  private boolean refuse(RoutingContext rc, String client) {
    rc.response()
        .setStatusCode(403)
        .end(
            "/git/<repoId> is qits-githost's internal storage scheme and is served only to "
                + CLIENT_ROLE_PREFIX
                + client
                + ". Clone from /git/<projectId>/<repoName>.");
    return true;
  }

  /** {@link #contentReaders}, trimmed and without the empty entries a stray comma leaves. */
  private List<String> contentReaderRoles() {
    return contentReaders.orElseGet(List::of).stream()
        .map(String::trim)
        .filter(role -> !role.isEmpty())
        .toList();
  }

  private void bootstrapPermit(RoutingContext rc, BootstrapIngressCredential credential) {
    if (!credential.permits(rc.request().getHeader(BootstrapIngressCredential.HEADER),
        rc.pathParam("repoId"), Instant.now())) {
      rc.response().setStatusCode(401).end();
      return;
    }
    rc.next();
  }

  /**
   * The bootstrap capability is not an identity, so it gets rule 2's check with the pattern it was
   * configured with — exactly as before C3.
   */
  private void snapshotBootstrapPushScope(RoutingContext rc, BootstrapIngressCredential credential) {
    rc.put(PUSH_SCOPE_KEY, RefScopeHook.external(credential.refPattern()));
    rc.next();
  }

  /**
   * The upload-pack body handler, with its limit stated. See {@link #maxNegotiationSize} for the
   * number and for why leaving it at {@code BodyHandler.create()}'s default was a bug rather than a
   * choice. File uploads are off: these routes carry one binary negotiation, never a multipart form,
   * and the default would have the handler spooling into a {@code file-uploads} directory nothing
   * ever reads. Receive-pack has no body handler at all — see {@link #holdRequestBody}.
   */
  private BodyHandler negotiationBodyHandler() {
    return BodyHandler.create(false).setBodyLimit(maxNegotiationSize.asLongValue());
  }

  /**
   * The FIRST handler of every receive-pack chain (qits-2512): keeps the pack where it is until the
   * worker is ready to stream it.
   *
   * <p>Without a {@link BodyHandler} nothing reads the body on the event loop, and a Vert.x request
   * that flows with no data handler <em>drops</em> what arrives. Quarkus pauses every request at its
   * root handler, and nothing in front of these routes resumes it — its auth layer does only to send
   * a challenge, which ends the exchange anyway — so the body is already held when this runs. The
   * pause here is that guarantee restated where the route relies on it: everything after this —
   * the storage-scheme guard, the scope snapshot, the hop to a worker, the name lookup there — can
   * take as long as it likes, and the bytes wait in Vert.x's inbound buffer with the socket's reads
   * stopped behind them. {@link RequestInputStream} resumes the request on the worker's first read.
   *
   * <p>It also records the request's context for the worker, and makes sure an exchange that ends
   * <b>without reading the body to its end</b> — a 403, a 404, a 503, a failed receive — does not
   * leave its connection behind: a paused request whose response is complete wedges a keep-alive
   * connection, since Vert.x hands the next request on it nothing until this one's body has been
   * consumed. Such a connection is closed once the response is out, as Quarkus' own 413 does; the
   * client has its answer, and the rest of an unread pack is not worth reading.
   */
  private void holdRequestBody(RoutingContext rc) {
    HttpServerRequest request = rc.request();
    request.pause();
    rc.put(REQUEST_CONTEXT_KEY, Vertx.currentContext());
    rc.addEndHandler(
        ignored -> {
          if (!request.isEnded()) {
            request.connection().close();
          }
        });
    rc.next();
  }

  /** The lifecycle {@code PUT}'s body handler. See {@link #LIFECYCLE_BODY_LIMIT} for the number. */
  private BodyHandler lifecycleBodyHandler() {
    return BodyHandler.create(false).setBodyLimit(LIFECYCLE_BODY_LIMIT);
  }

  /** The name door's body handler. See {@link #NAMES_BODY_LIMIT} for the number. */
  private BodyHandler namesBodyHandler() {
    return BodyHandler.create(false).setBodyLimit(NAMES_BODY_LIMIT);
  }

  /** {@code GET …/info/refs?service=…} — the smart-HTTP ref advertisement. */
  private void infoRefs(RoutingContext rc, OpenedRepo opened) {
    String service = rc.request().getParam("service");
    // try(repo) wraps the whole body — including the early returns — so a repo opened eagerly by
    // the
    // route handler is closed on every path (the 403 dumb-HTTP branch below would otherwise leak
    // it).
    // A null repo is a no-op for try-with-resources.
    try (Repository repo = opened == null ? null : opened.repo()) {
      if (!UPLOAD.equals(service) && !RECEIVE.equals(service)) {
        // Dumb-HTTP (no ?service=) is unsupported; only the smart protocol is served.
        rc.response().setStatusCode(403).end("only smart HTTP is supported");
        return;
      }
      if (repo == null) {
        rc.response().setStatusCode(404).end();
        return;
      }
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      PacketLineOut pck = new PacketLineOut(buf);
      pck.writeString("# service=" + service + "\n");
      pck.end(); // flush-pkt (0000) between the service line and the advertisement
      PacketLineOutRefAdvertiser adv = new PacketLineOutRefAdvertiser(pck);
      if (UPLOAD.equals(service)) {
        // The same configured UploadPack as service() below: the capabilities advertised here
        // (filter, the want policy's allow-*-sha1-in-want) are what the client then sends, so the
        // two instances must agree or a partial clone is refused half-way.
        UploadPack up = uploadPack(repo);
        up.sendAdvertisedRefs(adv);
      } else {
        ReceivePack rp = new ReceivePack(repo);
        rp.setBiDirectionalPipe(false);
        // The ADVERTISEMENT half of push options, and the one that is easy to miss: a client only
        // sends `-o` if the capability was offered here, so without this line the options in
        // service() below are silently never seen and every guarded push is simply refused. The two
        // calls are one feature spread over two ReceivePack instances — they move together.
        rp.setAllowPushOptions(true);
        rp.sendAdvertisedRefs(adv);
      }
      rc.response()
          .putHeader("Content-Type", "application/x-" + service + "-advertisement")
          .putHeader("Cache-Control", "no-cache")
          .end(Buffer.buffer(buf.toByteArray()));
    } catch (Exception e) {
      fail(rc, service, e);
    }
  }

  /**
   * The pack config every upload-pack serves with: JGit's own, with the delta SEARCH turned off
   * (qits-2207). Stored deltas still go out as deltas — {@code reuseDeltas} and {@code
   * reuseObjects} stay on — so only the re-search stops.
   *
   * <p>JGit skips the search only for objects in a GC/GC_REST pack ({@code wasDeltaAttempted}), and
   * this host never garbage-collects (see {@code GitPack}): every object a push stored whole is
   * searched again on every clone, and nothing ever remembers the answer. For qits-landing-app that
   * was ~22 s of single-threaded CPU per clone to save 2.7 MB of a 125 MB pack — +2 % on the wire
   * now, for the 22 s back.
   */
  static PackConfig uploadPackConfig(Repository repo) {
    PackConfig config = new PackConfig(repo);
    config.setDeltaCompress(false);
    return config;
  }

  /**
   * The one UploadPack both halves of a fetch use — the advertisement in {@link #infoRefs} and the
   * exchange in {@link #service} — so what is advertised is exactly what is then accepted.
   *
   * <p><b>Partial clone (qits-3009).</b> {@code filter} is advertised ({@code
   * uploadpack.allowFilter}), so a client may clone {@code --filter=blob:none}: qits-landing-app's
   * full history is 1.26 GiB on the wire, its commits and trees 5 MB. Such a client later fetches
   * the blobs a checkout needs <em>by id</em>, and those ids are no ref's tip, which JGit's default
   * {@code ADVERTISED} policy refuses — so the want policy is {@link RequestPolicy#ANY}.
   *
   * <p>The tradeoff, chosen on purpose: whoever may already read this repository (every route
   * reaching here has authorised the caller for it) can fetch any object stored in it by id,
   * including one no ref reaches any more — a force-pushed-away commit, a deleted branch. Nobody
   * outside the repository's readers gains anything, and those readers saw that content when it
   * was pushed. {@code ANY} runs no reachability walk, which is why it was preferred over {@code
   * REACHABLE_COMMIT}: without bitmaps every blob want would walk history on a shared worker thread,
   * a DoS lever even on an authenticated route. Once bitmaps exist (qits-3012) this is revisited
   * and tightened to reachable objects.
   */
  static UploadPack uploadPack(Repository repo) {
    UploadPack up = new UploadPack(repo);
    up.setBiDirectionalPipe(false);
    up.setPackConfig(uploadPackConfig(repo));
    up.setTransferConfig(uploadTransferConfig(repo));
    up.setRequestPolicy(RequestPolicy.ANY);
    return up;
  }

  /** The repository's transfer settings with {@code uploadpack.allowFilter} on (qits-3009). */
  static TransferConfig uploadTransferConfig(Repository repo) {
    Config config = new Config(repo.getConfig());
    config.setBoolean("uploadpack", null, "allowfilter", true);
    return new TransferConfig(config);
  }

  /** {@code POST …/git-(upload|receive)-pack} — the actual fetch/push exchange. */
  private void service(RoutingContext rc, String service, OpenedRepo opened) {
    if (opened == null) {
      rc.response().setStatusCode(404).end();
      return;
    }
    RequestInputStream streamed = null;
    try (Repository repo = opened.repo()) {
      InputStream in;
      if (UPLOAD.equals(service)) {
        in = new ByteArrayInputStream(rc.body().buffer().getBytes());
      } else {
        // qits-2512: the pack is streamed, never held — see holdRequestBody and RequestInputStream.
        streamed =
            new RequestInputStream(
                rc.request(), rc.get(REQUEST_CONTEXT_KEY), RequestInputStream.DEFAULT_CAPACITY);
        in = streamed;
      }
      if ("gzip".equals(rc.request().getHeader("Content-Encoding"))) {
        in = new GZIPInputStream(in);
      }
      if (UPLOAD.equals(service)) {
        UploadPack up = uploadPack(repo);
        //
        // STREAMED, not buffered (qits-2172). The pack used to go into a ByteArrayOutputStream and
        // out in one end() once JGit had finished it: for a 128 MB repository the client then got
        // zero bytes for a minute, which trips git's own low-speed bound
        // (GIT_HTTP_LOW_SPEED_LIMIT/TIME, curl 28) — and every clone held its whole pack in heap.
        // Now the head goes out first and each flush reaches the client as JGit writes. A failure
        // after that point cannot become a 500 any more; fail() breaks the connection instead, so
        // a cut-off pack never reads as a short 200.
        rc.response()
            .setStatusCode(200)
            .putHeader("Content-Type", "application/x-" + service + "-result")
            .putHeader("Cache-Control", "no-cache")
            .setChunked(true);
        ResponseOutputStream raw = new ResponseOutputStream(rc.response());
        OutputStream out = ResponseOutputStream.buffered(raw);
        try {
          up.upload(in, out, null);
        } catch (UploadPackInternalServerErrorException | ServiceMayNotContinueException e) {
          Throwable refusal = clientRefusal(e);
          if (refusal == null) {
            throw e;
          }
          // qits-3076: the CLIENT asked for something the protocol refuses — typically a want for
          // an object this repository lacks (WantNotValidException), routine since partial clones
          // fetch blobs by id (qits-3009). JGit has already written its answer, `ERR want … not
          // valid`, into `out`; it only has to reach the client, and the response ends cleanly so
          // git prints that message instead of a broken transfer. Not a server fault: no ERROR.
          LOG.infof(
              "git %s refused a client request for %s: %s",
              service, opened.repoId(), refusal.getMessage());
        }
        out.flush();
        raw.end();
      } else {
        // The REQUEST is streamed (qits-2512); the RESPONSE stays buffered, because it is a short
        // report-status, never a pack.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ReceivePack rp = new ReceivePack(repo);
        rp.setBiDirectionalPipe(false);
        // The RECEIVING half of push options — the advertisement in infoRefs() is the other, and
        // neither works alone. This is the only bypass channel that behaves identically through all
        // three doors this host is reachable through, because options ride inside the pack protocol
        // while qits-gateway strips the whole X-Qits- header prefix unconditionally.
        rp.setAllowPushOptions(true);
        // The default branch's seatbelt. Inert unless qits.repositories.git.protect-default-branch
        // (or this repository's own protection row) says otherwise — see ProtectedRefHook. Bound to
        // the repo id rather than handed the ReceivePack alone, because the override is a row keyed
        // on that id and a DFS repository has no directory to derive it from.
        rp.setPreReceiveHook(preReceiveHook(opened.repoId(), pushScope(rc)));
        // The post-receive announcement: fires after the ref updates land, still inside receive(),
        // so the repository is readable and the pack's objects are there to be measured. The
        // announcer must not block the push and must not throw — see ScmAnnouncer.
        //
        // Run under the CAUSE the pusher was acting on, if it named one. This is the hand-rolled
        // half of qits-eventstream's causation-over-HTTP: CausationServerFilter does it for every
        // JAX-RS resource method, and this service has none — these are raw Vert.x routes, so the
        // header is read here or the chain breaks at the git host. See causationOf.
        UUID cause = causationOf(rc);
        rp.setPostReceiveHook(
            (pack, commands) ->
                CausationScope.with(
                    cause, () -> announce(opened, repo, commands)));
        rp.receive(in, out, null);
        // JGit stops reading where the pack ends; the request's own end — the last chunk's
        // terminator — may still be on its way. Read up to it, so a push that worked leaves its
        // keep-alive connection reusable instead of being closed by holdRequestBody's end handler.
        drainTrailer(streamed);
        rc.response()
            .putHeader("Content-Type", "application/x-" + service + "-result")
            .putHeader("Cache-Control", "no-cache")
            .end(Buffer.buffer(out.toByteArray()));
      }
    } catch (Exception e) {
      fail(rc, service, e);
    } finally {
      if (streamed != null) {
        streamed.close();
      }
    }
  }

  /**
   * The most {@link #drainTrailer} reads past the end of a pack. A git client sends nothing after
   * its pack, so in practice this is zero bytes and an end; anything beyond it is not a push this
   * worker owes its time to, and the connection is closed instead.
   */
  private static final int MAX_TRAILER_BYTES = 64 * 1024;

  /** Reads {@code in} to its end, or gives up after {@link #MAX_TRAILER_BYTES}. */
  private static void drainTrailer(InputStream in) {
    byte[] scratch = new byte[8192];
    long read = 0;
    try {
      int n;
      while (read <= MAX_TRAILER_BYTES && (n = in.read(scratch)) >= 0) {
        read += n;
      }
    } catch (IOException e) {
      // The push is already decided and reported; what follows its pack changes nothing about it.
      LOG.debugf(e, "could not read past the end of a pack");
    }
  }

  /**
   * Decide the push's scope while the request still runs on the event loop and still carries its
   * verified identity. The worker reads only the result.
   */
  private void snapshotPushScope(RoutingContext rc) {
    SecurityIdentity identity =
        rc.user() instanceof QuarkusHttpUser user ? user.getSecurityIdentity() : null;
    rc.put(PUSH_SCOPE_KEY, RefScopeHook.scopeOf(identity, syncClient.orElse(null)));
    rc.next();
  }

  /**
   * Three checks, in order: the scope, the default-branch hook, the commit messages. The scope check
   * rejects every command of a push that touches one ref outside the scope, so the protected-ref
   * check never sees a partly allowed push. The scope also decides whether the protected-ref hook
   * accepts {@code -o qits.token=}. The commit-message check runs only when the two before it
   * rejected nothing, so a push is never walked just to be refused for a reason it already has.
   */
  private PreReceiveHook preReceiveHook(String repoId, RefScopeHook.Scope scope) {
    if (scope.bypassesRefRules()) {
      // TEMPORARY (qits-3140, removed in qits-3158): the githost sync copies what the other host
      // already accepted, within the limits syncRefRules enforces.
      return (pack, commands) -> syncRefRules(repoId, pack, commands);
    }
    PreReceiveHook protectedHook =
        protectedRefs.forRepository(repoId, scope.tokenBypassAllowed());
    PreReceiveHook messageHook = commitMessages.forRepository(repoId);
    return (pack, commands) -> {
      if (RefScopeHook.rejectOutsideScope(commands, scope)) {
        LOG.infof(
            "refused push to %s (%s): %s",
            repoId,
            scope.rule(),
            commands.isEmpty() ? "" : commands.iterator().next().getMessage());
        return;
      }
      protectedHook.onPreReceive(pack, commands);
      if (commands.stream().allMatch(c -> c.getResult() == ReceiveCommand.Result.NOT_ATTEMPTED)) {
        messageHook.onPreReceive(pack, commands);
      }
    };
  }

  /**
   * TEMPORARY (qits-3140, removed in qits-3158): what the githost sync credential may still not do,
   * enforced here so that a leaked credential cannot rewrite history, in one push or in two.
   *
   * <ul>
   *   <li>It never forces: every non-fast-forward update is refused.
   *   <li>A tag never moves: every update of a {@code refs/tags/*} ref is refused.
   *   <li>It never deletes a protected ref ({@link #syncMayDelete}): the default branch, {@code
   *       main}, release branches and tags. So none of them can be deleted and then pushed again
   *       with other content. Every other branch may be deleted, the short-lived source branches
   *       {@code external/*} and {@code maintenance/*} included: a release pins its merged sha,
   *       so deleting one and pushing it again rewrites nothing that shipped.
   * </ul>
   *
   * <p>Creating a ref and fast-forwarding one are accepted for every ref. A refusal refuses the
   * whole push. The sync reports a refused ref as a conflict and does not retry it.
   */
  static void syncRefRules(String repoId, ReceivePack pack, Collection<ReceiveCommand> commands) {
    String defaultBranch;
    try {
      defaultBranch = pack.getRepository().getFullBranch();
    } catch (IOException e) {
      defaultBranch = null;
    }
    boolean refused = false;
    for (ReceiveCommand command : commands) {
      String ref = command.getRefName();
      if (command.getType() == ReceiveCommand.Type.UPDATE_NONFASTFORWARD) {
        command.setResult(
            ReceiveCommand.Result.REJECTED_NONFASTFORWARD,
            "the githost sync never forces: " + ref + " is not a fast-forward");
        refused = true;
      } else if (command.getType() == ReceiveCommand.Type.UPDATE
          && ref.startsWith(Constants.R_TAGS)) {
        command.setResult(
            ReceiveCommand.Result.REJECTED_NONFASTFORWARD,
            "the githost sync never forces: " + ref + " is a tag, and tags never move");
        refused = true;
      } else if (command.getType() == ReceiveCommand.Type.DELETE
          && !syncMayDelete(ref, defaultBranch)) {
        command.setResult(
            ReceiveCommand.Result.REJECTED_NODELETE,
            "the githost sync never deletes a protected ref: " + ref);
        refused = true;
      }
    }
    if (refused) {
      // All or nothing, as for every other refusal on this host.
      for (ReceiveCommand command : commands) {
        if (command.getResult() == ReceiveCommand.Result.NOT_ATTEMPTED) {
          command.setResult(
              ReceiveCommand.Result.REJECTED_OTHER_REASON,
              "refused with the whole push, because another ref of it was refused");
        }
      }
    }
    LOG.infof(
        "githost sync push to %s: %d ref(s)%s", repoId, commands.size(), refused ? ", refused" : "");
  }

  /** The refs the sync may never delete, by prefix. See {@link #syncRefRules}. */
  static final List<String> SYNC_UNDELETABLE_PREFIXES =
      List.of(
          Constants.R_TAGS,
          Constants.R_HEADS + "release/");

  /**
   * Whether the sync may delete {@code ref}: any branch except the default branch, {@code main}
   * and anything under {@link #SYNC_UNDELETABLE_PREFIXES}. Never a tag or any other ref.
   */
  static boolean syncMayDelete(String ref, String defaultBranch) {
    if (ref == null || !ref.startsWith(Constants.R_HEADS)) {
      return false;
    }
    if (ref.equals(defaultBranch) || ref.equals(Constants.R_HEADS + "main")) {
      return false;
    }
    return SYNC_UNDELETABLE_PREFIXES.stream().noneMatch(ref::startsWith);
  }

  private static RefScopeHook.Scope pushScope(RoutingContext rc) {
    RefScopeHook.Scope scope = rc.get(PUSH_SCOPE_KEY);
    // Every receive-pack route captures a scope first. If a wiring mistake ever skips that, refuse
    // the push rather than treat the caller as unrestricted on a worker thread.
    return scope == null ? RefScopeHook.nothing() : scope;
  }

  /**
   * The cause this push is being made <b>because of</b>, out of {@value
   * CausationHeader#NAME}, or {@code null} when the pusher named none.
   *
   * <p>qits-eventstream propagates a cause across an HTTP hop with a pair of JAX-RS filters, and
   * {@code CausationServerFilter} would do exactly this for a resource method. This service has no
   * JAX-RS surface at all — the git protocol is raw Vert.x routes — so the incoming half is read
   * here by hand, and a chain that reaches the git host through, say, a workspace integrate keeps
   * going into the {@code SCMPublish*} events rather than restarting at them.
   *
   * <p><b>Lenient, and that is the contract rather than laziness.</b> Blank and malformed both read
   * as absent: causation is advisory, and a push must never be refused over a field only the chain
   * graph reads. It mirrors {@code CausationHeader.parse}, which is package-private in the library
   * and so cannot be called from here; the parsing is four lines and the semantics are what matter.
   *
   * <p>The header sits inside the gateway's reserved {@code X-Qits-} namespace, which is what makes
   * it unforgeable from outside: qits-gateway drops every client-supplied header with that prefix
   * before it proxies. Service-to-service traffic on qits-net carries it untouched — and that is
   * also the traffic that has a cause worth carrying.
   */
  private static UUID causationOf(RoutingContext rc) {
    String raw = rc.request().getHeader(CausationHeader.NAME);
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return UUID.fromString(raw.trim());
    } catch (IllegalArgumentException notAUuid) {
      return null;
    }
  }

  /**
   * Tells every {@link ScmAnnouncer} on the classpath about a landed push.
   *
   * <p>Wrapped so one announcer cannot take a push down with it: this runs inside {@code
   * ReceivePack.receive}, before the response is written, and the refs are already updated by the
   * time it is reached. A push that succeeded must be reported as a success even if nobody could be
   * told about it.
   *
   * <p><b>The address travels with the push.</b> {@code opened} carries the {@code (projectId,
   * repoName)} the pusher used, so an announcer echoes the public identity without asking anyone
   * what this repository is called — the whole reason the git host can serve names and still hold
   * no domain. A push on the id-addressed scheme announces both as null.
   */
  private void announce(OpenedRepo opened, Repository repo, Collection<ReceiveCommand> commands) {
    ScmAnnouncer.announceToEach(
        announcers, opened.repoId(), opened.projectId(), opened.repoName(), repo, commands);
  }

  // --- content reads ------------------------------------------------------------------------------

  /** {@code …/:repoId/blob/:rev/<path>} — the path is required, so the tail is {@code .+}. */
  private static String blobRoute() {
    return BASE + "/(?<repoId>" + REPO_ID_PATTERN + ")/blob/(?<rev>[^/]+)/(?<path>.+)";
  }

  /**
   * {@code …/:repoId/tree/:rev} plus {@code suffix} — registered twice, with and without a path,
   * rather than once with an optional group: an unmatched named group is a shape vertx-web's
   * parameter scraping does not have to handle, and two routes cost nothing.
   *
   * <p>A method rather than a constant for the reason {@code MavenPaths.route} is one: a {@code
   * static final String} built from a constant expression is inlined by javac into every reader.
   */
  private static String treeRoute(String suffix) {
    return BASE + "/(?<repoId>" + REPO_ID_PATTERN + ")/tree/(?<rev>[^/]+)" + suffix;
  }

  /**
   * {@code …/:projectId/:repoName/blob/:rev/<path>} — the public spelling of the blob read, and the
   * one CI and the deployer use: a pipeline config and a deploy spec are read by name, because
   * nothing above the projects↔githost seam holds a storage id.
   *
   * <p>The two name segments are as loose as the id one is strict, and deliberately: they are lookup
   * keys handed to the resolver, never paths, and the id the resolver answers with is re-validated
   * by {@link #open(String)} before it reaches the store. {@code [^/]+} is what keeps them one
   * segment each.
   */
  private static String namedBlobRoute() {
    return BASE + "/(?<projectId>[^/]+)/(?<repoName>[^/]+)/blob/(?<rev>[^/]+)/(?<path>.+)";
  }

  /** {@code …/:projectId/:repoName/tree/:rev} plus {@code suffix} — see {@link #treeRoute}. */
  private static String namedTreeRoute(String suffix) {
    return BASE + "/(?<projectId>[^/]+)/(?<repoName>[^/]+)/tree/(?<rev>[^/]+)" + suffix;
  }

  /**
   * {@code GET …/:repoId/blob/:rev/<path>} — the raw bytes at that path in that revision, {@code
   * application/octet-stream}, with the resolved commit in {@value #COMMIT_SHA_HEADER}.
   *
   * <p>404 for a repository, revision or path that does not resolve, and for a path that resolves
   * to something other than a file (a directory, a symlink, a submodule gitlink — none of them has
   * bytes a consumer could use as file content). 400 for a rev or path this route will not look up
   * at all. 413 for a blob past {@link #MAX_BLOB_BYTES}.
   *
   * <p>A revision is anything the repository holds, reachable from a ref or not. That is the point
   * rather than an oversight: a post-receive consumer reads at the sha it was told about, which the
   * branch may already have moved past. The {@code UploadPack} want policy matches it since
   * qits-3009 — {@code ANY}, see {@link #uploadPack} — so a reader of the repository could already
   * reach any stored object by id here before the wire allowed it too.
   */
  private void serveBlob(RoutingContext rc) {
    String rev = decodePercent(rc.pathParam("rev"));
    String path = normalizePath(rc.pathParam("path"));
    if (contentReadIsNotAClone(rc, rev, path)
        || contentReadRefused(rc)
        || !blobRequestIsWellFormed(rc, rev, path)) {
      return;
    }
    OpenedRepo opened = open(rc.pathParam("repoId"));
    if (opened == null) {
      rc.response().setStatusCode(404).end();
      return;
    }
    serveBlob(rc, opened, rev, path);
  }

  /**
   * {@code GET …/:projectId/:repoName/blob/:rev/<path>} — the same read, addressed the public way.
   *
   * <p>Resolution comes BEFORE validation here, unlike the id-addressed handler: a request this
   * route matched may still be an id-addressed read (the {@code /git/A/blob/blob/…} overlap), and it
   * only stays this route's once a repository of that name exists. Validating first would answer a
   * 400 for a rev the other reading never had.
   */
  private void serveBlobByName(RoutingContext rc) {
    OpenedRepo opened = openByNameOrHandOff(rc);
    if (opened == null) {
      return;
    }
    String rev = decodePercent(rc.pathParam("rev"));
    String path = normalizePath(rc.pathParam("path"));
    if (!blobRequestIsWellFormed(rc, rev, path)) {
      opened.repo().close(); // opened eagerly; nothing below will close it
      return;
    }
    serveBlob(rc, opened, rev, path);
  }

  /** Whether a blob request is one this route will look up at all; answers the 400 if it is not. */
  private boolean blobRequestIsWellFormed(RoutingContext rc, String rev, String path) {
    if (!isValidRev(rev)) {
      rc.response().setStatusCode(400).end("rev must match " + REV_PATTERN);
      return false;
    }
    if (!isValidPath(path) || path.isEmpty()) {
      rc.response().setStatusCode(400).end("path must be a repository-relative file path");
      return false;
    }
    return true;
  }

  /** The blob read itself, once a scheme has resolved the repository. Closes {@code opened}. */
  private void serveBlob(RoutingContext rc, OpenedRepo opened, String rev, String path) {
    try (Repository repo = opened.repo();
        RevWalk walk = new RevWalk(repo)) {
      RevCommit commit = resolveCommit(repo, walk, rev);
      if (commit == null) {
        rc.response().setStatusCode(404).end();
        return;
      }
      try (TreeWalk found = TreeWalk.forPath(repo, path, commit.getTree())) {
        if (found == null || !isFile(found.getFileMode(0))) {
          rc.response().setStatusCode(404).end();
          return;
        }
        ObjectLoader loader = repo.open(found.getObjectId(0), Constants.OBJ_BLOB);
        if (loader.getSize() > MAX_BLOB_BYTES) {
          rc.response()
              .setStatusCode(413)
              .end("blob is larger than the " + MAX_BLOB_BYTES + " bytes this route serves");
          return;
        }
        rc.response()
            .putHeader("Content-Type", "application/octet-stream")
            .putHeader(COMMIT_SHA_HEADER, commit.name())
            .end(Buffer.buffer(loader.getBytes(MAX_BLOB_BYTES)));
      }
    } catch (MissingObjectException | IncorrectObjectTypeException e) {
      // A well-formed object id this repository does not hold, or holds as the wrong type. Both are
      // "no such content here", which is a 404 rather than the 500 fail() would make of them.
      rc.response().setStatusCode(404).end();
    } catch (Exception e) {
      fail(rc, "git-blob", e);
    }
  }

  /**
   * {@code GET …/:repoId/tree/:rev[/<path>]} — {@code {"entries":[{"name","type"}]}} for the
   * directory at that revision, no path meaning the root tree. 404 when the revision or the path
   * does not resolve, and when the path resolves to something that is not a tree.
   *
   * <p>{@code type} is {@code tree}, {@code blob} or {@code commit}. A symlink is listed as {@code
   * blob}, because what a caller does with an entry is descend into it or read it, and a symlink is
   * read. A <b>submodule gitlink</b> is neither: it is a pointer, and it is the one entry kind whose
   * value is not its bytes but the sha it names. So a gitlink — and only a gitlink — carries two
   * more fields, {@code sha} (the commit it pins, 40 hex) and {@code mode} ({@code "160000"}), and
   * its {@code type} is git's own name for that entry, {@code commit}.
   *
   * <p>The consumer is qits-platform-maintenance, which scans gitlink pins: a pin's version <i>is</i>
   * the sha of the mode-160000 entry, and its {@code GitHostReader} reads both {@code sha} and
   * {@code mode}/{@code type} off this answer, pinning nothing (with a WARN) when they are absent.
   * The fields stay gitlink-only rather than going on every entry: a sha on each blob and tree would
   * be uniform but would grow every listing of a big directory for readers that never asked, and no
   * caller has needed a blob's object id — the {@code blob} route addresses content by path, not by
   * id. A reader that switches on {@code type} keeps working: nothing that was {@code tree} or
   * {@code blob} moved, only the gitlinks that used to collapse into {@code blob}.
   *
   * <p>Descending into a gitlink stays a 404 on both this route and the blob route, which is the
   * truth: the submodule's objects live in another repository and this one holds none of them. The
   * {@code sha} on the entry is the whole answer about a gitlink — read the pinned repository at
   * that sha to go further.
   *
   * <p>The order is the tree's own — git's canonical sort — so it is stable across revisions without
   * this route sorting anything.
   *
   * <p>{@code ?recursive=true} walks every blob and gitlink beneath the listed directory into the
   * one answer instead of stopping at its immediate children: a tree itself is never listed (there
   * is nothing left to say about one once its contents are inline), and a gitlink is not descended
   * into, which is unchanged from the non-recursive answer — JGit does not descend into one either.
   * Every entry then carries {@code path}, its path relative to the listed directory, alongside the
   * {@code name} fields above; {@code name} stays the entry's own last segment. The top-level object
   * also carries {@code "recursive": true}, so a caller can tell a recursive answer apart from an
   * older git host that silently ignored the parameter and answered non-recursively. Any other value
   * — absent, {@code false}, anything unrecognized — is the plain, non-recursive answer this javadoc
   * describes above, byte-for-byte. This exists for qits-maintenance's estate-pins plan, which reads
   * every gitlink of a wrapper fold in one call rather than one directory listing per directory
   * (qits-1258).
   */
  private void serveTree(RoutingContext rc) {
    String rev = decodePercent(rc.pathParam("rev"));
    String path = normalizePath(rc.pathParam("path"));
    if (contentReadIsNotAClone(rc, rev, path)
        || contentReadRefused(rc)
        || !treeRequestIsWellFormed(rc, rev, path)) {
      return;
    }
    OpenedRepo opened = open(rc.pathParam("repoId"));
    if (opened == null) {
      rc.response().setStatusCode(404).end();
      return;
    }
    serveTree(rc, opened, rev, path);
  }

  /**
   * {@code GET …/:projectId/:repoName/tree/:rev[/<path>]} — the same listing, addressed the public
   * way. Resolution before validation, for the reason {@link #serveBlobByName} states.
   */
  private void serveTreeByName(RoutingContext rc) {
    OpenedRepo opened = openByNameOrHandOff(rc);
    if (opened == null) {
      return;
    }
    String rev = decodePercent(rc.pathParam("rev"));
    String path = normalizePath(rc.pathParam("path"));
    if (!treeRequestIsWellFormed(rc, rev, path)) {
      opened.repo().close(); // opened eagerly; nothing below will close it
      return;
    }
    serveTree(rc, opened, rev, path);
  }

  /** Whether a tree request is one this route will look up at all; answers the 400 if it is not. */
  private boolean treeRequestIsWellFormed(RoutingContext rc, String rev, String path) {
    if (!isValidRev(rev)) {
      rc.response().setStatusCode(400).end("rev must match " + REV_PATTERN);
      return false;
    }
    if (!isValidPath(path)) {
      rc.response().setStatusCode(400).end("path must be a repository-relative directory path");
      return false;
    }
    return true;
  }

  /** The tree listing itself, once a scheme has resolved the repository. Closes {@code opened}. */
  private void serveTree(RoutingContext rc, OpenedRepo opened, String rev, String path) {
    try (Repository repo = opened.repo();
        RevWalk walk = new RevWalk(repo)) {
      RevCommit commit = resolveCommit(repo, walk, rev);
      if (commit == null) {
        rc.response().setStatusCode(404).end();
        return;
      }
      ObjectId tree = path.isEmpty() ? commit.getTree() : subtree(repo, commit, path);
      if (tree == null) {
        rc.response().setStatusCode(404).end();
        return;
      }
      boolean recursive = "true".equals(rc.request().getParam("recursive"));
      JsonArray entries = new JsonArray();
      try (TreeWalk walker = new TreeWalk(repo)) {
        walker.addTree(tree);
        walker.setRecursive(recursive);
        while (walker.next()) {
          JsonObject entry = entry(walker);
          if (recursive) {
            entry.put("path", walker.getPathString());
          }
          entries.add(entry);
        }
      }
      JsonObject body = new JsonObject().put("entries", entries);
      if (recursive) {
        body.put("recursive", true);
      }
      rc.response()
          .putHeader("Content-Type", "application/json")
          .putHeader(COMMIT_SHA_HEADER, commit.name())
          .end(body.encode());
    } catch (MissingObjectException | IncorrectObjectTypeException e) {
      rc.response().setStatusCode(404).end();
    } catch (Exception e) {
      fail(rc, "git-tree", e);
    }
  }

  /**
   * One listing entry: {@code name} and {@code type} for anything, plus {@code sha} and {@code mode}
   * for a gitlink, which is a pin rather than content. See {@link #serveTree(RoutingContext)}. A
   * recursive listing adds {@code path} on top, relative to the listed directory; {@code name} stays
   * the entry's own last segment either way.
   */
  private static JsonObject entry(TreeWalk walker) {
    FileMode mode = walker.getFileMode(0);
    JsonObject entry = new JsonObject().put("name", walker.getNameString());
    if (FileMode.GITLINK.equals(mode)) {
      return entry
          .put("type", "commit")
          .put("sha", walker.getObjectId(0).name())
          .put("mode", "160000");
    }
    return entry.put("type", FileMode.TREE.equals(mode) ? "tree" : "blob");
  }

  /** The tree object at {@code path}, or {@code null} if there is none or it is not a tree. */
  private ObjectId subtree(Repository repo, RevCommit commit, String path) throws IOException {
    try (TreeWalk found = TreeWalk.forPath(repo, path, commit.getTree())) {
      return found == null || !FileMode.TREE.equals(found.getFileMode(0))
          ? null
          : found.getObjectId(0);
    }
  }

  /**
   * The commit {@code rev} names, or {@code null} if this repository does not hold one.
   *
   * <p>{@link Repository#resolve} takes a full sha or a ref name; a full sha is returned <b>without
   * an existence check</b>, so the miss for a well-formed but unreachable id lands here, in {@code
   * parseCommit}. An annotated tag is peeled, which is what makes a tag name work as a rev.
   */
  private RevCommit resolveCommit(Repository repo, RevWalk walk, String rev) throws IOException {
    ObjectId id;
    try {
      id = repo.resolve(rev);
    } catch (RevisionSyntaxException e) {
      // Guarded by REV_PATTERN already; treated as "no such revision" rather than a 500 in case
      // JGit's parser refuses something the pattern allows.
      return null;
    }
    if (id == null) {
      return null;
    }
    try {
      return walk.parseCommit(id);
    } catch (MissingObjectException | IncorrectObjectTypeException e) {
      return null;
    }
  }

  /**
   * Hands the request back to the router when it is a name-addressed clone rather than a content
   * read, and reports whether it did.
   *
   * <p>{@code /git/<projectId>/<repoName>/info/refs} is the one CLONE shape that matches these
   * routes too — with {@code repoName} spelled {@code blob} or {@code tree}, so {@code rev} comes
   * out {@code info} and {@code path} {@code refs}. Answering it would make a repository unclonable
   * because of what it is called, so {@link RoutingContext#next} lets the name-addressed route have
   * it. Every other route of that scheme is a POST.
   *
   * <p>The name-addressed CONTENT reads overlap these routes too, in the {@code /git/A/blob/blob/…}
   * and {@code /git/A/tree/tree/…} shapes — and they are dealt with at the other end: those routes
   * are registered first and hand the request down here when the name does not resolve, so there is
   * nothing left for this check to catch.
   */
  private boolean contentReadIsNotAClone(RoutingContext rc, String rev, String path) {
    if ("info".equals(rev) && "refs".equals(path)) {
      rc.next();
      return true;
    }
    return false;
  }

  /** Whether the mode names a file whose bytes are its content. */
  private static boolean isFile(FileMode mode) {
    return FileMode.REGULAR_FILE.equals(mode) || FileMode.EXECUTABLE_FILE.equals(mode);
  }

  /** A sha or a ref name, and nothing that would read as an option or a revision expression. */
  private static boolean isValidRev(String rev) {
    return rev != null && !rev.contains("..") && rev.matches(REV_PATTERN);
  }

  /**
   * A repository-relative path: no leading or doubled slash, no {@code .} or {@code ..} segment, no
   * control characters, bounded in length. The empty string is valid and means the root — {@link
   * #serveBlob} refuses it separately, because a blob has no root.
   *
   * <p>Dot segments cannot arrive anyway: vertx-web matches against {@code normalizedPath()}, which
   * collapses them before routing. Checked all the same, because that is a property of the router
   * this route would rather not inherit silently.
   */
  private static boolean isValidPath(String path) {
    if (path == null || path.length() > MAX_PATH_LENGTH) {
      return false;
    }
    if (path.isEmpty()) {
      return true;
    }
    if (path.startsWith("/") || path.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
      return false;
    }
    for (String segment : path.split("/", -1)) {
      if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
        return false;
      }
    }
    return true;
  }

  /** A path tail with its trailing slashes dropped; {@code null} becomes the root. */
  private static String normalizePath(String raw) {
    String path = decodePercent(raw);
    if (path == null) {
      return "";
    }
    while (path.endsWith("/")) {
      path = path.substring(0, path.length() - 1);
    }
    return path;
  }

  /**
   * Percent-decodes one path segment. Hand-rolled rather than {@link java.net.URLDecoder}, which
   * also turns {@code +} into a space — a ref named {@code 1.0+build} would decode to one that does
   * not exist. Bytes are collected and read back as UTF-8, so a non-ASCII file name survives.
   */
  private static String decodePercent(String raw) {
    if (raw == null || raw.indexOf('%') < 0) {
      return raw;
    }
    ByteArrayOutputStream bytes = new ByteArrayOutputStream(raw.length());
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (c == '%' && i + 2 < raw.length()) {
        int high = Character.digit(raw.charAt(i + 1), 16);
        int low = Character.digit(raw.charAt(i + 2), 16);
        if (high >= 0 && low >= 0) {
          bytes.write((high << 4) + low);
          i += 2;
          continue;
        }
      }
      bytes.writeBytes(String.valueOf(c).getBytes(StandardCharsets.UTF_8));
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }

  /**
   * {@code GET /git} — {@code {"repositories": [...]}}, every repository this host serves.
   *
   * <p>Sorted here rather than by the provider, so the order is a property of the response.
   * Filtered here for the same reason the id check in {@link
   * #open(String)} is: an id that is not a valid slug cannot be served by any route on this host, so
   * listing one would advertise a repository no caller could clone.
   *
   * <p>The class-wide Git HTTP policy applies here, and so does the id-addressed scheme's guard: the
   * ids this answers are storage keys, so with {@code qits.githost.storage-client} configured the
   * listing is qits-projects' alone. A caller enumerating repositories to act on them wants
   * qits-projects' listing, which answers names.
   *
   * <p>An enumeration failure is a 500 by way of {@link #fail}, never an empty list: a trigger
   * engine told "no repositories" stops triggering and reports nothing wrong.
   */
  private void listRepositories(RoutingContext rc) {
    try {
      JsonArray repositories = new JsonArray();
      provider.repositoryIds().stream()
          .filter(repoId -> repoId.matches(REPO_ID_PATTERN))
          .sorted()
          .forEach(repositories::add);
      rc.response()
          .putHeader("Content-Type", "application/json")
          .end(new JsonObject().put("repositories", repositories).encode());
    } catch (Exception e) {
      fail(rc, "git-list", e);
    }
  }

  /**
   * {@code PUT …/:repoId} — create, idempotently. {@code defaultBranch} is validated as a branch
   * name before it reaches {@link GitRepositoryProvider#create}: the same argv-safety discipline
   * every user-supplied ref gets before it reaches JGit.
   */
  private void createRepository(RoutingContext rc) {
    String repoId = rc.pathParam("repoId");
    if (repoId == null || !repoId.matches(REPO_ID_PATTERN)) {
      rc.response().setStatusCode(400).end("repo id must match " + REPO_ID_PATTERN);
      return;
    }
    String defaultBranch = readDefaultBranch(rc);
    if (defaultBranch == null) {
      rc.response()
          .setStatusCode(400)
          .end(
              "defaultBranch must be a non-blank branch name with no leading dash, no \"..\", and"
                  + " no whitespace");
      return;
    }
    try {
      provider.create(repoId, defaultBranch);
      respondRepository(rc, 201, repoId);
    } catch (IOException e) {
      // create() throws IOException both for "already exists" and for any other creation failure,
      // with no subtype to tell them apart. Re-opening does: PUT is idempotent, so a repository
      // that is there now is success (200) regardless of which defaultBranch it already carries —
      // not necessarily the one just requested.
      if (repositoryExists(repoId)) {
        respondRepository(rc, 200, repoId);
      } else {
        LOG.errorf(e, "failed to create git repository %s", repoId);
        rc.response().setStatusCode(500).end();
      }
    } catch (Exception e) {
      fail(rc, "git-create", e);
    }
  }

  /** {@code GET …/:repoId} — {@code {"repoId", "defaultBranch"}}, or 404. */
  private void describeRepository(RoutingContext rc) {
    String repoId = rc.pathParam("repoId");
    if (repoId == null || !repoId.matches(REPO_ID_PATTERN)) {
      rc.response().setStatusCode(400).end("repo id must match " + REPO_ID_PATTERN);
      return;
    }
    respondRepository(rc, 200, repoId);
  }

  /** {@code HEAD …/:repoId} — the same existence question as {@link #describeRepository}, no body. */
  private void headRepository(RoutingContext rc) {
    String repoId = rc.pathParam("repoId");
    if (repoId == null || !repoId.matches(REPO_ID_PATTERN)) {
      rc.response().setStatusCode(400).end();
      return;
    }
    try (Repository repo = provider.open(repoId)) { // null repo: a no-op close
      rc.response().setStatusCode(repo == null ? 404 : 200).end();
    } catch (Exception e) {
      fail(rc, "git-head", e);
    }
  }

  /**
   * {@code DELETE …/:repoId} — delete the repository: 204 when it existed and its rows are gone, 404
   * when this host holds no such repository. Nothing is announced; there is no repository-level
   * event, and create announces nothing either.
   *
   * <p><b>Rows go, bytes stay.</b> The packs, the pack files, the protection override and the
   * lines-of-code memos are deleted in one transaction. Their blobs are not: the store is
   * content-addressed and shared, nothing counts references to a blob, and its one delete is
   * reachable only from the sweep that does not run. So a deleted repository leaves its pack blobs
   * orphaned until a census exists to collect them — the same residue every repack already leaves.
   *
   * <p>Nothing is opened here. See {@code DfsGitRepositoryProvider.delete} for why a {@link
   * Repository} must not be held across the delete.
   */
  private void deleteRepository(RoutingContext rc) {
    String repoId = rc.pathParam("repoId");
    if (repoId == null || !repoId.matches(REPO_ID_PATTERN)) {
      rc.response().setStatusCode(400).end("repo id must match " + REPO_ID_PATTERN);
      return;
    }
    try {
      rc.response().setStatusCode(provider.delete(repoId) ? 204 : 404).end();
    } catch (Exception e) {
      fail(rc, "git-delete", e);
    }
  }

  // --- the name door ------------------------------------------------------------------------------

  /** A validated {@code PUT …/:repoId/names} body. */
  private record NamesStatement(
      String projectId, String projectSlug, List<String> names, long revision) {}

  /**
   * {@code PUT …/:repoId/names} — qits-projects stating a repository's whole name set at a
   * revision. Validated in full before anything is read or written, then refused with a 404 for a
   * repository the store does not hold (the same existence question {@code GET …/:repoId} asks), and
   * otherwise handed to {@link RepositoryNameStore#apply}, which applies it only if the revision is
   * newer than the one held.
   *
   * <p>Always 200 once applied or not: a stale statement is not an error — it is a retry or a
   * reordering that lost to a newer one — so it answers {@code "applied": false} with the set this
   * host holds, which is what the caller can reconcile against.
   */
  private void putRepositoryNames(RoutingContext rc) {
    String repoId = rc.pathParam("repoId");
    if (repoId == null || !repoId.matches(REPO_ID_PATTERN)) {
      rc.response().setStatusCode(400).end("repo id must match " + REPO_ID_PATTERN);
      return;
    }
    NamesStatement statement;
    try {
      statement = readNamesStatement(rc.body().buffer());
    } catch (IllegalArgumentException malformed) {
      rc.response().setStatusCode(400).end(malformed.getMessage());
      return;
    }
    try {
      if (!repositoryExists(repoId)) {
        rc.response().setStatusCode(404).end();
        return;
      }
      RepositoryNameStore.Applied applied =
          repositoryNameStore.apply(
              repoId,
              statement.projectId(),
              statement.projectSlug(),
              statement.names(),
              statement.revision());
      respondNames(rc, namesBody(repoId, applied.state()).put("applied", applied.applied()));
    } catch (Exception e) {
      fail(rc, "git-names", e);
    }
  }

  /**
   * {@code GET …/:repoId/names} — the name set this host holds for the repository, 404 for one it
   * does not hold. A repository nobody stated names for answers an empty set at revision {@code -1}.
   */
  private void getRepositoryNames(RoutingContext rc) {
    String repoId = rc.pathParam("repoId");
    if (repoId == null || !repoId.matches(REPO_ID_PATTERN)) {
      rc.response().setStatusCode(400).end("repo id must match " + REPO_ID_PATTERN);
      return;
    }
    try {
      if (!repositoryExists(repoId)) {
        rc.response().setStatusCode(404).end();
        return;
      }
      RepositoryNameStore.NamesState state =
          repositoryNameStore
              .namesOf(repoId)
              .orElse(
                  new RepositoryNameStore.NamesState(
                      null, null, List.of(), RepositoryNameStore.NO_REVISION));
      respondNames(rc, namesBody(repoId, state));
    } catch (Exception e) {
      fail(rc, "git-names", e);
    }
  }

  private static JsonObject namesBody(String repoId, RepositoryNameStore.NamesState state) {
    return new JsonObject()
        .put("repoId", repoId)
        .put("projectId", state.projectId())
        .put("projectSlug", state.projectSlug())
        .put("names", new JsonArray(new ArrayList<Object>(state.names())))
        .put("revision", state.revision());
  }

  private static void respondNames(RoutingContext rc, JsonObject body) {
    rc.response()
        .setStatusCode(200)
        .putHeader("Content-Type", "application/json")
        .end(body.encode());
  }

  /**
   * Parses and validates the name door's body, or throws {@link IllegalArgumentException} carrying
   * the 400's message. A {@link JsonNode} rather than a bound DTO — the wire rule this repository
   * keeps so nothing needs {@code @RegisterForReflection}.
   *
   * <p>A name is a url SEGMENT, so it may hold no {@code /} and no whitespace, and it may not end in
   * {@code .git}: the routes strip that suffix before the lookup, so a name stored with it could
   * never be asked for.
   */
  private NamesStatement readNamesStatement(Buffer body) {
    if (body == null || body.length() == 0) {
      throw new IllegalArgumentException("the body must be a JSON object");
    }
    JsonNode root;
    try {
      root = objectMapper.readTree(body.getBytes());
    } catch (IOException e) {
      throw new IllegalArgumentException("the body must be a JSON object");
    }
    if (root == null || !root.isObject()) {
      throw new IllegalArgumentException("the body must be a JSON object");
    }
    String projectId = text(root, "projectId", MAX_PROJECT_ID_LENGTH);
    String projectSlug = text(root, "projectSlug", MAX_NAME_LENGTH);
    JsonNode names = root.get("names");
    if (names == null || !names.isArray()) {
      throw new IllegalArgumentException("names must be an array of repository names");
    }
    List<String> parsed = new ArrayList<>(names.size());
    for (JsonNode name : names) {
      if (!name.isTextual() || !isValidRepositoryName(name.asText())) {
        throw new IllegalArgumentException(
            "every name must be a non-blank string of at most "
                + MAX_NAME_LENGTH
                + " characters, with no '/', no whitespace, and not ending in .git");
      }
      parsed.add(name.asText());
    }
    JsonNode revision = root.get("revision");
    if (revision == null
        || !revision.isIntegralNumber()
        || !revision.canConvertToLong()
        || revision.asLong() < 0) {
      throw new IllegalArgumentException("revision must be an integer >= 0");
    }
    return new NamesStatement(projectId, projectSlug, parsed, revision.asLong());
  }

  /** A required, non-blank string field of at most {@code max} characters. */
  private static String text(JsonNode root, String field, int max) {
    JsonNode value = root.get(field);
    if (value == null
        || !value.isTextual()
        || value.asText().isBlank()
        || value.asText().length() > max) {
      throw new IllegalArgumentException(
          field + " must be a non-blank string of at most " + max + " characters");
    }
    return value.asText();
  }

  private static boolean isValidRepositoryName(String name) {
    return !name.isBlank()
        && name.length() <= MAX_NAME_LENGTH
        && name.indexOf('/') < 0
        && name.chars().noneMatch(Character::isWhitespace)
        && !name.endsWith(".git");
  }

  /**
   * Opens {@code repoId} and writes {@code {"repoId", "defaultBranch"}} at {@code status}, or 404 if
   * the store holds no such repository. Shared by the create 200/201 arms and by {@link
   * #describeRepository}, so all three report the repository's own {@code HEAD} rather than trusting
   * whatever a caller asked for.
   */
  private void respondRepository(RoutingContext rc, int status, String repoId) {
    try (Repository repo = provider.open(repoId)) { // null repo: a no-op close
      if (repo == null) {
        rc.response().setStatusCode(404).end();
        return;
      }
      rc.response()
          .setStatusCode(status)
          .putHeader("Content-Type", "application/json")
          .end(
              new JsonObject()
                  .put("repoId", repoId)
                  .put("defaultBranch", defaultBranchOf(repo))
                  .encode());
    } catch (Exception e) {
      fail(rc, "git-lifecycle", e);
    }
  }

  /** Whether the store already holds {@code repoId}. */
  private boolean repositoryExists(String repoId) {
    try (Repository repo = provider.open(repoId)) { // null repo: a no-op close
      return repo != null;
    }
  }

  /** The repository's {@code HEAD}, as a short branch name, or {@code null} if it names none. */
  private String defaultBranchOf(Repository repo) throws IOException {
    String full = repo.getFullBranch();
    return full != null && full.startsWith(Constants.R_HEADS)
        ? full.substring(Constants.R_HEADS.length())
        : full;
  }

  /**
   * Reads and validates {@code defaultBranch} from the request body, or {@code null} if the body is
   * missing, malformed, or the value fails validation.
   */
  private String readDefaultBranch(RoutingContext rc) {
    Buffer body = rc.body().buffer();
    if (body == null || body.length() == 0) {
      return null;
    }
    String candidate;
    try {
      candidate = new JsonObject(body).getString("defaultBranch");
    } catch (Exception e) {
      return null;
    }
    return isValidBranchName(candidate) ? candidate : null;
  }

  /**
   * Non-blank, no leading dash (an option-injection shape), no {@code ..}, no whitespace — the same
   * argv-safety discipline every user-supplied ref is checked against before it reaches JGit.
   */
  private static boolean isValidBranchName(String name) {
    return name != null
        && !name.isBlank()
        && !name.startsWith("-")
        && !name.contains("..")
        && name.chars().noneMatch(Character::isWhitespace);
  }

  /** Opens the repo named by the {@code repoId} path param (the id-addressed scheme). */
  private OpenedRepo open(RoutingContext rc, String param) {
    return open(rc.pathParam(param));
  }

  /**
   * Validates the id and hands it to the {@link GitRepositoryProvider}. Returns {@code null} (→
   * 404) for an id that isn't a valid repo-id slug or that the store does not hold; the caller
   * closes the returned repo.
   *
   * <p><b>This is the whole storage seam.</b> Everything above it — {@link #infoRefs} and {@link
   * #service} — takes a {@code Repository} and never learns that its packs and refs are blobs.
   *
   * <p>The slug check stays <b>here</b> rather than moving into the provider, because it is a
   * property of the url: nothing under this seam touches a filesystem, so a traversal-shaped id
   * would simply be an unknown id there, and it has to be refused rather than looked up.
   *
   * <p>A store that cannot answer <b>throws</b> rather than returning null, and nothing here catches
   * it: the blocking handler hands it to Vert.x, which answers 500. Only a clean "no such
   * repository" is a 404.
   */
  private OpenedRepo open(String repoId) {
    if (repoId == null) {
      return null;
    }
    // Git's conventional spelling of a repository url carries a `.git` suffix, and every submodule
    // url a wrapper's `.gitmodules` states does (`../<name>.git` resolves against the wrapper's
    // origin) — so a workspace container's submodule remotes address exactly this route with the
    // suffix. An id can never legitimately end in `.git` (the slug pattern refuses dots), so
    // stripping it is a pure alias, the same one the name-addressed route already grants.
    if (repoId.endsWith(".git")) {
      repoId = repoId.substring(0, repoId.length() - 4);
    }
    if (!repoId.matches(REPO_ID_PATTERN)) {
      return null;
    }
    Repository repo = provider.open(repoId);
    return repo == null ? null : new OpenedRepo(repoId, null, null, repo);
  }

  /**
   * Opens the repository addressed by {@code /git/:projectId/:repoName}: strips an
   * optional {@code
   * .git} suffix, resolves {@code (projectId, name)} through the {@link RepositoryNameResolver} to
   * a repo id, then opens that repo through the provider. The path segments are only lookup
   * keys (never filesystem paths), and the resolved id is re-validated by {@link
   * #open(String)}, so traversal is impossible. With no resolver configured this is a 404.
   *
   * <p>The address is kept on the result: a push here announces {@code (projectId, repoName)} as the
   * pusher spelled them, with the {@code .git} suffix stripped — the name a consumer can act on.
   *
   * @throws RepositoryNameResolver.Unavailable if the resolver could not answer at all, which the
   *     callers turn into a 503. A miss is {@link NamedRepo#MISS} and a 404; the two must not be
   *     confused — an outage answered as a miss is {@code fe26a6c} restated on this seam.
   */
  private NamedRepo openByName(RoutingContext rc) {
    String projectId = rc.pathParam("projectId");
    String repoName = rc.pathParam("repoName");
    if (projectId == null || repoName == null || repositoryNames.isUnsatisfied()) {
      return NamedRepo.MISS;
    }
    String name =
        repoName.endsWith(".git") ? repoName.substring(0, repoName.length() - 4) : repoName;
    String repoId = repositoryNames.get().resolveRepositoryId(projectId, name).orElse(null);
    if (repoId == null) {
      return NamedRepo.MISS;
    }
    OpenedRepo opened = open(repoId);
    return opened == null
        ? NamedRepo.ABSENT
        : new NamedRepo(new OpenedRepo(opened.repoId(), projectId, name, opened.repo()), true);
  }

  /**
   * What a name lookup came back with, and it is three answers rather than two: the repository, "no
   * such name", and <b>"that name resolves and the store holds no such repository"</b>.
   *
   * <p>The third used to be the second, and the difference only shows on the content routes' hand-off
   * ({@link #openByNameOrHandOff}). A miss may still be an id-addressed read of a repository CALLED
   * {@code blob} or {@code tree}, so it is handed down; a name that RESOLVED settles the reading,
   * and passing it on would put a request the public scheme has already claimed in front of the
   * id-addressed guard — which answers a 403 about an address the caller never used, in place of
   * the truthful 404. Same status either way when the guard is off; a misleading one when it is on.
   */
  private record NamedRepo(OpenedRepo opened, boolean resolved) {
    /** No repository under that name — the answer, not a failure to get one. */
    static final NamedRepo MISS = new NamedRepo(null, false);

    /** The name resolves; the store holds no repository at the id it resolves to. */
    static final NamedRepo ABSENT = new NamedRepo(null, true);
  }

  /**
   * Runs {@code served} with the name-addressed repository ({@code null} when there is no such
   * name), or answers 503 when the resolver could not be asked.
   *
   * <p>503 rather than 404 is the whole of {@code fe26a6c} restated on this seam: a git client
   * records a 404 as "this repository does not exist" and stops, while a 503 is a condition it
   * retries. A name index that cannot be read must not read as every repository on the platform
   * having been deleted.
   */
  private void byName(RoutingContext rc, Consumer<OpenedRepo> served) {
    NamedRepo named;
    try {
      named = openByName(rc);
    } catch (RepositoryNameResolver.Unavailable e) {
      resolverUnavailable(rc, e);
      return;
    }
    // A miss and a resolved-but-absent name are one answer here — 404, in the consumer — because
    // these routes have no second reading to hand a request to.
    served.accept(named.opened());
  }

  /**
   * The name-addressed content routes' resolution: the repository, or {@code null} with the request
   * already dealt with — 503 when the resolver could not answer, 404 when the name resolved and the
   * store holds nothing at it, and handed back to the router when it answered "no such name",
   * because an id-addressed content route registered below may still match this shape (see {@link
   * #init}). A shape neither reading serves ends as the router's own 404.
   *
   * <p><b>Only the last of those three is handed on</b>, and {@link NamedRepo} says why: an outage
   * and a resolved name are both this scheme's answer, and passing either down would let the
   * id-addressed guard answer a 403 about an address the caller never spelled.
   */
  private OpenedRepo openByNameOrHandOff(RoutingContext rc) {
    NamedRepo named;
    try {
      named = openByName(rc);
    } catch (RepositoryNameResolver.Unavailable e) {
      resolverUnavailable(rc, e);
      return null;
    }
    if (named.opened() != null) {
      return named.opened();
    }
    if (named.resolved()) {
      // The name is this scheme's, and this scheme has no repository to serve at it. See NamedRepo.
      rc.response().setStatusCode(404).end();
      return null;
    }
    rc.next();
    return null;
  }

  /** 503, and the reason in the log rather than on the wire. */
  private void resolverUnavailable(RoutingContext rc, RepositoryNameResolver.Unavailable e) {
    LOG.warnf(
        "name-addressed request %s refused: the repository name lookup is unavailable (%s)",
        rc.request().path(), e.getMessage());
    rc.response()
        .setStatusCode(503)
        .end("the repository name lookup is unavailable; this is not an answer about the name");
  }

  /**
   * The client-side refusal behind an upload-pack failure whose answer JGit has already written to
   * the client, or null for a genuine server fault (qits-3076). JGit's own {@code upload} writes the
   * message for both kinds before it throws — a {@link PackProtocolException}'s own text, or a
   * generic "internal server error" — but only a protocol error is the client's doing; a server
   * fault part-way through a pack still breaks the connection through {@link #fail}.
   */
  static Throwable clientRefusal(Exception e) {
    if (e instanceof UploadPackInternalServerErrorException
        && e.getCause() instanceof PackProtocolException protocol) {
      return protocol;
    }
    if (e instanceof ServiceMayNotContinueException refused && refused.isOutput()) {
      return refused;
    }
    return null;
  }

  private void fail(RoutingContext rc, String service, Exception e) {
    LOG.errorf(e, "git %s failed", service);
    failResponse(rc.response());
  }

  /**
   * A 500 while nothing has been sent; once a head has gone out, a broken connection (qits-2172).
   *
   * <p>Every route but upload-pack builds its body in memory and writes it in one {@code end()}, so
   * it reaches this method with no head written and answers 500 as it always has. Upload-pack streams
   * the pack, so its head — a 200 — is already on the wire when JGit fails part-way. Ending that
   * response would terminate the chunked body cleanly and hand the client a short 200 that looks
   * complete; resetting it closes the connection mid-body, which the client sees as the broken
   * transfer it is. A response that already ended has nothing left to fix.
   */
  static void failResponse(HttpServerResponse response) {
    if (!response.headWritten()) {
      response.setStatusCode(500).end();
    } else if (!response.ended() && !response.closed()) {
      response.reset();
    }
  }
}

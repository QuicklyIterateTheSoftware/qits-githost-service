package eu.wohlben.qits.githost;

import io.quarkus.security.identity.SecurityIdentity;
import jakarta.json.JsonString;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * Which refs a push may touch. This is the receive-pack half of principal-bound Git refs
 * (epic qits-543, dossier page "Plan (as of 2026-09-13)", contract C3).
 *
 * <p>The decision is made once per push, at the HTTP boundary, from the verified identity ({@link
 * #scopeOf}). The result is an immutable {@link Scope}. The hook reads only that scope. It never
 * reads a header or a thread-local while JGit runs on a worker thread.
 *
 * <p>The rules, in this order:
 *
 * <ol>
 *   <li>The identity carries a {@value #GIT_REFS_CLAIM} claim: every ref the push touches must match
 *       an entry of that list, whatever roles the identity has. An entry is an exact ref, or a
 *       prefix pattern that ends in {@code *}.
 *   <li>Else it carries a {@value #GIT_REF_PATTERN_CLAIM} claim (the workstation token): the pattern
 *       must be {@value #EXTERNAL_BRANCH_PATTERN} and every ref must be under it, whatever roles the
 *       identity has. A JWT with the {@value #EXTERNAL_GIT_ROLE} role and no such claim may push
 *       nothing, as before.
 *   <li>Else it is a person: a JWT with a {@value #CREDENTIAL_TYPE_CLAIM} claim (the {@code qits}
 *       CLI token). A person may push only {@value #EXTERNAL_BRANCH_PATTERN}, whatever roles the
 *       person has.
 *   <li>Else it is a client token that states no scope. If it holds {@value #SYSTEM_ROLE} — a static
 *       platform service, or a commission that still inherits its owner's roles — nothing here
 *       restricts it. Without {@value #SYSTEM_ROLE} (a {@code qits:agent} or {@code qits:ci-run}
 *       commission with no list) it may push nothing: a credential without a scope must not become
 *       unrestricted just because it lost the owner's roles.
 * </ol>
 *
 * <p>Before all four rules, and before even the maintenance-branch ownership check below: a token
 * whose groups contain {@value #DESK_ADMIN_ROLE} (the delivery desk's admin commission, qits-1621)
 * is refused outright, with {@value #DESK_ADMIN_REFUSAL}. This is checked first because the
 * commission also holds {@code qits:agent}, which would otherwise land it in rule 1 (with a {@value
 * #GIT_REFS_CLAIM} list) or rule 4 (without one) above.
 *
 * <p>Before all four, one ref family has an owner: {@value #MAINTENANCE_BRANCH_PREFIX}{@code *}
 * belongs to qits-maintenance. Only the {@value #MAINTENANCE_AUTOMATIONS_PREFIX}{@code *} slice of
 * it is reachable at all now (qits-1133): qits-maintenance's own branches are {@code
 * ReleaseRequestAutomation} runs' {@code maintenance/automations/<kind>/<requestId>}, pushed on its
 * behalf by a qits-ci automation run, and a create, update or delete of one of THOSE is admitted
 * only from a maintenance-flow pusher — a JWT holding {@value #CI_RUN_ROLE}, whose {@value
 * #CONTEXT_KIND_CLAIM} is {@value #CI_RUN_CONTEXT_KIND} (so not a {@code bootstrap-publish}
 * commission, which shares the role), and whose {@value #GIT_REFS_CLAIM} list names that ref as an
 * exact entry. A prefix entry such as {@code refs/heads/maintenance/automations/*} or {@code
 * refs/heads/*} does not count. Everyone else is refused there, rule 4's unrestricted service
 * clients included: work meant for the same release request goes on the pusher's own branch, which
 * then joins the request ({@code qits release-request join}), so a bump run's rebuild never has to
 * overwrite anybody's commits. The decision is captured into {@link Scope#maintenanceRefs()} with
 * the rest of the scope — and {@link Scope#maintenanceRefs()} is filtered to that one prefix on the
 * way in, so a {@code git_refs} entry naming anything else under {@value #MAINTENANCE_BRANCH_PREFIX}
 * — a {@code maintenance/<group>} branch, the shape qits-maintenance pushed before qits-1133 — is
 * never admitted, whoever names it and however it is phrased, because nothing composes such an
 * entry any more and this hook does not take one on trust. Every such ref is refused outright, for
 * every credential: qits-maintenance retired the group-branch shape, and the retirement is
 * enforced here rather than merely followed. A legacy {@code maintenance/<group>} branch already on
 * a repository is not pushed to again; whoever may delete branches today keeps that ability through
 * a door this hook does not sit in front of (qits-githost's {@code DELETE
 * /githost/api/repositories/{repoId}/branches/{name}}, which qits-maintenance's {@code
 * AutomationBranchSweep} calls with its own {@code qits:system} bearer and which this receive-pack
 * hook never sees).
 *
 * <p>Only rule 4 with {@value #SYSTEM_ROLE} may use {@code -o qits.token=} ({@link
 * Scope#tokenBypassAllowed()}); see {@link ProtectedRefHook}. A push with no verified identity, or
 * with no scope captured at all, may push nothing.
 *
 * <p>Refusal is all-or-nothing, even when the Git client did not ask for the protocol's
 * {@code atomic} capability. Every command is rejected before JGit updates a ref, so a push with one
 * refused ref cannot land its other refs.
 */
final class RefScopeHook {

  static final String EXTERNAL_BRANCH_PREFIX = "refs/heads/external/";
  static final String EXTERNAL_BRANCH_PATTERN = EXTERNAL_BRANCH_PREFIX + "*";

  /**
   * The delivery desk's admin role (qits-1621). It is checked before every other rule and whatever
   * {@value #GIT_REFS_CLAIM} the token states: the desk-admin commission never pushes, full stop —
   * see {@link #DESK_ADMIN_REFUSAL}.
   */
  static final String DESK_ADMIN_ROLE = "qits:desk-admin";

  static final String DESK_ADMIN_REFUSAL = "qits:desk-admin never pushes (qits-1621)";

  /** The list of refs a credential may push (contract C1). Absent means no scope is stated. */
  static final String GIT_REFS_CLAIM = "git_refs";

  /** The workstation token's single pattern. Older than {@link #GIT_REFS_CLAIM}. */
  static final String GIT_REF_PATTERN_CLAIM = "git_ref_pattern";

  /** Present on a token that a person holds (the {@code qits} CLI token says {@code cli}). */
  static final String CREDENTIAL_TYPE_CLAIM = "credential_type";

  static final String EXTERNAL_GIT_ROLE = "qits:git:external";

  /** What makes a client token without a scope a platform service client (rule 4). */
  static final String SYSTEM_ROLE = "qits:system";

  /**
   * The namespace qits-maintenance owns. Owning it is not the same as every ref under it being
   * reachable: only {@value #MAINTENANCE_AUTOMATIONS_PREFIX}{@code *} is (qits-1133). A {@code
   * maintenance/<group>} branch — directly under this prefix, the shape qits-maintenance pushed
   * before qits-1133 — is refused for every credential now, bump runs included; see {@link
   * #maintenanceRefusal}.
   */
  static final String MAINTENANCE_BRANCH_PREFIX = "refs/heads/maintenance/";

  /**
   * The one slice of {@value #MAINTENANCE_BRANCH_PREFIX}{@code *} a maintenance-flow pusher may
   * still be admitted to (qits-1133): qits-maintenance's {@code ReleaseRequestAutomation} runs push
   * {@code maintenance/automations/<kind>/<requestId>}, named exactly in the run's {@value
   * #GIT_REFS_CLAIM} list. Nothing composes a {@value #GIT_REFS_CLAIM} entry under {@value
   * #MAINTENANCE_BRANCH_PREFIX} that is NOT under this one any more — the old group-bump branch,
   * {@code maintenance/<group>}, is retired — and {@link #scopeOf} filters {@link
   * Scope#maintenanceRefs()} to this prefix so that an entry naming one anyway is never admitted.
   */
  static final String MAINTENANCE_AUTOMATIONS_PREFIX = MAINTENANCE_BRANCH_PREFIX + "automations/";

  /** The role every CI run's credential holds, bump runs among them. */
  static final String CI_RUN_ROLE = "qits:ci-run";

  /** What the idp stamps a commission's kind as (idp's {@code ClaimNames.CONTEXT_KIND}). */
  static final String CONTEXT_KIND_CLAIM = "context_kind";

  /** A CI run's kind. {@code bootstrap-publish} holds {@link #CI_RUN_ROLE} too, but not this. */
  static final String CI_RUN_CONTEXT_KIND = "ci-run";

  /** Every entry of a {@link #GIT_REFS_CLAIM} list starts with this. Anything else matches nothing. */
  private static final String BRANCH_PREFIX = "refs/heads/";

  /** How many scope entries a refusal lists before it says "and N more". */
  private static final int LISTED_ENTRIES = 5;

  static final String INVALID_PATTERN_REFUSAL =
      "an external workstation credential without a valid git_ref_pattern claim may push nothing";
  static final String UNREADABLE_GIT_REFS_REFUSAL =
      "this credential's git_refs claim is not a list of refs, so it may push nothing";
  static final String NO_IDENTITY_REFUSAL =
      "this push has no verified identity, so it may push nothing";
  static final String UNSCOPED_CLIENT_REFUSAL =
      "a client token with no git_refs claim and without qits:system may push nothing";

  /** Which rule decided a push's scope. */
  enum Rule {
    /** Rule 1: the {@link #GIT_REFS_CLAIM} list. */
    GIT_REFS,
    /** Rule 2: the workstation's {@link #GIT_REF_PATTERN_CLAIM}, or the bootstrap ingress. */
    GIT_REF_PATTERN,
    /** Rule 3: a person. */
    PERSON,
    /** Rule 4: a client token without a scope that holds {@link #SYSTEM_ROLE}. Unrestricted. */
    SERVICE_CLIENT,
    /** Rule 4 without {@link #SYSTEM_ROLE}: a client token that states no scope. Refuses everything. */
    UNSCOPED_CLIENT,
    /** No verified identity, or no captured scope. Refuses everything. */
    NONE,
    /** Rule 0: the token's groups contain {@link #DESK_ADMIN_ROLE}. Refuses everything (qits-1621). */
    DESK_ADMIN,
    /**
     * TEMPORARY (qits-3140, removed in qits-3158): the githost sync credential ({@link
     * SyncCredential}). Every ref, and no ref rule, protected branch or message check applies —
     * but it never forces, never moves a tag and never deletes a protected ref ({@code
     * GitHostRoutes.syncRefRules}).
     */
    SYNC
  }

  /**
   * One push's scope, captured on the event loop and read on the worker.
   *
   * @param rule the rule that decided it
   * @param holder who the refusal message says this is, such as {@code "a person's credential"}
   * @param refs the entries a ref must match; empty means no ref. Unused for {@link
   *     Rule#SERVICE_CLIENT}.
   * @param problem a refusal for every command whatever its ref, or {@code null}
   * @param maintenanceRefs the refs under {@value #MAINTENANCE_AUTOMATIONS_PREFIX} this push may
   *     touch: the exact entries of a maintenance-flow pusher's list that fall under that one
   *     prefix, otherwise empty. Never anything under {@value #MAINTENANCE_BRANCH_PREFIX} outside
   *     it (qits-1133) — a {@code maintenance/<group>} entry is dropped by {@link #scopeOf} before
   *     it ever reaches here. Checked before every rule, {@link Rule#SERVICE_CLIENT} included.
   */
  record Scope(
      Rule rule, String holder, List<String> refs, String problem, List<String> maintenanceRefs) {

    Scope {
      refs = List.copyOf(refs);
      maintenanceRefs = List.copyOf(maintenanceRefs);
    }

    /** A scope that may touch no maintenance branch. */
    Scope(Rule rule, String holder, List<String> refs, String problem) {
      this(rule, holder, refs, problem, List.of());
    }

    /**
     * Whether this push may touch {@code ref} as far as the maintenance branches go. A ref outside
     * {@value #MAINTENANCE_BRANCH_PREFIX} is not this rule's business and answers {@code true}
     * unconditionally; one inside it — {@code maintenance/automations/...} or a retired {@code
     * maintenance/<group>} alike — answers {@code true} only when it is one of {@link
     * #maintenanceRefs}' exact entries, which (qits-1133) are never anything outside {@value
     * #MAINTENANCE_AUTOMATIONS_PREFIX}. So a {@code maintenance/<group>} ref answers {@code false}
     * here whatever the pusher, because no entry here could ever name one.
     */
    boolean admitsMaintenance(String ref) {
      return ref == null
          || rule == Rule.SYNC
          || !ref.startsWith(MAINTENANCE_BRANCH_PREFIX)
          || maintenanceRefs.contains(ref);
    }

    /** Whether nothing here restricts the push (rule 4). */
    boolean unrestricted() {
      return rule == Rule.SERVICE_CLIENT || rule == Rule.SYNC;
    }

    /**
     * Whether this push skips the default branch's protection and the commit message check too:
     * only the githost sync credential's (qits-3140, temporary). It copies history the other host
     * already accepted, so checking it again here could only make the two hosts differ.
     */
    boolean bypassesRefRules() {
      return rule == Rule.SYNC;
    }

    /** Whether {@code -o qits.token=} may bypass the default branch's protection (rule 4 only). */
    boolean tokenBypassAllowed() {
      return rule == Rule.SERVICE_CLIENT;
    }

    /** Whether this scope lets the push touch {@code ref}. */
    boolean permits(String ref) {
      if (unrestricted()) {
        return true;
      }
      if (problem != null) {
        return false;
      }
      return refs.stream().anyMatch(entry -> matches(entry, ref));
    }

    /** The allowed scope in words, such as "a person's credential may push only refs/heads/external/*". */
    String allowance() {
      if (refs.isEmpty()) {
        return holder + " may push no ref";
      }
      String listed = String.join(", ", refs.subList(0, Math.min(LISTED_ENTRIES, refs.size())));
      int more = refs.size() - LISTED_ENTRIES;
      return holder + " may push only " + listed + (more > 0 ? " and " + more + " more" : "");
    }
  }

  private RefScopeHook() {}

  /**
   * Rule 2's scope: the workstation pattern, which must be exactly {@value
   * #EXTERNAL_BRANCH_PATTERN}. The bootstrap ingress uses it too, with the pattern it was given.
   */
  static Scope external(String grantedPattern) {
    String holder = "an external workstation credential";
    return EXTERNAL_BRANCH_PATTERN.equals(grantedPattern)
        ? new Scope(Rule.GIT_REF_PATTERN, holder, List.of(EXTERNAL_BRANCH_PATTERN), null)
        : new Scope(Rule.GIT_REF_PATTERN, holder, List.of(), INVALID_PATTERN_REFUSAL);
  }

  /** The scope for a push whose scope was never captured, or that has no verified identity. */
  static Scope nothing() {
    return new Scope(Rule.NONE, "this push", List.of(), NO_IDENTITY_REFUSAL);
  }

  /** Rule 0's scope: a token holding {@link #DESK_ADMIN_ROLE}. Refuses every command outright. */
  private static Scope deskAdmin() {
    return new Scope(Rule.DESK_ADMIN, "qits:desk-admin", List.of(), DESK_ADMIN_REFUSAL);
  }

  /**
   * Applies the four rules to the verified identity. Call it on the event loop, while the request
   * still carries its identity.
   *
   * <p>Rule 0 runs first, before the identity's {@value #GIT_REFS_CLAIM} (or any other claim) is
   * even read: a token whose groups contain {@value #DESK_ADMIN_ROLE} is refused outright, whatever
   * scope it states (qits-1621).
   */
  static Scope scopeOf(SecurityIdentity identity) {
    return scopeOf(identity, null);
  }

  /**
   * {@link #scopeOf(SecurityIdentity)}, with the client the githost sync credential must have been
   * commissioned by ({@code qits.githost.sync-client}); null admits no sync token.
   */
  static Scope scopeOf(SecurityIdentity identity, String syncClient) {
    if (identity == null || identity.isAnonymous()) {
      return nothing();
    }
    if (identity.hasRole(DESK_ADMIN_ROLE)) {
      return deskAdmin();
    }
    if (!(identity.getPrincipal() instanceof JsonWebToken jwt)) {
      // Every credential that reaches this service is a verified JWT: the forwarded X-Qits-User /
      // X-Qits-Roles identity that used to land here as a person is gone with forward-auth
      // (qits-1338, qits-1364). Anything else is not an identity a scope can be read from.
      return nothing();
    }
    switch (SyncCredential.of(identity, syncClient)) {
      // TEMPORARY (qits-3140, removed in qits-3158): the githost sync. Checked before every claim
      // rule, because it states no git_refs and holds no role, so rule 4 would refuse it.
      case SYNC -> {
        return new Scope(Rule.SYNC, SyncCredential.HOLDER, List.of(), null);
      }
      case REFUSED -> {
        return new Scope(Rule.NONE, SyncCredential.HOLDER, List.of(), SyncCredential.REFUSAL);
      }
      case NOT_SYNC -> {}
    }
    if (jwt.containsClaim(GIT_REFS_CLAIM)) {
      Scope scope = gitRefs(jwt.getClaim(GIT_REFS_CLAIM));
      return maintenancePusher(identity, jwt)
          ? new Scope(
              scope.rule(),
              scope.holder(),
              scope.refs(),
              scope.problem(),
              scope.refs().stream()
                  .filter(
                      ref -> ref.startsWith(MAINTENANCE_AUTOMATIONS_PREFIX) && ref.indexOf('*') < 0)
                  .toList())
          : scope;
    }
    Optional<Object> pattern = jwt.claim(GIT_REF_PATTERN_CLAIM);
    if (pattern.isPresent() || identity.hasRole(EXTERNAL_GIT_ROLE)) {
      return external(pattern.map(RefScopeHook::text).orElse(null));
    }
    if (jwt.containsClaim(CREDENTIAL_TYPE_CLAIM)) {
      return person();
    }
    if (identity.hasRole(SYSTEM_ROLE)) {
      return new Scope(Rule.SERVICE_CLIENT, "a platform service client", List.of(), null);
    }
    return new Scope(
        Rule.UNSCOPED_CLIENT, "this credential", List.of(), UNSCOPED_CLIENT_REFUSAL);
  }

  /**
   * Whether this identity is one of qits-maintenance's bump runs: {@value #CI_RUN_ROLE} and a
   * {@value #CONTEXT_KIND_CLAIM} of {@value #CI_RUN_CONTEXT_KIND}. Which maintenance branches it
   * may touch is still its list's exact entries, narrowed (qits-1133) to those under {@value
   * #MAINTENANCE_AUTOMATIONS_PREFIX} by {@link #scopeOf}.
   */
  private static boolean maintenancePusher(SecurityIdentity identity, JsonWebToken jwt) {
    String contextKind = jwt.claim(CONTEXT_KIND_CLAIM).map(RefScopeHook::text).orElse(null);
    return identity.hasRole(CI_RUN_ROLE) && CI_RUN_CONTEXT_KIND.equals(contextKind);
  }

  private static Scope person() {
    return new Scope(
        Rule.PERSON, "a person's credential", List.of(EXTERNAL_BRANCH_PATTERN), null);
  }

  /**
   * Rule 1's scope. quarkus-oidc hands a JSON array claim over as a {@code jakarta.json.JsonArray}
   * of {@link JsonString}; plain strings are read as well. Anything else is not a list of refs, and
   * a credential whose list cannot be read may push nothing.
   */
  private static Scope gitRefs(Object claim) {
    String holder = "this credential";
    if (!(claim instanceof Collection<?> entries)) {
      return new Scope(Rule.GIT_REFS, holder, List.of(), UNREADABLE_GIT_REFS_REFUSAL);
    }
    List<String> refs = new ArrayList<>();
    for (Object entry : entries) {
      String ref = text(entry);
      if (ref == null) {
        return new Scope(Rule.GIT_REFS, holder, List.of(), UNREADABLE_GIT_REFS_REFUSAL);
      }
      refs.add(ref);
    }
    return new Scope(Rule.GIT_REFS, holder, refs, null);
  }

  /** A claim value as a string: a plain string or a JSON string. {@code null} for anything else. */
  private static String text(Object value) {
    if (value instanceof String string) {
      return string;
    }
    if (value instanceof JsonString json) {
      return json.getString();
    }
    return null;
  }

  /**
   * Whether one scope entry covers {@code ref}. An entry that ends in {@code *} covers every ref
   * that starts with what precedes the {@code *}; any other entry must equal the ref. So {@code
   * refs/heads/t-1-*} covers {@code refs/heads/t-1-fix} but not {@code refs/heads/t-1}. An entry
   * outside {@code refs/heads/}, or with a {@code *} anywhere else, matches nothing: the idp refuses
   * such entries, and this host does not guess.
   */
  static boolean matches(String entry, String ref) {
    if (entry == null || ref == null || !entry.startsWith(BRANCH_PREFIX)) {
      return false;
    }
    int star = entry.indexOf('*');
    if (star < 0) {
      return entry.equals(ref);
    }
    if (star != entry.length() - 1) {
      return false;
    }
    return ref.startsWith(entry.substring(0, star));
  }

  /**
   * Rejects every command when the scope refuses any of them.
   *
   * @return {@code true} when every command was rejected, so the caller must not run further hooks
   */
  static boolean rejectOutsideScope(Collection<ReceiveCommand> commands, Scope scope) {
    if (rejectDeskAdmin(commands, scope)) {
      return true;
    }
    if (rejectMaintenance(commands, scope)) {
      return true;
    }
    if (scope.unrestricted()) {
      return false;
    }
    if (scope.problem() != null) {
      for (ReceiveCommand command : commands) {
        command.setResult(ReceiveCommand.Result.REJECTED_OTHER_REASON, scope.problem());
      }
      return true;
    }
    String firstRefused =
        commands.stream()
            .map(ReceiveCommand::getRefName)
            .filter(ref -> !scope.permits(ref))
            .findFirst()
            .orElse(null);
    if (firstRefused == null) {
      return false;
    }
    String allowance = scope.allowance();
    for (ReceiveCommand command : commands) {
      String ref = command.getRefName();
      command.setResult(
          ReceiveCommand.Result.REJECTED_OTHER_REASON,
          scope.permits(ref)
              ? "refused with the whole push, because " + firstRefused + " is outside the push"
                  + " scope: " + allowance
              : ref + " is outside the push scope: " + allowance);
    }
    return true;
  }

  /**
   * Rejects every command outright when the scope is {@link Rule#DESK_ADMIN}, before even the
   * maintenance-branch check: a desk-admin token is refused the same way whatever ref it names,
   * {@value #MAINTENANCE_BRANCH_PREFIX} included.
   */
  private static boolean rejectDeskAdmin(Collection<ReceiveCommand> commands, Scope scope) {
    if (scope.rule() != Rule.DESK_ADMIN) {
      return false;
    }
    for (ReceiveCommand command : commands) {
      command.setResult(ReceiveCommand.Result.REJECTED_OTHER_REASON, DESK_ADMIN_REFUSAL);
    }
    return true;
  }

  /**
   * Rejects every command when one touches a maintenance branch the scope does not admit. Runs
   * before every rule, so even an unrestricted service client cannot write there.
   */
  private static boolean rejectMaintenance(Collection<ReceiveCommand> commands, Scope scope) {
    String firstRefused =
        commands.stream()
            .map(ReceiveCommand::getRefName)
            .filter(ref -> !scope.admitsMaintenance(ref))
            .findFirst()
            .orElse(null);
    if (firstRefused == null) {
      return false;
    }
    for (ReceiveCommand command : commands) {
      String ref = command.getRefName();
      command.setResult(
          ReceiveCommand.Result.REJECTED_OTHER_REASON,
          scope.admitsMaintenance(ref)
              ? "refused with the whole push, because " + maintenanceRefusal(firstRefused)
              : maintenanceRefusal(ref));
    }
    return true;
  }

  /**
   * Why {@code ref} is refused, and what to do instead. {@code ref} is somewhere under {@value
   * #MAINTENANCE_BRANCH_PREFIX} — {@link #rejectMaintenance} is the only caller — and the two
   * shapes under it get two different sentences: a {@code maintenance/automations/...} branch is
   * qits-maintenance's own, reachable only through its bump runs, where the ordinary "push your own
   * and join the request" applies; anything else under {@value #MAINTENANCE_BRANCH_PREFIX} is a
   * {@code maintenance/<group>} branch, the group-bump shape retired in qits-1133, and no sentence
   * about joining a request applies to a ref nothing composes any more.
   */
  static String maintenanceRefusal(String ref) {
    return ref.startsWith(MAINTENANCE_AUTOMATIONS_PREFIX)
        ? ref
            + " is managed by qits-maintenance and may be pushed only by its bump runs: push your"
            + " own branch and join the release request (qits release-request join)"
        : ref
            + " is a maintenance/<group> branch; group branches were retired in qits-1133 and no"
            + " credential may push, update or delete one";
  }
}

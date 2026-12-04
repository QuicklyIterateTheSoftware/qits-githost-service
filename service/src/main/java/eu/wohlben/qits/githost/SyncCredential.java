package eu.wohlben.qits.githost;

import io.quarkus.security.identity.SecurityIdentity;
import jakarta.json.JsonString;
import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * TEMPORARY (qits-3140): the githost sync's own credential. Remove it with the sync task in
 * qits-3158, part of the cutover qits-3154.
 *
 * <p>While the Java and the Go githost run side by side, qits-maintenance copies every push from
 * one host to the other (epic qits-3133, "Sync rules"). It pushes with a commissioned qits-idp
 * token of context kind {@value #CONTEXT_KIND}. qits-idp gives that kind no role at all (an
 * unknown kind gets only its own {@code clients/<subject>}), so no door on the platform admits it.
 * This host admits it to three things and nothing else:
 *
 * <ul>
 *   <li>the git routes ({@link GitDoorPolicy});
 *   <li>the id-addressed storage scheme, except deleting a repository ({@code GitHostRoutes}), so
 *       the sync can list, create and name a repository the other host already holds;
 *   <li>every ref: a push with this credential skips the ref rules ({@link RefScopeHook}), the
 *       default branch's protection ({@link ProtectedRefHook}) and the commit message check
 *       ({@link CommitMessageHook}). It copies history the other host already accepted.
 * </ul>
 *
 * <p><b>It is bound to qits-maintenance.</b> A token counts as the sync's only when its {@value
 * #COMMISSIONED_BY_CLAIM} claim (the client that commissioned it) equals {@code
 * qits.githost.sync-client}, and only when it carries no role but its own {@code clients/<subject>}
 * and no {@code git_refs}. Unset, no token is the sync's. A token of this kind that fails either
 * check is REFUSED outright: no door and no ref, rather than falling to the ordinary rules.
 *
 * <p>So a leaked credential cannot rewrite history, three rules still hold for it: no
 * non-fast-forward update, no move of a tag, and no delete of a protected ref (the default branch,
 * {@code main}, release branches and tags). It may delete any other branch, {@code external/*} and
 * {@code maintenance/*} included. See {@code GitHostRoutes.syncRefRules}.
 */
final class SyncCredential {

  /** The context kind the sync's token is commissioned under, stamped as {@code context_kind}. */
  static final String CONTEXT_KIND = "githost-sync";

  /**
   * The claim naming the service client that commissioned the token: OAuth's authorized party.
   * qits-idp must stamp it on a commissioned token's JWT; until it does, no token is the sync's.
   */
  static final String COMMISSIONED_BY_CLAIM = "azp";

  /** What a refusal or a log line calls it. */
  static final String HOLDER = "the githost sync credential";

  static final String REFUSAL =
      "a githost-sync token that qits.githost.sync-client did not commission, or that carries a"
          + " role or git_refs, may do nothing";

  /** What one identity is, as far as the sync goes. */
  enum Verdict {
    /** Not a sync token: the ordinary rules decide. */
    NOT_SYNC,
    /** The sync's token. */
    SYNC,
    /** A sync-kind token that is not the sync's: refused everything. */
    REFUSED
  }

  private SyncCredential() {}

  static Verdict of(SecurityIdentity identity, String syncClient) {
    if (identity == null
        || identity.isAnonymous()
        || !(identity.getPrincipal() instanceof JsonWebToken jwt)
        || !CONTEXT_KIND.equals(text(jwt.getClaim(RefScopeHook.CONTEXT_KIND_CLAIM)))) {
      return Verdict.NOT_SYNC;
    }
    String client = syncClient == null ? "" : syncClient.trim();
    boolean bound = !client.isEmpty() && client.equals(text(jwt.getClaim(COMMISSIONED_BY_CLAIM)));
    boolean bare =
        !jwt.containsClaim(RefScopeHook.GIT_REFS_CLAIM)
            && identity.getRoles().stream().allMatch(role -> role.startsWith("clients/"));
    return bound && bare ? Verdict.SYNC : Verdict.REFUSED;
  }

  private static String text(Object value) {
    if (value instanceof String string) {
      return string;
    }
    return value instanceof JsonString json ? json.getString() : null;
  }
}

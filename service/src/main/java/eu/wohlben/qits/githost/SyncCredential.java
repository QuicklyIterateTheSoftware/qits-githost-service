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
 * <p>So a leaked credential cannot rewrite history, three rules still hold for it: no
 * non-fast-forward update, no move of a tag, and no delete of a protected ref (the default branch,
 * {@code main}, release branches and tags). It may delete any other branch, {@code external/*} and
 * {@code maintenance/*} included. See {@code GitHostRoutes.syncRefRules}.
 */
final class SyncCredential {

  /** The context kind the sync's token is commissioned under, stamped as {@code context_kind}. */
  static final String CONTEXT_KIND = "githost-sync";

  /** What a refusal or a log line calls it. */
  static final String HOLDER = "the githost sync credential";

  private SyncCredential() {}

  /** Whether this identity is the sync's token. */
  static boolean heldBy(SecurityIdentity identity) {
    return identity != null
        && !identity.isAnonymous()
        && identity.getPrincipal() instanceof JsonWebToken jwt
        && heldBy(jwt);
  }

  /** Whether this token is the sync's: its {@code context_kind} is {@value #CONTEXT_KIND}. */
  static boolean heldBy(JsonWebToken jwt) {
    Object kind = jwt.getClaim(RefScopeHook.CONTEXT_KIND_CLAIM);
    String text =
        kind instanceof String string
            ? string
            : kind instanceof JsonString json ? json.getString() : null;
    return CONTEXT_KIND.equals(text);
  }
}

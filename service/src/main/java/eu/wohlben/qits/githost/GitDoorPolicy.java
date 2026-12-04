package eu.wohlben.qits.githost;

import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.security.HttpSecurityPolicy;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.List;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Who may open the git routes ({@code /git}, {@code /git/*}): a holder of one of {@code
 * qits.githost.git-door.roles-allowed}, or the githost sync credential ({@link SyncCredential}).
 *
 * <p>This was the plain {@code roles-allowed} policy {@code git} until qits-3140. The sync's token
 * holds no role, so a roles list cannot admit it; this policy admits the same roles and that one
 * token. When the sync is removed (qits-3158), this can go back to {@code roles-allowed}.
 *
 * <p>It only opens the door. What a push may touch is still {@link RefScopeHook}'s decision.
 */
@ApplicationScoped
public class GitDoorPolicy implements HttpSecurityPolicy {

  /** The name {@code quarkus.http.auth.permission.git.policy} refers to. */
  static final String NAME = "git-door";

  @ConfigProperty(name = "qits.githost.git-door.roles-allowed")
  List<String> rolesAllowed;

  @ConfigProperty(name = "qits.githost.sync-client")
  Optional<String> syncClient;

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public Uni<CheckResult> checkPermission(
      RoutingContext request, Uni<SecurityIdentity> identity, AuthorizationRequestContext context) {
    return identity.map(this::check);
  }

  private CheckResult check(SecurityIdentity identity) {
    if (identity == null || identity.isAnonymous()) {
      return CheckResult.DENY;
    }
    switch (SyncCredential.of(identity, syncClient.orElse(null))) {
      case SYNC -> {
        return CheckResult.PERMIT;
      }
      case REFUSED -> {
        return CheckResult.DENY;
      }
      case NOT_SYNC -> {}
    }
    for (String role : rolesAllowed) {
      if (identity.hasRole(role.trim())) {
        return CheckResult.PERMIT;
      }
    }
    return CheckResult.DENY;
  }
}

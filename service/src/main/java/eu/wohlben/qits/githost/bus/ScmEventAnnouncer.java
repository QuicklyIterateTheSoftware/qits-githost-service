package eu.wohlben.qits.githost.bus;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.eventstream.QitsEventBus;
import eu.wohlben.qits.githost.ScmAnnouncer;
import eu.wohlben.qits.githost.persistence.RepositoryNameStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.jboss.logging.Logger;

/**
 * The shipped {@link ScmAnnouncer}: it turns a landed push into {@code SCMPublishCommit}, {@code
 * SCMPublishTag}, {@code SCMDeleteBranch} and {@code SCMDeleteTag}, and hands each to {@link
 * QitsEventBus}. The producing end of this service's event-bus wiring, and the whole replacement for
 * {@code PostReceiveNotifier}.
 *
 * <p><b>What the replacement buys.</b> The notifier POSTed to two configured urls, retried in
 * memory for about three minutes and then logged the loss at WARN — a window the platform lost
 * events in twice, both times during a cutover in which a consumer was being redeployed. The bus
 * attempts the idempotent {@code PUT} inline and, if that does not land, writes an outbox row a
 * scheduled sweeper owns from there. A consumer that was down reads the event back; nothing is
 * decided here about who cares.
 *
 * <p><b>It lives in {@code bus/} rather than beside the routes</b>, exactly as qits-ci's {@code
 * BuildSuccessfulAnnouncer} does: {@link eu.wohlben.qits.githost.GitHostRoutes} knows the port and
 * not the bus, so a build of this service without an event bus is a matter of removing this class.
 *
 * <p><b>The push's receive time is stamped once</b>, here, and every event of the push carries it.
 * A per-event {@code Instant.now()} would spread one push over a handful of microseconds and make
 * the log's order of a multi-ref push an artifact of iteration order.
 *
 * <p><b>It does not throw and it does not block on the network.</b> {@link QitsEventBus#publish}
 * never throws; the inline attempt is bounded by {@code qits.eventstream.publish-timeout} and
 * everything past it belongs to the outbox. What is left is a database write per event on the
 * unhappy path — which is why this is still the shape that must not grow a retry loop of its own.
 *
 * <p><b>{@code projectId} is the one coordinate it translates</b> (epic qits-2909, qits-2951): every
 * event names a project by its logical id, the slug. The address a push arrives on spells the
 * project by its id or its slug, and so does a REST door's caller; an id this host holds a slug for
 * ({@link RepositoryNameStore#slugOf}, the {@code git_project} row qits-projects states with every
 * name set) goes out as that slug. Anything else goes out as it arrived: a slug already is one, and
 * an id with no held slug, or a slug read that failed, is still an id every consumer reads
 * (qits-3077…qits-3083). An id-addressed push names no project and stays without one. The lookup is
 * this service's own database, one primary-key read and no network.
 */
@ApplicationScoped
public class ScmEventAnnouncer implements ScmAnnouncer {

  @Override
  public boolean publishesEvents() {
    return true;
  }

  private static final Logger LOG = Logger.getLogger(ScmEventAnnouncer.class);

  @Inject QitsEventBus bus;

  @Inject RepositoryNameStore names;

  /**
   * Runs on a Vert.x worker thread inside {@code ReceivePack.receive}, with no request context
   * bound — the same shape {@code CatalogRepository} documents. The outbox opens its own
   * transaction; this is what gives it a context to open it in. Inside a {@code @QuarkusTest} the
   * context is already active and the annotation is a no-op.
   */
  @Override
  @ActivateRequestContext
  public void onPostReceive(
      String repoId,
      String projectId,
      String repoName,
      Repository repo,
      Collection<ReceiveCommand> commands) {
    Instant receivedAt = Instant.now();
    List<QitsEvent> events =
        PostReceiveEvents.of(
            repoId, logicalProjectId(projectId), repoName, repo, commands, receivedAt);
    for (QitsEvent event : events) {
      bus.publish(event);
    }
    LOG.debugf("push to %s announced as %d event(s)", repoId, events.size());
  }

  /**
   * The project's slug when {@code projectId} is an id this host holds one for, otherwise {@code
   * projectId} unchanged. Never throws: a failed read is one WARN and the value as it arrived.
   */
  String logicalProjectId(String projectId) {
    if (projectId == null || projectId.isBlank()) {
      return projectId;
    }
    try {
      return names.slugOf(projectId).orElse(projectId);
    } catch (RuntimeException e) {
      LOG.warnf("no slug read for project %s, announcing it as addressed: %s", projectId, e);
      return projectId;
    }
  }
}

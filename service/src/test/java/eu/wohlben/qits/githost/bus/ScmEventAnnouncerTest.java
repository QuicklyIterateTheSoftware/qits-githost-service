package eu.wohlben.qits.githost.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import eu.wohlben.qits.githost.persistence.RepositoryNameStore;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The project an event names (epic qits-2909, qits-2951): the slug this host holds for the id the
 * push was addressed by, and otherwise the value as it arrived — never a failed push.
 */
class ScmEventAnnouncerTest {

  private static final String ID = "01a23103-19cf-76f1-9f32-fbd132c98bef";

  private static ScmEventAnnouncer announcerOver(RepositoryNameStore store) {
    ScmEventAnnouncer announcer = new ScmEventAnnouncer();
    announcer.names = store;
    return announcer;
  }

  private static RepositoryNameStore holding(Map<String, String> slugs) {
    return new RepositoryNameStore() {
      @Override
      public Optional<String> slugOf(String projectId) {
        return Optional.ofNullable(slugs.get(projectId));
      }
    };
  }

  @Test
  void anIdWithAHeldSlugIsNamedByTheSlug() {
    assertEquals("qits", announcerOver(holding(Map.of(ID, "qits"))).logicalProjectId(ID));
  }

  @Test
  void aSlugOrAnUnknownIdGoesOutAsItArrived() {
    ScmEventAnnouncer announcer = announcerOver(holding(Map.of(ID, "qits")));
    assertEquals("qits", announcer.logicalProjectId("qits"));
    String unknown = "01a23103-0000-7000-8000-000000000000";
    assertEquals(unknown, announcer.logicalProjectId(unknown));
  }

  @Test
  void noProjectStaysNoProject() {
    ScmEventAnnouncer announcer = announcerOver(holding(Map.of()));
    assertNull(announcer.logicalProjectId(null));
    assertEquals("", announcer.logicalProjectId(""));
  }

  @Test
  void aStoreThatCannotBeAskedLeavesTheIdAsAddressed() {
    RepositoryNameStore severed =
        new RepositoryNameStore() {
          @Override
          public Optional<String> slugOf(String projectId) {
            throw new IllegalStateException("database gone");
          }
        };
    assertEquals(ID, announcerOver(severed).logicalProjectId(ID));
  }
}

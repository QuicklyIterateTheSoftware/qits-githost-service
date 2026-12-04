package eu.wohlben.qits.githost;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** TEMPORARY (qits-3140, removed in qits-3158): which refs the githost sync may delete. */
class SyncRefRulesTest {

  @Test
  void everyBranchButTheProtectedOnesMayBeDeleted() {
    assertTrue(GitHostRoutes.syncMayDelete("refs/heads/feature", "refs/heads/main"));
    assertTrue(GitHostRoutes.syncMayDelete("refs/heads/ticket/t-1", "refs/heads/main"));
    assertTrue(GitHostRoutes.syncMayDelete("refs/heads/external/qits-1", "refs/heads/main"));
    assertTrue(GitHostRoutes.syncMayDelete("refs/heads/maintenance/x", "refs/heads/main"));

    assertFalse(GitHostRoutes.syncMayDelete("refs/heads/main", "refs/heads/main"));
    assertFalse(GitHostRoutes.syncMayDelete("refs/heads/trunk", "refs/heads/trunk"));
    assertFalse(GitHostRoutes.syncMayDelete("refs/heads/main", "refs/heads/trunk"));
    assertFalse(GitHostRoutes.syncMayDelete("refs/heads/release/r-1", "refs/heads/main"));
    assertFalse(GitHostRoutes.syncMayDelete("refs/tags/v1", "refs/heads/main"));
    assertFalse(GitHostRoutes.syncMayDelete("refs/notes/x", "refs/heads/main"));
  }
}

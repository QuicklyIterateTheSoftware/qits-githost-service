package eu.wohlben.qits.githost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.eclipse.jgit.internal.storage.dfs.DfsBlockCacheConfig;
import org.eclipse.jgit.internal.storage.dfs.DfsRepositoryDescription;
import org.eclipse.jgit.internal.storage.dfs.InMemoryRepository;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.storage.pack.PackConfig;
import org.eclipse.jgit.transport.ServiceMayNotContinueException;
import org.eclipse.jgit.transport.UploadPack.RequestPolicy;
import org.eclipse.jgit.transport.UploadPackInternalServerErrorException;
import org.eclipse.jgit.transport.WantNotValidException;
import org.junit.jupiter.api.Test;

/** JGit's upload-pack tunings as values: qits-2207's delta search and cache, qits-3009's filter. */
class UploadPackConfigTest {

  @Test
  void uploadPackSearchesForNoDeltasButReusesStoredOnes() throws Exception {
    try (InMemoryRepository repo =
        new InMemoryRepository(new DfsRepositoryDescription("upload-pack-config"))) {
      PackConfig config = GitHostRoutes.uploadPackConfig(repo);
      assertFalse(config.isDeltaCompress(), "the delta search is off");
      assertTrue(config.isReuseDeltas(), "stored deltas still go out as deltas");
      assertTrue(config.isReuseObjects(), "stored objects are still copied as they are");
    }
  }

  /** qits-3009: filter is offered, and a want may name any object of the repository. */
  @Test
  void uploadPackAllowsFilterAndAnyWant() throws Exception {
    try (InMemoryRepository repo =
        new InMemoryRepository(new DfsRepositoryDescription("upload-pack-filter"))) {
      assertTrue(GitHostRoutes.uploadTransferConfig(repo).isAllowFilter(), "filter is offered");
      assertEquals(RequestPolicy.ANY, GitHostRoutes.uploadPack(repo).getRequestPolicy());
    }
  }

  @Test
  void blockCacheHoldsAQuarterGibibyte() {
    DfsBlockCacheConfig config = JGitBlockCache.config();
    assertEquals(256L * 1024 * 1024, config.getBlockLimit());
    assertEquals(
        new DfsBlockCacheConfig().getBlockSize(), config.getBlockSize(), "JGit's block size");
  }

  /**
   * qits-3076: a protocol error is the client's, answered and ended cleanly; anything else JGit
   * failed on is a server fault, which still breaks the connection.
   */
  @Test
  void onlyAProtocolErrorIsTheClientsRefusal() {
    WantNotValidException want = new WantNotValidException(ObjectId.zeroId());
    assertSame(want, GitHostRoutes.clientRefusal(new UploadPackInternalServerErrorException(want)));

    ServiceMayNotContinueException written = new ServiceMayNotContinueException("no");
    written.setOutput();
    assertSame(written, GitHostRoutes.clientRefusal(written));
    assertNull(GitHostRoutes.clientRefusal(new ServiceMayNotContinueException("unwritten")));

    assertNull(
        GitHostRoutes.clientRefusal(
            new UploadPackInternalServerErrorException(new IOException("storage read failed"))));
    assertNull(GitHostRoutes.clientRefusal(new IOException("storage read failed")));
  }
}

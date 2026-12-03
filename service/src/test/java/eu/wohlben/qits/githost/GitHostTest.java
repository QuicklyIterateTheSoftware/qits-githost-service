package eu.wohlben.qits.githost;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.githost.persistence.GitPack;
import eu.wohlben.qits.githost.persistence.GitPackFile;
import eu.wohlben.qits.githost.persistence.GitRepositoryLoc;
import eu.wohlben.qits.githost.persistence.GitRepositoryProtection;
import eu.wohlben.qits.githost.persistence.RepositoryLocStore;
import eu.wohlben.qits.githost.persistence.RepositoryProtectionStore;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The git host under the <b>shipped</b> configuration: protection off platform-wide, no push token.
 * A real {@code git clone} + {@code push} round-trip moves the ref in the served repository, an
 * unknown repo id is a 404, a traversal-shaped id is rejected, and the default branch's seatbelt
 * refuses and accepts exactly what it is supposed to.
 *
 * <p>No {@code @TestProfile} at all, and that is the point — this class is what the deployed process
 * does. It used to be an abstract suite with two subclasses, one per storage backend; there is one
 * backend now, so the suite and its shipped-config subclass are one class again.
 *
 * <p><b>Nothing below reads a directory</b>, and that constraint outlived the second backend. A
 * repository is provisioned through {@link GitRepositoryProvider} and every fact about it is then
 * asked over the wire — {@code git ls-remote} rather than {@code git rev-parse} in a served bare.
 * There is no bare to read: packs and refs are blobs, so the git CLI has nothing to open.
 *
 * <p>Protection is likewise turned on through {@link RepositoryProtectionStore} rather than by
 * writing {@code [qits] protectDefaultBranch} into a repository's config, because a {@code
 * DfsRepository}'s config does not persist.
 *
 * <p>The paths are spelled out absolutely on purpose. These routes are raw Vert.x and carry the
 * gateway segment as a literal, so nothing in the JAX-RS configuration would catch them drifting —
 * this suite is the only thing that does.
 */
@QuarkusTest
public class GitHostTest {

  @Inject RepositoryNameSeeder repositoryNames;

  @Inject GitRepositoryProvider repositories;

  @Inject RepositoryProtectionStore protections;

  @Inject RepositoryLocStore locs;

  /** A well-formed commit sha, for a loc memo whose only job is to be a row the delete must take. */
  private static final String LOC_SHA = String.format("%040x", 1);

  @TestHTTPResource("/git")
  URL gitBase;

  @BeforeEach
  void resetAliases() {
    repositoryNames.clear();
  }

  /** A severed name store is a QuarkusMock, which outlives the case that installed it. */
  @AfterEach
  void restoreTheNameStore() {
    repositoryNames.beUnavailable(false);
  }

  /** One commit on {@code main}, in a repository this host provisioned itself. */
  private String seedOrigin() throws Exception {
    return GitHostFixture.seedOrigin(repositories, gitBase);
  }

  private void protect(String repoId) {
    protections.setProtectionOverride(repoId, true);
  }

  private String refSha(String repoId, String ref) throws Exception {
    return GitHostFixture.requireRemoteRefSha(gitBase, repoId, ref);
  }

  @Test
  public void cloneAndPushMovesTheRefInTheOrigin() throws Exception {
    String repoId = seedOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);
    assertTrue(Files.exists(clone.resolve(".git")), "clone should have produced a working copy");

    String branch = GitHostFixture.git(clone, "git", "rev-parse", "--abbrev-ref", "HEAD").trim();

    GitHostFixture.commitFile(clone, "pushed.txt", "from a container\n", "test(qits-1): push");
    String pushedSha = GitHostFixture.head(clone);
    GitHostFixture.git(clone, "git", "push", "origin", branch);

    assertEquals(
        pushedSha,
        refSha(repoId, "refs/heads/" + branch),
        "push should have advanced the served repository's branch ref");
  }

  @Test
  public void aPushLargerThanTheBodyHandlerDefaultSucceeds() throws Exception {
    // Regression guard for a silent 10 MiB cap. BodyHandler.create() is not unlimited: vertx-web's
    // BodyHandlerImpl defaults bodyLimit to 10485760, so every push above that was 413'd — while
    // this service's config comment and the README both said the binding number was 64M. Since
    // qits-2512 receive-pack has no BodyHandler at all — the pack is streamed — and the case below
    // this one proves there is no limit left; this one stays as the guard on the old number.
    //
    // 12 MB of incompressible bytes: git deflates the pack, so a compressible file would ride under
    // the old cap and prove nothing. It also puts the push past http.postBuffer (1 MB by default),
    // which is what makes git send it chunked — the encoding where the global wire ceiling does not
    // apply.
    String repoId = seedOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);

    byte[] incompressible = new byte[12 * 1024 * 1024];
    new Random(20260729L).nextBytes(incompressible);
    Files.write(clone.resolve("big.bin"), incompressible);

    String branch = GitHostFixture.git(clone, "git", "rev-parse", "--abbrev-ref", "HEAD").trim();
    GitHostFixture.git(clone, "git", "add", "big.bin");
    GitHostFixture.commitFile(clone, "big.txt", "beside the blob\n", "test(qits-1): big");
    String pushedSha = GitHostFixture.head(clone);
    GitHostFixture.git(clone, "git", "push", "origin", branch);

    assertEquals(
        pushedSha,
        refSha(repoId, "refs/heads/" + branch),
        "a pack larger than BodyHandler's 10 MiB default must reach the repository");
  }

  @Test
  public void aPushOfHundredsOfMegabytesIsStreamedAndLands() throws Exception {
    // qits-2512: receive-pack used to buffer the whole pack through a BodyHandler capped at 64M
    // (qits.repositories.git.max-pack-size), so the screenshot-baselines automation's ~6400-file
    // commit was a 413 — and every push sat in heap twice. Now the body is streamed into JGit with
    // backpressure, and there is no pack-size limit at all. 208 MiB of incompressible bytes (four
    // 52 MiB files, so no single blob dominates and git deflates nothing away) is more than three
    // times the old cap and more than the test JVM could have held twice over in its heap; chunked
    // past http.postBuffer, so the global Content-Length ceiling does not apply either.
    String repoId = seedOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);
    try {
      Random random = new Random(20261122L);
      byte[] incompressible = new byte[52 * 1024 * 1024];
      for (int i = 0; i < 4; i++) {
        random.nextBytes(incompressible);
        Files.write(clone.resolve("huge-" + i + ".bin"), incompressible);
        GitHostFixture.git(clone, "git", "add", "huge-" + i + ".bin");
      }
      incompressible = null;
      GitHostFixture.commitFile(clone, "huge.txt", "beside the blobs\n", "test(qits-2512): huge");
      String pushedSha = GitHostFixture.head(clone);
      // bigFileThreshold keeps git from delta-searching 52 MiB of noise against itself: the pack
      // goes out as it is, which is all this case is about, in seconds rather than minutes.
      GitHostFixture.git(
          clone, "git", "-c", "core.bigFileThreshold=1m", "push", "-q", "origin", "main");

      assertEquals(
          pushedSha,
          refSha(repoId, "refs/heads/main"),
          "a pack far past the old 64M limit must stream through and reach the repository");
    } finally {
      deleteRecursively(clone);
    }
  }

  @Test
  public void aRefusedStreamedPushIsStillReportedAndMovesNothing() throws Exception {
    // qits-2512: with the pack streamed, the pre-receive hooks still run only once JGit has parsed it
    // whole, and their refusal still comes back as report-status — not as a broken connection, and
    // not as a push that half landed. 4 MiB of incompressible bytes is hundreds of request chunks,
    // so the refusal is decided after the stream has paused and resumed many times.
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);
    String before = refSha(repoId, "refs/heads/main");

    byte[] incompressible = new byte[4 * 1024 * 1024];
    new Random(20261123L).nextBytes(incompressible);
    Files.write(clone.resolve("refused.bin"), incompressible);
    GitHostFixture.git(clone, "git", "add", "refused.bin");
    GitHostFixture.commitFile(clone, "refused.txt", "by hand\n", "test(qits-2512): refused");
    String refusal = GitHostFixture.gitExpectingFailure(clone, "git", "push", "origin", "main");

    assertTrue(refusal.contains("protected ref refs/heads/main"), refusal);
    assertEquals(
        before,
        refSha(repoId, "refs/heads/main"),
        "a refused streamed push must leave the ref exactly where it was");
  }

  private static void deleteRecursively(Path root) throws java.io.IOException {
    try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
      for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  @Test
  public void uploadPackStreamsThePackChunked() throws Exception {
    // qits-2172: the pack used to be produced whole into memory and sent in one end(), so a large
    // clone saw nothing for as long as JGit took to write it and tripped git's low-speed bound. A
    // streamed answer is chunked (no Content-Length could be known up front) and still a complete,
    // well-formed upload-pack result. ResponseOutputStreamTest proves the bytes leave before the end.
    String repoId = seedOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);
    Random random = new Random(20261113L);
    for (int i = 0; i < 4; i++) {
      byte[] incompressible = new byte[1024 * 1024];
      random.nextBytes(incompressible);
      Files.write(clone.resolve("random-" + i + ".bin"), incompressible);
      GitHostFixture.git(clone, "git", "add", "random-" + i + ".bin");
      GitHostFixture.commitFile(clone, "step.txt", "step " + i + "\n", "test(qits-1): random " + i);
    }
    GitHostFixture.git(clone, "git", "push", "origin", "main");
    String tip = refSha(repoId, "refs/heads/main");

    String request = pktLine("want " + tip + " side-band-64k ofs-delta\n") + "0000" + pktLine("done\n");
    java.net.HttpURLConnection http =
        (java.net.HttpURLConnection) new URL(gitBase + "/" + repoId + "/git-upload-pack").openConnection();
    http.setRequestMethod("POST");
    http.setDoOutput(true);
    http.setRequestProperty("Content-Type", "application/x-git-upload-pack-request");
    http.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
    assertEquals(200, http.getResponseCode());
    assertEquals("chunked", http.getHeaderField("Transfer-Encoding"));
    assertNull(http.getHeaderField("Content-Length"));
    assertEquals("application/x-git-upload-pack-result", http.getContentType());
    byte[] body = http.getInputStream().readAllBytes();
    String text = new String(body, StandardCharsets.ISO_8859_1);
    assertTrue(text.startsWith("0008NAK\n"), "the result opens with the NAK pkt-line");
    assertTrue(text.contains("PACK"), "the pack rides the sideband");
    assertTrue(body.length > 4 * 1024 * 1024, "all four incompressible MiB arrived: " + body.length);
    assertTrue(text.endsWith("0000"), "the result closes with a flush-pkt");
  }

  @Test
  public void uploadPackServesWithoutADeltaSearch() throws Exception {
    // qits-2207: nothing here is ever garbage-collected, so JGit never counts an object as
    // delta-attempted and searched every whole object again on every clone. The search is off
    // (GitHostRoutes.uploadPackConfig); its progress phase is "Compressing objects", which a
    // `--progress` clone relays as `remote: Compressing objects`. Two versions of one file over two
    // pushes plus a second file, so there are whole objects a search would have taken up.
    String repoId = seedOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);
    String body = "a line long enough to be worth a delta, repeated\n".repeat(64);
    GitHostFixture.commitFile(clone, "notes.txt", body, "test(qits-1): notes");
    GitHostFixture.git(clone, "git", "push", "origin", "main");
    GitHostFixture.commitFile(
        clone, "notes.txt", body + "and one more line\n", "test(qits-1): more");
    GitHostFixture.commitFile(
        clone, "other.txt", "another file, well past sixteen bytes\n", "test(qits-1): other");
    GitHostFixture.git(clone, "git", "push", "origin", "main");
    String tip = refSha(repoId, "refs/heads/main");

    Path again = Files.createTempDirectory("qits-githost-progress");
    Files.delete(again);
    String progress =
        GitHostFixture.git(
            null, "git", "clone", "--progress", gitBase + "/" + repoId, again.toString());

    assertFalse(
        progress.contains("Compressing objects"),
        "upload-pack must not run a delta search:\n" + progress);
    assertTrue(progress.contains("remote:"), "the clone relayed the remote's progress:\n" + progress);
    assertEquals(tip, GitHostFixture.head(again), "the clone round-trips");
  }

  /**
   * qits-3009, AC1: a {@code --filter=blob:none} clone. The clone carries commits and trees only;
   * the checkout then fetches the blobs it needs <em>by id</em> — ids no ref advertises, which is
   * what the want policy {@code ANY} is for — and reading history fetches the older ones the same
   * way. The result is a working copy whose content is right and whose objects fsck clean.
   */
  @Test
  public void aBloblessPartialCloneChecksOutAndFetchesHistoryOnDemand() throws Exception {
    String repoId = seedOrigin();
    Path origin = GitHostFixture.clone(gitBase, repoId);
    GitHostFixture.commitFile(origin, "old.txt", "first version\n", "test(qits-1): old");
    GitHostFixture.commitFile(origin, "old.txt", "second version\n", "test(qits-1): newer");
    GitHostFixture.git(origin, "git", "push", "-q", "origin", "main");
    String tip = refSha(repoId, "refs/heads/main");

    Path partial = Files.createTempDirectory("qits-githost-partial");
    Files.delete(partial);
    GitHostFixture.git(
        null,
        "git",
        "clone",
        "-q",
        "--no-checkout",
        "--filter=blob:none",
        gitBase + "/" + repoId,
        partial.toString());

    assertEquals(
        "true", GitHostFixture.git(partial, "git", "config", "remote.origin.promisor").trim());
    assertTrue(
        missingObjects(partial) > 0,
        "the clone left blobs behind for later: the filter was honoured, not ignored");

    GitHostFixture.git(partial, "git", "checkout", "-q", "main");
    assertEquals(tip, GitHostFixture.head(partial));
    assertEquals("second version\n", Files.readString(partial.resolve("old.txt")));

    // An older blob no checkout touched: fetched by id on demand.
    assertEquals(
        "first version\n", GitHostFixture.git(partial, "git", "show", "HEAD~1:old.txt"));
    GitHostFixture.git(partial, "git", "fsck", "--strict");
  }

  /**
   * qits-3009, AC2: a client that asks for no filter is served exactly as before — a complete
   * repository, nothing promised for later. The advertisement differs only by the capabilities a
   * partial clone needs.
   */
  @Test
  public void aPlainCloneIsCompleteAndTheAdvertisementOffersFilter() throws Exception {
    String repoId = seedOrigin();
    Path origin = GitHostFixture.clone(gitBase, repoId);
    GitHostFixture.commitFile(origin, "more.txt", "more\n", "test(qits-1): more");
    GitHostFixture.git(origin, "git", "push", "-q", "origin", "main");

    Path plain = GitHostFixture.clone(gitBase, repoId);
    assertEquals(0, missingObjects(plain), "a plain clone has every object");
    assertNull(
        GitHostFixture.gitOrNull(plain, "git", "config", "remote.origin.promisor"),
        "a plain clone is not a partial one");
    GitHostFixture.git(plain, "git", "fsck", "--strict");

    given()
        .when()
        .get("/git/" + repoId + "/info/refs?service=git-upload-pack")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body(containsString(" filter"))
        .body(containsString("allow-reachable-sha1-in-want"));
  }

  /**
   * qits-3076: a want for an object the repository lacks — a partial clone's lazy fetch of a blob
   * that is not there, or a foreign id — is the client's mistake. It is answered as JGit answers it,
   * with the protocol's {@code ERR want … not valid}, which git prints; not with a reset connection
   * (git's "RPC failed"), and not with an ERROR line that reads as a server fault.
   */
  @Test
  public void aWantForAnObjectTheRepositoryLacksIsAnsweredWithErrNotAReset() throws Exception {
    String repoId = seedOrigin();
    Path partial = Files.createTempDirectory("qits-githost-badwant");
    Files.delete(partial);
    GitHostFixture.git(
        null,
        "git",
        "clone",
        "-q",
        "--filter=blob:none",
        gitBase + "/" + repoId,
        partial.toString());
    String absent = "1234567890abcdef1234567890abcdef12345678";

    List<LogRecord> records = new CopyOnWriteArrayList<>();
    Handler capture =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            records.add(record);
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    java.util.logging.Logger routes =
        java.util.logging.Logger.getLogger(GitHostRoutes.class.getName());
    routes.addHandler(capture);
    String out;
    try {
      out = GitHostFixture.gitExpectingFailure(partial, "git", "fetch", "origin", absent);
    } finally {
      routes.removeHandler(capture);
    }

    assertTrue(
        out.contains("want " + absent + " not valid"), "git printed the protocol's ERR:\n" + out);
    assertFalse(out.contains("RPC failed"), "the transfer was answered, not broken:\n" + out);
    assertTrue(
        records.stream().noneMatch(r -> r.getLevel().intValue() >= Level.SEVERE.intValue()),
        "a client's bad want is not logged as ERROR: "
            + records.stream().map(r -> r.getLevel() + " " + r.getMessage()).toList());
    assertTrue(
        records.stream()
            .anyMatch(
                r ->
                    r.getLevel().intValue() == Level.INFO.intValue()
                        && r.getMessage().contains("refused a client request")),
        "the refusal is logged at INFO: "
            + records.stream().map(r -> r.getLevel() + " " + r.getMessage()).toList());
    // The repository still serves the same client afterwards.
    GitHostFixture.git(partial, "git", "fetch", "-q", "origin");
  }

  /** Objects the clone knows of but does not hold — a partial clone's promised ones. */
  private static long missingObjects(Path repo) throws Exception {
    return GitHostFixture.git(repo, "git", "rev-list", "--objects", "--all", "--missing=print")
        .lines()
        .filter(line -> line.startsWith("?"))
        .count();
  }

  private static String pktLine(String payload) {
    return String.format("%04x", payload.length() + 4) + payload;
  }

  @Test
  public void infoRefsAdvertisesUploadPackForAKnownRepo() throws Exception {
    String repoId = seedOrigin();
    given()
        .when()
        .get("/git/" + repoId + "/info/refs?service=git-upload-pack")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .contentType(containsString("git-upload-pack-advertisement"));
  }

  @Test
  public void gitSuffixedIdAddressesTheSameRepository() throws Exception {
    // The conventional url spelling: every submodule remote a wrapper's `.gitmodules` produces ends
    // in `.git`, and it must reach the same repository the bare id does — a workspace container's
    // submodule fetch/push depends on it.
    String repoId = seedOrigin();
    given()
        .when()
        .get("/git/" + repoId + ".git/info/refs?service=git-upload-pack")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .contentType(containsString("git-upload-pack-advertisement"));
  }

  @Test
  public void missingServiceParamIs403ForAKnownRepo() throws Exception {
    // A known repo id with no ?service= (dumb-HTTP) is 403. The handler opens the repo eagerly, so
    // this path must still close it — regression guard for the try(repo)-wraps-the-403 fix.
    String repoId = seedOrigin();
    given()
        .when()
        .get("/git/" + repoId + "/info/refs")
        .then()
        .statusCode(Response.Status.FORBIDDEN.getStatusCode());
  }

  @Test
  public void unknownRepoIdIs404() {
    // Existence is the ref database's answer: an id nothing was ever created under reads empty,
    // and that has to be a 404 — a clone of a typo'd id would otherwise hand back an empty
    // repository and look like a repository that lost its history.
    given()
        .when()
        .get("/git/" + UUID.randomUUID() + "/info/refs?service=git-upload-pack")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  @Test
  public void traversalShapedIdIsRejected() {
    // A dotted name can't match the strict repo-id slug, so the route refuses it (404) before the
    // provider sees it. The check stays on the route because it is a property of the url: nothing
    // under it touches a filesystem, so a traversal-shaped id would merely be an unknown id there.
    given()
        .when()
        .get("/git/foo.bar/info/refs?service=git-upload-pack")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  @Test
  public void nameAddressedCloneResolvesThroughTheAliasTable() throws Exception {
    // A repository import registers the repo's url-basename ("testing-repo") as a project-scoped
    // name alias, so it is servable at /git/<projectId>/<name> as well as
    // /git/<repoId>. The two schemes still differ in path length under the new prefix,
    // which is what keeps Vert.x dispatching them unambiguously.
    String projectId = UUID.randomUUID().toString();
    String repoId = seedOrigin();
    repositoryNames.register(projectId, "testing-repo", repoId);

    Path clone = Files.createTempDirectory("qits-githost-named-clone");
    Files.delete(clone);
    GitHostFixture.git(
        null, "git", "clone", gitBase + "/" + projectId + "/testing-repo", clone.toString());
    assertTrue(
        Files.exists(clone.resolve(".git")), "name-addressed clone should produce a working copy");

    // A trailing .git on the name segment is stripped before the alias lookup.
    Path cloneDotGit = Files.createTempDirectory("qits-githost-named-clone-dotgit");
    Files.delete(cloneDotGit);
    GitHostFixture.git(
        null,
        "git",
        "clone",
        gitBase + "/" + projectId + "/testing-repo.git",
        cloneDotGit.toString());
    assertTrue(
        Files.exists(cloneDotGit.resolve(".git")), "a .git suffix on the name still resolves");

    // The id-addressed route keeps working for the same repo (back-compat).
    given()
        .when()
        .get("/git/" + repoId + "/info/refs?service=git-upload-pack")
        .then()
        .statusCode(Response.Status.OK.getStatusCode());
  }

  @Test
  public void unknownNameInProjectIs404() {
    String projectId = UUID.randomUUID().toString();
    given()
        .when()
        .get("/git/" + projectId + "/no-such-name/info/refs?service=git-upload-pack")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  // --- content reads: blob and tree --------------------------------------------------------------
  // The verb the wire protocol has not got. Every case here is asked over HTTP against a repository
  // seeded through a real push, because what is under test is the route grammar and the resolution,
  // both of which a JGit call in-process would step straight over.

  /** The seeded repository plus a nested directory, so a tree listing has both kinds of entry. */
  private String contentOrigin() throws Exception {
    String repoId = seedOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);
    Files.createDirectories(clone.resolve("docs"));
    Files.writeString(clone.resolve("docs/guide.md"), "guide\n");
    GitHostFixture.git(clone, "git", "add", "docs/guide.md");
    GitHostFixture.commitFile(clone, "pipeline.yml", "steps: []\n", "test(qits-1): content");
    GitHostFixture.git(clone, "git", "push", "origin", "main");
    return repoId;
  }

  @Test
  public void aBlobIsServedBySpaAndByBranchNameWithTheResolvedCommitOnTheResponse()
      throws Exception {
    String repoId = contentOrigin();
    String head = refSha(repoId, "refs/heads/main");

    // By branch name: the answer names the commit it resolved to, which is what lets a caller pin a
    // later read to that sha instead of to a ref that may have moved.
    byte[] byBranch =
        given()
            .when()
            .get("/git/" + repoId + "/blob/main/pipeline.yml")
            .then()
            .statusCode(Response.Status.OK.getStatusCode())
            .contentType(containsString("application/octet-stream"))
            .header("Git-Commit-Sha", equalTo(head))
            .extract()
            .asByteArray();
    assertEquals("steps: []\n", new String(byBranch, StandardCharsets.UTF_8));

    // By sha, at a path in a subdirectory. Reading at the exact sha is the point of the route: a
    // post-receive consumer holds one and must not race the branch.
    byte[] bySha =
        given()
            .when()
            .get("/git/" + repoId + "/blob/" + head + "/docs/guide.md")
            .then()
            .statusCode(Response.Status.OK.getStatusCode())
            .header("Git-Commit-Sha", equalTo(head))
            .extract()
            .asByteArray();
    assertEquals("guide\n", new String(bySha, StandardCharsets.UTF_8));
  }

  @Test
  public void aBlobIsAlsoServedAtACommitNoRefPointsAt() throws Exception {
    // Reachable but not a tip: the shape a consumer reading a pushed sha is in once another push
    // has landed. A content read must answer it without sending the caller back to a fetch by sha
    // (which upload-pack also serves since qits-3009, but only to a git client).
    String repoId = contentOrigin();
    String parent = refSha(repoId, "refs/heads/main");
    Path clone = GitHostFixture.clone(gitBase, repoId);
    GitHostFixture.commitFile(clone, "later.txt", "after\n", "test(qits-1): later");
    GitHostFixture.git(clone, "git", "push", "origin", "main");
    assertEquals(GitHostFixture.head(clone), refSha(repoId, "refs/heads/main"));

    given()
        .when()
        .get("/git/" + repoId + "/blob/" + parent + "/pipeline.yml")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .header("Git-Commit-Sha", equalTo(parent));
  }

  @Test
  public void theTreeListsTheRootAndASubdirectory() throws Exception {
    String repoId = contentOrigin();
    String head = refSha(repoId, "refs/heads/main");

    given()
        .when()
        .get("/git/" + repoId + "/tree/main")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .contentType(containsString("application/json"))
        .header("Git-Commit-Sha", equalTo(head))
        .body("entries.name", hasItems("README.md", "docs", "pipeline.yml"))
        .body("entries.find { it.name == 'docs' }.type", equalTo("tree"))
        .body("entries.find { it.name == 'README.md' }.type", equalTo("blob"));

    // A path names the directory to list, and a trailing slash is the same request.
    given()
        .when()
        .get("/git/" + repoId + "/tree/" + head + "/docs/")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("entries.size()", equalTo(1))
        .body("entries[0].name", equalTo("guide.md"))
        .body("entries[0].type", equalTo("blob"));
  }

  @Test
  public void aSubmoduleGitlinkIsListedAsACommitCarryingThePinnedSha() throws Exception {
    // qits-platform-maintenance scans gitlink pins, and a pin's version IS the sha of the
    // mode-160000 tree entry — so the entry has to carry it. Everything else in the listing keeps
    // the shape it had, which is the other half of what is asserted here.
    String repoId = contentOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);
    // Any sha will do — a submodule's commits live in the submodule, not here — but the seeded
    // repository's own tip is one this host can be seen not to be resolving.
    String pinned = GitHostFixture.head(clone);
    GitHostFixture.commitGitlink(clone, "pinned-module", pinned, "test(qits-1): pin a submodule");
    GitHostFixture.git(clone, "git", "push", "origin", "main");

    given()
        .when()
        .get("/git/" + repoId + "/tree/main")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("entries.find { it.name == 'pinned-module' }.type", equalTo("commit"))
        .body("entries.find { it.name == 'pinned-module' }.sha", equalTo(pinned))
        .body("entries.find { it.name == 'pinned-module' }.mode", equalTo("160000"))
        // Unchanged for everything that is not a gitlink: name and type, and no more than that.
        .body("entries.find { it.name == 'README.md' }.type", equalTo("blob"))
        .body("entries.find { it.name == 'README.md' }.sha", nullValue())
        .body("entries.find { it.name == 'README.md' }.mode", nullValue())
        .body("entries.find { it.name == 'docs' }.type", equalTo("tree"))
        .body("entries.find { it.name == 'docs' }.sha", nullValue());

    // A gitlink cannot be descended into: the objects it names are in another repository and this
    // one holds none of them. The sha on the entry is the whole answer.
    given()
        .when()
        .get("/git/" + repoId + "/tree/main/pinned-module")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
    given()
        .when()
        .get("/git/" + repoId + "/blob/main/pinned-module")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  @Test
  public void theTreeListsRecursivelyInOneAnswer() throws Exception {
    // qits-1258: qits-maintenance reads every gitlink of a wrapper fold in one call instead of one
    // directory listing per directory, so a nested gitlink has to come back in the root's own
    // answer, path and all.
    String repoId = contentOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);
    String pinned = GitHostFixture.head(clone);
    GitHostFixture.commitGitlink(clone, "docs/nested-module", pinned, "test(qits-1): pin a nested submodule");
    GitHostFixture.git(clone, "git", "push", "origin", "main");
    String head = refSha(repoId, "refs/heads/main");

    given()
        .when()
        .get("/git/" + repoId + "/tree/main?recursive=true")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .contentType(containsString("application/json"))
        .header("Git-Commit-Sha", equalTo(head))
        .body("recursive", equalTo(true))
        // A tree itself is never listed — only the blobs and the gitlink beneath it, each carrying
        // a path relative to the directory that was asked for.
        .body("entries.find { it.name == 'docs' }", nullValue())
        .body("entries.find { it.name == 'guide.md' }.path", equalTo("docs/guide.md"))
        .body("entries.find { it.name == 'guide.md' }.type", equalTo("blob"))
        .body("entries.find { it.name == 'README.md' }.path", equalTo("README.md"))
        .body("entries.find { it.name == 'pipeline.yml' }.path", equalTo("pipeline.yml"))
        .body("entries.find { it.name == 'nested-module' }.path", equalTo("docs/nested-module"))
        .body("entries.find { it.name == 'nested-module' }.type", equalTo("commit"))
        .body("entries.find { it.name == 'nested-module' }.sha", equalTo(pinned))
        .body("entries.find { it.name == 'nested-module' }.mode", equalTo("160000"));

    // A subdirectory recurses too, each of its entries' paths relative to IT rather than the root.
    given()
        .when()
        .get("/git/" + repoId + "/tree/" + head + "/docs?recursive=true")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("recursive", equalTo(true))
        .body("entries.size()", equalTo(2))
        .body("entries.find { it.name == 'guide.md' }.path", equalTo("guide.md"))
        .body("entries.find { it.name == 'nested-module' }.path", equalTo("nested-module"));
  }

  @Test
  public void withoutTheParameterTheTreeAnswerIsUnchanged() throws Exception {
    // No `path`, no `recursive` — byte-for-byte what an older git host, which never heard of the
    // parameter, already answers. Any value other than the literal `true` is the same plain answer.
    String repoId = contentOrigin();
    for (String query : new String[] {"", "?recursive=false", "?recursive=garbage"}) {
      given()
          .when()
          .get("/git/" + repoId + "/tree/main" + query)
          .then()
          .statusCode(Response.Status.OK.getStatusCode())
          .body("recursive", nullValue())
          .body("entries.find { it.name == 'docs' }.type", equalTo("tree"))
          .body("entries.find { it.name == 'docs' }.path", nullValue())
          .body("entries.find { it.name == 'README.md' }.path", nullValue());
    }
  }

  @Test
  public void aSlashyBranchNameIsReadableAsAnEncodedSegment() throws Exception {
    // A rev is one path segment, so `feature/x` has to arrive as %2F — the npm scoped-package
    // lesson, and RestAssured re-encodes the escape unless url encoding is turned off.
    String repoId = contentOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);
    GitHostFixture.git(clone, "git", "switch", "-q", "-c", "feature/reads");
    GitHostFixture.commitFile(clone, "branchy.txt", "on a slashy branch\n", "test(qits-1): branchy");
    GitHostFixture.git(clone, "git", "push", "origin", "feature/reads");

    byte[] body =
        given()
            .urlEncodingEnabled(false)
            .when()
            .get("/git/" + repoId + "/blob/feature%2Freads/branchy.txt")
            .then()
            .statusCode(Response.Status.OK.getStatusCode())
            .header("Git-Commit-Sha", equalTo(GitHostFixture.head(clone)))
            .extract()
            .asByteArray();
    assertEquals("on a slashy branch\n", new String(body, StandardCharsets.UTF_8));
  }

  @Test
  public void everythingThatDoesNotResolveIs404() throws Exception {
    String repoId = contentOrigin();
    String head = refSha(repoId, "refs/heads/main");

    // A repository this host does not hold.
    given()
        .when()
        .get("/git/" + UUID.randomUUID() + "/blob/main/pipeline.yml")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
    // A ref that is not there.
    given()
        .when()
        .get("/git/" + repoId + "/blob/no-such-branch/pipeline.yml")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
    // A well-formed sha nothing in this repository is. Repository.resolve hands a full id back
    // WITHOUT checking it exists, so this case is caught by parseCommit and nowhere else.
    given()
        .when()
        .get(
            "/git/"
                + repoId
                + "/blob/0123456789abcdef0123456789abcdef01234567/pipeline.yml")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
    // A path that is not in that commit.
    given()
        .when()
        .get("/git/" + repoId + "/blob/" + head + "/nowhere.yml")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
    // A directory read as a blob, and a file listed as a tree: each resolves, and neither is what
    // the caller asked for.
    given()
        .when()
        .get("/git/" + repoId + "/blob/main/docs")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
    given()
        .when()
        .get("/git/" + repoId + "/tree/main/pipeline.yml")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
    given()
        .when()
        .get("/git/" + repoId + "/tree/main/no-such-directory")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  @Test
  public void aMalformedRevIs400RatherThan404() throws Exception {
    // The MavenPaths lesson: an unusable request that missed the route is reported as an absent
    // resource and sends the caller debugging the wrong thing. So the rev group is loose in the
    // route and strict in the handler.
    String repoId = contentOrigin();
    // The last two are `main^{tree}` and `HEAD@{2}` — revision EXPRESSIONS, which Repository.resolve
    // would answer and this route will not. They are spelled percent-encoded because `^`, `@` and
    // the braces are not legal raw in a URI path, and decoding them before the check is exactly
    // what stops the escape being the way past it.
    for (String rev : new String[] {"-oops", "a..b", "main%5E%7Btree%7D", "HEAD%40%7B2%7D"}) {
      given()
          .urlEncodingEnabled(false)
          .when()
          .get("/git/" + repoId + "/blob/" + rev + "/pipeline.yml")
          .then()
          .statusCode(Response.Status.BAD_REQUEST.getStatusCode());
      given()
          .urlEncodingEnabled(false)
          .when()
          .get("/git/" + repoId + "/tree/" + rev)
          .then()
          .statusCode(Response.Status.BAD_REQUEST.getStatusCode());
    }
  }

  @Test
  public void aBlobLargerThanTheRouteServesIs413() throws Exception {
    // The bound is a constant sized for source files. 9 MB of incompressible bytes clears it; a
    // compressible file would ride under it in the pack and prove nothing about what is served.
    String repoId = seedOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);
    byte[] incompressible = new byte[9 * 1024 * 1024];
    new Random(20260806L).nextBytes(incompressible);
    Files.write(clone.resolve("big.bin"), incompressible);
    GitHostFixture.git(clone, "git", "add", "big.bin");
    GitHostFixture.commitFile(clone, "small.txt", "beside it\n", "test(qits-1): big");
    GitHostFixture.git(clone, "git", "push", "origin", "main");

    given()
        .when()
        .get("/git/" + repoId + "/blob/main/big.bin")
        .then()
        .statusCode(Response.Status.REQUEST_ENTITY_TOO_LARGE.getStatusCode());
    // The bound is per blob, not per repository: the small file beside it is still served.
    given()
        .when()
        .get("/git/" + repoId + "/blob/main/small.txt")
        .then()
        .statusCode(Response.Status.OK.getStatusCode());
  }

  // --- content reads, name-addressed -------------------------------------------------------------
  // The public spelling of the same two routes: qits-ci reads a pipeline config and qits-deployments
  // a deploy spec, and neither of them holds a storage id any more.

  @Test
  public void aBlobAndATreeAreServedByProjectAndName() throws Exception {
    String projectId = UUID.randomUUID().toString();
    String repoId = contentOrigin();
    String head = refSha(repoId, "refs/heads/main");
    repositoryNames.register(projectId, "testing-repo", repoId);

    byte[] blob =
        given()
            .when()
            .get("/git/" + projectId + "/testing-repo/blob/main/pipeline.yml")
            .then()
            .statusCode(Response.Status.OK.getStatusCode())
            .contentType(containsString("application/octet-stream"))
            .header("Git-Commit-Sha", equalTo(head))
            .extract()
            .asByteArray();
    assertEquals("steps: []\n", new String(blob, StandardCharsets.UTF_8));

    // A .git suffix on the name segment resolves here exactly as it does on a clone.
    given()
        .when()
        .get("/git/" + projectId + "/testing-repo.git/blob/" + head + "/docs/guide.md")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .header("Git-Commit-Sha", equalTo(head));

    given()
        .when()
        .get("/git/" + projectId + "/testing-repo/tree/main")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .contentType(containsString("application/json"))
        .header("Git-Commit-Sha", equalTo(head))
        .body("entries.name", hasItems("README.md", "docs", "pipeline.yml"));

    given()
        .when()
        .get("/git/" + projectId + "/testing-repo/tree/" + head + "/docs/")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("entries[0].name", equalTo("guide.md"));
  }

  @Test
  public void aNameAddressedContentReadOfAnUnknownNameIs404() throws Exception {
    String projectId = UUID.randomUUID().toString();
    given()
        .when()
        .get("/git/" + projectId + "/no-such-name/blob/main/pipeline.yml")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
    given()
        .when()
        .get("/git/" + projectId + "/no-such-name/tree/main")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  @Test
  public void bothReadingsOfTheOverlappingShapeAreServed() throws Exception {
    // /git/A/blob/blob/<rev>/<path> is the one shape both content schemes match: a NAME-addressed
    // read of a repository called `blob`, and an id-addressed read at a revision called `blob`. The
    // name routes are registered first and hand the request down when the name does not resolve, so
    // neither reading is unreachable. The same argument for tree, one segment shorter.
    String projectId = UUID.randomUUID().toString();
    String named = seedOrigin();
    Path clone = GitHostFixture.clone(gitBase, named);
    GitHostFixture.commitFile(clone, "in-blob.txt", "inside the repo called blob\n", "test(qits-1): blob repo");
    GitHostFixture.git(clone, "git", "push", "origin", "main");
    repositoryNames.register(projectId, "blob", named);
    repositoryNames.register(projectId, "tree", named);

    byte[] byName =
        given()
            .when()
            .get("/git/" + projectId + "/blob/blob/main/in-blob.txt")
            .then()
            .statusCode(Response.Status.OK.getStatusCode())
            .extract()
            .asByteArray();
    assertEquals("inside the repo called blob\n", new String(byName, StandardCharsets.UTF_8));

    given()
        .when()
        .get("/git/" + projectId + "/tree/tree/main")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("entries.name", hasItems("in-blob.txt"));

    // The id reading of the very same shape — five segments, `blob` twice: a repository whose
    // BRANCH is called blob, read at a two-segment path. The name routes match it first, find no
    // such name and hand it down, which is the whole of the mechanism.
    String byId = contentOrigin();
    Path other = GitHostFixture.clone(gitBase, byId);
    GitHostFixture.git(other, "git", "switch", "-q", "-c", "blob");
    GitHostFixture.commitFile(other, "on-blob.txt", "on a branch called blob\n", "test(qits-1): blob branch");
    GitHostFixture.git(other, "git", "push", "origin", "blob");

    byte[] atRevBlob =
        given()
            .when()
            .get("/git/" + byId + "/blob/blob/docs/guide.md")
            .then()
            .statusCode(Response.Status.OK.getStatusCode())
            .extract()
            .asByteArray();
    assertEquals("guide\n", new String(atRevBlob, StandardCharsets.UTF_8));

    // And its tree counterpart, four segments with `tree` twice: a directory listed at a branch
    // called tree.
    GitHostFixture.git(other, "git", "switch", "-q", "-c", "tree");
    GitHostFixture.git(other, "git", "push", "origin", "tree");
    given()
        .when()
        .get("/git/" + byId + "/tree/tree/docs")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("entries[0].name", equalTo("guide.md"));
  }

  @Test
  public void aResolverOutageIs503AndAMissIsStill404() throws Exception {
    // fe26a6c on this seam: a git client records a 404 as "this repository is gone" and stops, so a
    // name index that could not be read must never produce one. The store is severed here — its
    // every lookup throws, as a lost database does — and every name-addressed route answers 503,
    // even for a name the index holds; the miss, which IS an answer, stays a 404.
    String projectId = UUID.randomUUID().toString();
    String repoId = contentOrigin();
    repositoryNames.register(projectId, "testing-repo", repoId);
    repositoryNames.beUnavailable(true);

    for (String path :
        new String[] {
          "/git/" + projectId + "/testing-repo/info/refs?service=git-upload-pack",
          "/git/" + projectId + "/testing-repo/blob/main/pipeline.yml",
          "/git/" + projectId + "/testing-repo/tree/main",
          "/git/" + projectId + "/testing-repo/tree/main/docs"
        }) {
      given()
          .when()
          .get(path)
          .then()
          .statusCode(Response.Status.SERVICE_UNAVAILABLE.getStatusCode());
    }
    given()
        .when()
        .post("/git/" + projectId + "/testing-repo/git-upload-pack")
        .then()
        .statusCode(Response.Status.SERVICE_UNAVAILABLE.getStatusCode());

    // The id-addressed scheme reads no name, so it is untouched by the outage.
    given()
        .when()
        .get("/git/" + repoId + "/blob/main/pipeline.yml")
        .then()
        .statusCode(Response.Status.OK.getStatusCode());

    repositoryNames.beUnavailable(false);
    given()
        .when()
        .get("/git/" + projectId + "/nothing-here/info/refs?service=git-upload-pack")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  @Test
  public void aRepositoryCalledBlobIsStillClonableByName() throws Exception {
    // The one request shape the content routes and the name-addressed scheme both match:
    // /git/<projectId>/blob/info/refs is a clone of a repository CALLED blob, and it is
    // registered first. The handler hands it back to the router rather than answering it, so a
    // repository does not become unclonable because of what it is called.
    String projectId = UUID.randomUUID().toString();
    String repoId = seedOrigin();
    repositoryNames.register(projectId, "blob", repoId);

    Path clone = Files.createTempDirectory("qits-githost-blob-named-clone");
    Files.delete(clone);
    GitHostFixture.git(null, "git", "clone", "-q", gitBase + "/" + projectId + "/blob",
        clone.toString());
    assertTrue(Files.exists(clone.resolve(".git")), "a repository named blob must still clone");
  }

  // --- the default branch's seatbelt (ProtectedRefHook) -------------------------------------------
  // These run under the SHIPPED configuration: qits.repositories.git.protect-default-branch=false
  // and no qits.repositories.git.push-token at all. So they cover the two halves this profile can
  // prove — that the feature is inert as shipped, and that a repository which opts IN through its
  // protection row gets the whole refuse/accept matrix, with the token unconfigured (nothing
  // matches). The configured and configured-empty token cases are different process configurations
  // and live in GitHostPushTokenTest / GitHostEmptyPushTokenTest.

  @Test
  public void theReceivePackAdvertisementOffersPushOptions() throws Exception {
    // The silent-failure guard. A client only sends `-o` if the capability was advertised HERE, in
    // infoRefs — so a ReceivePack that allows push options on the POST but not on the GET produces
    // the confusing failure where every option is simply never seen and every bypass is refused.
    // The two setAllowPushOptions calls are one feature; this asserts the half that has no other
    // symptom.
    String repoId = seedOrigin();
    given()
        .when()
        .get("/git/" + repoId + "/info/refs?service=git-receive-pack")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .contentType(containsString("git-receive-pack-advertisement"))
        .body(containsString("push-options"));
  }

  @Test
  public void protectionIsInertInTheShippedDefaults() throws Exception {
    // The trap this workstream is built around: the change ships by a push to the very service that
    // would refuse it. Default-off is what makes that safe, and "off" has to mean off for the
    // roughest push there is — a force push over the default branch, with no option supplied.
    String repoId = seedOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);

    GitHostFixture.rewriteTip(clone, "test(qits-1): rewritten with no option at all");
    String rewritten = GitHostFixture.head(clone);
    GitHostFixture.git(clone, "git", "push", "--force", "origin", "main");

    assertEquals(
        rewritten,
        refSha(repoId, "refs/heads/main"),
        "with protection off a plain force push must behave exactly as it always did");
  }

  @Test
  public void aDirectUpdateOfTheProtectedRefIsRefusedWithAnActionableMessage() throws Exception {
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);
    String before = refSha(repoId, "refs/heads/main");

    GitHostFixture.commitFile(clone, "direct.txt", "by hand\n", "test(qits-1): direct");
    String refusal = GitHostFixture.gitExpectingFailure(clone, "git", "push", "origin", "main");

    assertTrue(refusal.contains("protected ref refs/heads/main"), refusal);
    // A refusal a human cannot act on is a worse bug than the accidental push, so both doors are
    // named: where releases go, and what the alternative requires.
    assertTrue(refusal.contains("/workspaces/api/workspaces/{id}/integrate"), refusal);
    assertTrue(refusal.contains("qits.token="), refusal);
    assertEquals(
        before,
        refSha(repoId, "refs/heads/main"),
        "a refused push must leave the ref exactly where it was");
  }

  @Test
  public void theReleaseOptionAcceptsAFastForward() throws Exception {
    // The sanctioned domain door: what qits-workspaces' integrate flow sends, and nothing else.
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);

    GitHostFixture.commitFile(clone, "release.txt", "2026.731.193059\n", "test(qits-1): release");
    String released = GitHostFixture.head(clone);
    GitHostFixture.git(clone, "git", "push", "-o", "qits.release", "origin", "main");

    assertEquals(released, refSha(repoId, "refs/heads/main"));
  }

  @Test
  public void theReleaseOptionRefusesANonFastForward() throws Exception {
    // Fast-forward-only is what bounds the release door: the integrate flow's push IS the
    // compare-and-swap that makes two concurrent releases resolve into one, and granting it force
    // would defeat that silently.
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);
    String before = refSha(repoId, "refs/heads/main");

    GitHostFixture.rewriteTip(clone, "test(qits-1): rewritten history");
    String refusal =
        GitHostFixture.gitExpectingFailure(
            clone, "git", "push", "--force", "-o", "qits.release", "origin", "main");

    assertTrue(refusal.contains("fast-forward only"), refusal);
    assertEquals(before, refSha(repoId, "refs/heads/main"));
  }

  @Test
  public void deletingTheProtectedRefIsRefusedWithAndWithoutTheReleaseOption() throws Exception {
    // The accidental `:main` is exactly what a seatbelt is for, and the release door never deletes.
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);
    String before = refSha(repoId, "refs/heads/main");

    String bare = GitHostFixture.gitExpectingFailure(clone, "git", "push", "origin", ":main");
    assertTrue(bare.contains("protected ref refs/heads/main"), bare);

    String withRelease =
        GitHostFixture.gitExpectingFailure(
            clone, "git", "push", "-o", "qits.release", "origin", ":main");
    assertTrue(withRelease.contains("never deletes it"), withRelease);

    assertEquals(before, refSha(repoId, "refs/heads/main"), "main must still exist");
  }

  @Test
  public void creatingTheDefaultBranchIsAllowedWhileProtectionIsOn() throws Exception {
    // An empty repository has no default branch to protect, and blocking the seeding push buys no
    // safety — this is what keeps qits-local-up.sh's first-run push working with no option at all.
    String repoId = GitHostFixture.emptyOrigin(repositories);
    protect(repoId);

    Path local = GitHostFixture.localRepo();
    String seeded = GitHostFixture.head(local);
    GitHostFixture.git(local, "git", "push", gitBase + "/" + repoId, "main");

    assertEquals(seeded, refSha(repoId, "refs/heads/main"));
  }

  @Test
  public void anyOtherBranchIsUntouchedByProtection() throws Exception {
    // The protected ref is the repository's HEAD and nothing else. Workspace branches are
    // force-pushed and deleted constantly, and this guard must be invisible to them.
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);

    GitHostFixture.git(clone, "git", "switch", "-q", "-c", "workspace-branch");
    GitHostFixture.commitFile(clone, "work.txt", "in progress\n", "test(qits-1): work");
    GitHostFixture.git(clone, "git", "push", "origin", "workspace-branch");
    GitHostFixture.rewriteTip(clone, "test(qits-1): reworked");
    GitHostFixture.git(clone, "git", "push", "--force", "origin", "workspace-branch");
    assertEquals(GitHostFixture.head(clone), refSha(repoId, "refs/heads/workspace-branch"));

    GitHostFixture.git(clone, "git", "push", "origin", ":workspace-branch");
    assertNull(
        GitHostFixture.remoteRefSha(gitBase, repoId, "refs/heads/workspace-branch"),
        "an unprotected branch must still be deletable");
  }

  @Test
  public void aPushTokenIsRefusedWhenNoneIsConfigured() throws Exception {
    // Settled decision 3, and the half of it most easily got wrong: UNSET means nothing matches. A
    // deployment with protection on and no token configured has no escape hatch at all, and the
    // message says so rather than leaving the pusher guessing at a value.
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);
    String before = refSha(repoId, "refs/heads/main");

    GitHostFixture.commitFile(clone, "guessed.txt", "let me in\n", "test(qits-1): guess");
    String refusal =
        GitHostFixture.gitExpectingFailure(
            clone, "git", "push", "-o", "qits.token=anything-at-all", "origin", "main");

    assertTrue(refusal.contains("no push token configured"), refusal);
    assertEquals(before, refSha(repoId, "refs/heads/main"));
  }

  // --- tags (the release flow's checkout target and its uniqueness guarantee) ---------------------
  // Nothing here had ever been measured: no test in this repo pushed a tag, so JGit's acceptance of
  // one was inferred from ReceivePack's defaults. These five cases are that measurement, and the
  // release-split design rests on them.

  @Test
  public void anAnnotatedTagPushIsAcceptedWhileTheDefaultBranchIsProtected() throws Exception {
    // ProtectedRefHook guards exactly one ref name — the repository's HEAD — so a tag is simply
    // another ref to it. Measured rather than reasoned: this is the answer that decides whether the
    // release can carry a tag at all.
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);

    String tagObject = GitHostFixture.tagObject(clone, "v2026.801.63140", "release");
    GitHostFixture.git(clone, "git", "push", "origin", tagObject + ":refs/tags/v2026.801.63140");

    assertEquals(
        tagObject,
        refSha(repoId, "refs/tags/v2026.801.63140"),
        "an annotated tag must land with protection on and no push option at all");
    // The advertisement peels a ref that names a tag OBJECT and only such a ref, so a non-null
    // answer here is "the ref names the tag, not the commit — peeling is the consumer's job".
    assertNotNull(
        GitHostFixture.peeledRemoteRef(gitBase, repoId, "refs/tags/v2026.801.63140"),
        "the ref must name the tag object");
  }

  @Test
  public void onePushCarriesTheBranchAndTheTagAsOneReceivePack() throws Exception {
    // The shape the release flow uses: `git push -o qits.release origin HEAD:refs/heads/main
    // <tagobj>:refs/tags/<version>`. One push is one receive-pack, so both commands ride one
    // pre-receive and one post-receive — which is why the single push option authorises the branch
    // update while the tag rides along beside it.
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);

    GitHostFixture.commitFile(clone, "release.txt", "2026.801.63140\n", "test(qits-1): release");
    String released = GitHostFixture.head(clone);
    String tagObject = GitHostFixture.tagObject(clone, "v2026.801.63140", "release");

    String trace =
        GitHostFixture.gitTracingHttp(
            clone,
            "git",
            "push",
            "-o",
            "qits.release",
            "origin",
            "HEAD:refs/heads/main",
            tagObject + ":refs/tags/v2026.801.63140");

    assertEquals(
        1L,
        GitHostFixture.receivePackRequests(trace),
        "both refs must ride ONE receive-pack, or they are two pushes and two hooks");
    assertEquals(released, refSha(repoId, "refs/heads/main"));
    assertEquals(tagObject, refSha(repoId, "refs/tags/v2026.801.63140"));
  }

  @Test
  public void anAtomicPushIsSupportedAndARefusedBranchTakesTheTagWithIt() throws Exception {
    // The measurement qits-workspaces needs before it chooses between one atomic push and a
    // sequence, and the answer was not the one JGit's ref backend suggests: this host DOES
    // advertise `atomic`, so the capability is negotiated and both commands stand or fall together.
    // It is also the measurement that chose the DFS ref backend — JGit's other one does not
    // advertise `atomic` at all, and a push carrying the flag fails outright against it.
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);
    String before = refSha(repoId, "refs/heads/main");

    given()
        .when()
        .get("/git/" + repoId + "/info/refs?service=git-receive-pack")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body(containsString("atomic"));

    // --force is what makes this a measurement of the HOST rather than of the client: without it
    // git refuses a non-fast-forward locally and never sends anything, so the server's atomic
    // handling is never reached. Forced, both commands go out and ProtectedRefHook refuses the
    // branch — the release door is fast-forward only.
    GitHostFixture.rewriteTip(clone, "test(qits-1): rewritten history");
    String tagObject = GitHostFixture.tagObject(clone, "v1", "atomic probe");

    String atomic =
        GitHostFixture.gitExpectingFailure(
            clone,
            "git",
            "push",
            "--atomic",
            "--force",
            "-o",
            "qits.release",
            "origin",
            "HEAD:refs/heads/main",
            tagObject + ":refs/tags/v1");
    assertTrue(atomic.contains("fast-forward only"), atomic);
    assertEquals(before, refSha(repoId, "refs/heads/main"));
    assertNull(
        GitHostFixture.remoteRefSha(gitBase, repoId, "refs/tags/v1"),
        "an atomic push whose branch was refused must leave no tag behind");

    // And the contrast that makes the flag worth passing: the same push without --atomic applies
    // the tag anyway, leaving a tag for a release that never landed.
    String partial =
        GitHostFixture.gitExpectingFailure(
            clone,
            "git",
            "push",
            "--force",
            "-o",
            "qits.release",
            "origin",
            "HEAD:refs/heads/main",
            tagObject + ":refs/tags/v1");
    assertTrue(partial.contains("fast-forward only"), partial);
    assertEquals(before, refSha(repoId, "refs/heads/main"));
    assertEquals(
        tagObject,
        refSha(repoId, "refs/tags/v1"),
        "without --atomic a refused branch command does not roll the tag back");
  }

  @Test
  public void pushingATagThatAlreadyExistsIsRefusedUnlessItIsForced() throws Exception {
    // Settled decision 3: the tag IS the version-uniqueness guarantee, because a second release
    // stamped the same version cannot create the ref a second time. Where the refusal comes from is
    // worth knowing precisely — the git CLI refuses any non-forced update of an existing
    // refs/tags/* ref off the advertisement, while this host allows it under --force, exactly as
    // JGit's receive.denyNonFastForwards default says it should. So the guarantee holds for the
    // release flow (which never forces) and is a client-side one.
    String repoId = seedOrigin();
    Path clone = GitHostFixture.clone(gitBase, repoId);

    String first = GitHostFixture.tagObject(clone, "v1", "first release");
    GitHostFixture.git(clone, "git", "push", "origin", first + ":refs/tags/v1");

    GitHostFixture.commitFile(clone, "second.txt", "again\n", "test(qits-1): second");
    String second = GitHostFixture.tagObject(clone, "v1", "second release, same version");
    String refusal =
        GitHostFixture.gitExpectingFailure(
            clone, "git", "push", "origin", second + ":refs/tags/v1");

    assertTrue(refusal.contains("already exists"), refusal);
    assertEquals(
        first,
        refSha(repoId, "refs/tags/v1"),
        "the first release's tag must survive the second release's push");

    GitHostFixture.git(clone, "git", "push", "--force", "origin", second + ":refs/tags/v1");
    assertEquals(
        second,
        refSha(repoId, "refs/tags/v1"),
        "the host itself allows a forced tag move, so the release push must never force");
  }

  @Test
  public void aDuplicateTagDoesNotStopTheBranchHalfOfTheSamePush() throws Exception {
    // What a duplicate version costs WITHOUT --atomic, which is the case the release flow has to
    // choose against: the tag command is rejected and the branch command lands anyway, so "the tag
    // guarantees uniqueness" would mean the release fails with its merge commit already on main.
    // The push above shows --atomic is available and prevents exactly this.
    String repoId = seedOrigin();
    protect(repoId);
    Path clone = GitHostFixture.clone(gitBase, repoId);

    String first = GitHostFixture.tagObject(clone, "v1", "first release");
    GitHostFixture.git(clone, "git", "push", "origin", first + ":refs/tags/v1");

    GitHostFixture.commitFile(clone, "again.txt", "same version\n", "test(qits-1): second release");
    String released = GitHostFixture.head(clone);
    String second = GitHostFixture.tagObject(clone, "v1", "second release, same version");

    String refusal =
        GitHostFixture.gitExpectingFailure(
            clone,
            "git",
            "push",
            "-o",
            "qits.release",
            "origin",
            "HEAD:refs/heads/main",
            second + ":refs/tags/v1");

    assertTrue(refusal.contains("already exists"), refusal);
    assertEquals(first, refSha(repoId, "refs/tags/v1"), "the tag did not move");
    assertEquals(
        released,
        refSha(repoId, "refs/heads/main"),
        "and main moved anyway — the two commands are independent");
  }

  // --- the lifecycle routes: PUT/GET/HEAD /git/:repoId (workstream BM) -------------------

  @Test
  public void putCreatesANewRepositoryAnd201s() {
    String repoId = UUID.randomUUID().toString();
    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"main\"}")
        .when()
        .put("/git/" + repoId)
        .then()
        .statusCode(Response.Status.CREATED.getStatusCode())
        .body("repoId", equalTo(repoId))
        .body("defaultBranch", equalTo("main"));
  }

  @Test
  public void aSecondPutOnTheSameIdIs200AndLeavesTheRepositoryUnchanged() {
    // PUT is idempotent: 201 on the call that created it, 200 on every call after — and a second
    // call asking for a DIFFERENT branch must not disturb the one already there.
    String repoId = UUID.randomUUID().toString();
    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"main\"}")
        .when()
        .put("/git/" + repoId)
        .then()
        .statusCode(Response.Status.CREATED.getStatusCode());

    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"other\"}")
        .when()
        .put("/git/" + repoId)
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("repoId", equalTo(repoId))
        .body("defaultBranch", equalTo("main"));
  }

  @Test
  public void putWithAnInvalidDefaultBranchIs400() {
    // The argv-safety check named in the plan: a leading dash reads as an option, not a branch.
    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"-oops\"}")
        .when()
        .put("/git/" + UUID.randomUUID())
        .then()
        .statusCode(Response.Status.BAD_REQUEST.getStatusCode());
  }

  @Test
  public void getReportsTheDefaultBranchOfAnExistingRepository() {
    String repoId = UUID.randomUUID().toString();
    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"main\"}")
        .when()
        .put("/git/" + repoId)
        .then()
        .statusCode(Response.Status.CREATED.getStatusCode());

    given()
        .when()
        .get("/git/" + repoId)
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("repoId", equalTo(repoId))
        .body("defaultBranch", equalTo("main"));
  }

  @Test
  public void getOnAnUnknownIdIs404OnTheLifecycleRoute() {
    given()
        .when()
        .get("/git/" + UUID.randomUUID())
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  @Test
  public void aTraversalShapedIdOnTheLifecycleRoutesIs400() {
    // Malformed input, not "not found" — unlike the smart-HTTP routes, which stay 404 so a
    // traversal-shaped id looks identical to an unknown one from outside.
    given()
        .when()
        .get("/git/foo.bar")
        .then()
        .statusCode(Response.Status.BAD_REQUEST.getStatusCode());
    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"main\"}")
        .when()
        .put("/git/foo.bar")
        .then()
        .statusCode(Response.Status.BAD_REQUEST.getStatusCode());
    given()
        .when()
        .delete("/git/foo.bar")
        .then()
        .statusCode(Response.Status.BAD_REQUEST.getStatusCode());
  }

  @Test
  public void headReportsExistenceWithNoBody() {
    String repoId = UUID.randomUUID().toString();
    given().when().head("/git/" + repoId).then().statusCode(
        Response.Status.NOT_FOUND.getStatusCode());

    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"main\"}")
        .when()
        .put("/git/" + repoId)
        .then()
        .statusCode(Response.Status.CREATED.getStatusCode());

    given().when().head("/git/" + repoId).then().statusCode(
        Response.Status.OK.getStatusCode());
  }

  @Test
  public void deleteTakesTheRepositoryAndEveryRowKeyedByItsId() {
    // The whole point of the verb: qits-projects deleting a repository row must leave nothing here.
    // So the repository is given all four kinds of row first — a create writes a reftable, which is
    // a pack and its files — and the delete is judged on all four.
    //
    // Created rather than pushed to on purpose. A push wakes the loc indexer on its own thread, and
    // a memo landing after the delete would make this assertion a coin toss rather than a fact.
    String repoId = UUID.randomUUID().toString();
    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"main\"}")
        .when()
        .put("/git/" + repoId)
        .then()
        .statusCode(Response.Status.CREATED.getStatusCode());
    protect(repoId);
    locs.saveQuietly(repoId, LOC_SHA, "{\"total\":1}");
    assertTrue(rowsOf(repoId) > 0, "the fixture must leave rows to delete");

    given()
        .when()
        .delete("/git/" + repoId)
        .then()
        .statusCode(Response.Status.NO_CONTENT.getStatusCode());

    assertEquals(0, rowsOf(repoId), "every table keyed by the id is empty");
    given().when().get("/git/" + repoId).then().statusCode(
        Response.Status.NOT_FOUND.getStatusCode());
    given().when().head("/git/" + repoId).then().statusCode(
        Response.Status.NOT_FOUND.getStatusCode());
    assertFalse(
        listRepositories().contains(repoId), "a repository that is gone is not one the host lists");

    // Idempotent only in effect, not in answer: the second call has nothing to delete, and saying
    // 204 to it would tell a caller it removed something.
    given()
        .when()
        .delete("/git/" + repoId)
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  @Test
  public void deleteOnAnUnknownIdIs404() {
    given()
        .when()
        .delete("/git/" + UUID.randomUUID())
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  @Test
  public void anIdIsReusableAfterItIsDeleted() throws Exception {
    // Nothing tombstones the id — the rows are gone, so a PUT on it creates rather than finding
    // something already there. That is what makes the delete a real one from a caller's side.
    //
    // Pushed to first, so this is also where a repository with real packs is proven deletable: the
    // case above creates rather than pushes, to keep the loc indexer out of its assertion.
    String repoId = seedOrigin();
    given()
        .when()
        .delete("/git/" + repoId)
        .then()
        .statusCode(Response.Status.NO_CONTENT.getStatusCode());
    assertEquals(0, packRowsOf(repoId), "a pushed repository's packs go with it");

    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"main\"}")
        .when()
        .put("/git/" + repoId)
        .then()
        .statusCode(Response.Status.CREATED.getStatusCode())
        .body("defaultBranch", equalTo("main"));
  }

  /** Every row this host keys by a repository id, counted as one number so a leftover cannot hide. */
  private static long rowsOf(String repoId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                GitPack.count("repositoryId", repoId)
                    + GitPackFile.count("repositoryId", repoId)
                    + GitRepositoryProtection.count("repositoryId", repoId)
                    + GitRepositoryLoc.count("repositoryId", repoId));
  }

  /** The pack rows alone — the half of {@link #rowsOf} no background worker can write. */
  private static long packRowsOf(String repoId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                GitPack.count("repositoryId", repoId) + GitPackFile.count("repositoryId", repoId));
  }

  // --- the collection listing: GET /git ------------------------------------------------
  // A host is never empty by the time these run — the suite has created repositories above, and the
  // pack catalog is one H2 instance for the whole run — so every case here is stated as a property
  // of the whole answer rather than as an equality against one. The empty host is a process configuration
  // of its own: GitHostListingEmptyTest.

  /** {@code GET /git}, as the ordered list of ids it carries. */
  private List<String> listRepositories() {
    return given()
        .when()
        .get("/git")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .contentType(containsString("application/json"))
        .extract()
        .jsonPath()
        .getList("repositories", String.class);
  }

  @Test
  public void aCreatedRepositoryAppearsInTheListing() {
    String repoId = UUID.randomUUID().toString();
    assertFalse(listRepositories().contains(repoId), "an id nothing created must not be listed");

    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"main\"}")
        .when()
        .put("/git/" + repoId)
        .then()
        .statusCode(Response.Status.CREATED.getStatusCode());

    assertTrue(
        listRepositories().contains(repoId),
        "a repository the host holds must be one the host lists");
  }

  @Test
  public void theListingIsSortedLexicographically() throws Exception {
    // Created out of order, under one run-unique prefix so the assertion survives a catalog that
    // outlives the class: the three are compared in isolation, and the whole answer is then checked
    // for sortedness so the order is a property of the response rather than of the insert order.
    //
    // Deleted again afterwards: these ids are not the UUIDs every real repository carries, and a
    // later class listing the whole store (ConsumerPactVerificationTest's "two repositories",
    // whose consumer pact expects UUIDs) must not find them there.
    String prefix = "listing-" + UUID.randomUUID();
    String[] suffixes = {"-c", "-a", "-b"};
    for (String suffix : suffixes) {
      repositories.create(prefix + suffix, "main");
    }
    try {
      List<String> listed = listRepositories();
      assertEquals(
          List.of(prefix + "-a", prefix + "-b", prefix + "-c"),
          listed.stream().filter(id -> id.startsWith(prefix)).toList());
      assertEquals(
          listed.stream().sorted().toList(),
          listed,
          "the whole listing is sorted, not merely the ids one test happened to create");
    } finally {
      for (String suffix : suffixes) {
        repositories.delete(prefix + suffix);
      }
    }
  }

  @Test
  public void theListingRouteLeavesThePerRepositoryRoutesAlone() throws Exception {
    // The collection sits one segment above every route that was there first, and a listing that
    // swallowed info/refs would break every clone on this platform while looking like a new feature
    // working.
    String repoId = seedOrigin();
    assertTrue(listRepositories().contains(repoId));

    given()
        .when()
        .get("/git/" + repoId + "/info/refs?service=git-upload-pack")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .contentType(containsString("git-upload-pack-advertisement"));
    given()
        .when()
        .get("/git/" + repoId)
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("repoId", equalTo(repoId));
  }

  @Test
  public void aPushToAPutCreatedRepositoryIsAccepted() throws Exception {
    String repoId = UUID.randomUUID().toString();
    given()
        .contentType(ContentType.JSON)
        .body("{\"defaultBranch\":\"main\"}")
        .when()
        .put("/git/" + repoId)
        .then()
        .statusCode(Response.Status.CREATED.getStatusCode());

    Path local = GitHostFixture.localRepo();
    String seeded = GitHostFixture.head(local);
    GitHostFixture.git(local, "git", "push", gitBase + "/" + repoId, "main");

    assertEquals(seeded, refSha(repoId, "refs/heads/main"));
  }
}

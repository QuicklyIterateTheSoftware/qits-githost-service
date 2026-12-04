package eu.wohlben.qits.githost;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): the githost sync credential ({@link SyncCredential})
 * against the shipped door, the storage-client guard and the default branch's protection, all on.
 *
 * <p>The token holds no role, as qits-idp issues it. It opens the git routes and the storage
 * scheme, pushes any ref past every ref rule, and opens nothing else.
 */
@QuarkusTest
@TestProfile(GitHostSyncCredentialTest.ShippedGuards.class)
public class GitHostSyncCredentialTest {

  public static class ShippedGuards implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(
          "quarkus.http.auth.permission.git.policy", GitDoorPolicy.NAME,
          "qits.githost.storage-client", "qits-projects",
          "qits.githost.sync-client", "dev-qits-maintenance",
          "qits.repositories.git.protect-default-branch", "true");
    }
  }

  static final String SYNC_CLAIMS =
      "{\"sub\":\"tok-githost-sync-1\",\"groups\":[\"clients/tok-githost-sync-1\"],"
          + "\"context_kind\":\"githost-sync\",\"azp\":\"dev-qits-maintenance\"}";

  /** The same kind, commissioned by another service client. */
  static final String OTHER_CLIENT_CLAIMS =
      "{\"sub\":\"tok-githost-sync-2\",\"groups\":[\"clients/tok-githost-sync-2\"],"
          + "\"context_kind\":\"githost-sync\",\"azp\":\"dev-qits-projects\"}";

  /** The sync's own client, but a token that also carries a role. */
  static final String WITH_ROLE_CLAIMS =
      "{\"sub\":\"tok-githost-sync-3\",\"groups\":[\"qits:system\"],"
          + "\"context_kind\":\"githost-sync\",\"azp\":\"dev-qits-maintenance\"}";

  /** The sync's own client, but a token that also carries git_refs. */
  static final String WITH_REFS_CLAIMS =
      "{\"sub\":\"tok-githost-sync-4\",\"groups\":[],\"git_refs\":[\"refs/heads/x\"],"
          + "\"context_kind\":\"githost-sync\",\"azp\":\"dev-qits-maintenance\"}";

  static final List<String> SYNC = TestTokenMechanism.token(SYNC_CLAIMS);

  /** Another commission of a kind with no role: the same token shape with any other kind. */
  static final String OTHER_KIND_CLAIMS =
      "{\"sub\":\"tok-other-1\",\"groups\":[\"clients/tok-other-1\"],"
          + "\"context_kind\":\"something-else\"}";

  @Inject RepositoryNameSeeder repositoryNames;

  @Inject GitRepositoryProvider repositories;

  @TestHTTPResource("/git")
  URL gitBase;

  private String repoId;

  private final String projectId = UUID.randomUUID().toString();

  @BeforeEach
  void seed() throws Exception {
    repositoryNames.clear();
    repoId = GitHostFixture.emptyOrigin(repositories);
    repositoryNames.register(projectId, "sync-repo", repoId);
    GitHostFixture.git(
        GitHostFixture.localRepo(),
        "git",
        "push",
        "-q",
        gitBase + "/" + projectId + "/sync-repo",
        "main");
  }

  @Test
  public void theSyncPushesEveryRefPastEveryRule() throws Exception {
    Path clone = Files.createTempDirectory("qits-githost-sync-clone");
    Files.delete(clone);
    GitHostFixture.gitAs(SYNC, null, "git", "clone", "-q", byId(), clone.toString());
    // A message no variant accepts, onto the protected default branch.
    GitHostFixture.commitFile(clone, "copied.txt", "copied\n", "copied from the other host");
    GitHostFixture.gitAs(SYNC, null, "git", "-C", clone.toString(), "tag", "v1");

    GitHostFixture.gitAs(
        SYNC,
        clone,
        "git",
        "push",
        "origin",
        "HEAD:refs/heads/main",
        "HEAD:refs/heads/maintenance/dependencies",
        "HEAD:refs/heads/feature",
        "refs/tags/v1");

    String head = GitHostFixture.head(clone);
    assertEquals(head, sha("refs/heads/main"));
    assertEquals(head, sha("refs/heads/maintenance/dependencies"));
    assertEquals(head, sha("refs/tags/v1"));

    // An ordinary branch is the one kind of ref the sync may delete.
    GitHostFixture.gitAs(SYNC, clone, "git", "push", "origin", ":refs/heads/feature");
    assertNull(sha("refs/heads/feature"));
  }

  /** The short-lived source branches: the sync copies their delete like any branch's. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "refs/heads/external/qits-1",
        "refs/heads/maintenance/automations/dependency-bump/r-1",
        "refs/heads/maintenance/dependencies"
      })
  public void theSyncDeletesASourceBranch(String ref) throws Exception {
    Path clone = Files.createTempDirectory("qits-githost-sync-clone");
    Files.delete(clone);
    GitHostFixture.gitAs(SYNC, null, "git", "clone", "-q", byId(), clone.toString());
    GitHostFixture.gitAs(SYNC, clone, "git", "push", "origin", "HEAD:" + ref);

    GitHostFixture.gitAs(SYNC, clone, "git", "push", "origin", ":" + ref);

    assertNull(sha(ref));
  }

  /** Every protected ref: the sync may create it, but never delete it and push it again. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "refs/heads/release/r-1",
        "refs/tags/v2"
      })
  public void theServerRefusesTheSyncDeletingAProtectedRef(String ref) throws Exception {
    Path clone = Files.createTempDirectory("qits-githost-sync-clone");
    Files.delete(clone);
    GitHostFixture.gitAs(SYNC, null, "git", "clone", "-q", byId(), clone.toString());
    GitHostFixture.gitAs(SYNC, clone, "git", "push", "origin", "HEAD:" + ref);
    String before = sha(ref);

    String refusal =
        GitHostFixture.gitExpectingFailureAs(
            SYNC, clone, "git", "push", "origin", ":" + ref, ":refs/heads/ordinary");

    assertTrue(refusal.contains("never deletes a protected ref"), refusal);
    assertEquals(before, sha(ref));
  }

  @Test
  public void theServerRefusesTheSyncAForcedPush() throws Exception {
    Path clone = Files.createTempDirectory("qits-githost-sync-clone");
    Files.delete(clone);
    GitHostFixture.gitAs(SYNC, null, "git", "clone", "-q", byId(), clone.toString());
    GitHostFixture.gitAs(SYNC, clone, "git", "push", "origin", "HEAD:refs/heads/feature");
    String main = sha("refs/heads/main");
    GitHostFixture.rewriteTip(clone, "rewritten");

    // --force: the client asks for it, so only the server's rule can stop it.
    String refusal =
        GitHostFixture.gitExpectingFailureAs(
            SYNC, clone, "git", "push", "--force", "origin", "HEAD:main", "HEAD:feature");

    assertTrue(refusal.contains("never forces"), refusal);
    assertEquals(main, sha("refs/heads/main"));
    assertEquals(main, sha("refs/heads/feature"));
  }

  @Test
  public void theServerRefusesTheSyncMovingATag() throws Exception {
    Path clone = Files.createTempDirectory("qits-githost-sync-clone");
    Files.delete(clone);
    GitHostFixture.gitAs(SYNC, null, "git", "clone", "-q", byId(), clone.toString());
    GitHostFixture.gitAs(SYNC, clone, "git", "tag", "v1");
    GitHostFixture.gitAs(SYNC, clone, "git", "push", "origin", "refs/tags/v1");
    String tagged = sha("refs/tags/v1");
    GitHostFixture.commitFile(clone, "next.txt", "next\n", "next");
    GitHostFixture.gitAs(SYNC, clone, "git", "tag", "-f", "v1");

    GitHostFixture.gitExpectingFailureAs(
        SYNC, clone, "git", "push", "--force", "origin", "refs/tags/v1");

    assertEquals(tagged, sha("refs/tags/v1"));
  }

  @Test
  public void theServerRefusesTheSyncDeletingTheDefaultBranch() throws Exception {
    Path clone = Files.createTempDirectory("qits-githost-sync-clone");
    Files.delete(clone);
    GitHostFixture.gitAs(SYNC, null, "git", "clone", "-q", byId(), clone.toString());
    String main = sha("refs/heads/main");

    String refusal =
        GitHostFixture.gitExpectingFailureAs(
            SYNC, clone, "git", "push", "origin", ":refs/heads/main");

    assertTrue(refusal.contains("never deletes a protected ref"), refusal);
    assertEquals(main, sha("refs/heads/main"));
  }

  @Test
  public void theSyncOpensTheStorageSchemeButNeverDeletesARepository() {
    sync().when().get("/git").then().statusCode(200);
    sync().when().get("/git/" + repoId).then().statusCode(200);
    sync().when().get("/git/" + repoId + "/names").then().statusCode(200);
    sync().when().delete("/git/" + repoId).then().statusCode(403);
    sync().when().get("/git/" + repoId).then().statusCode(200);
  }

  @Test
  public void theSyncOpensNoRestApi() {
    sync().when().get("/githost/api/repositories/" + repoId).then().statusCode(403);
  }

  /** Only qits-maintenance's client commissions the sync credential. */
  @Test
  public void aSyncTokenAnotherClientCommissionedIsRefused() throws Exception {
    assertRefused(OTHER_CLIENT_CLAIMS);
  }

  /** A sync token that also carries a role or git_refs is refused, not read by the other rules. */
  @Test
  public void aMixedSyncTokenIsRefused() throws Exception {
    assertRefused(WITH_ROLE_CLAIMS);
    assertRefused(WITH_REFS_CLAIMS);
  }

  private void assertRefused(String claims) throws Exception {
    given()
        .header(TestTokenMechanism.HEADER, claims)
        .when()
        .get("/git/" + projectId + "/sync-repo/info/refs?service=git-upload-pack")
        .then()
        .statusCode(403);
    given().header(TestTokenMechanism.HEADER, claims).when().get("/git/" + repoId).then().statusCode(403);
  }

  @Test
  public void anotherKindWithoutARoleStaysOutside() {
    given()
        .header(TestTokenMechanism.HEADER, OTHER_KIND_CLAIMS)
        .when()
        .get("/git/" + projectId + "/sync-repo/info/refs?service=git-upload-pack")
        .then()
        .statusCode(403);
  }

  private io.restassured.specification.RequestSpecification sync() {
    return given().header(TestTokenMechanism.HEADER, SYNC_CLAIMS);
  }

  private String byId() {
    return gitBase + "/" + repoId;
  }

  private String sha(String ref) throws Exception {
    String out = GitHostFixture.gitAs(SYNC, null, "git", "ls-remote", byId(), ref);
    for (String line : out.split("\n")) {
      String[] parts = line.trim().split("\\s+");
      if (parts.length == 2 && parts[1].equals(ref)) {
        return parts[0];
      }
    }
    return null;
  }
}

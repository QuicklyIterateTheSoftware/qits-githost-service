# qits-githost-service

The platform's git smart-HTTP host, deployed as the `qits-githost` application. Every repository
qits serves is here: workspace containers clone and push over HTTP, qits-ci reads a pipeline config
out of one file, qits-projects folds and tags release requests through its git primitives, and a
push announces itself to the platform as a durable domain event.

It also serves a page. Since the client landed, this is not a wire-protocol-only service: it carries
its own Angular SPA — served at `/` on this service's own host, `githost.<env>.<domain>` — and the
REST API that SPA reads at `/githost/api`, in the same process and on the same port as the git
protocol at `/git`. Both planes land on the authority every clone url already spells; the edge picks
the gate per request.

It moved out of `qits-platform-artifacts` with its history (byte-plane-split-plan.md phase 3). A git
repository is not an artifact — it only shared the blob store's storage layout — and every consumer
is an env service, so an env-scoped git host is the consistent shape.

## Modules

| Module | What it is |
|---|---|
| `git-storage` | The storage engine: a JGit `DfsRepository` whose packs, pack indexes and reftables are content-addressed blobs. A plain library jar with ONE FRAMEWORK compile dependency (JGit), plus qits-id-core (platform infrastructure, `Ids.newId()` for the pack name), and two ports it declares and does not implement. |
| `githost-events` | The event vocabulary. Depends on `qits-eventstream` and qits-id-core (platform infrastructure, `Ids.newId()` for each event's id) and nothing else. **This is the jar a consumer depends on.** |
| `service` | The deployable: the Vert.x routes, the REST API, the Angular client (`src/main/webui`, the `qits-githost-frontend` submodule, served by Quinoa), the two port adapters over `qits-blobstore`, the schema, and the publisher. |

## Addresses

Four surfaces, one port, one host. **`githost.<env>.<domain>` is this service's own host**, and it
serves the client at its root. `/githost` stays this service's machine segment and `/git` the wire
protocol's; the edge path-routes both on every host, so nothing that names them has to move.

| Address | What it is |
|---|---|
| `/git/**` | The git wire protocol. Plain Vert.x routes, the prefix a literal in `GitHostRoutes` — git treats the base as opaque, so no config key can move it. |
| `/githost/api/**` | The REST API (`quarkus.rest.path`), read by the client and by nothing that speaks git. |
| `/` | The Angular client, built and served by Quinoa out of `service/src/main/webui` (the `qits-githost-frontend` submodule). The old bare-`/githost` trailing-slash wart (upstream quinoa #960) went with the move to the root. |
| `/githost/q/**` | Quarkus' non-application root: health, and nothing else here. |

Because the client sits at the root, `/git` and `/bootstrap-git` are inside the SPA fallback's reach
for the first time. `quarkus.quinoa.ignored-path-prefixes` therefore lists all three absolutely —
`/githost,/git,/bootstrap-git` — so a mistyped machine path is a 404 rather than a web page a git
client would read as a ref advertisement.

It **was** `/git/q` for the non-application root, when `/git` was read as the whole segment. The
health gate in `.config/qits/deployments.yml` moved with it.

### The git routes

| Route | What it does |
|---|---|
**The name-addressed scheme is the public one.** `/git/<projectId>/<repoName>` is the clone url every
consumer holds — CI, the daemons, deploy pushes, humans. `/git/<repoId>` is **internal storage
plumbing**, spoken by qits-projects and nothing else: it is what mints and mirrors, and a UUID clone
url is never published. With `qits.githost.storage-client` configured, the id-addressed scheme is
served only to that client's self-role (see Configuration).

**The id-addressed CONTENT reads take one further list, and nothing else does.**
`qits.githost.content-readers` names roles admitted to `GET /git/<repoId>/blob/…` and `…/tree/…`
beside the storage client — the platform's deployer reads a released repository's
`.config/qits/deployments.yml` and is handed a storage id and no name, because a `SoftwareRelease`
carries the repository as its id. Clone, push, the lifecycle verbs and `GET /git` are untouched by
it and stay closed to the storage client alone. Unset — the shipped default — is the behaviour that
predates the key.

| Route | What it does |
|---|---|
| `GET /git/:projectId/:repoName/info/refs?service=…` | The ref advertisement, name-addressed. |
| `POST /git/:projectId/:repoName/git-upload-pack` | Fetch / clone. |
| `POST /git/:projectId/:repoName/git-receive-pack` | Push. |
| `GET /git/:projectId/:repoName/blob/:rev/<path>` | The raw bytes at that path in that revision. `Git-Commit-Sha` names the resolved commit. |
| `GET /git/:projectId/:repoName/tree/:rev[/<path>]` | `{"entries":[{"name","type"}]}` for the directory there. `type` is `tree`, `blob` or `commit`; a `commit` is a submodule gitlink and carries `sha` (the pinned commit) and `mode` (`"160000"`) as well. |
| `GET /git` | `{"repositories": ["<repoId>", …]}` — every repository this host serves, sorted. Storage ids. |
| `PUT /git/:repoId` | Create, idempotently. Body `{"defaultBranch": "main"}`. 201 created, 200 already there. |
| `GET /git/:repoId` | `{"repoId", "defaultBranch"}`, or 404. |
| `HEAD /git/:repoId` | The same existence question, no body. |
| `DELETE /git/:repoId` | Delete the repository. 204 gone, 404 no such repository. No body. |
| `PUT /git/:repoId/names` | qits-projects stating the repository's whole name set — see [The name index](#the-name-index). |
| `GET /git/:repoId/names` | The name set this host holds for the repository, or 404. |
| `GET /git/:repoId/info/refs?service=git-(upload\|receive)-pack` | The ref advertisement, id-addressed. |
| `POST /git/:repoId/git-upload-pack` | Fetch, id-addressed. |
| `POST /git/:repoId/git-receive-pack` | Push, id-addressed. |
| `GET /git/:repoId/blob/:rev/<path>` | The same blob read, id-addressed. |
| `GET /git/:repoId/tree/:rev[/<path>]` | The same tree read, id-addressed. |
| `GET /githost/q/health/ready` | Readiness, for qits-cd's health gate. |

The content reads carry a literal segment (`blob`, `tree`) and a tail that may hold slashes, so path
length does not separate the two schemes there. The name-addressed pair is registered first and hands
a request down when the name does not resolve; the id-addressed pair hands a
`/git/<project>/<blob|tree>/info/refs` clone back to the name-addressed route. So a repository is
never unreachable because of what it is called, and no shape is answered twice.

**The prefix changed.** It was `/artifacts/git` while the host lived inside qits-artifacts; standing
alone it drops the borrowed segment. qits-gateway routes verbatim by prefix, so `/git` is carried as
an extra prefix on this service's entry, and every client that names the old path has to be moved
with the cutover.

### The name index

The name-addressed scheme resolves `(project, repoName)` to a storage id, and is what makes a
committed relative submodule url (`../<name>.git`) work. **This host answers it from its own table, and from nothing else**
(`V6__repository_names.sql`, `persistence/RepositoryNameStore`, `StoredRepositoryNameResolver`), so
the public clone url serves whether or not qits-projects is up: nothing on the clone, fetch, push or
read path calls qits-projects. The first segment may
be the project's **id or its slug** (`/git/qits/<name>`); when one spelling matches as an id and
another project's slug, the id wins.

qits-projects owns the names and is the one writer, through the **name door** on the id-addressed
scheme, behind the same storage-client guard as the lifecycle verbs:

```
PUT /git/<repoId>/names
{"projectId": "<id>", "projectSlug": "qits", "names": ["qits-ci-service", "ci"], "revision": 7}
200 {"repoId", "projectId", "projectSlug", "names": [sorted], "revision", "applied": true|false}
```

- **A statement is the repository's whole set**, replaced at once: a name it no longer lists stops
  resolving. An empty list is a statement too.
- **Ordered by `revision`**, which qits-projects increases. A statement that is not newer than the one
  held changes nothing and answers `"applied": false` with the held set, so a retried or reordered
  delivery can never roll a rename back.
- **A name moves, it is never shared.** `(project, name)` is the key; a statement naming a name
  another repository of the project holds takes it over. Names are case-sensitive.
- **A slug is held by one project at a time**, and stating it for another project moves it.
- **400** for a malformed statement: a name must be non-blank, at most 255 characters, with no `/`, no
  whitespace and no `.git` suffix (the routes strip that before the lookup); `revision` an integer
  `>= 0`. **404** for a repository this host does not hold. Nothing is written either way.

`GET /git/<repoId>/names` answers the held set in the same shape without `applied`; a repository
nobody stated names for answers `"names": []` at revision `-1` with a null project. `DELETE
/git/<repoId>` takes the repository's names and revision with its packs (a project's slug stays).

**The index is the only source.** qits-projects pushes every repository's names here as they
change (and backfilled every existing one), so a name the index does not hold is a name no
repository carries: a **404**. A rename is a new statement, seen by the next request; the index
caches nothing, it is the table.

**A miss and an outage are different answers.** "No such name" reaches the client as a 404; the
index's database unreadable past its retry deadline is a **503**. A git client records a 404 as
"this repository is gone", so an outage answered that way would tell the platform every repository
had been deleted (the `fe26a6c` lesson).

### Who may push what

The path policy opens `/git/**` to six roles: `qits:admin` (a browser session), `qits:admin-agent`
(an ADMIN workspace's coding agent — admitted wherever `qits:admin` is, qits-628 follow-up, and for
now it may use everything `qits:admin` may use), `qits:system` (a platform service),
`qits:git:external` (a workstation token), and `qits:agent` / `qits:ci-run` (a commissioned agent or
CI run). A role only opens the door. **Which refs a push may touch comes from
the credential's scope, never from its roles** — `RefScopeHook`, contract C3 of
epic qits-543, dossier page "Plan (as of 2026-09-13)". The first row that fits decides:

| # | The credential | May push |
|---|---|---|
| 1 | carries `git_refs` (a JSON array) | only refs that match an entry: the exact ref, or any ref that starts with what precedes the `*` of an entry that ends in `*` (`refs/heads/t-1-*` covers `refs/heads/t-1-fix`, not `refs/heads/t-1`). An empty list pushes nothing. |
| 2 | carries `git_ref_pattern` (the workstation token), or holds `qits:git:external` | only `refs/heads/external/*`. Any other pattern, or the role without the claim, pushes nothing. |
| 3 | is a person: a JWT with `credential_type` (the `qits` CLI token) | only `refs/heads/external/*` |
| 4 | is a client token with none of those claims that holds `qits:system` — a platform service, or a commission that still inherits its owner's roles | anything. The default branch's seatbelt still applies. |
| 4 | is a client token with none of those claims, without `qits:system` — a `qits:agent` or `qits:ci-run` commission with no list | nothing |

`qits:admin`, `qits:admin-agent` and `qits:system` widen none of rows 1 to 3. A push with no verified identity pushes
nothing, and neither does an identity that is not a JWT: the forwarded `X-Qits-*` browser session
that row 3 used to cover is gone with forward-auth (qits-1338, qits-1364). The bootstrap ingress keeps row 2's check with the pattern it is configured with.

**`qits:desk-admin` never pushes**, whatever `git_refs` it carries (qits-1621). The delivery desk's
admin token holds `qits:agent` too, which would otherwise fall into row 1 or row 4 above — so this
check runs before all four rows, from the token's groups alone, and refuses the whole push with
`qits:desk-admin never pushes (qits-1621)`. The role is not added to
`quarkus.http.auth.policy.git.roles-allowed` above: the desk already fetches through `qits:agent`,
and this rule is what stops the push, not the path policy.

**`refs/heads/maintenance/*` belongs to qits-maintenance**, and that check comes before every row
above, row 4 included. Its bump runs (`MaintenanceBump`, `ReleaseRequestAutomation`) rebuild those
branches and may force them, so a create, update, force-update or delete there is admitted only
when the credential is a JWT that holds `qits:ci-run`, carries `context_kind: ci-run` (a
`bootstrap-publish` commission shares the role and is refused), and lists that ref in `git_refs` as
an **exact** entry — `refs/heads/maintenance/*` or `refs/heads/*` does not count. Everyone else — a
platform service client with `qits:system`, an agent or workspace commission, a person, a
workstation, the bootstrap ingress — is refused there, whole push and all:
`refs/heads/maintenance/x is managed by qits-maintenance and may be pushed only by its bump runs:
push your own branch and join the release request (qits release-request join)`. Work meant for the
same release request goes on the pusher's own branch, which then joins it. The `qits:system` REST
branch delete (below) is not a push and is not affected.

- **A push is refused whole.** If one ref is outside the scope, every ref in the push is refused and
  nothing lands. Git prints the reason per ref — the ref and what the credential may push:
  `refs/heads/main is outside the push scope: a person's credential may push only refs/heads/external/*`.
- **Only a platform service client may use `-o qits.token=`** (row 4 with `qits:system`). Any other
  credential is refused, even with the right value.
- **The scope is decided at the HTTP boundary**, on the event loop, and handed to the JGit worker as
  a value. The worker never reads a header or a thread-local. A push whose scope was never captured
  is refused.
- **One audience is accepted**: `qits-platform`, which every token on the platform carries — a
  machine's and a person's CLI token alike. The audience decides nothing about a push.
- **The git primitives are not part of this.** `/githost/api/repositories/{repoId}/merges`, `/tags`,
  `/commits` and the branch delete stay `qits:system` only.

### Commit messages

Every commit this host accepts has a message in one of a closed list of forms, defined in code as
`CommitMessageVariants`. The rule holds on every repository, for every pusher and on both write
paths: receive-pack (`CommitMessageHook`, the third pre-receive check after the scope and the
default branch's seatbelt, which runs only when those two refused nothing — on `/git/:repoId`,
`/git/:projectId/:repoName` and `/bootstrap-git` alike) and the REST commit primitive (`POST
…/commits`, see "The git primitives"). Nothing lets a non-matching commit through: there is no
per-repository file, no server switch, no exemption by identity (`qits:system`, `qits:ci-run`,
service clients and the bootstrap ingress included) and no push option. It checks **syntax only**:
an id is never looked up, and nothing here calls qits-projects.

A commit is accepted when the first line of its message — and, for `MERGE`, its parent count —
matches a variant. They are tried in this order and the first match wins:

| Variant | Accepts | Example |
|---|---|---|
| `MERGE` | any commit with two or more parents, whatever its message | `Merge branch 'feature' into main` |
| `BUMP` | `^bump\([0-9A-Za-z._-]+\): [0-9]+ dependencies$` — a qits-maintenance bump step | `bump(targeted): 3 dependencies` |
| `RELEASE` | `^release\([0-9]+\.[0-9]+\.[0-9]+\): .+$` — a release's version stamp through `POST …/commits` | `release(2026.1104.22323): stamp the version` |
| `PLATFORM` | `^chore\(platform\): \S.*$` — platform housekeeping | `chore(platform): initialize the repository template skeleton` |
| `SUBJECT` | `^[A-Za-z][A-Za-z0-9_/.-]*\((ID(?:, *ID)*)\)!?: \S.*$`, `ID` = `[A-Za-z0-9][A-Za-z0-9-]*-[0-9]{1,18}` | `feat(qits-1337): refuse malformed commit subjects` |

In `SUBJECT`, `<project>-<n>` is the qualified id of the ticket, epic or task the work belongs to,
and several ids may be given, separated by a comma and an optional space — `chore(qits-9, qits-10):
bump(targeted): 3 dependencies` is what maintenance writes. It is a strict subset of what
qits-projects' `CommitSubjectEntities` reads: the reader splits the parenthesised group on `,` and
strips each part, and every accepted subject's parts each name an entity there.
`commit-message-vectors.tsv` in the test resources is the shared table of cases, identical in
qits-projects-service.

- **Which commits**: every commit reachable from a pushed (non-delete) ref, branch or tag, and from
  no ref the repository already has. Annotated tags are peeled to their commit. A merge is accepted
  as `MERGE`; the commits it brings in are each checked. More than 10 000 new commits in one push is
  refused rather than waved through unchecked.
- **Adopting history**: a push into a repository that has **no ref at all** before it lands is not
  checked — an import, a cold bootstrap, the `/bootstrap-git` ingress — because there is nothing to
  rewrite that history onto. A freshly provisioned repository's `HEAD`, a symbolic ref to a branch
  that does not exist yet, is not a ref for this purpose. Once any ref exists, every new commit is
  checked.
- **A refusal is whole**, like the scope's: every ref is rejected with `commit message matches no
  accepted form; see the remote: lines for the forms`, and the pusher gets `remote:` lines naming
  each offending commit (short sha and first line, up to ten, then "and N more"), every accepted form
  with its example (generated from `CommitMessageVariants`, so it cannot drift), what the
  `SUBJECT` id is, and how to rewrite (`git commit --amend`, `git rebase -i`). `POST …/commits`
  answers the same forms in a 422.
- **A storage fault fails open**: if the walk cannot read the repository the push is let through and
  the fault is logged at ERROR. Receive-pack has already checked connectivity by then, so it is the
  host that is broken, not the push — and the push that fixes the host must not be stranded.

### The API

| Route | What it does |
|---|---|
| `GET /githost/api/repositories` | `{"repositories":[{"id", "protectDefaultBranch"}, …]}` — every repository this host serves, sorted, as records. |
| `GET /githost/api/loc[?repositoryId=…]` | `{"entries":[{"repositoryId", "commitSha", "status", "languages":[{"language", "mainLines", "testLines"}]}, …]}` — the lines of code of every repository's default branch, in one request, sorted by id. `repositoryId` (repeatable) narrows it; a named id this host does not hold is left out, an invalid one is a 400. Answered from the stored counts only: `COUNTED` carries the numbers, `PENDING` means the tip is not counted yet and this call queued its count, `EMPTY` means no commit yet. Same roles as the per-repository `/loc`. |

It answers the same question as `GET /git` and is not a duplicate of it: that one is a wire the
platform's machines read and its shape is fixed by them, this one is the browser's and may grow a
field. Both are **storage views** — the ids are opaque storage keys, not clone urls, and a repository's
public identity (`projectId`, `repoName`) lives in qits-projects. **`id` is the whole contract**; the client renders anything else that arrives and assumes
nothing about it, so a field is added here when it is honest and cheap and never as a placeholder.
`protectDefaultBranch` is the effective answer — the platform switch with the repository's override
applied — which is why it is not simply "there is a row".

**A read this API cannot make is a 5xx, never an empty list and never a 404.** Both halves of it
throw rather than fall back, which is the 2026-08-11 lesson (`fe26a6c`) applied one surface further
out: a page told "no repositories" shows an empty host, and nothing on it says the service could not
ask.

### Contracts: golden masters and pacts

This service is a pact provider, set up the way qits-projects-service is:

- **`docs/openapi.yml`** is the committed API document (`OpenApiSchemaExportTest`). Consumers
  generate their clients from it; it is published as `@apidocs/qits-githost`.
- **`golden-masters/`** holds what this service answers in each provider state
  (`contracts/ProviderStates`), recorded by `GoldenMasterRecordingTest`: ids frozen to
  `00000000-0000-4000-8000-00000000000N`, seeded commits fixed so their shas are stable. The
  platform publishes the folder as `@qits/githost-golden-masters` (npm) and
  `eu.wohlben.qits:qits-githost-golden-masters` (maven), only when it changed (`contracts:` in
  `.config/qits/release.yml`). Consumers mock with these answers.
- Both tests **compare by default** and fail with a diff. Rewrite with `-Dgolden.update=true`, then
  review the diff.
- **`ConsumerPactVerificationTest`** verifies every `pacts/<consumer>_qits-githost-service.json` on
  the test classpath — the consumers' pinned pact jars (`<consumer>-pacts-qits-githost-service`,
  test scope in `service/pom.xml`), named by repository on both sides. An empty classpath fails
  (`ClasspathPactLoader.REQUIRED`), and so does a state a pinned pact names that `ProviderStates`
  does not answer.
- **This service's own consumer pacts** sit in `pacts/`: against qits-idp (`IdpConsumerPactTest`,
  the oidc tenant's discovery read, issuer bound by value, and its JWKS read), built from its
  pinned golden masters. There is none against qits-projects: this service calls it for nothing. `ConsumerGuardTest` fails when a class starts
  calling out that no pact describes.
- From the qits-eventstream kit (qits-1163), `EventstreamPactTest` writes this service's pact of the
  outbox publish to qits-events, `pacts/qits-githost-service_qits-eventstream-javalib_qits-events-service.json`.

### The git primitives

Beside the browser's reads sit the **write primitives** — generic git operations a domain service
composes, all of them **in-core against the bare** (JGit, no worktree, no clone, no checkout) and all
of them **machine-only** (`qits:system`; a browser session's `qits:admin` is refused). They speak
refs, shas and paths and know nothing about what they are being used for. **Every ref move they
make is announced exactly like a push** (see "Events"), under the optional `projectId`/`repoName`
the caller names.

| Route | What it does |
|---|---|
| `POST /githost/api/repositories/{repoId}/merges` | Octopus-merges N sources into a target branch ref. |
| `POST /githost/api/repositories/{repoId}/tags` | Creates an annotated tag at a sha. **Refuses an existing tag.** |
| `POST /githost/api/repositories/{repoId}/commits` | Writes a map of path → content as one commit on a branch ref. |
| `DELETE /githost/api/repositories/{repoId}/branches/{name}` | Deletes a branch ref. Never the default branch. |
| `GET /githost/api/repositories/{repoId}/contains?commit=&in=` | Whether one commit is an ancestor of another. |

```
POST /githost/api/repositories/<repoId>/merges
{"target": "refs/heads/release/17",
 "sources": ["refs/heads/main", "feature/x", "refs/tags/2026.901.1", "<sha>"],
 "message": "…",                                  // optional
 "author": {"name": "…", "email": "…"},           // optional
 "resolutions": [{"path": "components/x", "gitlink": "<sha>"}],   // optional, see below
 "versionPins": true,                             // optional, see below
 "gitlinkPins": true,                             // optional, see below (needs projectId)
 "rebuild": true,                                 // optional, see below
 "projectId": "…", "repoName": "…"}               // optional: the address the move is announced under

200 {"target": "refs/heads/release/17", "sha": "<commit>", "outcome": "merged",
     "parents": ["…", "…"], "skipped": ["refs/heads/main"], "resolved": ["components/x", "pom.xml"],
     "resolvedVersions": [{"path": "pom.xml", "line": 5, "ours": "2026.1006.55511",
                           "theirs": "2026.1006.64435", "chosen": "2026.1006.64435"}],
     "resolvedGitlinks": [{"path": "components/x", "name": "x", "from": "<sha>", "to": "<sha>",
                           "tag": "2026.1006.64435"}]}
409 {"error": "merge-conflict", "target": "…",
     "conflicts": [{"path": "pom.xml", "head": "feature/x", "headSha": "…", "reason": "content",
                    "kind": "file", "base": "<blob>", "ours": "<blob>", "theirs": "<blob>",
                    "declined": null}]}
```

**The target's own tip is the first head**, which is what makes this git's octopus rather than an
invention: `git merge A B C` folds onto `HEAD` and writes four parents, and the target ref plays
`HEAD` here. A head another head already contains is dropped — git's own "Already up to date" — and
the two properties that matter fall out of that one rule:

- **nothing changed since the last merge → no new commit.** Every source is then a parent of the
  target's tip, so every source drops out and the target is the only head left: `outcome`
  `unchanged`, the same sha as last time. Re-merging is free and leaves no garbage.
- **one effective head → no empty octopus.** The ref is created at it or fast-forwarded onto it
  (`outcome` `fast-forward`); a one-parent "merge" is never written.

**`rebuild` leaves the target's tip out of the fold.** With it `true` the result is built from the
sources alone, as if the target did not exist, and the target is moved onto it with a lease on the
tip this call read (a concurrent move is the usual `409 ref-moved`), whether or not the old tip is
an ancestor of the new one. It is for a branch that is a pure function of its sources — a release
request's `release/<id>`: folding each new source tip onto the previous fold piled one two-parent
merge per source move onto the branch (51 commits on one request, measured 2026-10-09), where a
rebuild keeps `main..target` to the sources' own commits plus one merge. Guarantees:

- **the merge commit's parents are the effective sources in request order** — every source minus
  duplicates and minus those another source contains (listed in `skipped`) — so a reader can tell
  which parent is which source;
- **same parents, same order → `unchanged`**: a target whose tip already has exactly those parents
  is not touched, so re-asking stays free. With one effective head the target is moved onto it
  (`fast-forward`, even when that is not a fast-forward in git's sense) or left alone if it is
  already there.

Absent or `false`, the fold is exactly the old one.

`outcome` is therefore one of `merged`, `fast-forward` and `unchanged`. **A conflict moves no ref**
and is reported, never resolved: the paths, and for each the head that was being folded in when it
broke, spelled as the caller spelled it. Each conflict also says what **kind** of entry it is
(`gitlink` when it is mode 160000 on any of the three sides, `file` otherwise) and what `base`,
`ours` and `theirs` hold there — `null` where the path is absent on that side. A gitlink's three ids
are commits of the *submodule's* repository and are forwarded as values; nothing here resolves them.

**`resolutions` is the one thing this host will decide for a caller**, and it is opt-in: a directive
names a path whose conflict is an **unmerged gitlink** and the pin it should carry. Anything else is
a 400 — a path the merge decided on its own, a text conflict, a directive that matched nothing — so
the field can only ever overwrite what git itself refused to decide, and only ever as a mode-160000
entry. A conflict the directives do not cover in full is still a 409 rather than a half-fold. The
published commit's **parents are the real sources**: a merge commit's tree is independent of its
parents, and the rewritings the resolution needs are throwaway commits nothing ever points at.
`resolved` names the paths a fold decided this way, and is empty otherwise.

**`versionPins` is a merge rule the caller switches on, not a write.** With it `true`, a *text*
conflict in a file one registered **pin format** reads is decided when JGit's own merge result for
the file says it is nothing but a version bump on both sides: every conflicting chunk pairs ours and
theirs line for line, each pair is identical once the format's version tokens are masked, and each
differing token pair is one the format can order. The line written is the ours line with the newer
tokens; clean chunks are what JGit merged, and the file's bytes — encoding, line endings, final
newline — are its own. Nothing in the request reaches the file. It composes with `resolutions` and is
all or none the same way: a step with anything left undecided is the 409, naming only what is left,
and nothing is written. On an octopus the rule applies at whichever pairwise step meets the
conflict, against that step's base, accumulator and head. `resolvedVersions` lists one `{path, line,
ours, theirs, chosen}` per token pair decided (`line` 1-based in the file the deciding step wrote),
and those paths join `resolved`. The merge commit records the same decisions in git history, one
trailer per entry in that order — `Resolved-Version: <path>:<line> ours=<v> theirs=<v> -> <chosen>` —
after a blank line, or appended to the caller's message's own trailer block if it ends in one. A fold
that decided no version pin writes the message untouched. Absent or `false`, the fold is exactly the
old one.

The formats (`PinFormats.REGISTERED`; the flag applies all of them, and a path two formats claim is
decided by neither):

| Format | Files (by basename) | What is a version |
|---|---|---|
| `MavenPom` | `pom.xml` | any standalone `\d+(\.\d+)+` with an optional `-QUALIFIER`, not glued to a letter, digit, `_`, `.` or `-` |
| `NpmPackageJson` | `package.json` (never `package-lock.json`) | the same; a range operator (`^`, `~`) is not part of the token, so it has to agree on both sides |
| `Dockerfile` | `Dockerfile`, `*.Dockerfile`, `Dockerfile.*` | only the tag of `FROM [--flag=…] <image>:<tag> [AS name]` and a trivial `ARG NAME=<version>`; a line with a digest (`@sha256:…`) has none |

They share one ordering: the same qualifier (or none on both), then the values compared component by
component as numbers, the shorter padded with zeros — `2026.1006.x` beats `2026.919.x`, and `1.2`
against `1.2.0` has no newer side and stays a conflict. **Adding an ecosystem** (Cargo.toml, go.mod)
is one class implementing `PinFormat` — which files, which spans are versions, which is newer — plus
one entry in that list; the engine that walks the merge and enforces the rules above does not change.
The `PinFormat` javadoc sketches both. Lockfiles never match.

**`gitlinkPins` is the second merge rule**, for the gitlink conflict a wrapper fold meets most: two
heads each bumping one submodule to a release. With it `true`, an unmerged gitlink conflict whose two
sides are both present is decided when all of this holds: the `.gitmodules` of the head being folded
in at that step declares a `submodule.<name>` with that `path`; `(projectId, <name>)` resolves to a
repository this host holds (the same name index the git routes use); both shas are the peeled commit
of a `refs/tags/YYYY.MDD.HMMSS` tag there (the highest, if several), versions compared numerically
segment by segment; and the higher release **strictly contains** the other. The pin is the higher
release — always one the two sides already held. A newer release cut from a side branch, a
descendant carrying the lower version, an equal version, an untagged sha, an unknown name, no
`projectId`, an unreadable object or a resolver outage all decline the path, and its 409 entry
carries `declined`: one sentence, `the conflict at <path> is not one this service can decide: <why>`
(`null` everywhere else). An explicit `resolutions` entry for the path wins over the rule; it composes
with `versionPins` and is all or none the same way. `resolvedGitlinks` lists one `{path, name, from,
to, tag}` per decision (`from` the release that lost), every octopus step that decided it included,
and those paths join `resolved`. Each decision is also a trailer in the same block as the
`Resolved-Version` ones: `Resolved-Gitlink: <path> <from> -> <to> (<name> <tag>)`, full shas — the
line qits-projects' `ConflictResolver` wrote when it decided the same thing from outside. Absent or
`false`, the fold is exactly the old one.

```
GET /githost/api/repositories/<repoId>/contains?commit=<sha-or-rev>&in=<sha-or-rev>

200 {"repoId": "…", "commit": "<sha>", "in": "<sha>", "contains": true}
404 {"error": "no-such-commit", "detail": "feature/gone"}
```

The ancestry read, so a caller composing a fold does not have to clone a repository to answer one
boolean. `false` is an ordinary 200; only a parameter this host cannot make sense of is a 400, and
only a repository or an object that is not here is a 404.

```
POST /githost/api/repositories/<repoId>/tags
{"name": "2026.903.120000",          // or the full refs/tags/… ref
 "sha": "refs/heads/release/17",     // a ref, tag or sha naming the commit to tag
 "message": "…",                     // optional, defaults to the tag's own name
 "author": {"name": "…", "email": "…"},
 "projectId": "…", "repoName": "…"}  // optional: the address the tag is announced under

201 {"tag": "refs/tags/2026.903.120000", "sha": "<tag object>", "object": "<commit>"}
409 {"error": "tag-exists", "tag": "refs/tags/2026.903.120000", "sha": "<what the ref says>"}
```

**The 409 is the contract**, not a nicety: it is the platform's version-uniqueness guarantee, and it
replaces the atomic branch-and-tag push the workspaces release door relied on. A caller stamps a
version, asks for the tag, and `tag-exists` means "somebody already released that — stamp another
one", distinguishable from every other way the request could fail. The race is refused the same way:
the ref is created with an expected-old of zero, so two callers asking for one name produce one tag
and one refusal. Tags are always annotated.

```
POST /githost/api/repositories/<repoId>/commits
{"ref": "refs/heads/release/17",
 "message": "release(2026.1104.22323): stamp the version",
 "files": {"pom.xml": "…", "web/package.json": "…"},   // path -> UTF-8 content
 "deletePaths": ["old/thing.txt"],                     // optional
 "author": {"name": "…", "email": "…"},                // optional
 "projectId": "…", "repoName": "…"}                    // optional: the announced address

200 {"ref": "…", "sha": "<commit>", "parent": "<old tip>", "outcome": "committed" | "unchanged"}
409 {"error": "ref-moved", …}     // the branch moved under the caller
422 {"error": "malformed-commit-message", "detail": "…"}   // no accepted form; nothing written
```

**The message is held to the push's rule** ("Commit messages"), with one parent — the commit this
writes always has exactly one, so `MERGE` never applies — and a message no variant accepts is a 422
whose detail lists every accepted form. `POST …/merges` always writes a merge (or fast-forwards onto
commits the repository already holds), so its message is `MERGE` by construction and stays free.

The content is the caller's — this host writes it and reads none of it, which is why the primitive is
a map of paths and not an operation on manifests. **An edit that produces the tip's own tree writes
nothing** (`unchanged`, ref untouched), so a retried bump after a timeout is free rather than a
second empty commit. The ref moves as a compare-and-swap against the tip the request read.

```
DELETE /githost/api/repositories/<repoId>/branches/release/17      // 204
DELETE /githost/api/repositories/<repoId>/branches/release/17?projectId=…&repoName=…   // the announced address
DELETE /githost/api/repositories/<repoId>/branches/main            // 409 {"error":"protected-branch"}
```

The name is the path tail, so a slashy branch needs no encoding dance, and `refs/heads/…` is accepted
as well. **The default branch is refused unconditionally** — `ProtectedRefHook` guards the same ref
on the push door, and this door would otherwise be a hole in that seatbelt shaped like an HTTP call.
Unconditionally rather than under that hook's `protect-default-branch` switch: the switch ships off
because this host serves its own redeploy pushes, an argument about pushes that this door is not.

**These writes are announced like a push.** Each one that moves a ref hands every `ScmAnnouncer`
the `ReceiveCommand` a push carrying it would have held, so `SCMPublishCommit`, `SCMPublishTag` and
`SCMDeleteBranch` come out of a fold, a release commit, a release tag or a branch deletion exactly as
out of `git push`, and the lines-of-code memo is warmed the same way. The platform's invariant is
that every ref move is announced, whichever door moved it. `projectId` and `repoName` are optional
and echoed — on the body of a merge, a commit and a tag, as query parameters on a `DELETE`, which has
no body; a caller that omits them is announced with neither. A write that moved nothing
(`unchanged`) announces nothing, and an announcer's failure is logged and never fails the door.

### The client

`service/src/main/webui` is the `qits-githost-frontend` submodule, an Angular 21 SPA that Quinoa builds
during `mvn package` and serves at `/`. Its `baseHref` is `"/"` and the pairing is spelled in two
repositories — here as `quarkus.quinoa.ui-root-path`, there in `angular.json` — so a mismatch serves
a page whose every asset 404s. `docs/project-setup-quinoa-angular.md` in the superproject is
the doctrine; `application.properties` carries the per-key reasoning.

## Events

A push publishes through `QitsEventBus` — the qits-eventstream outbox, so a consumer that was down
while the push landed reads the event back. So does every write through the REST doors under
`/githost/api/repositories/{repoId}` (merges, commits, tags, branch deletions): each ref move they
make is announced exactly as the push carrying it would be, so a consumer cannot tell — and need not
care — which door moved a ref. A door write that moved nothing (`unchanged`) announces nothing, and
an announcer's failure never fails the door. This replaces the post-receive HTTP fan-out, which
retried in memory for about three minutes and then logged the loss.

Depend on `eu.wohlben.qits:qits-githost-events` for the vocabulary. Wire name = simple class name.

| Event | When | Payload |
|---|---|---|
| `SCMPublishCommit` | per successfully updated branch ref | `repoId`, `projectId`, `repoName`, `branch`, `oldSha`, `sha`, `parents[]`, `authorName`, `authorEmail`, `authoredAt`, `committedAt`, `message`, `receivedAt` |
| `SCMPublishTag` | per created or updated tag ref | `repoId`, `projectId`, `repoName`, `tagName`, `sha`, `targetSha`, `taggerName`, `taggerEmail`, `message`, `annotated`, `receivedAt` |
| `SCMDeleteBranch` | per deleted branch ref | `repoId`, `projectId`, `repoName`, `branch`, `sha` (the old tip), `receivedAt` |
| `SCMDeleteTag` | per deleted tag ref | `repoId`, `projectId`, `repoName`, `tagName`, `sha` (the old tip), `receivedAt` |

**`projectId` and `repoName` are the address the push arrived on**, echoed and not resolved: the
public clone url carries both, so the route already holds them when it announces and this host still
looks nothing up and stores no name. A REST door takes them from its caller instead — optional
`projectId`/`repoName` on the body of `POST …/merges`, `…/commits` and `…/tags`, and query parameters
of the same names on `DELETE …/branches/{name}`; a caller that omits them is served and announced
with neither. They are **null — omitted from the payload — for a push on the
id-addressed scheme**, which is qits-projects mirroring history the platform already announced. A
consumer that needs a name ignores those events. Both keys are additive: an older payload simply has
neither.

`occurredAt` is `receivedAt` on all four: when this host finished taking the push. A commit's own
two clocks (`authoredAt`, `committedAt`) are the pusher's and stay in the payload.

Two things are new against the old `{repoId, branch, oldSha, newSha}` body:

- **Tags leave the host at all.** The fan-out filtered to `refs/heads/*`.
- **Deletions are announced.** The fan-out skipped every `DELETE`.

A refused ref publishes nothing: it did not move.

### Causation

A push may name the event it is being made **because of**, in the `X-Qits-Causation-Id` header
(`CausationHeader.NAME`). Every event the push publishes is then stamped with that id as the
envelope's `parentId`, so a chain that reaches the git host — a workspace integrate, a bot acting on
an announcement — keeps going into the SCM events rather than restarting at them.

qits-eventstream propagates a cause with a pair of JAX-RS filters, and **a push is not a JAX-RS
request** — the git routes are raw Vert.x, which no filter sees. So `GitHostRoutes.causationOf`
reads the header itself and wraps the post-receive announcement in `CausationScope.with(...)`.
(There is a JAX-RS surface here now, at `/githost/api`, where those filters do apply, so a REST door
write announces under its request's cause with no help from this class.) Blank and malformed both read as absent: causation is
advisory and a push is never refused over it. Only the receive-pack path reads it — the content GETs
publish nothing.

A caller building the request by hand stamps it itself:

```java
UUID cause = CausationScope.current();
if (cause != null) builder.header(CausationHeader.NAME, cause.toString());
```

and `git` itself can carry one with `-c "http.extraHeader=X-Qits-Causation-Id: <uuid>"`.

The header sits inside the gateway's reserved `X-Qits-` namespace, which qits-gateway strips from
client traffic — so a cause cannot be forged from outside, and service-to-service traffic on qits-net
carries it untouched.

### Native images

`bus/EventWireReflection` registers the four records plus `EventEnvelope` (and, by name, the
canonical mapper's private mix-in) for reflection. Without it a native binary publishes nothing and
says so only in a WARN per push: `CanonicalJson` builds its own `ObjectMapper`, so no build step
knows those types are serialized. A fifth event means a fifth entry, and
`EventWireReflectionTest` is what fails when it is missing.

## Configuration

The library jars ship their own defaults at ordinal 100 (`qits-blobstore`: the blob datasource, the
grace period and the staging TTL; `qits-eventstream`: the bus url, the outbox datasource and
lineage, the retry budget). What this service owns is in
`service/src/main/resources/application.properties`.

| Key / variable | Meaning |
|---|---|
| `QITS_RESOURCE_DB_URL` / `_USERNAME` / `_PASSWORD` | This service's PostgreSQL database (pack catalog, protection overrides, name index, line counts). No defaults — an unset variable fails the boot. |
| `QITS_RESOURCE_EVENTSTREAM_URL` / `_USERNAME` / `_PASSWORD` | The outbox's own database, from the qits-eventstream jar. |
| `QITS_RESOURCE_IDP_URL` / `_CLIENT_ID` / `_CLIENT_SECRET` | This service's own qits-idp service client, from the `idp:client` resource: the `qits` oidc client (`quarkus.oidc-client.qits`) mints its `qits:system` bearer from them by client credentials. Without the variable the address falls back to the idp through the edge, `https://idp.qits.${QITS_DOMAIN}/idp` — never the `<env>-qits-idp` wire alias (qits-1330). The id defaults to `dev-qits-githost`, the secret to empty — a token request is then refused. Off under `%dev` and `%test`. |
| `QITS_EVENTS_URL` | Where qits-events answers. Scheme, host and port, no path. |
| `QITS_GITHOST_STORAGE_CLIENT` | The client id whose self-role (`clients/<value>`) opens the id-addressed scheme. Set it to qits-projects' service client and nothing else opens those routes — not `qits:admin`, not `qits:system`. Unset (shipped) leaves the scheme exactly as it was. |
| `QITS_REPOSITORIES_GIT_PROTECT_DEFAULT_BRANCH` | The default branch's seatbelt. Ships `false`. |
| `QITS_REPOSITORIES_GIT_PUSH_TOKEN` | What `-o qits.token=<value>` must match. No default: unset means no token matches. Only a platform service client may present it (see "Who may push what"). |
| `QITS_REPOSITORIES_GIT_MAX_NEGOTIATION_SIZE` | The largest fetch negotiation (`git-upload-pack` request body) this host buffers. Ships `64M`. A push has no size limit: receive-pack streams the pack into JGit and never buffers it (qits-2512). |
| `QITS_GIT_AUTHOR_NAME` / `QITS_GIT_AUTHOR_EMAIL` | Who a commit the git primitives manufacture belongs to. The platform's key pair — qits-workspaces reads the same one — defaulting to `qits <qits@local>`. |

There is no variable for where the bytes go any more. `qits.artifacts.blobs-datasource=githost`
points the blob store at this service's own database, and a deployment has no reason to move it.

Push options, all read inside the pack protocol rather than as headers (qits-gateway strips the
whole `X-Qits-` prefix, so a header would behave differently through the front door):

- `-o qits.release` — an integrate-produced release. Fast-forward only.
- `-o qits.token=<value>` — push the protected branch anyway, if the value matches and the pusher is
  a platform service client.

## Deployment

A release builds `docker/Dockerfile` — a Mandrel builder stage that native-compiles `service`, a
`ubi-minimal` runtime stage that carries only the binary — and pushes it as
`qits/qits-githost:<version>` — the release phase of `.config/qits/release.yml`, which declares the
`java-service` archetype and overrides no slot, riding `SCMRelease`. The archetype's release slot
is the image step followed by a `maven-base` step that builds every declared `type: maven` module
and its SBOM — here `githost-events`, so the platform publishes `eu.wohlben.qits:qits-githost-events`
from that last step, together with the contracts and `@apidocs/qits-githost` (qits-890).
`git-storage` is not declared and not published: nothing outside this repository depends on it. **Nothing builds a push any more**: per-push CI is retired platform-wide, and the same
document's `release-request:` phase runs the same build — minus the push — plus `mvn verify` and the
userflow publish against a release request's fold, `release/<id>`. Both halves gate, because every
step of the composed pipeline does and a step cannot declare otherwise: a red verify is a red verdict
for the fold and holds it. Both image builds run `--network host` with `--build-arg QITS_DOMAIN=…`, because
`qits-eventstream` exists only in the platform's own Maven repository (`registry.qits.$QITS_DOMAIN`)
and a docker build reaches no other address for it.

**Each image build is one step with two halves**, and the split is not cosmetic: the client depends on
`@qits/ui-components`, which lives only on the platform's own npm registry, and a docker `RUN` can
reach that registry by no address at all. So the step container builds the bundle first, and the
image build packages one that already exists — its Quinoa install/ci/build commands are neutered to
`--version`, and a missing bundle is a red build at a `test -f` guard rather than an image that
boots and serves `/` as a 404.

`.config/qits/deployments.yml` is the deploy answer: **an environment service** — every tier
runs its own git host, and a released version is deployed into a tier by a Deployment Request, never
by a branch — with `resources: postgresql:db, postgresql:eventstream:qits_githost_eventstream, idp:client` and the health gate
at `/githost/q/health/ready`. Those two resource **names** are load-bearing: they are what makes
`QITS_RESOURCE_DB_*` and `QITS_RESOURCE_EVENTSTREAM_*` exist, and neither triple has a default, so a
missing one kills the boot at Flyway rather than opening a store nobody meant. `idp:client` is this
application's own qits-idp service client (`<env>-qits-githost`), which qits-deployments provisions
and whose secret it stores and injects as `QITS_RESOURCE_IDP_*` (qits-1330). **There is no blobs
volume any more**: the container is stateless except for its two databases, so a deployment still
mounting one is carrying dead bytes. Deploy this service alone: replacing it blinks the host every
other repository's build clones from.

## User stories

Every integration test in `service` is a **userflow**: a `@UserStory` that emits its own
documentation under `service/target/userstories/<category>/<slug>/` — the steps, the command
transcripts, the files a story wrote, and a **network diagram** — which the second step of the
release-request phase publishes as the `@userflows/qits-githost` docs site, once per
release-request fold. That step gates like the one before it. The proof and the documentation are the same
artifact, so neither can go stale without the build going red.

**Three categories, nine stories.**

| category | story | what it proves |
| --- | --- | --- |
| `authentication` | On start, the git host fetches the platform's signing keys | the shipped `quarkus.oidc.*` block against a real listener — the one thing no `@QuarkusTest` here can exercise, since `%test` disables the tenant outright (`BearerIssuerTest` turns it on in-JVM for the issuer pin, qits-708) |
| `authentication` | A stranger's token never opens the git host | an unknown key and a wrong audience are both refused at the door |
| `git` | A developer clones a repository | the PUBLIC clone url serves a real `git clone`, and the clone's HEAD is the commit the origin was given |
| `git` | A push lands new history | receive-pack moved the ref, and the origin now advertises AND serves what the push carried |
| `git` | A pull fetches what a teammate pushed | two working copies, two initiators, one repository |
| `git` | A pipeline reads a file without cloning | the content routes answer a directory and a file in two plain GETs |
| `git` | A person's CLI token pushes only external branches | a token for the `qits-platform` audience gets in, and a person pushes `refs/heads/external/*` and not `main`, whatever their roles |
| `git` | An agent pushes only the branches it was given | a real `git_refs` claim lets the agent push its branch, and refuses an epic branch and `main` although it holds `qits:system` |
| `browse` | A reader opens a file in the code browser | the SPA's four reads, and that this plane asks qits-projects nothing |

`api/TokenValidationBootstrapIT` owns the first category; the rest live under
`githost/stories/{git,browse}/` with their support in `githost/stories/support/`.

**One profile, one launched process.** Every story class names
`TokenValidationBootstrapIT.PackagedWithMockIdp`, so failsafe launches the packaged artifact once
for the whole IT phase. That is not a speed optimisation: the git stories' only possible network tap
is the server's own access log, and one process means one log to attribute.

**One mock stands in for the platform.** `idp.MockIdp` serves the discovery document and the JWKS
and mints every bearer a story presents — validation is real, and a token minted for another audience is refused by the same
code path a deployment runs. Its recording is registered as a `NetworkCapture` source, so the far
half of that diagram is observed on the far side rather than claimed here. Nothing plays
qits-projects: the fixture states each story repository's name through `PUT /git/<repoId>/names`
(`stories/support/StoryNames`), as qits-projects does, and the git stories assert there is **no**
`qits-githost -> qits-projects` edge.

**The diagram is observed, never narrated.** Three taps feed it and no story method draws an edge:

- the framework's `NetworkTaps.restAssured` for what `TokenValidationBootstrapIT` sends (this
  repository's hand-copied `StoryNetworkFilter` was deleted when the tap shipped);
- `stories/support/StoryAccessLog`, which parses `quarkus.http.access-log`'s `%m %U %s` — `%U`
  carries the query, which is what distinguishes `?service=git-upload-pack` from
  `?service=git-receive-pack`;
- the idp mock's recording above.

`StoryAccessLog` does two things a copy of the sibling services' access-log tap does not. It decides
the **kind per line**: the three smart-HTTP shapes are `git` (a negotiated protocol exchange, whose
transport happening to be HTTP says nothing about what it means) and everything else — the content
routes, the browser plane — is `http`. And it stamps the **actor per line as it harvests**, rather
than reading one initiator at drain time, which is what lets the pull story draw the teammate's push
and the developer's pull as two different people.

**A story drives the public scheme; the fixture drives the storage one.** `stories/support/
StoryOrigin` provisions, names and seeds through `/git/:repoId` — it is playing qits-projects' own client,
which is the only caller with a legitimate reason to speak storage ids — and `StoryAccessLog` drops
every request on that scheme, because provisioning a fixture is setup rather than a walk anybody
takes. The two never collide, for the same reason the router can tell them apart: the public scheme
carries one more path segment. The fixture also **deletes before it creates**, since the storage ids
are fixed literals and the IT database is not wiped between builds — otherwise "a push lands NEW
history" would be pushing history that was already there.

**What is asserted, and what is deliberately not.** `assertEdge` pins every arrow;
`assertOnlyEdgesFrom` pins the actor *set*, which is the honest claim for a git flow because the
request COUNT of a clone or a push belongs to the client (protocol v2 splits a fetch into two POSTs
that dedupe into one edge; v0 sends one). `assertEdgeCount` appears exactly twice — the file read
and the code browser — where the number of requests is a property of the routes rather than of the
tool. `assertNotLeaked` runs in every git story: the bearer rides on `git -c http.extraHeader` and
is on four command lines per story, and `Commands.redact` is what keeps it out of the published
bytes.

Run them alone with:

```
./mvnw -B -pl service -am -DskipITs=false -Dtest=SKIPNONE \
  -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='*IT' verify
```

Both `git` and `curl` must be on `PATH`; a machine without either **skips** the affected classes
(`@EnabledIf` on `StoryTools`) rather than failing, because a skipped story emits nothing at all,
which is the honest answer for "this machine has no git".

## Storage

A repository has no directory anywhere, and no file anywhere either. Its packs, pack indexes and
reftables are blobs in this service's own content-addressed store; the pack list is rows in
`git_pack` / `git_pack_file`. So the only writers are receive-pack and the in-process REST doors, and
no ref moves through either without being announced.

New ids are UUIDv7: mint them with `eu.wohlben.qits.id.Ids.newId()`; a SQL backfill that mints ids
uses `uuidv7()`. `UUID.randomUUID()` only for secrets, nonces or kept prefixes, under
`@RandomUuid` (qits-2910).

**The blobs are rows too, on the same database.** `V2__blob_tables.sql` adds the store's three
tables — `blob`, `blob_content` and `blob_chunk` — and it is a **verbatim copy** of `qits-blobstore`'s
`src/main/resources/db/blobstore-tables.sql`, because a library owns no schema and ships no Flyway
migrations: the canonical text lives there and each consumer copies it into its own lineage, which
keeps a later drift readable as a diff. `qits.artifacts.blobs-datasource=githost` is what points the
store at them.

**So this service is stateless and the container holds nothing.** A pack's bytes and the row that
indexes it commit or fail together — the split-brain a blob directory invited, a pack file whose row
did not survive or a row whose file did not, cannot happen. A restart loses nothing.

A pack is written through a **scratch blob**, not a temp file: JGit's pack parser reads deltas back
out of a pack it has not finished storing, so `BlobStorePackBlobStore` stages into `blob_chunk` rows
it can also read from — flushed chunks from the database, the unflushed tail from the one buffered
chunk in memory. `ScratchBlob.openRead()` seals the staging (it writes the final short chunk, and a
write after it throws), which is why the adapter hashes before promoting and never the other way
round.

**The platform does not garbage collect git**, deliberately. The blob store has no delete on this
path, so `DfsGarbageCollector` does not reclaim, it duplicates — measured once on the platform's
largest repository, 22 packs and 7.8 MB became 2 packs and 15 MB. The accepted cost instead is about
three blobs and three rows per push.

**A repository can be deleted, and that frees rows rather than bytes.** `DELETE /git/:repoId` removes
every row keyed by the id — packs, pack files, the protection override, the lines-of-code memos, its
names and their revision — in
one transaction, so qits-projects deleting a repository no longer leaves a bare behind at an id
nobody holds. The pack blobs stay: the store is content-addressed and shared, nothing counts
references to a blob, so they are orphaned exactly as a repack's are. A census sweep is what will
collect both, and there is not one yet.

## Building

**Clone AND initialise the submodule.** `verify` runs `package` on its way to failsafe, and
`package` is where Quinoa builds the client — an uninitialised `service/src/main/webui` is an empty
directory, which Quinoa stops on (`No package.json found in Web UI directory`).

```
git submodule update --init service/src/main/webui
(cd service/src/main/webui && npm ci)
./mvnw -B verify
```

**Who a request is, in the suite and in `quarkus:dev`.** Forward-auth and its `%dev`/`%test` dev
user leave qits-auth-core with qits-1338, and the suite already runs without them (qits-1364): the
test `application.properties` blanks the dev user and renames the forward headers
(`%test.qits.auth.forward.*`, which go with qits-1338), so a request that names no caller is
anonymous. A test names its caller with `TestTokenMechanism`'s `X-Test-Token` — per request
(`TestTokenMechanism.claims`), per class (`defaultCaller` as REST-assured's default specification),
or per git client (`gitAs`). `quarkus:dev` needs a bearer for the same reason, for example
`curl -H "Authorization: Bearer $(qits-token qits-platform)" ...` or the `qits` CLI — with the
tenant switched back on (`-Dquarkus.oidc.tenant-enabled=true`; the shipped `%dev` turns it off).

`mvn test` alone needs neither node nor the submodule: Quinoa is disabled by default in test mode.
That is also why no `@QuarkusTest` can prove anything about what `/` serves — only the packaged
artifact can, and this service needs both its databases to boot, so those probes ride a platform
bootstrap. After the root-path flip the list to run is: `/` → 200 HTML with `<base href="/">`, a
deep link → `index.html`, `/githost/api/nope` and `/githost/q/nope` → 404 never HTML, and a mistyped
`/git/…` or `/bootstrap-git/…` → 404, which is the half the absolute `ignored-path-prefixes` list
now carries. `/githost/q/health/ready` → UP.

`npm ci` needs the platform's npm registries (`https://registry.qits.$QITS_DOMAIN/artifacts/npm/npm/`
for the `@qits` scope, `https://mirror.qits.$QITS_DOMAIN/npm/npmjs/` for the npmjs cache — the
client's committed `.npmrc`); Quinoa itself reuses the `node_modules` it finds and runs the host's
node.

Otherwise the build needs no docker: the suite drives the real `git` CLI against the in-process
routes and — in the userflow ITs — the real `git` and `curl` against the packaged artifact on a
socket the test JVM is not on, and both databases are real PostgreSQL binaries resolved as Maven
artifacts and spawned as a child process (zonky). A machine missing either tool skips the story
classes that need it and stays green. `qits-eventstream` resolves from the platform Maven repository; everything
else is Maven Central or this reactor. `qits-blobstore` is pinned to
`1.0.0-pgblobs-SNAPSHOT` while the PostgreSQL blob store is on its branch, so a build here needs
that branch installed (`./mvnw install` in `components/qits-registries/qits-registries-javalib`) until it releases.

On the deployment host add `-Dquarkus.http.test-port=0`: Quarkus' default test port 8081 is the
platform's npm registry there, and the whole suite otherwise dies with `Port already bound: 8081`,
which reads like a code failure and is not one. (`src/test/resources/application.properties` already
sets it; the flag is for anything that overrides that file.)

`service` compiles to a GraalVM native image, which is what a deployment runs:

```
sdk env && ./mvnw -B verify -Dnative
```

`.sdkmanrc` names `25.0.2-graalce`, so this needs no container. Without a GraalVM on the path Quarkus
falls back to a 1.8 GB Mandrel image over docker and stays green either way — recognise the fallback
by the image pull. The four `--initialize-at-run-time` flags in `application.properties` are JGit's,
and `bus/EventWireReflection` is the event vocabulary's: JGit is not a Quarkus extension and
`CanonicalJson` builds its own `ObjectMapper`, so nothing registers either on their behalf and both
failures land at runtime in the binary while every `@QuarkusTest` stays green.

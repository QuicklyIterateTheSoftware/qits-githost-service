# qits-githost as a GraalVM-native container IMAGE — the same shape as qits-artifacts',
# qits-platform-dns' and qits-gateway's docker/Dockerfile: a Mandrel builder stage compiles the
# binary, a minimal runtime stage carries only it.
#
# This file is not how the binary is built; it is how the binary is SHIPPED. `.sdkmanrc` names a
# GraalVM (25.0.2-graalce), so `sdk env && ./mvnw verify -Dnative` produces
# `service/target/qits-githost` locally with no container involved. What this adds is the image
# around it — and a way for a machine with no GraalVM (a CI runner, a laptop on a plain OpenJDK) to
# get a binary at all, since the builder stage brings its own native-image.
#
# Build from the repo root, on the network where the platform's Maven repository answers:
#
#     docker build --network host \
#       --build-arg QITS_DOMAIN=wohlben.eu \
#       -t qits/githost:latest -f docker/Dockerfile .
#
# BOTH FLAGS ARE REQUIRED and neither has a workable default. This reactor's `service` module depends
# on `qits-eventstream`, a jar published to the platform's own Maven repository and available from
# nowhere else — not Maven Central, and not the builder container's empty ~/.m2. A RUN step reaches
# the public internet and nothing else, so without `--network` there is no address that answers at
# all. See .config/qits/ci-post-receive.yml, which passes exactly this pair.
#
# --- this image does NOT run with an empty environment, and that is not a packaging bug ------------
# `docker run --rm qits/githost:latest` dies before the HTTP listener, at Flyway, because this
# service ships BOTH its datasources as the platform's generic resource contract and nothing resolves
# either:
#
#   quarkus.datasource.githost.jdbc.url=${QITS_RESOURCE_DB_URL}          (the pack catalog)
#   quarkus.datasource.eventstream.jdbc.url=${QITS_RESOURCE_EVENTSTREAM_URL}   (the outbox)
#
# THAT IS THE DESIGN AND A FALLBACK IS NOT A FIX. A git host that came up healthy on a store nobody
# meant would advertise zero refs to every clone and report no outage doing it. The refusal is what
# turns that into a visible failure.
#
# ON THE PLATFORM NOBODY SETS THESE BY HAND. This repository's .config/qits/deployments.yml carries
# `resources: postgresql:db, postgresql:eventstream:qits_githost_eventstream`; qits-deployments
# creates a role and a database for each on the tier's postgres before the successor container starts
# and injects all six variables.
#
# THOSE TWO DATABASES ARE THE WHOLE OF THIS CONTAINER'S STATE. Packs, pack indexes and reftables are
# chunk rows beside the git_pack / git_pack_file rows that index them (V2__blob_tables.sql, and
# qits.artifacts.blobs-datasource=githost), so there is NO blobs directory and NO volume to mount. A
# restart loses nothing: every repository this host serves lives in the database.
#
#   docker run \
#     -e QITS_RESOURCE_DB_URL=jdbc:postgresql://some-postgres:5432/qits_githost \
#     -e QITS_RESOURCE_DB_USERNAME=... -e QITS_RESOURCE_DB_PASSWORD=... \
#     -e QITS_RESOURCE_EVENTSTREAM_URL=jdbc:postgresql://some-postgres:5432/qits_githost_eventstream \
#     -e QITS_RESOURCE_EVENTSTREAM_USERNAME=... -e QITS_RESOURCE_EVENTSTREAM_PASSWORD=... \
#     qits/githost:latest
#
# The name-addressed scheme needs nothing here: `/git/:projectId/:repoName` answers from this host's
# own name index, which qits-projects fills. See README.md for the whole configuration surface.
#
# --- stage `build`: native-compile ----------------------------------------------------------------
# The builder JDK MUST be 25: native-image cannot read bytecode newer than its own JDK, and this
# project targets release 25.
#
# The platform's public domain: the release recipes pass --opt build-arg:QITS_DOMAIN. Global (above
# the first FROM) so the FROM lines below can read it too.
ARG QITS_DOMAIN=wohlben.eu

# `mirror.qits.${QITS_DOMAIN}/quay/…` is the platform's pull-through mirror of quay.io: the first
# build fetches the image from upstream and caches it, every later build is served from local disk.
# The tag is upstream's, unchanged — the mirror revalidates it, so `jdk-25` still moves when quay
# moves it.
FROM mirror.qits.${QITS_DOMAIN}/quay/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
USER root
WORKDIR /src

# Fetch the Maven distribution first, keyed only on the wrapper files, so a source-only change does
# not re-download it.
COPY mvnw .
COPY .mvn/ .mvn/
RUN ./mvnw --version

# The whole reactor, not a module list. `service` depends on `git-storage` and `githost-events` at
# this build's own version, which no registry holds yet when the image is built (githost-events is
# published by the java-service archetype's maven step, after this one, and git-storage never), so
# a builder container with an empty ~/.m2 has nowhere else to get them — the sources have to be in
# the context. Copying module by module would mean editing this file every time one is added, and
# forgetting to would fail the build with an unresolved dependency rather than anything that names
# the real cause. `.dockerignore` is what keeps this cheap, and it also stops a stale target/
# shadowing what this stage compiles.
COPY . .

# -Dnative flips quarkus.native.enabled (the `native` profile lives in service/pom.xml — only that
# module is an application). Cap native-image RAM so the build is deterministic on small machines.
#
# `-pl service -am` builds the app and its dependency closure rather than the whole reactor. It is
# not a module list: this repository publishes `githost-events` as a library for consumers, and a
# whole-reactor build would let a compile error in something no image contains block deploying this
# service. The image build should depend on exactly what the image contains.
#
# Tests are skipped because `./mvnw verify` on a clone is their gate (README.md) and re-running them
# here proves the same thing more slowly — and they need real `git` and two spawned postgres child
# processes, none of which this stage is the right place to arrange. Note the native profile also
# flips skipITs to false, so stopping at `package` rather than `verify` is deliberate.
#
# `-s .qits-maven-settings.xml` is what lets the `qits-maven` repository be an http:// URL at all:
# Maven blocks external http repositories by default, and an exact repository-id mirror is the one
# thing that outranks the blocker. The settings file permits that one id and nothing else.
#
# This repo depends on qits-eventstream, which lives only on the platform's own Maven repository.
# Both platform hosts are code plus one input, the public domain:
#
#   https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven   hosted Maven (qits-artifacts)
#   https://mirror.qits.$QITS_DOMAIN/mirror/maven/central      Maven Central cache (qits-mirror)
#
# The RUN below derives both and exports them for that RUN alone; `.qits-maven-settings.xml` reads
# them as ${env.…}, mirroring the `qits-maven` repository id onto the first and Central onto the
# second. The CI recipe passes QITS_DOMAIN; the default is the live platform's.
ARG QITS_DOMAIN=wohlben.eu
#
# --- and how Maven authenticates -------------------------------------------------------------------
# Both hosts answer 401 anonymously, so every build that resolves through them needs a credential.
# The two secret mounts put the CI run's commissioned client into THIS `RUN`'s environment and
# nowhere else — not a layer, not the image history. That is why they are not build args: this image
# is pullable, and a build arg is recorded where anyone who pulls it can read it.
# `.qits-maven-settings.xml` presents them as the username and password of both mirrors.
#
# FILE FORM, NOT `env=`. The mounts are bare (`/run/secrets/<id>`, read into this command's own
# environment by the two `cat`s) rather than the `env=` mount form they used to be: `env=` needs a
# dockerfile frontend that supports it, and under the platform's own buildkitd the frontend is the
# BUILDER's to pick rather than this file's, while the bare file mount is served identically by
# every frontend version. See qits-buildkit-plan.md in the wrapper.
#
# Absent secrets leave both variables empty — the `|| true` — so a hand build without them still
# starts, and fails at the first 401 with Maven naming the host. Pass your own client to build by
# hand: `--secret id=qits-client-id,env=… --secret id=qits-client-secret,env=…`.
#
# --- the Maven cache (qits-3025) ------------------------------------------------------------------
# Downloads are kept between builds in a cache mount, so a build fetches only what is new. The local
# repository is SPLIT: downloads go to `repository/cached/` (the mount, shared by every build on the
# node) and anything this build installs goes to `repository/installed/`, which is not mounted and
# is thrown away with the layer. So nothing a build installs can reach the shared cache.
# Builds on one node use the mount at the same time, so the resolver takes file locks, kept inside
# the mount so that all builds see the same lock files. Timeouts are in `.mvn/maven.config`.
# Temporary: the shared cache goes when the node Maven mirror lands (qits-3004); removal is qits-3027.
RUN --mount=type=secret,id=qits-client-id \
    --mount=type=secret,id=qits-client-secret \
    --mount=type=cache,id=qits-maven-cached,target=/root/.m2/repository/cached \
    export QITS_MAVEN_AUTH_USR="$(cat /run/secrets/qits-client-id 2>/dev/null || true)"; \
    export QITS_MAVEN_AUTH_PSW="$(cat /run/secrets/qits-client-secret 2>/dev/null || true)"; \
    export QITS_MAVEN_REPOSITORY_URL="https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven"; \
    export QITS_MAVEN_CENTRAL_URL="https://mirror.qits.$QITS_DOMAIN/mirror/maven/central"; \
    ./mvnw -B -ntp -s .qits-maven-settings.xml -pl service -am package -Dnative -DskipTests \
      -Dqits.maven.repository.url="$QITS_MAVEN_REPOSITORY_URL" \
      -Daether.enhancedLocalRepository.split=true \
      -Daether.enhancedLocalRepository.splitRemoteRepository=true \
      -Daether.syncContext.named.factory=file-lock \
      -Daether.syncContext.named.nameMapper=file-gav \
      -Daether.syncContext.named.basedir.locksDir=/root/.m2/repository/cached/.locks \
      -Dquarkus.native.native-image-xmx=4g \
      org.cyclonedx:cyclonedx-maven-plugin:2.9.1:makeBom \
      -DoutputFormat=json -DoutputName=sbom -DschemaVersion=1.6 \
      -Dcyclonedx.skipNotDeployed=false
# cyclonedx.skipNotDeployed=false is LOAD-BEARING, measured on qits-artifacts' first SBOM release
# (2026.902.45658): the service module skips maven-deploy — it ships as this image, not as a jar —
# and the plugin SKIPS deploy-skipping modules by default, with a green build and one INFO line. The
# sbom stage's COPY then fails on a file nothing wrote. The property spelling matters too: the bare
# -DskipNotDeployed=false is silently ignored; only the cyclonedx.-prefixed one reaches the plugin.
#
# The document covers the `service` module — the one this image ships — and not the git-storage and
# githost-events jars beside it in the reactor. Those are not this image's business: the
# githost-events jar is built, published and given its own SBOM by the java-service archetype's
# maven step, which builds every `type: maven` entry `.config/qits/release.yml` declares (qits-890;
# this repository overrides no slot), and git-storage is published by nothing, because nothing
# outside this repository depends on it.

# --- sbom -----------------------------------------------------------------------------------------
# The service module's CycloneDX document, exported so the release step can PUT it to the artifacts
# store. A stage rather than a layer of the runtime image, and BEFORE the runtime stage on purpose:
# the last stage is what a plain `docker build` builds, and that must stay the image. The release
# step reaches this one with `--opt target=sbom --output type=local` using the SAME build-args and
# secrets as the image build, so every layer above is a cache hit and the export costs seconds. `makeBom` rides
# on the mvnw invocation above rather than a second one, for the same cache reason — one RUN, one
# layer, one truth.
FROM scratch AS sbom
COPY --from=build /src/service/target/sbom.json /sbom.json

# --- runtime --------------------------------------------------------------------------------------
# `mirror.qits.${QITS_DOMAIN}/redhat/…` is the same mirror, pointed at registry.access.redhat.com.
FROM mirror.qits.${QITS_DOMAIN}/redhat/ubi9/ubi-minimal:9.6
WORKDIR /work

# NOTHING IS INSTALLED HERE, and `git` least of all. This service speaks the git wire protocol
# through JGit, in process; it shells out to nothing. A `git` binary on a host whose only job is to
# serve pack files to anonymous callers would be a tool for somebody else to reach for.
#
# `quarkus.package.output-name` names the binary `qits-githost` (no -runner suffix), so the process
# is identifiable in `ps` / `docker top`.
COPY --from=build --chown=1001:root /src/service/target/qits-githost /work/qits-githost
RUN chmod +x /work/qits-githost

# NO /data AND NO VOLUME. This image used to own a mount point for the pack files; pack bytes are
# PostgreSQL rows now, so the container writes nothing it needs to keep and there is nothing to
# mount. A deployment that still mounts the old volume is carrying dead bytes.
#
# Nothing is named here either: no QUARKUS_DATASOURCE_*. The two databases belong to the deployment,
# and this image refuses to start until a deployment says where they are.

# One port for all of it — /git/** (raw Vert.x), /githost/api/** (JAX-RS) and /githost/q/** (health)
# are three route stacks in one process, not three listeners.
EXPOSE 8080
USER 1001

# Quarkus binds 127.0.0.1 outside dev mode, which inside a container means nothing can reach it —
# not the gateway, not a peer on qits-net.
ENTRYPOINT ["/work/qits-githost", "-Dquarkus.http.host=0.0.0.0"]

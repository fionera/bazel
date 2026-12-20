// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.skycache;

import static com.google.common.base.Strings.nullToEmpty;
import static com.google.common.util.concurrent.Futures.immediateFuture;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.ForkJoinPool.commonPool;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.auth.Credentials;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.flogger.GoogleLogger;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.authandtls.AuthAndTLSOptions;
import com.google.devtools.build.lib.authandtls.CallCredentialsProvider;
import com.google.devtools.build.lib.authandtls.GoogleAuthUtils;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.ModuleNameAndPath;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.RepositoryOverride;
import com.google.devtools.build.lib.concurrent.safeexecutor.SafeExecutor;
import com.google.devtools.build.lib.concurrent.safeexecutor.SafeExecutorOwner;
import com.google.devtools.build.lib.remote.options.RemoteOptions;
import com.google.devtools.build.lib.server.FailureDetails.FailureDetail;
import com.google.devtools.build.lib.server.FailureDetails.RemoteAnalysisCaching;
import com.google.devtools.build.lib.skycache.proto.AnalysisCacheServiceGrpc;
import com.google.devtools.build.lib.skycache.proto.CreateReaderSessionRequest;
import com.google.devtools.build.lib.skycache.proto.CreateReaderSessionResponse;
import com.google.devtools.build.lib.skycache.proto.ResolveUploadVersionRequest;
import com.google.devtools.build.lib.skycache.proto.ResolveUploadVersionResponse;
import com.google.devtools.build.lib.skycache.proto.SkycacheValueServiceGrpc;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueStore;
import com.google.devtools.build.lib.skyframe.serialization.InMemoryFingerprintValueStore;
import com.google.devtools.build.lib.skyframe.serialization.SkycacheMetadataParams;
import com.google.devtools.build.lib.skyframe.serialization.analysis.ClientId;
import com.google.devtools.build.lib.skyframe.serialization.analysis.ClientId.SnapshotClientId;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisCacheClient;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisCacheMode;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisCachingServicesOptions;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisCachingServicesSupplier;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisMetadataWriter;
import com.google.devtools.build.lib.skyframe.serialization.analysis.SkycacheChannelStateAdvisor;
import com.google.devtools.build.lib.util.AbruptExitException;
import com.google.devtools.build.lib.util.CPU;
import com.google.devtools.build.lib.util.DetailedExitCode;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.versioning.LongVersionGetter;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.common.options.OptionsProvider;
import io.grpc.CallCredentials;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import javax.annotation.Nullable;

/**
 * gRPC-backed {@link RemoteAnalysisCachingServicesSupplier} speaking {@code langdock.skycache.v1}.
 *
 * <p>When neither {@code --experimental_analysis_cache_service} nor
 * {@code --experimental_remote_analysis_write_proxy} is set, transparently delegates to an
 * in-memory store so stock Bazel Skycache tests behave identically.
 */
final class SkycacheServicesSupplier implements RemoteAnalysisCachingServicesSupplier {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();
  private static final int MAX_OUTBOUND_MESSAGE_BYTES = 256 * 1024 * 1024;

  private static final SafeExecutorOwner FALLBACK_EXECUTOR = new SafeExecutorOwner(commonPool());
  private static final ListenableFuture<FingerprintValueStore> IN_MEMORY_STORE =
      immediateFuture(new InMemoryFingerprintValueStore());

  private record ChannelKey(
      String target,
      @Nullable String tlsCert,
      @Nullable String tlsClientCert,
      @Nullable String tlsClientKey,
      @Nullable String tlsAuthorityOverride) {}

  private final ConcurrentHashMap<ChannelKey, ManagedChannel> channelPool =
      new ConcurrentHashMap<>();

  // Command-scoped context populated by SkycacheModule.beforeCommand().
  @Nullable private volatile Path workspacePath;
  @Nullable private volatile Path externalReposDir;
  @Nullable private volatile Credentials credentials;
  private volatile Map<String, String> repoEnv = Map.of();

  // Command-scoped state populated by resolveSession() + configure().
  @Nullable private volatile ManagedChannel readChannel;
  @Nullable private volatile ManagedChannel writeChannel;
  @Nullable private volatile ScheduledExecutorService lingerScheduler;
  @Nullable private volatile SafeExecutorOwner commandExecutor;
  @Nullable private volatile GrpcFingerprintValueStore fingerprintValueStore;
  @Nullable private volatile GrpcAnalysisCacheClient analysisCacheClient;
  @Nullable private volatile GrpcMetadataWriter metadataWriter;
  @Nullable private volatile SkycacheMetadataParamsImpl metadataParams;
  private volatile SkycacheChannelStateAdvisor channelStateAdvisor =
      SkycacheChannelStateAdvisor.DISABLED;
  @Nullable private volatile String activeSessionId;
  private volatile String activeUploadCommitSha = "";
  private volatile boolean remoteConfigured = false;
  private volatile boolean keepServicesOn = false;

  void setCommandContext(
      @Nullable Path workspacePath,
      @Nullable Path externalReposDir,
      @Nullable Credentials credentials,
      Map<String, String> repoEnv) {
    this.workspacePath = workspacePath;
    this.externalReposDir = externalReposDir;
    this.credentials = credentials;
    this.repoEnv = repoEnv != null ? repoEnv : Map.of();
  }

  @Override
  public byte[] getExtraEnvironmentFingerprint(OptionsProvider optionsProvider) {
    if (!hasRemoteServiceConfigured(optionsProvider)) {
      return new byte[0];
    }
    Hasher hasher = Hashing.sha256().newHasher();
    hasher.putUnencodedChars(OS.getCurrent().name()).putByte((byte) 0);
    hasher.putUnencodedChars(CPU.getCurrent().name()).putByte((byte) 0);

    TreeMap<String, String> sortedRepoEnv = new TreeMap<>(repoEnv);
    hasher.putInt(sortedRepoEnv.size());
    for (Map.Entry<String, String> e : sortedRepoEnv.entrySet()) {
      hasher.putUnencodedChars(e.getKey()).putByte((byte) '=');
      hasher.putUnencodedChars(nullToEmpty(e.getValue())).putByte((byte) 0);
    }

    RepositoryOptions repoOpts = optionsProvider.getOptions(RepositoryOptions.class);
    if (repoOpts != null) {
      TreeSet<String> overrideNames = new TreeSet<>();
      if (repoOpts.getRepositoryOverrides() != null) {
        for (RepositoryOverride ov : repoOpts.getRepositoryOverrides()) {
          overrideNames.add(ov.repositoryName());
        }
      }
      hasher.putInt(overrideNames.size());
      for (String n : overrideNames) {
        hasher.putUnencodedChars(n).putByte((byte) 0);
      }

      TreeSet<String> moduleOverrides = new TreeSet<>();
      if (repoOpts.getModuleOverrides() != null) {
        for (ModuleNameAndPath mo : repoOpts.getModuleOverrides()) {
          moduleOverrides.add(mo.moduleName());
        }
      }
      hasher.putInt(moduleOverrides.size());
      for (String m : moduleOverrides) {
        hasher.putUnencodedChars(m).putByte((byte) 0);
      }
    }
    return hasher.hash().asBytes();
  }

  @Override
  public Optional<ResolvedSession> resolveSession(
      OptionsProvider optionsProvider,
      RemoteAnalysisCacheMode mode,
      String configAndStarlarkSemanticsHash,
      String bazelVersion,
      boolean useFakeStampData,
      String buildId)
      throws AbruptExitException {
    if (!hasRemoteServiceConfigured(optionsProvider) || workspacePath == null) {
      return Optional.empty();
    }

    RemoteAnalysisCachingServicesOptions svcOpts =
        optionsProvider.getOptions(RemoteAnalysisCachingServicesOptions.class);
    SkycacheClientOptions clientOpts = optionsProvider.getOptions(SkycacheClientOptions.class);
    AuthAndTLSOptions authOpts = optionsProvider.getOptions(AuthAndTLSOptions.class);
    RepositoryOptions repoOpts = optionsProvider.getOptions(RepositoryOptions.class);

    String readTarget = svcOpts != null ? nullToEmpty(svcOpts.getAnalysisCacheService()) : "";
    String writeTarget =
        svcOpts != null && !nullToEmpty(svcOpts.getRemoteAnalysisWriteProxy()).isEmpty()
            ? svcOpts.getRemoteAnalysisWriteProxy()
            : readTarget;
    String instanceName = resolveInstanceName(optionsProvider, clientOpts);
    Duration deadline = svcOpts != null ? svcOpts.getDeadline() : Duration.ofSeconds(12);
    long deadlineMillis = Math.max(1000L, deadline.toMillis());

    ImmutableSet<PathFragment> trackedSymlinks = parseTrackedSymlinks(clientOpts);
    List<RepositoryOverride> overrides =
        repoOpts != null && repoOpts.getRepositoryOverrides() != null
            ? repoOpts.getRepositoryOverrides()
            : ImmutableList.of();
    ImmutableSet<String> overriddenRepoNames = extractOverriddenRepoNames(overrides);

    CallCredentials callCredentials = resolveCallCredentials();
    GitWorkspaceTracker tracker = new GitWorkspaceTracker(workspacePath);

    try {
      if (mode.isRetrievalEnabled()) {
        if (readTarget.isEmpty()) {
          return Optional.empty();
        }
        ManagedChannel channel = getOrCreateChannel(readTarget, authOpts);
        this.readChannel = channel;
        AnalysisCacheServiceGrpc.AnalysisCacheServiceBlockingStub stub =
            configureBlockingStub(AnalysisCacheServiceGrpc.newBlockingStub(channel), callCredentials);

        String baseRef = clientOpts != null ? clientOpts.getGitBaseRef() : "origin/main";
        GitWorkspaceTracker.ReaderSnapshot snapshot =
            tracker.captureReaderSnapshot(baseRef, trackedSymlinks, overrides);

        CreateReaderSessionResponse resp =
            stub.withDeadlineAfter(deadlineMillis, MILLISECONDS)
                .createReaderSession(
                    CreateReaderSessionRequest.newBuilder()
                        .setInstanceName(instanceName)
                        .addAllCandidateBaseCommits(snapshot.candidateBaseCommits())
                        .setBazelVersion(bazelVersion)
                        .setConfigHash(configAndStarlarkSemanticsHash)
                        .setUseFakeStampData(useFakeStampData)
                        .addAllClientChangedPaths(snapshot.clientChangedPaths())
                        .setTreatEverythingAsModified(snapshot.treatEverythingAsModified())
                        .setWorkspaceId(snapshot.workspaceId())
                        .setBundlesCommitSha(snapshot.bundlesCommitSha())
                        .build());

        this.activeSessionId = resp.getSessionId();
        LongVersionGetter uploadVersionGetter = null;
        if (mode.serializesValues() && !writeTarget.isEmpty()) {
          UploadResolution upload =
              resolveUploadSession(
                  writeTarget,
                  authOpts,
                  callCredentials,
                  instanceName,
                  deadlineMillis,
                  tracker,
                  trackedSymlinks,
                  overriddenRepoNames,
                  clientOpts != null && clientOpts.getAllowDirtyUpload());
          uploadVersionGetter = upload.versionGetter();
        }

        Optional<ClientId> clientId =
            Optional.of(new SnapshotClientId(snapshot.workspaceId(), resp.getSnapshotVersion()));
        return Optional.of(
            new ResolvedSession(
                resp.getEvaluatingVersion(), clientId, uploadVersionGetter, trackedSymlinks));
      }

      if (mode.serializesValues()) {
        if (writeTarget.isEmpty()) {
          return Optional.empty();
        }
        UploadResolution upload =
            resolveUploadSession(
                writeTarget,
                authOpts,
                callCredentials,
                instanceName,
                deadlineMillis,
                tracker,
                trackedSymlinks,
                overriddenRepoNames,
                clientOpts != null && clientOpts.getAllowDirtyUpload());
        return Optional.of(
            new ResolvedSession(
                upload.headEvaluatingVersion(),
                Optional.empty(),
                upload.versionGetter(),
                trackedSymlinks));
      }
    } catch (IOException | StatusRuntimeException e) {
      if (mode.isRetrievalEnabled() && !mode.serializesValues()) {
        // Download-only mode must degrade cleanly to local evaluation if backend is unreachable.
        logger.atWarning().withCause(e).log(
            "Skycache: CreateReaderSession failed; falling back to local evaluation.");
        this.activeSessionId = null;
        this.readChannel = null;
        return Optional.empty();
      }
      throw new AbruptExitException(
          DetailedExitCode.of(
              FailureDetail.newBuilder()
                  .setMessage("Skycache session negotiation failed: " + e.getMessage())
                  .setRemoteAnalysisCaching(
                      RemoteAnalysisCaching.newBuilder()
                          .setCode(RemoteAnalysisCaching.Code.UPLOAD_FAILED))
                  .build()),
          e);
    }

    return Optional.empty();
  }

  private record UploadResolution(long headEvaluatingVersion, LongVersionGetter versionGetter) {}

  private UploadResolution resolveUploadSession(
      String writeTarget,
      AuthAndTLSOptions authOpts,
      @Nullable CallCredentials callCredentials,
      String instanceName,
      long deadlineMillis,
      GitWorkspaceTracker tracker,
      ImmutableSet<PathFragment> trackedSymlinks,
      ImmutableSet<String> overriddenRepoNames,
      boolean allowDirtyUpload)
      throws IOException, AbruptExitException {
    GitWorkspaceTracker.UploadHistory history = tracker.captureUploadHistory(trackedSymlinks);
    if (history == null) {
      throw new AbruptExitException(
          DetailedExitCode.of(
              FailureDetail.newBuilder()
                  .setMessage("Skycache UPLOAD requires a valid Git workspace.")
                  .setRemoteAnalysisCaching(
                      RemoteAnalysisCaching.newBuilder()
                          .setCode(RemoteAnalysisCaching.Code.UPLOAD_FAILED))
                  .build()));
    }
    if (history.isDirty() && !allowDirtyUpload) {
      throw new AbruptExitException(
          DetailedExitCode.of(
              FailureDetail.newBuilder()
                  .setMessage(
                      "Skycache UPLOAD requires a clean Git working tree (pass"
                          + " --experimental_skycache_allow_dirty_upload for testing).")
                  .setRemoteAnalysisCaching(
                      RemoteAnalysisCaching.newBuilder()
                          .setCode(RemoteAnalysisCaching.Code.UPLOAD_FAILED))
                  .build()));
    }

    ManagedChannel channel = getOrCreateChannel(writeTarget, authOpts);
    this.writeChannel = channel;
    AnalysisCacheServiceGrpc.AnalysisCacheServiceBlockingStub stub =
        configureBlockingStub(AnalysisCacheServiceGrpc.newBlockingStub(channel), callCredentials);

    ResolveUploadVersionResponse resp =
        stub.withDeadlineAfter(deadlineMillis, MILLISECONDS)
            .resolveUploadVersion(
                ResolveUploadVersionRequest.newBuilder()
                    .setInstanceName(instanceName)
                    .setHeadCommitSha(history.headCommitSha())
                    .addAllCommits(history.commitsOldestFirst())
                    .addAllLookupCommitShas(history.recentCommitShas())
                    .build());

    this.activeUploadCommitSha = history.headCommitSha();
    GitLongVersionGetter versionGetter =
        new GitLongVersionGetter(
            workspacePath,
            externalReposDir,
            resp.getHeadEvaluatingVersion(),
            history,
            resp.getCommitVersionsMap(),
            overriddenRepoNames);
    return new UploadResolution(resp.getHeadEvaluatingVersion(), versionGetter);
  }

  @Override
  public void configure(
      OptionsProvider optionsProvider,
      RemoteAnalysisCacheMode mode,
      @Nullable ClientId clientId,
      String buildId,
      @Nullable String originatingUser)
      throws AbruptExitException {
    if (!hasRemoteServiceConfigured(optionsProvider)) {
      this.remoteConfigured = false;
      return;
    }

    RemoteAnalysisCachingServicesOptions svcOpts =
        optionsProvider.getOptions(RemoteAnalysisCachingServicesOptions.class);
    SkycacheClientOptions clientOpts = optionsProvider.getOptions(SkycacheClientOptions.class);
    AuthAndTLSOptions authOpts = optionsProvider.getOptions(AuthAndTLSOptions.class);

    this.keepServicesOn = svcOpts != null && svcOpts.getKeepServicesOnForTesting();
    String readTarget = svcOpts != null ? nullToEmpty(svcOpts.getAnalysisCacheService()) : "";
    String writeTarget =
        svcOpts != null && !nullToEmpty(svcOpts.getRemoteAnalysisWriteProxy()).isEmpty()
            ? svcOpts.getRemoteAnalysisWriteProxy()
            : readTarget;
    String instanceName = resolveInstanceName(optionsProvider, clientOpts);

    Duration deadline = svcOpts != null ? svcOpts.getDeadline() : Duration.ofSeconds(12);
    Duration getLinger =
        clientOpts != null ? clientOpts.getGetLinger() : Duration.ofMillis(25);
    Duration putLinger =
        clientOpts != null ? clientOpts.getPutLinger() : Duration.ofMillis(50);
    int maxBatchSize = svcOpts != null ? svcOpts.getMaxBatchSize() : 4095;
    int readerMaxBatchSize = svcOpts != null ? svcOpts.getReaderMaxBatchSize() : 1024;
    int maxBatchBytes = clientOpts != null ? clientOpts.getMaxBatchBytes() : 16 * 1024 * 1024;
    int maxWriteConcurrency = svcOpts != null ? svcOpts.getMaxWriteConcurrency() : 16;
    int maxInFlightReads = svcOpts != null ? svcOpts.getMaxInFlightReadRequests() : 500_000;
    int cpuConcurrency = svcOpts != null ? svcOpts.getCpuConcurrency() : 0;
    int workerThreads =
        cpuConcurrency > 0 ? cpuConcurrency : Math.max(2, Runtime.getRuntime().availableProcessors());

    this.remoteConfigured = true;
    this.channelStateAdvisor = new SkycacheChannelStateAdvisor(maxInFlightReads);
    this.lingerScheduler =
        Executors.newScheduledThreadPool(
            2,
            r -> {
              Thread t = new Thread(r, "skycache-batch-linger");
              t.setDaemon(true);
              return t;
            });
    this.commandExecutor =
        new SafeExecutorOwner(
            Executors.newFixedThreadPool(
                workerThreads,
                r -> {
                  Thread t = new Thread(r, "skycache-worker");
                  t.setDaemon(true);
                  return t;
                }));

    CallCredentials callCredentials = resolveCallCredentials();
    this.metadataParams =
        (svcOpts == null || svcOpts.getAnalysisCacheEnableMetadataQueries())
            ? new SkycacheMetadataParamsImpl()
            : null;

    BatchingValueGetQueue getQueue = null;
    BatchingPutQueue putQueue = null;

    try {
      if (mode.isRetrievalEnabled() && !readTarget.isEmpty() && activeSessionId != null) {
        ManagedChannel rChan =
            this.readChannel != null ? this.readChannel : getOrCreateChannel(readTarget, authOpts);
        this.readChannel = rChan;

        SkycacheValueServiceGrpc.SkycacheValueServiceStub valReadStub =
            configureAsyncStub(SkycacheValueServiceGrpc.newStub(rChan), callCredentials);
        getQueue =
            new BatchingValueGetQueue(
                valReadStub,
                instanceName,
                readerMaxBatchSize,
                getLinger,
                deadline,
                lingerScheduler,
                channelStateAdvisor);

        AnalysisCacheServiceGrpc.AnalysisCacheServiceStub acAsyncStub =
            configureAsyncStub(AnalysisCacheServiceGrpc.newStub(rChan), callCredentials);
        AnalysisCacheServiceGrpc.AnalysisCacheServiceBlockingStub acBlockingStub =
            configureBlockingStub(AnalysisCacheServiceGrpc.newBlockingStub(rChan), callCredentials);

        BatchingAnalysisLookupQueue valueLookupQueue =
            new BatchingAnalysisLookupQueue(
                acAsyncStub,
                instanceName,
                activeSessionId,
                /* existenceOnly= */ false,
                readerMaxBatchSize,
                getLinger,
                deadline,
                lingerScheduler,
                channelStateAdvisor);
        BatchingAnalysisLookupQueue validityLookupQueue =
            new BatchingAnalysisLookupQueue(
                acAsyncStub,
                instanceName,
                activeSessionId,
                /* existenceOnly= */ true,
                readerMaxBatchSize,
                getLinger,
                deadline,
                lingerScheduler,
                channelStateAdvisor);

        SkycacheMetadataParamsImpl paramsRef = this.metadataParams;
        this.analysisCacheClient =
            new GrpcAnalysisCacheClient(
                acBlockingStub,
                instanceName,
                deadline,
                () -> paramsRef != null ? paramsRef.getTargets() : ImmutableList.of(),
                valueLookupQueue,
                validityLookupQueue);
      } else {
        this.analysisCacheClient = null;
      }

      if (mode.serializesValues() && !writeTarget.isEmpty()) {
        ManagedChannel wChan =
            this.writeChannel != null
                ? this.writeChannel
                : getOrCreateChannel(writeTarget, authOpts);
        this.writeChannel = wChan;

        SkycacheValueServiceGrpc.SkycacheValueServiceStub valWriteStub =
            configureAsyncStub(SkycacheValueServiceGrpc.newStub(wChan), callCredentials);
        putQueue =
            new BatchingPutQueue(
                valWriteStub,
                instanceName,
                maxBatchSize,
                maxBatchBytes,
                maxWriteConcurrency,
                putLinger,
                deadline,
                lingerScheduler);

        AnalysisCacheServiceGrpc.AnalysisCacheServiceBlockingStub metaWriteStub =
            configureBlockingStub(AnalysisCacheServiceGrpc.newBlockingStub(wChan), callCredentials);
        this.metadataWriter =
            new GrpcMetadataWriter(metaWriteStub, instanceName, activeUploadCommitSha, deadline);
      } else {
        this.metadataWriter = null;
      }

      this.fingerprintValueStore =
          (getQueue != null || putQueue != null)
              ? new GrpcFingerprintValueStore(getQueue, putQueue)
              : null;
    } catch (IOException e) {
      if (mode.isRetrievalEnabled() && !mode.serializesValues()) {
        logger.atWarning().withCause(e).log(
            "Skycache: failed to initialize gRPC channels; falling back to local evaluation.");
        this.analysisCacheClient = null;
        this.fingerprintValueStore = null;
        return;
      }
      throw new AbruptExitException(
          DetailedExitCode.of(
              FailureDetail.newBuilder()
                  .setMessage("Failed to initialize Skycache gRPC channel: " + e.getMessage())
                  .setRemoteAnalysisCaching(
                      RemoteAnalysisCaching.newBuilder()
                          .setCode(RemoteAnalysisCaching.Code.UPLOAD_FAILED))
                  .build()),
          e);
    }
  }

  @Override
  @Nullable
  public ListenableFuture<? extends FingerprintValueStore> getFingerprintValueStore() {
    if (!remoteConfigured) {
      return IN_MEMORY_STORE;
    }
    return fingerprintValueStore != null ? immediateFuture(fingerprintValueStore) : null;
  }

  @Override
  @Nullable
  public ListenableFuture<? extends RemoteAnalysisCacheClient> getAnalysisCacheClient() {
    if (!remoteConfigured) {
      return null;
    }
    return analysisCacheClient != null ? immediateFuture(analysisCacheClient) : null;
  }

  @Override
  @Nullable
  public ListenableFuture<? extends RemoteAnalysisMetadataWriter> getMetadataWriter() {
    if (!remoteConfigured) {
      return null;
    }
    return metadataWriter != null ? immediateFuture(metadataWriter) : null;
  }

  @Override
  public SafeExecutor getCommandExecutor() {
    if (!remoteConfigured || commandExecutor == null) {
      return FALLBACK_EXECUTOR;
    }
    return commandExecutor;
  }

  @Override
  public SkycacheChannelStateAdvisor getChannelStateAdvisor() {
    return remoteConfigured ? channelStateAdvisor : SkycacheChannelStateAdvisor.DISABLED;
  }

  @Override
  @Nullable
  public SkycacheMetadataParams getSkycacheMetadataParams() {
    return remoteConfigured ? metadataParams : null;
  }

  long getShedReads() {
    GrpcAnalysisCacheClient client = this.analysisCacheClient;
    return client != null ? client.getShedReads() : 0L;
  }

  @Override
  public void resetCommandState() {
    if (keepServicesOn) {
      return;
    }
    GrpcFingerprintValueStore store = this.fingerprintValueStore;
    if (store != null) {
      store.shutdown();
    }
    GrpcAnalysisCacheClient client = this.analysisCacheClient;
    if (client != null) {
      client.shutdown();
    }
    ScheduledExecutorService sched = this.lingerScheduler;
    if (sched != null) {
      sched.shutdownNow();
    }
    SafeExecutorOwner exec = this.commandExecutor;
    if (exec != null) {
      exec.shutdownNow();
      exec.awaitTermination(Duration.ofSeconds(5));
    }
    this.fingerprintValueStore = null;
    this.analysisCacheClient = null;
    this.metadataWriter = null;
    this.metadataParams = null;
    this.lingerScheduler = null;
    this.commandExecutor = null;
    this.activeSessionId = null;
    this.activeUploadCommitSha = "";
    this.channelStateAdvisor = SkycacheChannelStateAdvisor.DISABLED;
    this.remoteConfigured = false;
  }

  @Override
  public void blazeShutdown() {
    resetCommandState();
    for (ManagedChannel channel : channelPool.values()) {
      channel.shutdown();
      try {
        if (!channel.awaitTermination(3, SECONDS)) {
          channel.shutdownNow();
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        channel.shutdownNow();
      }
    }
    channelPool.clear();
  }

  private boolean hasRemoteServiceConfigured(OptionsProvider optionsProvider) {
    RemoteAnalysisCachingServicesOptions svcOpts =
        optionsProvider.getOptions(RemoteAnalysisCachingServicesOptions.class);
    if (svcOpts == null) {
      return false;
    }
    return !nullToEmpty(svcOpts.getAnalysisCacheService()).isEmpty()
        || !nullToEmpty(svcOpts.getRemoteAnalysisWriteProxy()).isEmpty();
  }

  private ManagedChannel getOrCreateChannel(String target, @Nullable AuthAndTLSOptions authOpts)
      throws IOException {
    AuthAndTLSOptions effectiveAuth = authOpts;
    if (effectiveAuth == null) {
      throw new IOException("AuthAndTLSOptions missing while initializing Skycache gRPC channel");
    }
    ChannelKey key =
        new ChannelKey(
            target,
            effectiveAuth.getTlsCertificate(),
            effectiveAuth.getTlsClientCertificate(),
            effectiveAuth.getTlsClientKey(),
            effectiveAuth.getTlsAuthorityOverride());
    ManagedChannel existing = channelPool.get(key);
    if (existing != null && !existing.isShutdown() && !existing.isTerminated()) {
      return existing;
    }
    ManagedChannel created =
        GoogleAuthUtils.newChannel(
            /* executor= */ null,
            target,
            /* proxy= */ null,
            effectiveAuth,
            /* interceptors= */ null,
            /* serviceConfig= */ null);
    ManagedChannel raced = channelPool.putIfAbsent(key, created);
    if (raced != null && !raced.isShutdown() && !raced.isTerminated()) {
      created.shutdown();
      return raced;
    }
    return created;
  }

  @Nullable
  private CallCredentials resolveCallCredentials() {
    Credentials creds = this.credentials;
    if (creds == null) {
      return null;
    }
    CallCredentialsProvider provider = GoogleAuthUtils.newCallCredentialsProvider(creds);
    return provider.getCallCredentials();
  }

  private static <T extends io.grpc.stub.AbstractStub<T>> T configureAsyncStub(
      T stub, @Nullable CallCredentials callCredentials) {
    T configured = stub.withMaxOutboundMessageSize(MAX_OUTBOUND_MESSAGE_BYTES);
    return callCredentials != null ? configured.withCallCredentials(callCredentials) : configured;
  }

  private static <T extends io.grpc.stub.AbstractStub<T>> T configureBlockingStub(
      T stub, @Nullable CallCredentials callCredentials) {
    T configured = stub.withMaxOutboundMessageSize(MAX_OUTBOUND_MESSAGE_BYTES);
    return callCredentials != null ? configured.withCallCredentials(callCredentials) : configured;
  }

  private static String resolveInstanceName(
      OptionsProvider optionsProvider, @Nullable SkycacheClientOptions clientOpts) {
    if (clientOpts != null && !nullToEmpty(clientOpts.getInstanceName()).isEmpty()) {
      return clientOpts.getInstanceName();
    }
    RemoteOptions remoteOpts = optionsProvider.getOptions(RemoteOptions.class);
    return remoteOpts != null ? nullToEmpty(remoteOpts.getRemoteInstanceName()) : "";
  }

  private static ImmutableSet<PathFragment> parseTrackedSymlinks(
      @Nullable SkycacheClientOptions clientOpts) {
    if (clientOpts == null || clientOpts.getTrackedExternalSymlinks() == null) {
      return ImmutableSet.of();
    }
    ImmutableSet.Builder<PathFragment> b = ImmutableSet.builder();
    for (String raw : clientOpts.getTrackedExternalSymlinks()) {
      if (raw != null && !raw.isEmpty()) {
        b.add(PathFragment.create(raw));
      }
    }
    return b.build();
  }

  private static ImmutableSet<String> extractOverriddenRepoNames(
      List<RepositoryOverride> overrides) {
    ImmutableSet.Builder<String> b = ImmutableSet.builder();
    for (RepositoryOverride ov : overrides) {
      String name = ov.repositoryName();
      if (!name.isEmpty()) {
        b.add(name);
      }
    }
    return b.build();
  }
}

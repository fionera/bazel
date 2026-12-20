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

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.skycache.proto.AnalysisCacheServiceGrpc;
import com.google.devtools.build.lib.skycache.proto.LookupTopLevelTargetsRequest;
import com.google.devtools.build.lib.skycache.proto.LookupTopLevelTargetsResponse;
import com.google.devtools.build.lib.skyframe.serialization.analysis.LookupResult;
import com.google.devtools.build.lib.skyframe.serialization.analysis.LookupTopLevelTargetsResult;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisCacheClient;
import com.google.devtools.build.lib.skyframe.serialization.analysis.proto.TopLevelTargetsMatchStatus;
import com.google.protobuf.ByteString;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicReference;

/** gRPC client implementing {@link RemoteAnalysisCacheClient} against {@code AnalysisCacheService}. */
final class GrpcAnalysisCacheClient
    implements RemoteAnalysisCacheClient.ValidityCheckingClient {
  private final AnalysisCacheServiceGrpc.AnalysisCacheServiceBlockingStub blockingStub;
  private final String instanceName;
  private final long deadlineMillis;
  private final Supplier<Collection<String>> targetsSupplier;
  private final BatchingAnalysisLookupQueue valueQueue;
  private final BatchingAnalysisLookupQueue validityQueue;
  private final ConcurrentHashMap<TopLevelTargetsCacheKey, LookupTopLevelTargetsResult>
      metadataCache = new ConcurrentHashMap<>();
  private final AtomicReference<TopLevelTargetsMatchStatus> matchStatus =
      new AtomicReference<>(TopLevelTargetsMatchStatus.MATCH_STATUS_UNSPECIFIED);

  GrpcAnalysisCacheClient(
      AnalysisCacheServiceGrpc.AnalysisCacheServiceBlockingStub blockingStub,
      String instanceName,
      Duration deadline,
      Supplier<Collection<String>> targetsSupplier,
      BatchingAnalysisLookupQueue valueQueue,
      BatchingAnalysisLookupQueue validityQueue) {
    this.blockingStub = blockingStub;
    this.instanceName = instanceName;
    this.deadlineMillis = Math.max(1000L, deadline.toMillis());
    this.targetsSupplier = targetsSupplier;
    this.valueQueue = valueQueue;
    this.validityQueue = validityQueue;
  }

  @Override
  public ListenableFuture<LookupResult> lookup(ByteString key) {
    return valueQueue.enqueueValueLookup(key);
  }

  @Override
  public ListenableFuture<Boolean> isKeyValid(ByteString key) {
    return validityQueue.enqueueValidityLookup(key);
  }

  @Override
  public LookupTopLevelTargetsResult lookupTopLevelTargets(
      long evaluatingVersion,
      String configurationHash,
      boolean useFakeStampData,
      String bazelVersion) {
    TopLevelTargetsCacheKey cacheKey =
        new TopLevelTargetsCacheKey(
            evaluatingVersion, configurationHash, useFakeStampData, bazelVersion);
    return metadataCache.computeIfAbsent(
        cacheKey,
        k -> {
          try {
            LookupTopLevelTargetsResponse resp =
                blockingStub
                    .withDeadlineAfter(deadlineMillis, MILLISECONDS)
                    .lookupTopLevelTargets(
                        LookupTopLevelTargetsRequest.newBuilder()
                            .setInstanceName(instanceName)
                            .setEvaluatingVersion(k.evaluatingVersion())
                            .setConfigurationHash(k.configurationHash())
                            .setUseFakeStampData(k.useFakeStampData())
                            .setBazelVersion(k.blazeVersion())
                            .addAllTargets(targetsSupplier.get())
                            .build());
            TopLevelTargetsMatchStatus status =
                TopLevelTargetsMatchStatus.forNumber(resp.getStatus());
            if (status == null) {
              status = TopLevelTargetsMatchStatus.MATCH_STATUS_UNSPECIFIED;
            }
            matchStatus.compareAndSet(TopLevelTargetsMatchStatus.MATCH_STATUS_UNSPECIFIED, status);
            return new LookupTopLevelTargetsResult(status, resp.getStatusMessage());
          } catch (StatusRuntimeException e) {
            matchStatus.compareAndSet(
                TopLevelTargetsMatchStatus.MATCH_STATUS_UNSPECIFIED,
                TopLevelTargetsMatchStatus.MATCH_STATUS_FAILURE);
            return new LookupTopLevelTargetsResult(
                TopLevelTargetsMatchStatus.MATCH_STATUS_FAILURE,
                "Metadata lookup failed: " + e.getStatus());
          }
        });
  }

  @Override
  public void bailOutDueToMissingFingerprint() {
    matchStatus.set(TopLevelTargetsMatchStatus.MATCH_STATUS_MISSING_FINGERPRINT);
  }

  long getShedReads() {
    return valueQueue.shedReads.get() + validityQueue.shedReads.get();
  }

  void shutdown() {
    valueQueue.shutdown();
    validityQueue.shutdown();
  }

  @Override
  public Stats getStats() {
    return new Stats(
        valueQueue.bytesSent.get() + validityQueue.bytesSent.get(),
        valueQueue.bytesReceived.get() + validityQueue.bytesReceived.get(),
        valueQueue.requestsSent.get() + validityQueue.requestsSent.get(),
        valueQueue.batches.get() + validityQueue.batches.get(),
        valueQueue.latencyMicros.getBuckets(),
        valueQueue.batchLatencyMicros.getBuckets(),
        matchStatus.get());
  }
}

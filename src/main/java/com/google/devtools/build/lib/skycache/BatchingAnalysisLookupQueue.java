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
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.skycache.proto.AnalysisCacheServiceGrpc;
import com.google.devtools.build.lib.skycache.proto.LookupEntry;
import com.google.devtools.build.lib.skycache.proto.LookupRequest;
import com.google.devtools.build.lib.skycache.proto.LookupResponse;
import com.google.devtools.build.lib.skyframe.serialization.analysis.LookupResult;
import com.google.devtools.build.lib.skyframe.serialization.analysis.SkycacheChannelStateAdvisor;
import com.google.devtools.build.lib.skyframe.serialization.analysis.proto.MissReason;
import com.google.devtools.build.lib.util.DecimalBucketer;
import com.google.protobuf.ByteString;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Linger-based deduplicating batch queue for {@code AnalysisCacheService.Lookup}.
 *
 * <p>Supports both full SkyValue retrieval ({@code existenceOnly = false}) and lightweight
 * invalidation checks ({@code existenceOnly = true}) without transferring value bytes.
 */
final class BatchingAnalysisLookupQueue {
  private record PendingLookup(
      SettableFuture<LookupResult> valueFuture,
      SettableFuture<Boolean> validityFuture,
      long enqueuedNanos) {}

  private final AnalysisCacheServiceGrpc.AnalysisCacheServiceStub stub;
  private final String instanceName;
  private final String sessionId;
  private final boolean existenceOnly;
  private final int maxBatchSize;
  private final long lingerMillis;
  private final long deadlineMillis;
  private final ScheduledExecutorService scheduler;
  private final SkycacheChannelStateAdvisor channelStateAdvisor;

  private final Object lock = new Object();
  private LinkedHashMap<ByteString, List<PendingLookup>> pending = new LinkedHashMap<>();
  private ScheduledFuture<?> lingerTask;
  private final AtomicBoolean closed = new AtomicBoolean(false);

  final AtomicLong bytesSent = new AtomicLong();
  final AtomicLong bytesReceived = new AtomicLong();
  final AtomicLong requestsSent = new AtomicLong();
  final AtomicLong batches = new AtomicLong();
  final AtomicLong shedReads = new AtomicLong();
  final DecimalBucketer latencyMicros = new DecimalBucketer();
  final DecimalBucketer batchLatencyMicros = new DecimalBucketer();

  BatchingAnalysisLookupQueue(
      AnalysisCacheServiceGrpc.AnalysisCacheServiceStub stub,
      String instanceName,
      String sessionId,
      boolean existenceOnly,
      int maxBatchSize,
      Duration linger,
      Duration deadline,
      ScheduledExecutorService scheduler,
      SkycacheChannelStateAdvisor channelStateAdvisor) {
    this.stub = stub;
    this.instanceName = instanceName;
    this.sessionId = sessionId;
    this.existenceOnly = existenceOnly;
    this.maxBatchSize = Math.max(1, maxBatchSize);
    this.lingerMillis = Math.max(0L, linger.toMillis());
    this.deadlineMillis = Math.max(1000L, deadline.toMillis());
    this.scheduler = scheduler;
    this.channelStateAdvisor = channelStateAdvisor;
  }

  ListenableFuture<LookupResult> enqueueValueLookup(ByteString key) {
    if (closed.get()) {
      return Futures.immediateFuture(new LookupResult(null, MissReason.MISS_REASON_INFRA_FAILURE));
    }
    if (!existenceOnly && channelStateAdvisor.isSaturated()) {
      shedReads.incrementAndGet();
      return Futures.immediateFuture(
          new LookupResult(null, MissReason.MISS_REASON_CACHE_SATURATED));
    }
    SettableFuture<LookupResult> future = SettableFuture.create();
    enqueueInternal(key, new PendingLookup(future, /* validityFuture= */ null, System.nanoTime()));
    return future;
  }

  ListenableFuture<Boolean> enqueueValidityLookup(ByteString key) {
    if (closed.get()) {
      return Futures.immediateFuture(Boolean.FALSE);
    }
    SettableFuture<Boolean> future = SettableFuture.create();
    enqueueInternal(key, new PendingLookup(/* valueFuture= */ null, future, System.nanoTime()));
    return future;
  }

  private void enqueueInternal(ByteString key, PendingLookup item) {
    Map<ByteString, List<PendingLookup>> batchToDispatch = null;
    synchronized (lock) {
      if (closed.get()) {
        failItem(item, MissReason.MISS_REASON_INFRA_FAILURE);
        return;
      }
      pending.computeIfAbsent(key, ignored -> new ArrayList<>(1)).add(item);
      if (pending.size() >= maxBatchSize) {
        batchToDispatch = takeOneBatchLocked();
      } else if (lingerTask == null) {
        if (lingerMillis == 0L) {
          batchToDispatch = takeOneBatchLocked();
        } else {
          lingerTask = scheduler.schedule(this::flushOneBatch, lingerMillis, MILLISECONDS);
        }
      }
    }
    if (batchToDispatch != null) {
      dispatch(batchToDispatch);
    }
  }

  void flushOneBatch() {
    Map<ByteString, List<PendingLookup>> batch;
    synchronized (lock) {
      lingerTask = null;
      batch = takeOneBatchLocked();
      if (!pending.isEmpty() && lingerTask == null && !closed.get()) {
        lingerTask = scheduler.schedule(this::flushOneBatch, lingerMillis, MILLISECONDS);
      }
    }
    if (batch != null) {
      dispatch(batch);
    }
  }

  void shutdown() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    Map<ByteString, List<PendingLookup>> remaining;
    synchronized (lock) {
      if (lingerTask != null) {
        lingerTask.cancel(false);
        lingerTask = null;
      }
      remaining = pending;
      pending = new LinkedHashMap<>();
    }
    for (List<PendingLookup> items : remaining.values()) {
      for (PendingLookup item : items) {
        failItem(item, MissReason.MISS_REASON_INFRA_FAILURE);
      }
    }
  }

  private Map<ByteString, List<PendingLookup>> takeOneBatchLocked() {
    if (pending.isEmpty()) {
      return null;
    }
    if (lingerTask != null) {
      lingerTask.cancel(false);
      lingerTask = null;
    }
    if (pending.size() <= maxBatchSize) {
      Map<ByteString, List<PendingLookup>> batch = pending;
      pending = new LinkedHashMap<>();
      return batch;
    }
    LinkedHashMap<ByteString, List<PendingLookup>> batch = new LinkedHashMap<>(maxBatchSize);
    var it = pending.entrySet().iterator();
    while (it.hasNext() && batch.size() < maxBatchSize) {
      var entry = it.next();
      batch.put(entry.getKey(), entry.getValue());
      it.remove();
    }
    return batch;
  }

  private void dispatch(Map<ByteString, List<PendingLookup>> batch) {
    LookupRequest.Builder req =
        LookupRequest.newBuilder()
            .setInstanceName(instanceName)
            .setSessionId(sessionId)
            .setExistenceOnly(existenceOnly);
    long sentBytes = 0;
    for (ByteString key : batch.keySet()) {
      req.addKeys(key);
      sentBytes += key.size();
    }
    bytesSent.addAndGet(sentBytes);
    requestsSent.addAndGet(batch.size());
    batches.incrementAndGet();

    int batchSize = batch.size();
    for (int i = 0; i < batchSize; i++) {
      channelStateAdvisor.incrementInFlightRequests();
    }
    long rpcStartNanos = System.nanoTime();

    stub.withDeadlineAfter(deadlineMillis, MILLISECONDS)
        .lookup(
            req.build(),
            new StreamObserver<LookupResponse>() {
              private LookupResponse response;

              @Override
              public void onNext(LookupResponse value) {
                this.response = value;
              }

              @Override
              public void onError(Throwable t) {
                channelStateAdvisor.decrementInFlightRequests(batchSize);
                long now = System.nanoTime();
                batchLatencyMicros.add(Math.max(0L, NANOSECONDS.toMicros(now - rpcStartNanos)));
                for (List<PendingLookup> waiters : batch.values()) {
                  for (PendingLookup waiter : waiters) {
                    latencyMicros.add(
                        Math.max(0L, NANOSECONDS.toMicros(now - waiter.enqueuedNanos())));
                    failItem(waiter, MissReason.MISS_REASON_INFRA_FAILURE);
                  }
                }
              }

              @Override
              public void onCompleted() {
                channelStateAdvisor.decrementInFlightRequests(batchSize);
                long now = System.nanoTime();
                batchLatencyMicros.add(Math.max(0L, NANOSECONDS.toMicros(now - rpcStartNanos)));

                Map<ByteString, LookupEntry> entries = new HashMap<>();
                if (response != null) {
                  for (LookupEntry entry : response.getEntriesList()) {
                    bytesReceived.addAndGet(
                        entry.getValue().size() + entry.getInvalidationFingerprint().size());
                    entries.put(entry.getKey(), entry);
                  }
                }

                for (Map.Entry<ByteString, List<PendingLookup>> e : batch.entrySet()) {
                  LookupEntry entry = entries.get(e.getKey());
                  for (PendingLookup waiter : e.getValue()) {
                    latencyMicros.add(
                        Math.max(0L, NANOSECONDS.toMicros(now - waiter.enqueuedNanos())));
                    if (waiter.validityFuture() != null) {
                      waiter.validityFuture().set(entry != null && entry.getHit());
                      continue;
                    }
                    if (entry == null) {
                      waiter
                          .valueFuture()
                          .set(new LookupResult(null, MissReason.MISS_REASON_SKYVALUE_MISS));
                    } else if (entry.getHit() && !entry.getValue().isEmpty()) {
                      ByteString invFp =
                          entry.getInvalidationFingerprint().isEmpty()
                              ? null
                              : entry.getInvalidationFingerprint();
                      waiter
                          .valueFuture()
                          .set(
                              new LookupResult(
                                  entry.getValue(), invFp, MissReason.MISS_REASON_UNSPECIFIED));
                    } else {
                      MissReason reason = MissReason.forNumber(entry.getMissReason());
                      if (reason == null || reason == MissReason.MISS_REASON_UNSPECIFIED) {
                        reason = MissReason.MISS_REASON_SKYVALUE_MISS;
                      }
                      waiter.valueFuture().set(new LookupResult(null, reason));
                    }
                  }
                }
              }
            });
  }

  private static void failItem(PendingLookup item, MissReason reason) {
    if (item.valueFuture() != null) {
      item.valueFuture().set(new LookupResult(null, reason));
    }
    if (item.validityFuture() != null) {
      item.validityFuture().set(Boolean.FALSE);
    }
  }
}

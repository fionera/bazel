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

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.skycache.proto.BatchGetRequest;
import com.google.devtools.build.lib.skycache.proto.BatchGetResponse;
import com.google.devtools.build.lib.skycache.proto.KeyValueEntry;
import com.google.devtools.build.lib.skycache.proto.SkycacheValueServiceGrpc;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueStore.MissingFingerprintValueException;
import com.google.devtools.build.lib.skyframe.serialization.KeyBytesProvider;
import com.google.devtools.build.lib.skyframe.serialization.analysis.SkycacheChannelStateAdvisor;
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
 * Linger-based deduplicating batch queue for {@code SkycacheValueService.BatchGet}.
 *
 * <p>Takes exactly one batch per flush call so concurrent arrivals accumulate cleanly into full
 * batches during closed-loop Skyframe pointer chasing.
 */
final class BatchingValueGetQueue {
  private record PendingGet(
      KeyBytesProvider keyProvider, SettableFuture<byte[]> future, long enqueuedNanos) {}

  private final SkycacheValueServiceGrpc.SkycacheValueServiceStub stub;
  private final String instanceName;
  private final int maxBatchSize;
  private final long lingerMillis;
  private final long deadlineMillis;
  private final ScheduledExecutorService scheduler;
  private final SkycacheChannelStateAdvisor channelStateAdvisor;

  private final Object lock = new Object();
  private LinkedHashMap<ByteString, List<PendingGet>> pending = new LinkedHashMap<>();
  private ScheduledFuture<?> lingerTask;
  private final AtomicBoolean closed = new AtomicBoolean(false);

  final AtomicLong valueBytesReceived = new AtomicLong();
  final AtomicLong keyBytesSent = new AtomicLong();
  final AtomicLong entriesFound = new AtomicLong();
  final AtomicLong entriesNotFound = new AtomicLong();
  final AtomicLong getBatches = new AtomicLong();
  final DecimalBucketer getLatencyMicros = new DecimalBucketer();
  final DecimalBucketer getBatchLatencyMicros = new DecimalBucketer();

  BatchingValueGetQueue(
      SkycacheValueServiceGrpc.SkycacheValueServiceStub stub,
      String instanceName,
      int maxBatchSize,
      Duration linger,
      Duration deadline,
      ScheduledExecutorService scheduler,
      SkycacheChannelStateAdvisor channelStateAdvisor) {
    this.stub = stub;
    this.instanceName = instanceName;
    this.maxBatchSize = Math.max(1, maxBatchSize);
    this.lingerMillis = Math.max(0L, linger.toMillis());
    this.deadlineMillis = Math.max(1000L, deadline.toMillis());
    this.scheduler = scheduler;
    this.channelStateAdvisor = channelStateAdvisor;
  }

  ListenableFuture<byte[]> enqueue(KeyBytesProvider keyProvider) {
    SettableFuture<byte[]> future = SettableFuture.create();
    if (closed.get()) {
      future.setException(new MissingFingerprintValueException(keyProvider));
      return future;
    }

    ByteString keyBytes = ByteString.copyFrom(keyProvider.toBytes());
    long now = System.nanoTime();
    Map<ByteString, List<PendingGet>> batchToDispatch = null;

    synchronized (lock) {
      if (closed.get()) {
        future.setException(new MissingFingerprintValueException(keyProvider));
        return future;
      }
      pending
          .computeIfAbsent(keyBytes, ignored -> new ArrayList<>(1))
          .add(new PendingGet(keyProvider, future, now));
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
    return future;
  }

  void flushOneBatch() {
    Map<ByteString, List<PendingGet>> batch;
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
    Map<ByteString, List<PendingGet>> remaining;
    synchronized (lock) {
      if (lingerTask != null) {
        lingerTask.cancel(false);
        lingerTask = null;
      }
      remaining = pending;
      pending = new LinkedHashMap<>();
    }
    for (List<PendingGet> waiters : remaining.values()) {
      for (PendingGet waiter : waiters) {
        waiter.future().setException(new MissingFingerprintValueException(waiter.keyProvider()));
      }
    }
  }

  private Map<ByteString, List<PendingGet>> takeOneBatchLocked() {
    if (pending.isEmpty()) {
      return null;
    }
    if (lingerTask != null) {
      lingerTask.cancel(false);
      lingerTask = null;
    }
    if (pending.size() <= maxBatchSize) {
      Map<ByteString, List<PendingGet>> batch = pending;
      pending = new LinkedHashMap<>();
      return batch;
    }
    LinkedHashMap<ByteString, List<PendingGet>> batch = new LinkedHashMap<>(maxBatchSize);
    var it = pending.entrySet().iterator();
    while (it.hasNext() && batch.size() < maxBatchSize) {
      var entry = it.next();
      batch.put(entry.getKey(), entry.getValue());
      it.remove();
    }
    return batch;
  }

  private void dispatch(Map<ByteString, List<PendingGet>> batch) {
    BatchGetRequest.Builder req = BatchGetRequest.newBuilder().setInstanceName(instanceName);
    long sentKeyBytes = 0;
    for (ByteString key : batch.keySet()) {
      req.addKeys(key);
      sentKeyBytes += key.size();
    }
    keyBytesSent.addAndGet(sentKeyBytes);
    getBatches.incrementAndGet();

    int batchSize = batch.size();
    for (int i = 0; i < batchSize; i++) {
      channelStateAdvisor.incrementInFlightRequests();
    }
    long rpcStartNanos = System.nanoTime();

    stub.withDeadlineAfter(deadlineMillis, MILLISECONDS)
        .batchGet(
            req.build(),
            new StreamObserver<BatchGetResponse>() {
              private BatchGetResponse response;

              @Override
              public void onNext(BatchGetResponse value) {
                this.response = value;
              }

              @Override
              public void onError(Throwable t) {
                channelStateAdvisor.decrementInFlightRequests(batchSize);
                long now = System.nanoTime();
                getBatchLatencyMicros.add(Math.max(0L, NANOSECONDS.toMicros(now - rpcStartNanos)));
                for (List<PendingGet> waiters : batch.values()) {
                  for (PendingGet waiter : waiters) {
                    entriesNotFound.incrementAndGet();
                    getLatencyMicros.add(
                        Math.max(0L, NANOSECONDS.toMicros(now - waiter.enqueuedNanos())));
                    waiter
                        .future()
                        .setException(new MissingFingerprintValueException(waiter.keyProvider(), t));
                  }
                }
              }

              @Override
              public void onCompleted() {
                channelStateAdvisor.decrementInFlightRequests(batchSize);
                long now = System.nanoTime();
                getBatchLatencyMicros.add(Math.max(0L, NANOSECONDS.toMicros(now - rpcStartNanos)));

                Map<ByteString, byte[]> found = new HashMap<>();
                if (response != null) {
                  for (KeyValueEntry entry : response.getEntriesList()) {
                    byte[] val = entry.getValue().toByteArray();
                    valueBytesReceived.addAndGet(val.length);
                    found.put(entry.getKey(), val);
                  }
                }

                for (Map.Entry<ByteString, List<PendingGet>> e : batch.entrySet()) {
                  byte[] val = found.get(e.getKey());
                  for (PendingGet waiter : e.getValue()) {
                    getLatencyMicros.add(
                        Math.max(0L, NANOSECONDS.toMicros(now - waiter.enqueuedNanos())));
                    if (val != null) {
                      entriesFound.incrementAndGet();
                      waiter.future().set(val);
                    } else {
                      entriesNotFound.incrementAndGet();
                      waiter
                          .future()
                          .setException(new MissingFingerprintValueException(waiter.keyProvider()));
                    }
                  }
                }
              }
            });
  }
}

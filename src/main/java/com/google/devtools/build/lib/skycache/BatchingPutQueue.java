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

import com.google.devtools.build.lib.skycache.proto.BatchPutRequest;
import com.google.devtools.build.lib.skycache.proto.BatchPutResponse;
import com.google.devtools.build.lib.skycache.proto.KeyValueEntry;
import com.google.devtools.build.lib.skycache.proto.SkycacheValueServiceGrpc;
import com.google.devtools.build.lib.skyframe.serialization.KeyBytesProvider;
import com.google.devtools.build.lib.skyframe.serialization.WriteStatus;
import com.google.devtools.build.lib.skyframe.serialization.WriteStatuses.SettableWriteStatus;
import com.google.devtools.build.lib.util.DecimalBucketer;
import com.google.protobuf.ByteString;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Linger-, count-, and byte-bounded deduplicating batch queue for {@code SkycacheValueService.BatchPut}. */
final class BatchingPutQueue {
  private static final class PendingPut {
    final ByteString value;
    final List<SettableWriteStatus> statuses = new ArrayList<>(1);
    final long firstEnqueuedNanos;

    PendingPut(ByteString value, SettableWriteStatus status, long now) {
      this.value = value;
      this.statuses.add(status);
      this.firstEnqueuedNanos = now;
    }
  }

  private final SkycacheValueServiceGrpc.SkycacheValueServiceStub stub;
  private final String instanceName;
  private final int maxBatchSize;
  private final int maxBatchBytes;
  private final long lingerMillis;
  private final long deadlineMillis;
  private final ScheduledExecutorService scheduler;
  private final Semaphore writePermits;

  private final Object lock = new Object();
  private LinkedHashMap<ByteString, PendingPut> pending = new LinkedHashMap<>();
  private int pendingBytes = 0;
  private ScheduledFuture<?> lingerTask;
  private final AtomicBoolean closed = new AtomicBoolean(false);

  final AtomicLong valueBytesSent = new AtomicLong();
  final AtomicLong keyBytesSent = new AtomicLong();
  final AtomicLong entriesWritten = new AtomicLong();
  final AtomicLong setBatches = new AtomicLong();
  final DecimalBucketer setLatencyMicros = new DecimalBucketer();
  final DecimalBucketer setBatchLatencyMicros = new DecimalBucketer();

  BatchingPutQueue(
      SkycacheValueServiceGrpc.SkycacheValueServiceStub stub,
      String instanceName,
      int maxBatchSize,
      int maxBatchBytes,
      int maxWriteConcurrency,
      Duration linger,
      Duration deadline,
      ScheduledExecutorService scheduler) {
    this.stub = stub;
    this.instanceName = instanceName;
    this.maxBatchSize = Math.max(1, maxBatchSize);
    this.maxBatchBytes = Math.max(1024, maxBatchBytes);
    this.lingerMillis = Math.max(0L, linger.toMillis());
    this.deadlineMillis = Math.max(1000L, deadline.toMillis());
    this.scheduler = scheduler;
    this.writePermits = new Semaphore(Math.max(1, maxWriteConcurrency));
  }

  WriteStatus enqueue(KeyBytesProvider keyProvider, byte[] serializedBytes) {
    SettableWriteStatus status = new SettableWriteStatus();
    if (closed.get()) {
      status.failWith(new IllegalStateException("Skycache BatchingPutQueue is shut down"));
      return status;
    }

    ByteString keyBytes = ByteString.copyFrom(keyProvider.toBytes());
    ByteString valBytes = ByteString.copyFrom(serializedBytes);
    int entryBytes = keyBytes.size() + valBytes.size();
    long now = System.nanoTime();
    Map<ByteString, PendingPut> batchToDispatch = null;

    synchronized (lock) {
      if (closed.get()) {
        status.failWith(new IllegalStateException("Skycache BatchingPutQueue is shut down"));
        return status;
      }
      if (!pending.isEmpty() && pendingBytes + entryBytes > maxBatchBytes) {
        batchToDispatch = takeBatchLocked();
      }
      PendingPut existing = pending.get(keyBytes);
      if (existing != null) {
        existing.statuses.add(status);
      } else {
        pending.put(keyBytes, new PendingPut(valBytes, status, now));
        pendingBytes += entryBytes;
      }
      if (batchToDispatch == null
          && (pending.size() >= maxBatchSize || pendingBytes >= maxBatchBytes)) {
        batchToDispatch = takeBatchLocked();
      } else if (lingerTask == null && !pending.isEmpty()) {
        if (lingerMillis == 0L) {
          batchToDispatch = takeBatchLocked();
        } else {
          lingerTask = scheduler.schedule(this::flush, lingerMillis, MILLISECONDS);
        }
      }
    }

    if (batchToDispatch != null) {
      dispatch(batchToDispatch);
    }
    return status;
  }

  void flush() {
    Map<ByteString, PendingPut> batch;
    synchronized (lock) {
      lingerTask = null;
      batch = takeBatchLocked();
    }
    if (batch != null) {
      dispatch(batch);
    }
  }

  void shutdown() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    flush();
  }

  private Map<ByteString, PendingPut> takeBatchLocked() {
    if (pending.isEmpty()) {
      return null;
    }
    if (lingerTask != null) {
      lingerTask.cancel(false);
      lingerTask = null;
    }
    Map<ByteString, PendingPut> batch = pending;
    pending = new LinkedHashMap<>();
    pendingBytes = 0;
    return batch;
  }

  private void dispatch(Map<ByteString, PendingPut> batch) {
    try {
      writePermits.acquire();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      for (PendingPut put : batch.values()) {
        for (SettableWriteStatus s : put.statuses) {
          s.failWith(e);
        }
      }
      return;
    }

    BatchPutRequest.Builder req = BatchPutRequest.newBuilder().setInstanceName(instanceName);
    long kBytes = 0;
    long vBytes = 0;
    for (Map.Entry<ByteString, PendingPut> e : batch.entrySet()) {
      req.addEntries(
          KeyValueEntry.newBuilder().setKey(e.getKey()).setValue(e.getValue().value).build());
      kBytes += e.getKey().size();
      vBytes += e.getValue().value.size();
    }
    keyBytesSent.addAndGet(kBytes);
    valueBytesSent.addAndGet(vBytes);
    entriesWritten.addAndGet(batch.size());
    setBatches.incrementAndGet();

    long rpcStartNanos = System.nanoTime();
    stub.withDeadlineAfter(deadlineMillis, MILLISECONDS)
        .batchPut(
            req.build(),
            new StreamObserver<BatchPutResponse>() {
              private BatchPutResponse response;

              @Override
              public void onNext(BatchPutResponse value) {
                this.response = value;
              }

              @Override
              public void onError(Throwable t) {
                writePermits.release();
                long now = System.nanoTime();
                setBatchLatencyMicros.add(Math.max(0L, NANOSECONDS.toMicros(now - rpcStartNanos)));
                for (PendingPut put : batch.values()) {
                  setLatencyMicros.add(
                      Math.max(0L, NANOSECONDS.toMicros(now - put.firstEnqueuedNanos)));
                  for (SettableWriteStatus s : put.statuses) {
                    s.failWith(t);
                  }
                }
              }

              @Override
              public void onCompleted() {
                writePermits.release();
                long now = System.nanoTime();
                setBatchLatencyMicros.add(Math.max(0L, NANOSECONDS.toMicros(now - rpcStartNanos)));
                boolean wasNovel = response == null || response.getStored() > 0;
                for (PendingPut put : batch.values()) {
                  setLatencyMicros.add(
                      Math.max(0L, NANOSECONDS.toMicros(now - put.firstEnqueuedNanos)));
                  for (SettableWriteStatus s : put.statuses) {
                    s.markSuccess(wasNovel);
                  }
                }
              }
            });
  }
}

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

import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueStore;
import com.google.devtools.build.lib.skyframe.serialization.KeyBytesProvider;
import com.google.devtools.build.lib.skyframe.serialization.WriteStatus;
import com.google.devtools.build.lib.skyframe.serialization.WriteStatuses;
import com.google.devtools.build.lib.util.Bucket;
import java.util.List;
import javax.annotation.Nullable;

/** gRPC-backed {@link FingerprintValueStore} delegating to batched get/put queues. */
final class GrpcFingerprintValueStore implements FingerprintValueStore {
  @Nullable private final BatchingValueGetQueue getQueue;
  @Nullable private final BatchingPutQueue putQueue;

  GrpcFingerprintValueStore(
      @Nullable BatchingValueGetQueue getQueue, @Nullable BatchingPutQueue putQueue) {
    this.getQueue = getQueue;
    this.putQueue = putQueue;
  }

  @Override
  public WriteStatus put(KeyBytesProvider fingerprint, byte[] serializedBytes) {
    if (putQueue == null) {
      return WriteStatuses.immediateFailedWriteStatus(
          new UnsupportedOperationException("Skycache write queue is not configured"));
    }
    return putQueue.enqueue(fingerprint, serializedBytes);
  }

  @Override
  public ListenableFuture<byte[]> get(KeyBytesProvider fingerprint) {
    if (getQueue == null) {
      return com.google.common.util.concurrent.Futures.immediateFailedFuture(
          new MissingFingerprintValueException(fingerprint));
    }
    return getQueue.enqueue(fingerprint);
  }

  @Override
  public void shutdown() {
    if (putQueue != null) {
      putQueue.shutdown();
    }
    if (getQueue != null) {
      getQueue.shutdown();
    }
  }

  @Override
  public Stats getStats() {
    return new Stats() {
      @Override
      public long valueBytesReceived() {
        return getQueue != null ? getQueue.valueBytesReceived.get() : 0;
      }

      @Override
      public long valueBytesSent() {
        return putQueue != null ? putQueue.valueBytesSent.get() : 0;
      }

      @Override
      public long keyBytesSent() {
        return (getQueue != null ? getQueue.keyBytesSent.get() : 0)
            + (putQueue != null ? putQueue.keyBytesSent.get() : 0);
      }

      @Override
      public long entriesWritten() {
        return putQueue != null ? putQueue.entriesWritten.get() : 0;
      }

      @Override
      public long entriesFound() {
        return getQueue != null ? getQueue.entriesFound.get() : 0;
      }

      @Override
      public long entriesNotFound() {
        return getQueue != null ? getQueue.entriesNotFound.get() : 0;
      }

      @Override
      public long getBatches() {
        return getQueue != null ? getQueue.getBatches.get() : 0;
      }

      @Override
      public long setBatches() {
        return putQueue != null ? putQueue.setBatches.get() : 0;
      }

      @Override
      public List<Bucket> getLatencyMicros() {
        return getQueue != null ? getQueue.getLatencyMicros.getBuckets() : List.of();
      }

      @Override
      public List<Bucket> setLatencyMicros() {
        return putQueue != null ? putQueue.setLatencyMicros.getBuckets() : List.of();
      }

      @Override
      public List<Bucket> getBatchLatencyMicros() {
        return getQueue != null ? getQueue.getBatchLatencyMicros.getBuckets() : List.of();
      }

      @Override
      public List<Bucket> setBatchLatencyMicros() {
        return putQueue != null ? putQueue.setBatchLatencyMicros.getBuckets() : List.of();
      }
    };
  }
}

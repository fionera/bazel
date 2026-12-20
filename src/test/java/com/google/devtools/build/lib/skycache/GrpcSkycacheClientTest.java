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

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.skycache.proto.AddTopLevelTargetsRequest;
import com.google.devtools.build.lib.skycache.proto.AddTopLevelTargetsResponse;
import com.google.devtools.build.lib.skycache.proto.AnalysisCacheServiceGrpc;
import com.google.devtools.build.lib.skycache.proto.BatchGetRequest;
import com.google.devtools.build.lib.skycache.proto.BatchGetResponse;
import com.google.devtools.build.lib.skycache.proto.BatchPutRequest;
import com.google.devtools.build.lib.skycache.proto.BatchPutResponse;
import com.google.devtools.build.lib.skycache.proto.KeyValueEntry;
import com.google.devtools.build.lib.skycache.proto.LookupEntry;
import com.google.devtools.build.lib.skycache.proto.LookupRequest;
import com.google.devtools.build.lib.skycache.proto.LookupResponse;
import com.google.devtools.build.lib.skycache.proto.LookupTopLevelTargetsRequest;
import com.google.devtools.build.lib.skycache.proto.LookupTopLevelTargetsResponse;
import com.google.devtools.build.lib.skycache.proto.SkycacheValueServiceGrpc;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueStore.MissingFingerprintValueException;
import com.google.devtools.build.lib.skyframe.serialization.StringKey;
import com.google.devtools.build.lib.skyframe.serialization.WriteStatus;
import com.google.devtools.build.lib.skyframe.serialization.analysis.LookupResult;
import com.google.devtools.build.lib.skyframe.serialization.analysis.LookupTopLevelTargetsResult;
import com.google.devtools.build.lib.skyframe.serialization.analysis.SkycacheChannelStateAdvisor;
import com.google.devtools.build.lib.skyframe.serialization.analysis.proto.MissReason;
import com.google.devtools.build.lib.skyframe.serialization.analysis.proto.TopLevelTargetsMatchStatus;
import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class GrpcSkycacheClientTest {
  private Server server;
  private ManagedChannel channel;
  private ScheduledExecutorService scheduler;

  private final Map<ByteString, ByteString> kvStore = new ConcurrentHashMap<>();
  private final AtomicInteger getRpcCount = new AtomicInteger();
  private final AtomicInteger putRpcCount = new AtomicInteger();
  private final AtomicInteger lookupRpcCount = new AtomicInteger();
  private final AtomicBoolean lastLookupExistenceOnly = new AtomicBoolean();
  private final AtomicInteger metadataQueryCount = new AtomicInteger();
  private final AtomicInteger metadataAddCount = new AtomicInteger();

  @Before
  public void setUp() throws Exception {
    String name = InProcessServerBuilder.generateName();
    server =
        InProcessServerBuilder.forName(name)
            .directExecutor()
            .addService(
                new SkycacheValueServiceGrpc.SkycacheValueServiceImplBase() {
                  @Override
                  public void batchGet(
                      BatchGetRequest request, StreamObserver<BatchGetResponse> observer) {
                    getRpcCount.incrementAndGet();
                    BatchGetResponse.Builder resp = BatchGetResponse.newBuilder();
                    for (ByteString key : request.getKeysList()) {
                      ByteString val = kvStore.get(key);
                      if (val != null) {
                        resp.addEntries(KeyValueEntry.newBuilder().setKey(key).setValue(val));
                      }
                    }
                    observer.onNext(resp.build());
                    observer.onCompleted();
                  }

                  @Override
                  public void batchPut(
                      BatchPutRequest request, StreamObserver<BatchPutResponse> observer) {
                    putRpcCount.incrementAndGet();
                    long stored = 0;
                    for (KeyValueEntry entry : request.getEntriesList()) {
                      if (kvStore.putIfAbsent(entry.getKey(), entry.getValue()) == null) {
                        stored++;
                      }
                    }
                    observer.onNext(BatchPutResponse.newBuilder().setStored(stored).build());
                    observer.onCompleted();
                  }
                })
            .addService(
                new AnalysisCacheServiceGrpc.AnalysisCacheServiceImplBase() {
                  @Override
                  public void lookup(
                      LookupRequest request, StreamObserver<LookupResponse> observer) {
                    lookupRpcCount.incrementAndGet();
                    lastLookupExistenceOnly.set(request.getExistenceOnly());
                    LookupResponse.Builder resp = LookupResponse.newBuilder();
                    for (ByteString key : request.getKeysList()) {
                      ByteString val = kvStore.get(key);
                      if (val != null) {
                        LookupEntry.Builder entry =
                            LookupEntry.newBuilder()
                                .setKey(key)
                                .setHit(true)
                                .setMissReason(MissReason.MISS_REASON_UNSPECIFIED.getNumber());
                        if (!request.getExistenceOnly()) {
                          entry.setValue(val);
                        }
                        resp.addEntries(entry);
                      } else {
                        resp.addEntries(
                            LookupEntry.newBuilder()
                                .setKey(key)
                                .setHit(false)
                                .setMissReason(MissReason.MISS_REASON_INVALIDATED.getNumber()));
                      }
                    }
                    observer.onNext(resp.build());
                    observer.onCompleted();
                  }

                  @Override
                  public void lookupTopLevelTargets(
                      LookupTopLevelTargetsRequest request,
                      StreamObserver<LookupTopLevelTargetsResponse> observer) {
                    metadataQueryCount.incrementAndGet();
                    observer.onNext(
                        LookupTopLevelTargetsResponse.newBuilder()
                            .setStatus(TopLevelTargetsMatchStatus.MATCH_STATUS_MATCH.getNumber())
                            .setStatusMessage("matched")
                            .build());
                    observer.onCompleted();
                  }

                  @Override
                  public void addTopLevelTargets(
                      AddTopLevelTargetsRequest request,
                      StreamObserver<AddTopLevelTargetsResponse> observer) {
                    metadataAddCount.incrementAndGet();
                    observer.onNext(AddTopLevelTargetsResponse.newBuilder().setSuccess(true).build());
                    observer.onCompleted();
                  }
                })
            .build()
            .start();
    channel = InProcessChannelBuilder.forName(name).directExecutor().build();
    scheduler = Executors.newSingleThreadScheduledExecutor();
  }

  @After
  public void tearDown() {
    scheduler.shutdownNow();
    channel.shutdownNow();
    server.shutdownNow();
  }

  @Test
  public void valueStore_batchesAndDeduplicatesPutsAndGets() throws Exception {
    SkycacheValueServiceGrpc.SkycacheValueServiceStub stub =
        SkycacheValueServiceGrpc.newStub(channel);
    BatchingPutQueue putQueue =
        new BatchingPutQueue(
            stub,
            "test-instance",
            /* maxBatchSize= */ 10,
            /* maxBatchBytes= */ 1024 * 1024,
            /* maxWriteConcurrency= */ 4,
            Duration.ofMillis(20),
            Duration.ofSeconds(5),
            scheduler);
    BatchingValueGetQueue getQueue =
        new BatchingValueGetQueue(
            stub,
            "test-instance",
            /* maxBatchSize= */ 10,
            Duration.ofMillis(20),
            Duration.ofSeconds(5),
            scheduler,
            SkycacheChannelStateAdvisor.DISABLED);
    GrpcFingerprintValueStore store = new GrpcFingerprintValueStore(getQueue, putQueue);

    WriteStatus w1 = store.put(new StringKey("k1"), "hello".getBytes(UTF_8));
    WriteStatus w1Dup = store.put(new StringKey("k1"), "hello".getBytes(UTF_8));
    WriteStatus w2 = store.put(new StringKey("k2"), "world".getBytes(UTF_8));
    putQueue.flush();
    assertThat(w1.get()).isTrue();
    assertThat(w1Dup.get()).isTrue();
    assertThat(w2.get()).isTrue();
    assertThat(putRpcCount.get()).isEqualTo(1);

    ListenableFuture<byte[]> g1 = store.get(new StringKey("k1"));
    ListenableFuture<byte[]> g1Dup = store.get(new StringKey("k1"));
    ListenableFuture<byte[]> gMissing = store.get(new StringKey("missing"));
    getQueue.flushOneBatch();

    assertThat(new String(g1.get(), UTF_8)).isEqualTo("hello");
    assertThat(new String(g1Dup.get(), UTF_8)).isEqualTo("hello");
    ExecutionException ex = assertThrows(ExecutionException.class, gMissing::get);
    assertThat(ex.getCause()).isInstanceOf(MissingFingerprintValueException.class);
    assertThat(getRpcCount.get()).isEqualTo(1);
    assertThat(store.getStats().entriesFound()).isEqualTo(2);
    assertThat(store.getStats().entriesNotFound()).isEqualTo(1);

    store.shutdown();
  }

  @Test
  public void analysisCacheClient_supportsValueLookupValidityFastPathAndMetadata() throws Exception {
    ByteString kHit = ByteString.copyFromUtf8("skykey-hit");
    ByteString kMiss = ByteString.copyFromUtf8("skykey-miss");
    kvStore.put(kHit, ByteString.copyFromUtf8("serialized-skyvalue"));

    AnalysisCacheServiceGrpc.AnalysisCacheServiceStub asyncStub =
        AnalysisCacheServiceGrpc.newStub(channel);
    AnalysisCacheServiceGrpc.AnalysisCacheServiceBlockingStub blockingStub =
        AnalysisCacheServiceGrpc.newBlockingStub(channel);
    SkycacheChannelStateAdvisor advisor = new SkycacheChannelStateAdvisor(100);

    BatchingAnalysisLookupQueue valueQueue =
        new BatchingAnalysisLookupQueue(
            asyncStub,
            "inst",
            "sess-1",
            /* existenceOnly= */ false,
            16,
            Duration.ofMillis(10),
            Duration.ofSeconds(5),
            scheduler,
            advisor);
    BatchingAnalysisLookupQueue validityQueue =
        new BatchingAnalysisLookupQueue(
            asyncStub,
            "inst",
            "sess-1",
            /* existenceOnly= */ true,
            16,
            Duration.ofMillis(10),
            Duration.ofSeconds(5),
            scheduler,
            advisor);

    GrpcAnalysisCacheClient client =
        new GrpcAnalysisCacheClient(
            blockingStub,
            "inst",
            Duration.ofSeconds(5),
            () -> ImmutableList.of("//app:all"),
            valueQueue,
            validityQueue);

    ListenableFuture<LookupResult> fHit = client.lookup(kHit);
    ListenableFuture<LookupResult> fMiss = client.lookup(kMiss);
    valueQueue.flushOneBatch();

    LookupResult rHit = fHit.get();
    assertThat(rHit.value()).isEqualTo(ByteString.copyFromUtf8("serialized-skyvalue"));
    assertThat(rHit.missReason()).isEqualTo(MissReason.MISS_REASON_UNSPECIFIED);

    LookupResult rMiss = fMiss.get();
    assertThat(rMiss.value()).isNull();
    assertThat(rMiss.missReason()).isEqualTo(MissReason.MISS_REASON_INVALIDATED);
    assertThat(lastLookupExistenceOnly.get()).isFalse();

    ListenableFuture<Boolean> vHit = client.isKeyValid(kHit);
    ListenableFuture<Boolean> vMiss = client.isKeyValid(kMiss);
    validityQueue.flushOneBatch();
    assertThat(vHit.get()).isTrue();
    assertThat(vMiss.get()).isFalse();
    assertThat(lastLookupExistenceOnly.get()).isTrue();

    // Metadata lookup is memoized.
    LookupTopLevelTargetsResult m1 = client.lookupTopLevelTargets(42L, "cfg", true, "10.0.0");
    LookupTopLevelTargetsResult m2 = client.lookupTopLevelTargets(42L, "cfg", true, "10.0.0");
    assertThat(m1.status()).isEqualTo(TopLevelTargetsMatchStatus.MATCH_STATUS_MATCH);
    assertThat(m2.status()).isEqualTo(TopLevelTargetsMatchStatus.MATCH_STATUS_MATCH);
    assertThat(metadataQueryCount.get()).isEqualTo(1);

    GrpcMetadataWriter writer =
        new GrpcMetadataWriter(blockingStub, "inst", "deadbeef", Duration.ofSeconds(5));
    assertThat(
            writer.addTopLevelTargets(
                "inv-1",
                42L,
                "cfg",
                true,
                "10.0.0",
                ImmutableList.of("//app:all"),
                ImmutableList.of("--config=ci")))
        .isTrue();
    assertThat(metadataAddCount.get()).isEqualTo(1);

    client.shutdown();
  }
}

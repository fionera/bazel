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

import com.google.devtools.build.lib.skycache.proto.AddTopLevelTargetsRequest;
import com.google.devtools.build.lib.skycache.proto.AddTopLevelTargetsResponse;
import com.google.devtools.build.lib.skycache.proto.AnalysisCacheServiceGrpc;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisMetadataWriter;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.time.Duration;
import java.util.Collection;

/** gRPC writer implementing {@link RemoteAnalysisMetadataWriter}. */
final class GrpcMetadataWriter implements RemoteAnalysisMetadataWriter {
  private final AnalysisCacheServiceGrpc.AnalysisCacheServiceBlockingStub blockingStub;
  private final String instanceName;
  private final String commitSha;
  private final long deadlineMillis;

  GrpcMetadataWriter(
      AnalysisCacheServiceGrpc.AnalysisCacheServiceBlockingStub blockingStub,
      String instanceName,
      String commitSha,
      Duration deadline) {
    this.blockingStub = blockingStub;
    this.instanceName = instanceName;
    this.commitSha = commitSha;
    this.deadlineMillis = Math.max(1000L, deadline.toMillis());
  }

  @Override
  public boolean addTopLevelTargets(
      String invocationId,
      long evaluatingVersion,
      String configurationHash,
      boolean useFakeStampData,
      String blazeVersion,
      Collection<String> targets,
      Collection<String> configFlags)
      throws IOException {
    try {
      AddTopLevelTargetsResponse resp =
          blockingStub
              .withDeadlineAfter(deadlineMillis, MILLISECONDS)
              .addTopLevelTargets(
                  AddTopLevelTargetsRequest.newBuilder()
                      .setInstanceName(instanceName)
                      .setInvocationId(invocationId)
                      .setEvaluatingVersion(evaluatingVersion)
                      .setCommitSha(commitSha)
                      .setConfigurationHash(configurationHash)
                      .setUseFakeStampData(useFakeStampData)
                      .setBazelVersion(blazeVersion)
                      .addAllTargets(targets)
                      .addAllConfigFlags(configFlags)
                      .build());
      return resp.getSuccess();
    } catch (StatusRuntimeException e) {
      throw new IOException("AddTopLevelTargets RPC failed: " + e.getStatus(), e);
    }
  }
}

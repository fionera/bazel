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

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.devtools.build.lib.skyframe.serialization.SkycacheMetadataParams;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Concrete {@link SkycacheMetadataParams} storing invocation metadata for Skycache RPCs. */
public final class SkycacheMetadataParamsImpl implements SkycacheMetadataParams {
  private volatile long evaluatingVersion;
  private volatile String bazelVersion = "";
  private volatile String configurationHash = "";
  private volatile boolean useFakeStampData;
  private volatile ImmutableList<String> targets = ImmutableList.of();
  private volatile ImmutableMap<String, String> userOptions = ImmutableMap.of();
  private volatile ImmutableSet<String> projectSclOptions = ImmutableSet.of();
  private volatile ImmutableList<String> configFlags = ImmutableList.of();

  @Override
  public void init(
      long clNumber,
      String bazelVersion,
      Collection<String> targets,
      boolean useFakeStampData,
      Map<String, String> userOptions,
      Set<String> projectSclOptions) {
    this.evaluatingVersion = clNumber;
    this.bazelVersion = bazelVersion != null ? bazelVersion : "";
    this.targets = targets != null ? ImmutableList.copyOf(targets) : ImmutableList.of();
    this.useFakeStampData = useFakeStampData;
    this.userOptions = userOptions != null ? ImmutableMap.copyOf(userOptions) : ImmutableMap.of();
    this.projectSclOptions =
        projectSclOptions != null ? ImmutableSet.copyOf(projectSclOptions) : ImmutableSet.of();
  }

  @Override
  public void setOriginalConfigurationOptions(Set<String> configOptions) {
    TreeSet<String> sorted = new TreeSet<>();
    if (configOptions != null) {
      for (Map.Entry<String, String> entry : userOptions.entrySet()) {
        if (configOptions.contains(entry.getKey())) {
          sorted.add(entry.getValue());
        }
      }
    }
    sorted.addAll(projectSclOptions);
    this.configFlags = ImmutableList.copyOf(sorted);
  }

  @Override
  public void setConfigurationHash(String configurationHash) {
    this.configurationHash = configurationHash != null ? configurationHash : "";
  }

  @Override
  public long getEvaluatingVersion() {
    return evaluatingVersion;
  }

  @Override
  public String getConfigurationHash() {
    return configurationHash;
  }

  @Override
  public String getBazelVersion() {
    return bazelVersion;
  }

  @Override
  public boolean getUseFakeStampData() {
    return useFakeStampData;
  }

  @Override
  public Collection<String> getTargets() {
    return targets;
  }

  @Override
  public Collection<String> getConfigFlags() {
    return configFlags;
  }
}

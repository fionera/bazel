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

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.devtools.build.lib.versioning.LongVersionGetter;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * Sound {@link LongVersionGetter} mapping workspace paths to authoritative monotonic commit
 * versions assigned by {@code AnalysisCacheService.ResolveUploadVersion}.
 *
 * <p>Guarantees that {@code FileInvalidationData} MTSVs written during upload live in the exact
 * same monotonic integer version space as the server's {@code VersionedChanges} index.
 */
final class GitLongVersionGetter implements LongVersionGetter {
  private final Path workspace;
  @Nullable private final Path externalReposDir;
  private final long headVersion;
  private final ImmutableMap<String, Long> fileVersions;
  private final ImmutableMap<String, Long> dirListingVersions;
  private final ImmutableMap<String, Long> deletedPathVersions;
  private final ImmutableSet<String> dirtyPaths;
  private final ImmutableSet<String> deletedDirtyPaths;
  private final ImmutableSet<String> overriddenRepoNames;

  GitLongVersionGetter(
      Path workspace,
      @Nullable Path externalReposDir,
      long headVersion,
      GitWorkspaceTracker.UploadHistory history,
      Map<String, Long> commitVersions,
      ImmutableSet<String> overriddenRepoNames) {
    this.workspace = workspace;
    this.externalReposDir = externalReposDir;
    this.headVersion = headVersion;
    this.dirtyPaths = history.dirtyPaths();
    this.deletedDirtyPaths = history.deletedDirtyPaths();
    this.overriddenRepoNames = overriddenRepoNames;

    ImmutableMap.Builder<String, Long> fv = ImmutableMap.builder();
    for (Map.Entry<String, String> e : history.fileLastCommitSha().entrySet()) {
      Long v = commitVersions.get(e.getValue());
      if (v != null) {
        fv.put(e.getKey(), v);
      }
    }
    this.fileVersions = fv.buildOrThrow();

    ImmutableMap.Builder<String, Long> dv = ImmutableMap.builder();
    for (Map.Entry<String, String> e : history.dirListingLastCommitSha().entrySet()) {
      Long v = commitVersions.get(e.getValue());
      if (v != null) {
        dv.put(e.getKey(), v);
      }
    }
    this.dirListingVersions = dv.buildOrThrow();

    ImmutableMap.Builder<String, Long> delv = ImmutableMap.builder();
    for (Map.Entry<String, String> e : history.deletedPathLastCommitSha().entrySet()) {
      Long v = commitVersions.get(e.getValue());
      if (v != null) {
        delv.put(e.getKey(), v);
      }
    }
    this.deletedPathVersions = delv.buildOrThrow();
  }

  @Override
  public long getFilePathOrSymlinkVersion(Path path) {
    if (path.startsWith(workspace)) {
      String rel = path.relativeTo(workspace).getPathString();
      if (dirtyPaths.contains(rel)) {
        return CURRENT_VERSION;
      }
      return fileVersions.getOrDefault(rel, MINIMAL);
    }
    if (externalReposDir != null && path.startsWith(externalReposDir)) {
      PathFragment rel = path.relativeTo(externalReposDir);
      if (rel.segmentCount() > 0 && overriddenRepoNames.contains(rel.getSegment(0))) {
        return headVersion;
      }
      return MINIMAL;
    }
    // Fail closed for unknown paths outside workspace and external repos.
    return CURRENT_VERSION;
  }

  @Override
  public long getDirectoryListingVersion(Path path) {
    if (path.startsWith(workspace)) {
      String rel = path.relativeTo(workspace).getPathString();
      for (String dirty : dirtyPaths) {
        if (GitWorkspaceTracker.parentDir(dirty).equals(rel)) {
          return CURRENT_VERSION;
        }
      }
      return dirListingVersions.getOrDefault(rel, MINIMAL);
    }
    if (externalReposDir != null && path.startsWith(externalReposDir)) {
      PathFragment rel = path.relativeTo(externalReposDir);
      if (rel.segmentCount() > 0 && overriddenRepoNames.contains(rel.getSegment(0))) {
        return headVersion;
      }
      return MINIMAL;
    }
    return CURRENT_VERSION;
  }

  @Override
  public long getNonexistentPathVersion(Path path) {
    if (path.startsWith(workspace)) {
      String rel = path.relativeTo(workspace).getPathString();
      if (deletedDirtyPaths.contains(rel)) {
        return CURRENT_VERSION;
      }
      return deletedPathVersions.getOrDefault(rel, MINIMAL);
    }
    if (externalReposDir != null && path.startsWith(externalReposDir)) {
      return MINIMAL;
    }
    return CURRENT_VERSION;
  }
}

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

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.flogger.GoogleLogger;
import com.google.common.hash.Hashing;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.RepositoryOverride;
import com.google.devtools.build.lib.skycache.proto.CommitChangedFiles;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.annotation.Nullable;

/**
 * Sound Git workspace state snapshotter for Skycache upload and download sessions.
 *
 * <p>Always sets {@code GIT_OPTIONAL_LOCKS=0} so Bazel invocations never contend with IDE or user
 * Git locks. Handles:
 * <ul>
 *   <li>Candidate first-parent ancestor commits from {@code git merge-base HEAD <baseRef>}.</li>
 *   <li>Committed branch deltas + staged + unstaged edits + untracked files.</li>
 *   <li>Ancestor directory creation/deletion expansion for recursive {@code glob()} soundness.</li>
 *   <li>Tracked external symlinks pointing to sibling Git repos (e.g. {@code packages/bundles}).</li>
 *   <li>{@code --override_repository} external repo invalidation markers.</li>
 * </ul>
 */
final class GitWorkspaceTracker {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();
  private static final int MAX_CANDIDATE_BASE_COMMITS = 64;
  private static final int MAX_UPLOAD_HISTORY_COMMITS = 512;
  private static final long GIT_TIMEOUT_SECONDS = 15L;

  record ReaderSnapshot(
      String workspaceId,
      ImmutableList<String> candidateBaseCommits,
      ImmutableList<String> clientChangedPaths,
      boolean treatEverythingAsModified,
      String bundlesCommitSha) {}

  record UploadHistory(
      String headCommitSha,
      boolean isDirty,
      ImmutableList<CommitChangedFiles> commitsOldestFirst,
      ImmutableList<String> recentCommitShas,
      ImmutableMap<String, String> fileLastCommitSha,
      ImmutableMap<String, String> dirListingLastCommitSha,
      ImmutableMap<String, String> deletedPathLastCommitSha,
      ImmutableSet<String> dirtyPaths,
      ImmutableSet<String> deletedDirtyPaths,
      String bundlesCommitSha) {}

  private final java.nio.file.Path workspaceDir;

  GitWorkspaceTracker(Path workspacePath) {
    this.workspaceDir = java.nio.file.Path.of(workspacePath.getPathString());
  }

  GitWorkspaceTracker(java.nio.file.Path workspaceDir) {
    this.workspaceDir = workspaceDir;
  }

  String computeWorkspaceId() {
    String host = System.getenv("HOSTNAME");
    if (host == null || host.isEmpty()) {
      host = "local";
    }
    return Hashing.sha256()
        .hashString(host + ":" + workspaceDir.toAbsolutePath().normalize(), UTF_8)
        .toString()
        .substring(0, 16);
  }

  ReaderSnapshot captureReaderSnapshot(
      String baseRef,
      ImmutableSet<PathFragment> trackedExternalSymlinks,
      List<RepositoryOverride> repositoryOverrides) {
    String workspaceId = computeWorkspaceId();
    try {
      String headSha = runGitLine(workspaceDir, "rev-parse", "HEAD");
      if (headSha == null || headSha.isEmpty()) {
        return failClosedSnapshot(workspaceId);
      }
      String mergeBase = runGitLine(workspaceDir, "merge-base", "HEAD", baseRef);
      if (mergeBase == null || mergeBase.isEmpty()) {
        // Fallback: if baseRef doesn't exist locally (e.g. shallow single-branch clone),
        // use HEAD itself as candidate base.
        mergeBase = headSha;
      }

      List<String> candidates =
          runGitLines(
              workspaceDir,
              "rev-list",
              "--first-parent",
              "-n",
              String.valueOf(MAX_CANDIDATE_BASE_COMMITS),
              mergeBase);
      if (candidates.isEmpty()) {
        return failClosedSnapshot(workspaceId);
      }

      TreeSet<String> changedPaths = new TreeSet<>();
      // 1. Committed branch deltas + staged + unstaged relative to mergeBase.
      List<String> diffPaths = runGitNulSeparated(workspaceDir, "diff", "--name-only", "-z", mergeBase);
      changedPaths.addAll(diffPaths);

      // 2. Untracked non-gitignored files (affect DirectoryListingKey and nonexistent FileKey).
      List<String> untracked =
          runGitNulSeparated(workspaceDir, "ls-files", "--others", "--exclude-standard", "-z");
      changedPaths.addAll(untracked);

      // 3. Ancestor directory creation/deletion expansion for recursive glob() soundness.
      Set<String> candidateDirs = new LinkedHashSet<>();
      for (String p : changedPaths) {
        String cur = parentDir(p);
        while (!cur.isEmpty()) {
          if (!candidateDirs.add(cur)) {
            break;
          }
          cur = parentDir(cur);
        }
      }
      if (!candidateDirs.isEmpty()) {
        Set<String> baseDirs = listBaseDirectories(workspaceDir, mergeBase);
        for (String dir : candidateDirs) {
          boolean existsInBase = baseDirs.contains(dir);
          boolean existsNow = Files.isDirectory(workspaceDir.resolve(dir));
          if (existsInBase != existsNow) {
            changedPaths.add(dir);
          }
        }
      }

      // 4. Tracked external symlinks (e.g. packages/bundles -> ../langdock-bundles).
      String bundlesSha = "";
      for (PathFragment symlinkRel : trackedExternalSymlinks) {
        java.nio.file.Path link = workspaceDir.resolve(symlinkRel.getPathString());
        if (!Files.exists(link)) {
          changedPaths.add(symlinkRel.getPathString());
          continue;
        }
        java.nio.file.Path resolved = link.toRealPath();
        String subHead = runGitLine(resolved, "rev-parse", "HEAD");
        if (subHead != null && !subHead.isEmpty()) {
          if (bundlesSha.isEmpty()) {
            bundlesSha = subHead;
          }
          // Include dirty & untracked changes inside the sibling repo prefixed by symlinkRel.
          String prefix = symlinkRel.getPathString() + "/";
          for (String subChanged : runGitNulSeparated(resolved, "diff", "--name-only", "-z", "HEAD")) {
            changedPaths.add(prefix + subChanged);
          }
          for (String subUntracked :
              runGitNulSeparated(resolved, "ls-files", "--others", "--exclude-standard", "-z")) {
            changedPaths.add(prefix + subUntracked);
          }
        } else {
          // Non-git symlink target: invalidate the entire subtree soundly.
          changedPaths.add(symlinkRel.getPathString());
        }
      }

      // 5. --override_repository overrides: invalidate external/<repo> subtree soundly.
      if (repositoryOverrides != null) {
        for (RepositoryOverride override : repositoryOverrides) {
          String repoName = override.repositoryName();
          if (!repoName.isEmpty()) {
            changedPaths.add("external/" + repoName);
          }
        }
      }

      return new ReaderSnapshot(
          workspaceId,
          ImmutableList.copyOf(candidates),
          ImmutableList.copyOf(changedPaths),
          /* treatEverythingAsModified= */ false,
          bundlesSha);
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      logger.atWarning().withCause(e).log(
          "Skycache: failed to capture sound Git reader snapshot; failing closed.");
      return failClosedSnapshot(workspaceId);
    }
  }

  @Nullable
  UploadHistory captureUploadHistory(ImmutableSet<PathFragment> trackedExternalSymlinks) {
    try {
      String headSha = runGitLine(workspaceDir, "rev-parse", "HEAD");
      if (headSha == null || headSha.isEmpty()) {
        return null;
      }

      // Check working tree cleanliness + capture dirty/deleted paths.
      Set<String> dirtyPaths = new LinkedHashSet<>();
      Set<String> deletedDirtyPaths = new LinkedHashSet<>();
      List<String> statusEntries =
          runGitNulSeparated(workspaceDir, "status", "--porcelain=v1", "-z");
      for (int i = 0; i < statusEntries.size(); i++) {
        String entry = statusEntries.get(i);
        if (entry.length() < 4) {
          continue;
        }
        char x = entry.charAt(0);
        char y = entry.charAt(1);
        String path = entry.substring(3);
        dirtyPaths.add(path);
        if (x == 'D' || y == 'D') {
          deletedDirtyPaths.add(path);
        }
        if (x == 'R' || x == 'C') {
          // Next NUL-delimited token is the old path.
          if (i + 1 < statusEntries.size()) {
            String oldPath = statusEntries.get(++i);
            dirtyPaths.add(oldPath);
            deletedDirtyPaths.add(oldPath);
          }
        }
      }

      String bundlesSha = "";
      for (PathFragment symlinkRel : trackedExternalSymlinks) {
        java.nio.file.Path link = workspaceDir.resolve(symlinkRel.getPathString());
        if (Files.exists(link)) {
          java.nio.file.Path resolved = link.toRealPath();
          String subHead = runGitLine(resolved, "rev-parse", "HEAD");
          if (subHead != null && !subHead.isEmpty()) {
            if (bundlesSha.isEmpty()) {
              bundlesSha = subHead;
            }
            List<String> subStatus =
                runGitNulSeparated(resolved, "status", "--porcelain=v1", "-z");
            String prefix = symlinkRel.getPathString() + "/";
            for (String entry : subStatus) {
              if (entry.length() >= 4) {
                dirtyPaths.add(prefix + entry.substring(3));
              }
            }
          }
        }
      }

      // Single git log pass over recent first-parent commits to compute per-file & per-dir last
      // modifying commits AND commit deltas to register with bb_skycache.
      String rawLog =
          runGitRaw(
              workspaceDir,
              "log",
              "--first-parent",
              "-m",
              "-n",
              String.valueOf(MAX_UPLOAD_HISTORY_COMMITS),
              "--name-status",
              "--format=COMMIT%x00%H%x00%P");

      List<CommitChangedFiles> newestFirst = new ArrayList<>();
      List<String> recentShas = new ArrayList<>();
      Map<String, String> fileLastCommit = new HashMap<>();
      Map<String, String> dirListingLastCommit = new HashMap<>();
      Map<String, String> deletedPathLastCommit = new HashMap<>();

      String curSha = null;
      String curParent = "";
      Set<String> curChangedFiles = new LinkedHashSet<>();
      Set<String> curChangedDirs = new LinkedHashSet<>();

      for (String line : rawLog.split("\r?\n")) {
        if (line.startsWith("COMMIT\0")) {
          if (curSha != null) {
            newestFirst.add(
                CommitChangedFiles.newBuilder()
                    .setCommitSha(curSha)
                    .setParentCommitSha(curParent)
                    .addAllChangedPaths(curChangedFiles)
                    .addAllChangedDirs(curChangedDirs)
                    .setBundlesCommitSha(curSha.equals(headSha) ? bundlesSha : "")
                    .build());
          }
          String[] parts = line.split("\0", -1);
          curSha = parts.length > 1 ? parts[1] : "";
          String parents = parts.length > 2 ? parts[2] : "";
          curParent = parents.isEmpty() ? "" : parents.split(" ")[0];
          recentShas.add(curSha);
          curChangedFiles = new LinkedHashSet<>();
          curChangedDirs = new LinkedHashSet<>();
          continue;
        }
        if (curSha == null || line.isEmpty()) {
          continue;
        }
        String[] cols = line.split("\t");
        if (cols.length < 2) {
          continue;
        }
        String status = cols[0];
        if (status.startsWith("R") || status.startsWith("C")) {
          if (cols.length >= 3) {
            String oldP = cols[1];
            String newP = cols[2];
            recordCommitChange(
                curSha,
                oldP,
                'D',
                curChangedFiles,
                curChangedDirs,
                fileLastCommit,
                dirListingLastCommit,
                deletedPathLastCommit);
            recordCommitChange(
                curSha,
                newP,
                'A',
                curChangedFiles,
                curChangedDirs,
                fileLastCommit,
                dirListingLastCommit,
                deletedPathLastCommit);
          }
        } else {
          recordCommitChange(
              curSha,
              cols[1],
              status.charAt(0),
              curChangedFiles,
              curChangedDirs,
              fileLastCommit,
              dirListingLastCommit,
              deletedPathLastCommit);
        }
      }
      if (curSha != null) {
        newestFirst.add(
            CommitChangedFiles.newBuilder()
                .setCommitSha(curSha)
                .setParentCommitSha(curParent)
                .addAllChangedPaths(curChangedFiles)
                .addAllChangedDirs(curChangedDirs)
                .setBundlesCommitSha(curSha.equals(headSha) ? bundlesSha : "")
                .build());
      }

      List<CommitChangedFiles> oldestFirst = new ArrayList<>(newestFirst.size());
      for (int i = newestFirst.size() - 1; i >= 0; i--) {
        oldestFirst.add(newestFirst.get(i));
      }

      return new UploadHistory(
          headSha,
          !dirtyPaths.isEmpty(),
          ImmutableList.copyOf(oldestFirst),
          ImmutableList.copyOf(recentShas),
          ImmutableMap.copyOf(fileLastCommit),
          ImmutableMap.copyOf(dirListingLastCommit),
          ImmutableMap.copyOf(deletedPathLastCommit),
          ImmutableSet.copyOf(dirtyPaths),
          ImmutableSet.copyOf(deletedDirtyPaths),
          bundlesSha);
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      logger.atWarning().withCause(e).log("Skycache: failed to capture Git upload history.");
      return null;
    }
  }

  private static void recordCommitChange(
      String commitSha,
      String path,
      char kind,
      Set<String> curChangedFiles,
      Set<String> curChangedDirs,
      Map<String, String> fileLastCommit,
      Map<String, String> dirListingLastCommit,
      Map<String, String> deletedPathLastCommit) {
    curChangedFiles.add(path);
    // Log walks newest -> oldest, so putIfAbsent retains the newest modifying commit.
    fileLastCommit.putIfAbsent(path, commitSha);
    if (kind == 'D') {
      deletedPathLastCommit.putIfAbsent(path, commitSha);
    }
    if (kind == 'A' || kind == 'D' || kind == 'T') {
      String parent = parentDir(path);
      curChangedDirs.add(parent);
      dirListingLastCommit.putIfAbsent(parent, commitSha);
    }
  }

  private static Set<String> listBaseDirectories(java.nio.file.Path repoDir, String commitSha)
      throws IOException, InterruptedException {
    List<String> files = runGitNulSeparated(repoDir, "ls-tree", "-r", "--name-only", "-z", commitSha);
    Set<String> dirs = new LinkedHashSet<>();
    for (String f : files) {
      String cur = parentDir(f);
      while (!cur.isEmpty()) {
        if (!dirs.add(cur)) {
          break;
        }
        cur = parentDir(cur);
      }
    }
    return dirs;
  }

  private static ReaderSnapshot failClosedSnapshot(String workspaceId) {
    return new ReaderSnapshot(
        workspaceId,
        ImmutableList.of(),
        ImmutableList.of(),
        /* treatEverythingAsModified= */ true,
        "");
  }

  static String parentDir(String posixPath) {
    int idx = posixPath.lastIndexOf('/');
    return idx < 0 ? "" : posixPath.substring(0, idx);
  }

  @Nullable
  private static String runGitLine(java.nio.file.Path dir, String... args)
      throws IOException, InterruptedException {
    List<String> lines = runGitLines(dir, args);
    return lines.isEmpty() ? null : lines.get(0);
  }

  private static List<String> runGitLines(java.nio.file.Path dir, String... args)
      throws IOException, InterruptedException {
    String raw = runGitRaw(dir, args);
    List<String> out = new ArrayList<>();
    for (String line : raw.split("\r?\n")) {
      String trimmed = line.trim();
      if (!trimmed.isEmpty()) {
        out.add(trimmed);
      }
    }
    return out;
  }

  private static List<String> runGitNulSeparated(java.nio.file.Path dir, String... args)
      throws IOException, InterruptedException {
    String raw = runGitRaw(dir, args);
    List<String> out = new ArrayList<>();
    if (raw.isEmpty()) {
      return out;
    }
    for (String token : raw.split("\0")) {
      if (!token.isEmpty()) {
        out.add(token);
      }
    }
    return out;
  }

  static String resolveGitBinary() {
    String envGit = System.getenv("SKYCACHE_GIT_BIN");
    if (envGit != null && !envGit.isEmpty() && Files.isExecutable(java.nio.file.Path.of(envGit))) {
      return envGit;
    }
    // Prefer standard system git locations before PATH so sealed invocations (PATH=/non-existent)
    // and sandbox wrapper shims never break or add subprocess overhead.
    for (String stdPath : new String[] {"/usr/bin/git", "/opt/homebrew/bin/git", "/usr/local/bin/git"}) {
      if (Files.isExecutable(java.nio.file.Path.of(stdPath))) {
        return stdPath;
      }
    }
    String pathEnv = System.getenv("PATH");
    if (pathEnv != null) {
      for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
        if (!dir.isEmpty()) {
          java.nio.file.Path candidate = java.nio.file.Path.of(dir, "git");
          if (Files.isExecutable(candidate)) {
            return candidate.toString();
          }
        }
      }
    }
    return "git";
  }

  private static String runGitRaw(java.nio.file.Path dir, String... args)
      throws IOException, InterruptedException {
    List<String> cmd = new ArrayList<>(args.length + 1);
    cmd.add(resolveGitBinary());
    for (String a : args) {
      cmd.add(a);
    }
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.directory(dir.toFile());
    pb.environment().put("GIT_OPTIONAL_LOCKS", "0");
    pb.redirectErrorStream(false);
    Process p = pb.start();
    ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    try (InputStream in = p.getInputStream()) {
      in.transferTo(stdout);
    }
    boolean exited = p.waitFor(GIT_TIMEOUT_SECONDS, SECONDS);
    if (!exited) {
      p.destroyForcibly();
      throw new IOException("git command timed out: " + cmd);
    }
    if (p.exitValue() != 0) {
      return "";
    }
    return stdout.toString(UTF_8);
  }
}

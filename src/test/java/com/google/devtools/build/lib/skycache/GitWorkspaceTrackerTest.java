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

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.RepositoryOverride;

import com.google.devtools.build.lib.versioning.LongVersionGetter;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class GitWorkspaceTrackerTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void capturesDirtySubdirCreationTrackedSymlinkAndOverrideRepos() throws Exception {
    Path repo = tmp.newFolder("main-repo").toPath();
    Path bundles = tmp.newFolder("langdock-bundles").toPath();

    initGitRepo(bundles);
    Files.writeString(bundles.resolve("agent.yaml"), "v1\n", UTF_8);
    git(bundles, "add", ".");
    git(bundles, "commit", "-m", "init bundles");

    initGitRepo(repo);
    Files.createDirectories(repo.resolve("packages"));
    Files.createSymbolicLink(repo.resolve("packages/bundles"), bundles);
    Files.writeString(repo.resolve("BUILD.bazel"), "# root\n", UTF_8);
    git(repo, "add", "BUILD.bazel", "packages/bundles");
    git(repo, "commit", "-m", "base commit");
    git(repo, "update-ref", "refs/remotes/origin/main", "HEAD");

    // Create a new subdirectory with an untracked file and edit sibling repo.
    Files.createDirectories(repo.resolve("a/b/c"));
    Files.writeString(repo.resolve("a/b/c/new.txt"), "hi\n", UTF_8);
    Files.writeString(bundles.resolve("agent.yaml"), "v2\n", UTF_8);

    GitWorkspaceTracker tracker = new GitWorkspaceTracker(repo);
    GitWorkspaceTracker.ReaderSnapshot snap =
        tracker.captureReaderSnapshot(
            "origin/main",
            ImmutableSet.of(PathFragment.create("packages/bundles")),
            ImmutableList.of(
                new RepositoryOverride("runtime_bundles_source", "/tmp/override")));

    assertThat(snap.treatEverythingAsModified()).isFalse();
    assertThat(snap.candidateBaseCommits()).hasSize(1);
    assertThat(snap.clientChangedPaths()).contains("a/b/c/new.txt");
    // Ancestor directories created since merge-base must be included for recursive glob soundness.
    assertThat(snap.clientChangedPaths()).contains("a/b/c");
    assertThat(snap.clientChangedPaths()).contains("a/b");
    assertThat(snap.clientChangedPaths()).contains("a");
    // Tracked external symlink dirty edit & overridden repo invalidation marker.
    assertThat(snap.clientChangedPaths()).contains("packages/bundles/agent.yaml");
    assertThat(snap.clientChangedPaths()).contains("external/runtime_bundles_source");
  }

  @Test
  public void uploadHistoryAndGitLongVersionGetterMapCommitVersionsSoundly() throws Exception {
    Path repo = tmp.newFolder("upload-repo").toPath();
    initGitRepo(repo);
    Files.createDirectories(repo.resolve("pkg"));
    Files.writeString(repo.resolve("pkg/a.txt"), "v1\n", UTF_8);
    git(repo, "add", ".");
    git(repo, "commit", "-m", "c1");
    String c1 = gitOutput(repo, "rev-parse", "HEAD").trim();

    Files.writeString(repo.resolve("pkg/b.txt"), "v2\n", UTF_8);
    git(repo, "add", ".");
    git(repo, "commit", "-m", "c2");
    String c2 = gitOutput(repo, "rev-parse", "HEAD").trim();

    GitWorkspaceTracker tracker = new GitWorkspaceTracker(repo);
    GitWorkspaceTracker.UploadHistory history = tracker.captureUploadHistory(ImmutableSet.of());
    assertThat(history).isNotNull();
    assertThat(history.isDirty()).isFalse();
    assertThat(history.headCommitSha()).isEqualTo(c2);
    assertThat(history.commitsOldestFirst()).hasSize(2);
    assertThat(history.commitsOldestFirst().get(0).getCommitSha()).isEqualTo(c1);
    assertThat(history.commitsOldestFirst().get(1).getCommitSha()).isEqualTo(c2);

    FileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    com.google.devtools.build.lib.vfs.Path ws = fs.getPath("/ws");
    com.google.devtools.build.lib.vfs.Path ext = fs.getPath("/out/external");
    GitLongVersionGetter vg =
        new GitLongVersionGetter(
            ws,
            ext,
            /* headVersion= */ 20L,
            history,
            ImmutableMap.of(c1, 10L, c2, 20L),
            ImmutableSet.of("overridden_repo"));

    assertThat(vg.getFilePathOrSymlinkVersion(ws.getRelative("pkg/a.txt"))).isEqualTo(10L);
    assertThat(vg.getFilePathOrSymlinkVersion(ws.getRelative("pkg/b.txt"))).isEqualTo(20L);
    assertThat(vg.getDirectoryListingVersion(ws.getRelative("pkg"))).isEqualTo(20L);
    assertThat(vg.getFilePathOrSymlinkVersion(ext.getRelative("rules_go+/BUILD.bazel")))
        .isEqualTo(LongVersionGetter.MINIMAL);
    assertThat(vg.getFilePathOrSymlinkVersion(ext.getRelative("overridden_repo/BUILD.bazel")))
        .isEqualTo(20L);
    assertThat(vg.getFilePathOrSymlinkVersion(fs.getPath("/etc/passwd")))
        .isEqualTo(LongVersionGetter.CURRENT_VERSION);
  }

  private static void initGitRepo(Path dir) throws IOException, InterruptedException {
    git(dir, "init");
    git(dir, "config", "user.email", "test@example.com");
    git(dir, "config", "user.name", "Test");
  }

  private static void git(Path dir, String... args) throws IOException, InterruptedException {
    String[] cmd = new String[args.length + 1];
    cmd[0] = GitWorkspaceTracker.resolveGitBinary();
    System.arraycopy(args, 0, cmd, 1, args.length);
    ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
    pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
    pb.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes(), UTF_8);
    int code = p.waitFor();
    if (code != 0) {
      throw new AssertionError("git " + java.util.Arrays.toString(args) + " exited " + code + ": " + out);
    }
  }

  private static String gitOutput(Path dir, String... args)
      throws IOException, InterruptedException {
    String[] cmd = new String[args.length + 1];
    cmd[0] = GitWorkspaceTracker.resolveGitBinary();
    System.arraycopy(args, 0, cmd, 1, args.length);
    ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
    pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
    pb.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes(), UTF_8);
    int code = p.waitFor();
    if (code != 0) {
      throw new AssertionError("git exited " + code + ": " + out);
    }
    return out;
  }
}

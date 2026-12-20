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
package com.google.devtools.build.lib.skyframe.serialization.analysis;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.collect.nestedset.DeferredNestedSetCodec;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.NestedSetOwnerScope;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.Root.RootCodecDependencies;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.protobuf.ByteString;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class SkycacheBzlmodPortabilityTest {

  @Test
  public void rootCodec_relocatesExternalRepoAndOutputBaseRootsPortably() throws Exception {
    FileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);

    Path wsA = fs.getPath("/machine_a/workspace");
    Path execA = fs.getPath("/machine_a/out/execroot/_main");
    Path outA = fs.getPath("/machine_a/out");
    Path extA = outA.getRelative("external");

    Path wsB = fs.getPath("/machine_b/repo");
    Path execB = fs.getPath("/machine_b/ob/execroot/_main");
    Path outB = fs.getPath("/machine_b/ob");
    Path extB = outB.getRelative("external");

    ObjectCodecRegistry registry =
        ObjectCodecRegistry.newBuilder().add(Root.rootCodec()).build();

    ObjectCodecs codecsA =
        new ObjectCodecs(
            registry,
            ImmutableClassToInstanceMap.of(
                RootCodecDependencies.class,
                new RootCodecDependencies(
                    ImmutableList.of(Root.fromPath(wsA), Root.fromPath(execA)), extA, outA)));
    ObjectCodecs codecsB =
        new ObjectCodecs(
            registry,
            ImmutableClassToInstanceMap.of(
                RootCodecDependencies.class,
                new RootCodecDependencies(
                    ImmutableList.of(Root.fromPath(wsB), Root.fromPath(execB)), extB, outB)));

    // External repository root relocates cleanly from machine A's output_base to machine B's.
    Root extRepoRootA = Root.fromPath(extA.getRelative("rules_go+"));
    ByteString bytes = codecsA.serialize(extRepoRootA);
    Root deserializedExt = (Root) codecsB.deserialize(bytes);
    assertThat(deserializedExt).isEqualTo(Root.fromPath(extB.getRelative("rules_go+")));

    // Other output_base root relocates cleanly too.
    Root otherOutRootA = Root.fromPath(outA.getRelative("custom_root"));
    ByteString outBytes = codecsA.serialize(otherOutRootA);
    Root deserializedOut = (Root) codecsB.deserialize(outBytes);
    assertThat(deserializedOut).isEqualTo(Root.fromPath(outB.getRelative("custom_root")));
  }

  @Test
  public void buildWithNoIdentityOwner_hasOwnerWithoutTouchingActiveScope() {
    assertThat(DeferredNestedSetCodec.checkNestedSetOwner.get()).isTrue();
    try (var ignored = NestedSetOwnerScope.enter("test-owner")) {
      NestedSet<String> s =
          NestedSetBuilder.<String>stableOrder().add("a").add("b").buildWithNoIdentityOwner();
      assertThat(s.getOwner()).isNotNull();
      assertThat(NestedSetOwnerScope.getCurrentNestedSetCount()).isEqualTo(0);
    }
  }
}

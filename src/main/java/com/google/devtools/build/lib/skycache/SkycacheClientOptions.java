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

import com.google.devtools.common.options.Converters.DurationConverter;
import com.google.devtools.common.options.Converters.RangeConverter;
import com.google.devtools.common.options.Option;
import com.google.devtools.common.options.OptionDocumentationCategory;
import com.google.devtools.common.options.OptionEffectTag;
import com.google.devtools.common.options.OptionsBase;
import com.google.devtools.common.options.OptionsClass;
import java.time.Duration;
import java.util.List;

/** Client-side options for the gRPC Skycache transport and Git invalidation tracker. */
@OptionsClass
public abstract class SkycacheClientOptions extends OptionsBase {

  /** Converter ensuring positive byte limits (1 KiB .. 128 MiB). */
  public static final class MaxBatchBytesConverter extends RangeConverter {
    public MaxBatchBytesConverter() {
      super(1024, 128 * 1024 * 1024);
    }
  }

  @Option(
      name = "experimental_remote_analysis_cache_get_linger",
      defaultValue = "25ms",
      documentationCategory = OptionDocumentationCategory.REMOTE,
      effectTags = {OptionEffectTag.BAZEL_INTERNAL_CONFIGURATION},
      converter = DurationConverter.class,
      help = "Linger window for batching Skycache read RPCs before dispatch.")
  public abstract Duration getGetLinger();

  @Option(
      name = "experimental_remote_analysis_cache_put_linger",
      defaultValue = "50ms",
      documentationCategory = OptionDocumentationCategory.REMOTE,
      effectTags = {OptionEffectTag.BAZEL_INTERNAL_CONFIGURATION},
      converter = DurationConverter.class,
      help = "Linger window for batching Skycache write RPCs before dispatch.")
  public abstract Duration getPutLinger();

  @Option(
      name = "experimental_remote_analysis_cache_max_batch_bytes",
      defaultValue = "16777216",
      documentationCategory = OptionDocumentationCategory.REMOTE,
      effectTags = {OptionEffectTag.BAZEL_INTERNAL_CONFIGURATION},
      converter = MaxBatchBytesConverter.class,
      help = "Soft maximum serialized payload bytes per Skycache BatchPut RPC.")
  public abstract int getMaxBatchBytes();

  @Option(
      name = "experimental_skycache_git_base_ref",
      defaultValue = "origin/main",
      documentationCategory = OptionDocumentationCategory.REMOTE,
      effectTags = {OptionEffectTag.BAZEL_INTERNAL_CONFIGURATION},
      help = "Git ref used to find the merge-base and candidate primed ancestor commits.")
  public abstract String getGitBaseRef();

  @Option(
      name = "experimental_skycache_tracked_external_symlinks",
      defaultValue = "null",
      allowMultiple = true,
      documentationCategory = OptionDocumentationCategory.REMOTE,
      effectTags = {OptionEffectTag.BAZEL_INTERNAL_CONFIGURATION},
      help =
          "Workspace-relative paths of symlinks pointing to external Git repositories (e.g."
              + " packages/bundles) whose contents are diffed and invalidated by Skycache.")
  public abstract List<String> getTrackedExternalSymlinks();

  @Option(
      name = "experimental_skycache_allow_dirty_upload",
      defaultValue = "false",
      documentationCategory = OptionDocumentationCategory.REMOTE,
      effectTags = {OptionEffectTag.BAZEL_INTERNAL_CONFIGURATION},
      help = "Allows Skycache UPLOAD from a dirty Git working tree (intended for testing only).")
  public abstract boolean getAllowDirtyUpload();

  @Option(
      name = "experimental_skycache_instance_name",
      defaultValue = "",
      documentationCategory = OptionDocumentationCategory.REMOTE,
      effectTags = {OptionEffectTag.BAZEL_INTERNAL_CONFIGURATION},
      help =
          "Optional instance_name sent to Skycache RPCs; falls back to --remote_instance_name if"
              + " unset.")
  public abstract String getInstanceName();
}

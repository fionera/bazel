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

import com.google.auth.Credentials;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableList;
import com.google.common.flogger.GoogleLogger;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.authandtls.AuthAndTLSOptions;
import com.google.devtools.build.lib.authandtls.GoogleAuthUtils;
import com.google.devtools.build.lib.authandtls.credentialhelper.CredentialHelperEnvironment;
import com.google.devtools.build.lib.authandtls.credentialhelper.CredentialModule;
import com.google.devtools.build.lib.cmdline.LabelConstants;
import com.google.devtools.build.lib.collect.nestedset.DeferredNestedSetCodec;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.runtime.WorkspaceBuilder;
import com.google.devtools.build.lib.skyframe.serialization.SerializationModule;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisCacheMode;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisCachingOptions;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisCachingServicesOptions;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisCachingServicesSupplier;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.common.options.OptionsBase;
import java.io.IOException;
import javax.annotation.Nullable;

/**
 * Bazel {@link SerializationModule} subclass wiring the {@code langdock.skycache.v1} gRPC
 * transport, {@link CredentialModule} authentication, and Git-backed invalidation oracle.
 */
public final class SkycacheModule extends SerializationModule {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();

  private final SkycacheServicesSupplier supplier = new SkycacheServicesSupplier();
  @Nullable private CredentialModule credentialModule;
  @Nullable private CommandEnvironment currentEnv;

  @Override
  public void workspaceInit(
      BlazeRuntime runtime, BlazeDirectories directories, WorkspaceBuilder builder) {
    this.credentialModule = runtime.getBlazeModule(CredentialModule.class);
    super.workspaceInit(runtime, directories, builder);
  }

  @Override
  protected RemoteAnalysisCachingServicesSupplier getAnalysisCachingServicesSupplier(
      BlazeRuntime runtime) {
    return supplier;
  }

  @Override
  public Iterable<Class<? extends OptionsBase>> getCommandOptions(String commandName) {
    if ("build".equals(commandName)) {
      return ImmutableList.of(
          RemoteAnalysisCachingServicesOptions.class, SkycacheClientOptions.class);
    }
    return ImmutableList.of();
  }

  @Override
  public void beforeCommand(CommandEnvironment env) {
    this.currentEnv = env;
    RemoteAnalysisCachingOptions racOpts =
        env.getOptions().getOptions(RemoteAnalysisCachingOptions.class);
    if (racOpts != null) {
      DeferredNestedSetCodec.checkNestedSetOwner.set(racOpts.getCheckNestedSetOwner());
    }
    if (racOpts == null || racOpts.getMode() == RemoteAnalysisCacheMode.OFF) {
      return;
    }

    Credentials credentials = null;
    AuthAndTLSOptions authOpts = env.getOptions().getOptions(AuthAndTLSOptions.class);
    if (authOpts != null && credentialModule != null) {
      try {
        credentials =
            GoogleAuthUtils.newCredentials(
                CredentialHelperEnvironment.newBuilder()
                    .setEventReporter(env.getReporter())
                    .setWorkspacePath(env.getWorkspace())
                    .setClientEnvironment(Suppliers.ofInstance(env.getClientEnv()))
                    .setHelperExecutionTimeout(authOpts.getCredentialHelperTimeout())
                    .build(),
                credentialModule.getCredentialCache(),
                env.getCommandLinePathFactory(),
                env.getRuntime().getFileSystem(),
                authOpts);
      } catch (IOException e) {
        logger.atWarning().withCause(e).log("Skycache: failed to initialize auth credentials");
        env.getReporter()
            .handle(Event.warn("Skycache: failed to initialize auth credentials: " + e.getMessage()));
      }
    }

    BlazeDirectories dirs = env.getDirectories();
    Path outputBase = dirs.getOutputBase();
    Path externalReposDir =
        outputBase != null
            ? outputBase.getRelative(LabelConstants.EXTERNAL_REPOSITORY_LOCATION)
            : null;
    supplier.setCommandContext(dirs.getWorkspace(), externalReposDir, credentials, env.getRepoEnv());
  }

  @Override
  public void afterCommand() {
    long shed = supplier.getShedReads();
    CommandEnvironment env = this.currentEnv;
    if (shed > 0 && env != null) {
      env.getReporter()
          .handle(
              Event.warn(
                  String.format(
                      "Skycache: shed %d read requests due to channel saturation.", shed)));
    }
    this.currentEnv = null;
    super.afterCommand();
  }
}

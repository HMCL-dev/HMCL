// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.forge;

import org.jackhuang.hmcl.download.ArtifactMalformedException;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.forge.ForgeNewInstallProfile.Processor;
import org.jackhuang.hmcl.download.game.GameInstanceJsonDownloadTask;
import org.jackhuang.hmcl.download.game.GameLibrariesTask;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutionContext;
import org.jackhuang.hmcl.task.TaskProgress;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.ZlibUtils;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.ChecksumMismatchException;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.platform.CommandBuilder;
import org.jackhuang.hmcl.util.platform.SystemUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.zip.ZipException;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;
import static org.jackhuang.hmcl.util.gson.JsonUtils.fromNonNullJson;

/// Installs Forge by running the client processors in the installer profile.
@NotNullByDefault
public class ForgeNewInstallTask extends Task<GameInstancePatch> {

    /// Runs one installer processor and checks its declared outputs.
    @NotNullByDefault
    private class ProcessorTask extends Task<@Nullable Void> {

        /// Profile entry describing the command and its expected outputs.
        private Processor processor;
        /// Processor variables shared by the tasks for this installation.
        private Map<String, @Nullable String> vars;

        /// Creates a task that resolves processor arguments against the supplied variables.
        public ProcessorTask(Processor processor, Map<String, @Nullable String> vars) {
            this.processor = processor;
            this.vars = vars;
            setSignificance(Task.Significance.MODERATE);
        }

        /// Checks existing artifacts and invokes this processor if its outputs are missing or invalid.
        @Override
        public @Nullable Void execute(TaskExecutionContext context) throws Exception {
            Map<String, String> outputs = new HashMap<>();
            boolean miss = false;

            for (Map.Entry<String, String> entry : processor.getOutputs().entrySet()) {
                @Nullable String key = entry.getKey();
                @Nullable String value = entry.getValue();

                key = parseLiteral(key, vars);
                value = parseLiteral(value, vars);

                if (key == null || value == null) {
                    throw new ArtifactMalformedException("Invalid forge installation configuration");
                }

                outputs.put(key, value);

                Path artifact = Paths.get(key);
                if (Files.exists(artifact)) {
                    String code;
                    try (InputStream stream = Files.newInputStream(artifact)) {
                        code = (DigestUtils.digestToString("SHA-1", stream));
                    }

                    if (!Objects.equals(code, value)) {
                        Files.delete(artifact);
                        LOG.info("Found existing file is not valid: " + artifact);

                        miss = true;
                    }
                } else {
                    miss = true;
                }
            }

            if (!processor.getOutputs().isEmpty() && !miss) {
                return null;
            }

            Path jar = gameRepository.getLayout().getArtifactFile(processor.getJar());
            if (!Files.isRegularFile(jar))
                throw new FileNotFoundException("Game processor file not found, should be downloaded in preprocess");

            @Nullable String mainClass;
            try (JarFile jarFile = new JarFile(jar.toFile())) {
                mainClass = jarFile.getManifest().getMainAttributes().getValue(Attributes.Name.MAIN_CLASS);
            }

            if (StringUtils.isBlank(mainClass))
                throw new Exception("Game processor jar does not have main class " + jar);

            List<String> command = new ArrayList<>();
            command.add(JavaRuntime.getDefault().getBinary().toString());
            command.add("-cp");

            List<String> classpath = new ArrayList<>(processor.getClasspath().size() + 1);
            for (Artifact artifact : processor.getClasspath()) {
                Path file = gameRepository.getLayout().getArtifactFile(artifact);
                if (!Files.isRegularFile(file))
                    throw new Exception("Game processor dependency missing");
                classpath.add(file.toString());
            }
            classpath.add(jar.toString());
            command.add(String.join(File.pathSeparator, classpath));

            command.add(mainClass);

            List<String> args = new ArrayList<>(processor.getArgs().size());
            for (String arg : processor.getArgs()) {
                @Nullable String parsed = parseLiteral(arg, vars);
                if (parsed == null)
                    throw new ArtifactMalformedException("Invalid forge installation configuration");
                args.add(parsed);
            }

            command.addAll(args);

            LOG.info("Executing external processor " + processor.getJar().toString() + ", command line: " + new CommandBuilder().addAll(command).toString());
            int exitCode = SystemUtils.callExternalProcess(command);
            if (exitCode != 0)
                throw new IOException("Game processor exited abnormally with code " + exitCode);

            for (Map.Entry<String, String> entry : outputs.entrySet()) {
                Path artifact = Paths.get(entry.getKey());
                if (!Files.isRegularFile(artifact))
                    throw new FileNotFoundException("File missing: " + artifact);

                String code;
                try (InputStream stream = Files.newInputStream(artifact)) {
                    code = DigestUtils.digestToString("SHA-1", stream);
                }

                if (!Objects.equals(code, entry.getValue())) {
                    if (!ZlibUtils.IS_ZLIB_COMPATIBLE && FileUtils.getExtension(artifact).equals("jar")) {
                        // Forge/NeoForge generates JARs dynamically during installation.
                        // When native compression libraries such as zlib-ng are in use,
                        // the resulting JAR may be compressed differently, causing its
                        // SHA-1 hash to differ from the expected value recorded in the
                        // install profile. In this case, fall back to verifying that the
                        // file is at least a structurally valid ZIP/JAR archive.
                        try {
                            FileDownloadTask.ZIP_INTEGRITY_CHECK_HANDLER.checkIntegrity(artifact, artifact);
                            LOG.info("Ignoring SHA-1 mismatch for " + artifact + " due to non-standard zlib compression output");
                            continue;
                        } catch (Exception ignored) {
                        }
                    }


                    Files.delete(artifact);
                    throw new ChecksumMismatchException("SHA-1", entry.getValue(), code);
                }
            }
            return null;
        }
    }

    /// Provides repository and download services for the installation.
    private final DefaultDependencyManager dependencyManager;
    /// Repository used to locate installed libraries.
    private final DefaultGameRepository gameRepository;
    /// Manifest of the target instance.
    private final GameInstanceManifest manifest;
    /// Source vanilla client JAR copied before processors are invoked.
    private final Path minecraftJar;
    /// Installer JAR containing the installation profile.
    private final Path installer;

    /// Version recorded in the resulting patch.
    private final String selfVersion;

    /// Creates a Forge processor installation task.
    ///
    /// @param dependencyManager repository-scoped download services
    /// @param manifest          working manifest receiving the Forge patch
    /// @param minecraftJar      source vanilla client JAR copied for processor use
    /// @param selfVersion       Forge version recorded in the returned patch
    /// @param installer         Forge installer JAR
    public ForgeNewInstallTask(
            DefaultDependencyManager dependencyManager,
            GameInstanceManifest manifest,
            Path minecraftJar,
            String selfVersion,
            Path installer) {
        this.dependencyManager = dependencyManager;
        this.gameRepository = dependencyManager.getGameRepository();
        this.manifest = manifest;
        this.minecraftJar = minecraftJar;
        this.installer = installer;
        this.selfVersion = selfVersion;

        setSignificance(Task.Significance.MAJOR);
    }

    /// Expands embedded variables and removes quoting and escapes.
    ///
    /// @throws IllegalArgumentException if a token is missing or the pattern is malformed
    private static String replaceTokens(Map<String, @Nullable String> tokens, String value) {
        StringBuilder buf = new StringBuilder();
        for (int x = 0; x < value.length(); x++) {
            char c = value.charAt(x);
            if (c == '\\') {
                if (x == value.length() - 1)
                    throw new IllegalArgumentException("Illegal pattern (Bad escape): " + value);
                buf.append(value.charAt(++x));
            } else if (c == '{' || c == '\'') {
                StringBuilder key = new StringBuilder();
                for (int y = x + 1; y <= value.length(); y++) {
                    if (y == value.length())
                        throw new IllegalArgumentException("Illegal pattern (Unclosed " + c + "): " + value);
                    char d = value.charAt(y);
                    if (d == '\\') {
                        if (y == value.length() - 1)
                            throw new IllegalArgumentException("Illegal pattern (Bad escape): " + value);
                        key.append(value.charAt(++y));
                    } else {
                        if (c == '{' && d == '}') {
                            x = y;
                            break;
                        }
                        if (c == '\'' && d == '\'') {
                            x = y;
                            break;
                        }
                        key.append(d);
                    }
                }
                if (c == '\'') {
                    buf.append(key);
                } else {
                    if (!tokens.containsKey(key.toString()))
                        throw new IllegalArgumentException("Illegal pattern: " + value + " Missing Key: " + key);
                    buf.append(tokens.get(key.toString()));
                }
            } else {
                buf.append(c);
            }
        }
        return buf.toString();
    }

    /// Resolves a variable, quoted string, or artifact path and applies the converter to other expanded text.
    /// Returns `null` for a standalone variable without a value.
    ///
    /// @throws E if the converter fails
    private <E extends Exception> @Nullable String parseLiteral(
            String literal,
            Map<String, @Nullable String> var,
            ExceptionalFunction<String, String, E> plainConverter) throws E {
        if (StringUtils.isSurrounded(literal, "{", "}"))
            return var.get(StringUtils.removeSurrounding(literal, "{", "}"));
        else if (StringUtils.isSurrounded(literal, "'", "'"))
            return StringUtils.removeSurrounding(literal, "'");
        else if (StringUtils.isSurrounded(literal, "[", "]"))
            return gameRepository.getLayout().getArtifactFile(Artifact.fromDescriptor(StringUtils.removeSurrounding(literal, "[", "]"))).toString();
        else
            return plainConverter.apply(replaceTokens(var, literal));
    }

    /// Resolves a processor argument, returning `null` for a standalone variable without a value.
    private @Nullable String parseLiteral(String literal, Map<String, @Nullable String> var) {
        return parseLiteral(literal, var, ExceptionalFunction.identity());
    }

    /// Maps option names to resolved arguments, using an empty string for flags and `null` for unresolved variables.
    private Map<String, @Nullable String> parseOptions(List<String> args, Map<String, @Nullable String> vars) {
        Map<String, @Nullable String> options = new LinkedHashMap<>();
        @Nullable String optionName = null;
        for (String arg : args) {
            if (arg.startsWith("--")) {
                if (optionName != null) {
                    options.put(optionName, "");
                }
                optionName = arg.substring(2);
            } else {
                if (optionName == null) {
                    // ignore
                } else {
                    options.put(optionName, parseLiteral(arg, vars));
                    optionName = null;
                }
            }
        }
        if (optionName != null) {
            options.put(optionName, "");
        }
        return options;
    }

    /// Returns a direct download task for a client mappings request with a version and output path, or `null` otherwise.
    private @Nullable Task<?> patchDownloadMojangMappingsTask(Processor processor, Map<String, @Nullable String> vars) {
        Map<String, @Nullable String> options = parseOptions(processor.getArgs(), vars);
        if (!"DOWNLOAD_MOJMAPS".equals(options.get("task")) || !"client".equals(options.get("side")))
            return null;
        @Nullable String version = options.get("version");
        @Nullable String output = options.get("output");
        if (version == null || output == null)
            return null;

        LOG.info("Patching DOWNLOAD_MOJMAPS task");
        return new GameInstanceJsonDownloadTask(version, dependencyManager)
                .thenComposeAsync(json -> {
                    @Nullable DownloadInfo mappings = fromNonNullJson(json, GameInstanceManifest.class)
                            .getDownloads().get(DownloadType.CLIENT_MAPPINGS);
                    if (mappings == null) {
                        throw new Exception("client_mappings download info not found");
                    }

                    DownloadProvider downloadProvider = dependencyManager.getDownloadProvider();
                    DownloadCandidates mappingsUrl = downloadProvider.getDownloadCandidates(mappings.getUrl());
                    var mappingsTask = new FileDownloadTask(
                            mappingsUrl,
                            Path.of(output),
                            FileDownloadTask.IntegrityCheck.of("SHA-1", mappings.getSha1()));
                    mappingsTask.setCaching(true);
                    mappingsTask.setCacheRepository(dependencyManager.getCacheRepository());
                    return mappingsTask;
                });
    }

    /// Creates the processor task, substituting a download for a supported mappings operation.
    private Task<?> createProcessorTask(Processor processor, Map<String, @Nullable String> vars) {
        @Nullable Task<?> task = patchDownloadMojangMappingsTask(processor, vars);
        if (task == null) {
            task = new ProcessorTask(processor, vars);
        }
        return task;
    }

    /// Resolves installer libraries, runs client processors in order, and returns the completed patch.
    @Override
    public GameInstancePatch execute(TaskExecutionContext context) throws Exception {
        ForgeNewInstallProfile profile;
        GameInstanceManifest forgeVersion;
        try (FileSystem fs = CompressingUtils.createReadOnlyZipFileSystem(installer)) {
            profile = JsonUtils.fromNonNullJson(Files.readString(fs.getPath("install_profile.json")), ForgeNewInstallProfile.class);
            forgeVersion = JsonUtils.fromNonNullJson(Files.readString(fs.getPath(profile.getJson())), GameInstanceManifest.class);

            for (Library library : profile.getLibraries()) {
                Path file = fs.getPath("maven").resolve(library.getPath());
                if (Files.exists(file)) {
                    Path dest = gameRepository.getLayout().getLibraryFile(manifest.id(), library);
                    FileUtils.copyFile(file, dest);
                }
            }

            if (profile.getPath().isPresent()) {
                Path mainJar = profile.getPath().get().getPath(fs.getPath("maven"));
                if (Files.exists(mainJar)) {
                    Path dest = gameRepository.getLayout().getArtifactFile(profile.getPath().get());
                    FileUtils.copyFile(mainJar, dest);
                }
            }
        } catch (ZipException ex) {
            throw new ArtifactMalformedException("Malformed forge installer file", ex);
        }

        context.run(new GameLibrariesTask(dependencyManager, manifest, true, profile.getLibraries()));

        if (!Files.isRegularFile(minecraftJar)) {
            throw new FileNotFoundException("Minecraft client JAR not found: " + minecraftJar);
        }
        Path tempDir = Files.createTempDirectory("forge_installer");
        try (Closeable cleanup = () -> FileUtils.deleteDirectory(tempDir)) {
            // External processors must not receive the shared cache path.
            Path isolatedMinecraftJar = tempDir.resolve("minecraft.jar");
            FileUtils.copyFile(minecraftJar, isolatedMinecraftJar);

            Map<String, @Nullable String> vars = new HashMap<>();

            try (FileSystem fs = CompressingUtils.createReadOnlyZipFileSystem(installer)) {
                for (Map.Entry<String, String> entry : profile.getData().entrySet()) {
                    String key = entry.getKey();
                    String value = entry.getValue();

                    vars.put(key, parseLiteral(value,
                            Collections.emptyMap(),
                            str -> {
                                Path dest = Files.createTempFile(tempDir, null, null);
                                FileUtils.copyFile(fs.getPath(str), dest);
                                return dest.toString();
                            }));
                }
            } catch (ZipException ex) {
                throw new ArtifactMalformedException("Malformed forge installer file", ex);
            }

            vars.put("SIDE", "client");
            vars.put("MINECRAFT_JAR", FileUtils.getAbsolutePath(isolatedMinecraftJar));
            vars.put("MINECRAFT_VERSION", profile.getMinecraft());
            vars.put("ROOT", FileUtils.getAbsolutePath(gameRepository.getBaseDirectory()));
            vars.put("INSTALLER", installer.toAbsolutePath().toString());
            vars.put("LIBRARY_DIR", FileUtils.getAbsolutePath(gameRepository.getLayout().getLibrariesDirectory()));

            List<Processor> processors = profile.getProcessors();
            TaskProgress progress = context.progress();
            progress.update(0, processors.size());

            int completed = 0;
            for (Processor processor : processors) {
                context.run(createProcessorTask(processor, vars));
                progress.update(++completed, processors.size());
            }
            context.run(dependencyManager.checkComponentCompletionAsync(forgeVersion, true));

            return GameInstancePatch.fromManifest(
                    forgeVersion,
                    GameComponentType.FORGE.getPatchId(),
                    selfVersion,
                    GameInstancePatch.PRIORITY_LOADER);
        }
    }
}

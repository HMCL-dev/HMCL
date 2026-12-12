// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.download.optifine;

import org.jackhuang.hmcl.download.*;
import org.jackhuang.hmcl.download.game.GameDownloadTask;
import org.jackhuang.hmcl.download.game.GameLibrariesTask;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.ASMUtils;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.platform.CommandBuilder;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.util.platform.SystemUtils;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.jackhuang.hmcl.download.UnsupportedInstallationException.NEO_FORGE_OPTIFINE_K3_PRE3;

/**
 * <b>Note</b>: OptiFine should be installed in the end.
 *
 * @author huangyuhui
 */
public final class OptiFineInstallTask extends Task<GameInstancePatch> {

    private final DefaultGameRepository gameRepository;
    private final DefaultDependencyManager dependencyManager;
    private final GameInstanceManifest manifest;
    private final OptiFineRemoteVersion remote;
    /// Vanilla client JAR used as patcher input.
    private final Path minecraftJar;
    private final @Nullable Path installer;
    private final List<Task<?>> dependents = new ArrayList<>(0);
    private final List<Task<?>> dependencies = new ArrayList<>(1);
    private @Nullable Path dest;

    private final Library optiFineLibrary;
    private final Library optiFineInstallerLibrary;

    /// Creates an OptiFine task that downloads its installer.
    ///
    /// @param dependencyManager repository-scoped download services
    /// @param manifest          working manifest receiving the OptiFine patch
    /// @param remoteVersion     selected OptiFine version
    /// @param minecraftJar      vanilla client JAR for the target Minecraft version
    public OptiFineInstallTask(
            DefaultDependencyManager dependencyManager,
            GameInstanceManifest manifest,
            OptiFineRemoteVersion remoteVersion,
            Path minecraftJar) {
        this(dependencyManager, manifest, remoteVersion, minecraftJar, null);
    }

    /// Creates an OptiFine task with an optional local installer.
    ///
    /// @param dependencyManager repository-scoped download services
    /// @param manifest          working manifest receiving the OptiFine patch
    /// @param remoteVersion     selected OptiFine version
    /// @param minecraftJar      vanilla client JAR for the target Minecraft version
    /// @param installer         local installer JAR, or `null` to download it
    public OptiFineInstallTask(
            DefaultDependencyManager dependencyManager,
            GameInstanceManifest manifest,
            OptiFineRemoteVersion remoteVersion,
            Path minecraftJar,
            @Nullable Path installer) {
        this.dependencyManager = dependencyManager;
        this.gameRepository = dependencyManager.getGameRepository();
        this.manifest = manifest;
        this.remote = remoteVersion;
        this.minecraftJar = minecraftJar;
        this.installer = installer;

        String mavenVersion = remote.getGameVersion() + "_" + remote.getSelfVersion();

        optiFineLibrary = new Library(new Artifact("optifine", "OptiFine", mavenVersion));

        optiFineInstallerLibrary = new Library(
                new Artifact("optifine", "OptiFine", mavenVersion, "installer"), null,
                new LibrariesDownloadInfo(new LibraryDownloadInfo(
                        "optifine/OptiFine/" + mavenVersion + "/OptiFine-" + mavenVersion + "-installer.jar",
                        remote.getUrls().get(0).toString()))
        );
    }

    @Override
    public boolean doPreExecute() {
        return true;
    }

    @Override
    public void preExecute() throws Exception {
        Path installerFile = Files.createTempFile("optifine-installer", ".jar");
        dest = installerFile;

        if (installer == null) {
            DownloadProvider downloadProvider = dependencyManager.getDownloadProvider();
            var task = new FileDownloadTask(
                    downloadProvider.getDownloadCandidates(remote),
                    installerFile, null);
            task.setCacheRepository(dependencyManager.getCacheRepository());
            task.setCaching(true);
            dependents.add(task);
        } else {
            FileUtils.copyFile(installer, installerFile);
        }
    }

    @Override
    public Collection<Task<?>> getDependents() {
        return dependents;
    }

    @Override
    public Collection<Task<?>> getDependencies() {
        return dependencies;
    }

    @Override
    public boolean isRelyingOnDependencies() {
        return false;
    }

    @Override
    public void execute() throws Exception {
        if (!Files.isRegularFile(minecraftJar)) {
            throw new IOException("Minecraft client JAR not found: " + minecraftJar);
        }
        Path installerFile = Objects.requireNonNull(dest);
        String originalMainClass = manifest.mainClass();
        if (!GameComponentAnalyzer.FORGE_OPTIFINE_MAIN.contains(originalMainClass)) {
            throw new UnsupportedInstallationException(UnsupportedInstallationException.UNSUPPORTED_LAUNCH_WRAPPER);
        }

        checkNeoForgeCompatibility(manifest, remote.getGameVersion().toString(), installerFile);

        List<Library> libraries = new ArrayList<>(4);
        libraries.add(optiFineLibrary);

        Path optiFineInstallerLibraryPath = gameRepository.getLayout().getLibraryFile(manifest.id(), optiFineInstallerLibrary);
        FileUtils.copyFile(installerFile, optiFineInstallerLibraryPath);

        try (FileSystem fs2 = CompressingUtils.createWritableZipFileSystem(optiFineInstallerLibraryPath)) {
            Files.deleteIfExists(fs2.getPath("/META-INF/mods.toml"));
        }

        // Install launch wrapper modified by OptiFine
        boolean hasLaunchWrapper = false;
        try (FileSystem fs = CompressingUtils.createReadOnlyZipFileSystem(installerFile)) {
            Path optiFineLibraryPath = gameRepository.getLayout().getLibraryFile(manifest.id(), optiFineLibrary);
            if (Files.exists(fs.getPath("optifine/Patcher.class"))) {
                String[] command = {
                        JavaRuntime.getDefault().getBinary().toString(),
                        "-cp",
                        installerFile.toString(),
                        "optifine.Patcher",
                        minecraftJar.toAbsolutePath().normalize().toString(),
                        installerFile.toString(),
                        optiFineLibraryPath.toString()
                };
                int exitCode = SystemUtils.callExternalProcess(command);
                if (exitCode != 0)
                    throw new IOException("OptiFine patcher failed, command: " + new CommandBuilder().addAll(Arrays.asList(command)));
            } else {
                FileUtils.copyFile(installerFile, optiFineLibraryPath);
            }

            try (FileSystem fs2 = CompressingUtils.createWritableZipFileSystem(optiFineLibraryPath)) {
                Files.deleteIfExists(fs2.getPath("/META-INF/mods.toml"));
            }

            Path launchWrapper2 = fs.getPath("launchwrapper-2.0.jar");
            if (Files.exists(launchWrapper2)) {
                Library launchWrapper = new Library(new Artifact("optifine", "launchwrapper", "2.0"));
                Path launchWrapperFile = gameRepository.getLayout().getLibraryFile(manifest.id(), launchWrapper);
                Files.createDirectories(launchWrapperFile.toAbsolutePath().getParent());
                FileUtils.copyFile(launchWrapper2, launchWrapperFile);
                hasLaunchWrapper = true;
                libraries.add(launchWrapper);
            }

            Path launchWrapperVersionText = fs.getPath("launchwrapper-of.txt");
            if (Files.exists(launchWrapperVersionText)) {
                String launchWrapperVersion = Files.readString(launchWrapperVersionText).trim();
                Path launchWrapperJar = fs.getPath("launchwrapper-of-" + launchWrapperVersion + ".jar");

                Library launchWrapper = new Library(new Artifact("optifine", "launchwrapper-of", launchWrapperVersion));

                if (Files.exists(launchWrapperJar)) {
                    Path launchWrapperFile = gameRepository.getLayout().getLibraryFile(manifest.id(), launchWrapper);
                    Files.createDirectories(launchWrapperFile.toAbsolutePath().getParent());
                    FileUtils.copyFile(launchWrapperJar, launchWrapperFile);

                    hasLaunchWrapper = true;
                    libraries.add(launchWrapper);
                }
            }

            Path buildofText = fs.getPath("buildof.txt");
            if (Files.exists(buildofText)) {
                String buildof = Files.readString(buildofText).trim();
                VersionNumber buildofVer = VersionNumber.asVersion(buildof);

                if (GameComponentAnalyzer.BOOTSTRAP_LAUNCHER_MAIN.equals(originalMainClass)) {
                    // OptiFine H1 Pre2+ is compatible with Forge 1.17
                    if (buildofVer.compareTo("20210924-190833") < 0) {
                        throw new UnsupportedInstallationException(UnsupportedInstallationException.FORGE_1_17_OPTIFINE_H1_PRE2);
                    }
                }
            }
        }

        if (!hasLaunchWrapper) {
            libraries.add(new Library(new Artifact("net.minecraft", "launchwrapper", "1.12")));
        }

        setResult(new GameInstancePatch(
                GameComponentType.OPTIFINE.getPatchId(),
                remote.getSelfVersion(),
                10000,
                new Arguments().addGameArguments("--tweakClass", "optifine.OptiFineTweaker"),
                GameComponentAnalyzer.LAUNCH_WRAPPER_MAIN,
                libraries
        ));

        dependencies.add(new GameLibrariesTask(dependencyManager, manifest, true, getResult().getLibraries()));
    }

    /// Creates a task that installs OptiFine from a local installer JAR.
    ///
    /// @param dependencyManager repository-scoped download services
    /// @param manifest           working manifest receiving the OptiFine patch
    /// @param gameVersion       Minecraft version expected by the installation
    /// @param installer         the OptiFine installer JAR
    /// @return the task producing the OptiFine patch
    /// @throws IOException              if the installer is malformed or unsupported
    /// @throws VersionMismatchException if the installer targets another Minecraft version
    /// @throws UnsupportedInstallationException if NeoForge is installed and the OptiFine build
    ///                                  lacks the module descriptor NeoForge needs
    public static Task<GameInstancePatch> install(
            DefaultDependencyManager dependencyManager,
            GameInstanceManifest manifest,
            String gameVersion,
            Path installer) throws IOException, VersionMismatchException, UnsupportedInstallationException {
        OptiFineRemoteVersion remoteVersion = readInstallerVersion(installer, gameVersion);
        checkNeoForgeCompatibility(manifest, gameVersion, installer);
        return new GameDownloadTask(dependencyManager, manifest)
                .thenComposeAsync(minecraftJar -> new OptiFineInstallTask(
                        dependencyManager, manifest, remoteVersion, minecraftJar, installer));
    }

    private static void checkNeoForgeCompatibility(
            GameInstanceManifest manifest,
            String gameVersion,
            Path installerFile) throws IOException, UnsupportedInstallationException {
        GameComponentAnalyzer analyzer = GameComponentAnalyzer.analyze(manifest, GameVersionNumber.asGameVersion(gameVersion));
        if (!analyzer.has(GameComponentType.NEO_FORGE))
            return;

        try (FileSystem fs = CompressingUtils.createReadOnlyZipFileSystem(installerFile)) {
            if (!Files.exists(fs.getPath(fs.getSeparator(), "srg", "META-INF", "neoforge.mods.toml")))
                throw new UnsupportedInstallationException(NEO_FORGE_OPTIFINE_K3_PRE3);
        }
    }

    /// Reads the installer's version fields and checks its Minecraft version against the target.
    static OptiFineRemoteVersion readInstallerVersion(Path installer, String gameVersion)
            throws IOException, VersionMismatchException {
        byte[] classFile;
        try (FileSystem fs = CompressingUtils.createReadOnlyZipFileSystem(installer)) {
            Path configClass = fs.getPath("Config.class");
            if (!Files.exists(configClass)) configClass = fs.getPath("net/optifine/Config.class");
            if (!Files.exists(configClass)) configClass = fs.getPath("notch/net/optifine/Config.class");
            if (!Files.exists(configClass)) throw new IOException("Unrecognized installer");
            classFile = Files.readAllBytes(configClass);
        }

        var fields = new ClassVisitor(Opcodes.ASM9) {
            /// Minecraft version required by the installer.
            private @Nullable String mcVersion;
            /// OptiFine edition, such as HD_U.
            private @Nullable String edition;
            /// Release identifier within the edition.
            private @Nullable String release;

            /// Collects the three string constants that identify the installer.
            @Override
            public @Nullable FieldVisitor visitField(int access, String name, String descriptor,
                                                     @Nullable String signature, @Nullable Object value) {
                if ((access & Opcodes.ACC_STATIC) != 0 && "Ljava/lang/String;".equals(descriptor) && value instanceof String text) {
                    switch (name) {
                        case "MC_VERSION" -> mcVersion = text;
                        case "OF_EDITION" -> edition = text;
                        case "OF_RELEASE" -> release = text;
                    }
                }
                return null;
            }
        };
        try {
            ClassReader reader = ASMUtils.newClassReaderWithoutVersionCheck(classFile);
            if (reader.readInt(0) != 0xCAFEBABE)
                throw new IOException("Malformed OptiFine Config.class");
            reader.accept(fields, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException e) {
            throw new IOException("Malformed OptiFine Config.class", e);
        }
        if (fields.mcVersion == null || fields.edition == null || fields.release == null)
            throw new IOException("Unrecognized OptiFine installer");
        if (!fields.mcVersion.equals(gameVersion))
            throw new VersionMismatchException(fields.mcVersion, gameVersion);

        return new OptiFineRemoteVersion(GameVersionNumber.asGameVersion(fields.mcVersion),
                fields.edition + "_" + fields.release, Collections.singletonList(""), false);
    }
}

// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import com.google.gson.JsonParseException;
import kala.compress.archivers.zip.ZipArchiveReader;
import kala.compress.archivers.zip.ZipArchiveEntry;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.modpack.*;
import org.jackhuang.hmcl.modpack.curse.CurseModpackProvider;
import org.jackhuang.hmcl.modpack.mcbbs.McbbsModpackManifest;
import org.jackhuang.hmcl.modpack.mcbbs.McbbsModpackProvider;
import org.jackhuang.hmcl.modpack.modrinth.ModrinthModpackProvider;
import org.jackhuang.hmcl.modpack.multimc.MultiMCComponents;
import org.jackhuang.hmcl.modpack.multimc.MultiMCInstanceConfiguration;
import org.jackhuang.hmcl.modpack.multimc.MultiMCModpackProvider;
import org.jackhuang.hmcl.modpack.server.ServerModpackManifest;
import org.jackhuang.hmcl.modpack.server.ServerModpackProvider;
import org.jackhuang.hmcl.modpack.server.ServerModpackRemoteInstallTask;
import org.jackhuang.hmcl.setting.*;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.PortablePath;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.i18n.LocalizedText;
import org.jackhuang.hmcl.util.io.CompressingUtils;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.Zipper;
import org.jackhuang.hmcl.util.tree.ArchiveFileTree;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static org.jackhuang.hmcl.util.Lang.mapOf;
import static org.jackhuang.hmcl.util.Pair.pair;

    /// Utilities for reading, installing, and applying modpack-specific game settings.
@NotNullByDefault
public final class ModpackHelper {
    /// Groups game files with the rest of the modpack downloads.
    private static final @Unmodifiable List<TaskStage.Hint> MODPACK_STAGE_HINTS = List.of(
            new TaskStage.Hint(InstallStage.MODPACK),
            new TaskStage.Hint(InstallStage.MODPACK_DOWNLOAD, List.of(InstallStage.ASSETS, InstallStage.LIBRARIES)));

    /// The maximum number of wrapping layers — nested archives or redundant root folders — that
    /// [ModpackHelper#resolveModpackArchive] strips while searching for the actual modpack archive.
    private static final int MAX_MODPACK_UNWRAP_DEPTH = 3;

    private ModpackHelper() {
    }

    private static final Map<String, ModpackProvider> providers = mapOf(
            pair(CurseModpackProvider.INSTANCE.getName(), CurseModpackProvider.INSTANCE),
            pair(McbbsModpackProvider.INSTANCE.getName(), McbbsModpackProvider.INSTANCE),
            pair(ModrinthModpackProvider.INSTANCE.getName(), ModrinthModpackProvider.INSTANCE),
            pair(MultiMCModpackProvider.INSTANCE.getName(), MultiMCModpackProvider.INSTANCE),
            pair(ServerModpackProvider.INSTANCE.getName(), ServerModpackProvider.INSTANCE),
            pair(HMCLModpackProvider.INSTANCE.getName(), HMCLModpackProvider.INSTANCE)
    );

    static {
        MultiMCComponents.setImplementation(Metadata.FULL_NAME + " v" + Metadata.VERSION);
    }

    @Nullable
    public static ModpackProvider getProviderByType(String type) {
        return providers.get(type);
    }

    public static boolean isFileModpackByExtension(Path file) {
        String ext = FileUtils.getExtension(file);
        return "zip".equals(ext) || "mrpack".equals(ext);
    }

    public static Modpack readModpackManifest(Path file) throws UnsupportedModpackException, ManuallyCreatedModpackException {
        try (ZipArchiveReader zipFile = CompressingUtils.openZipFile(file)) {
            // Order for trying detecting manifest is necessary here.
            // Do not change to iterating providers.
            for (ModpackProvider provider : new ModpackProvider[]{
                    McbbsModpackProvider.INSTANCE,
                    CurseModpackProvider.INSTANCE,
                    ModrinthModpackProvider.INSTANCE,
                    HMCLModpackProvider.INSTANCE,
                    MultiMCModpackProvider.INSTANCE,
                    ServerModpackProvider.INSTANCE}) {
                try {
                    return provider.readManifest(zipFile, file);
                } catch (Exception ignored) {
                }
            }
        } catch (IOException ignored) {
        }

        try {
            findMinecraftDirectoryInManuallyCreatedModpack(file.toString(), file);
            throw new ManuallyCreatedModpackException(file);
        } catch (IOException e) {
            // ignore it
        }

        throw new UnsupportedModpackException(file.toString());
    }

    /// Returns the actual modpack archive to install from a user-selected file.
    ///
    /// Modpacks in the wild are sometimes wrapped in ways the providers cannot read directly:
    /// the archive itself is packed inside another archive, or every entry sits below one
    /// redundant top-level folder. This method returns `file` unchanged when it is already
    /// recognizable, including a manually created modpack; otherwise it strips up to
    /// [ModpackHelper#MAX_MODPACK_UNWRAP_DEPTH] wrapping layers by extracting the single inner
    /// archive, or by repacking the entries without their common top-level folder, into a
    /// temporary file. Unwrapping continues through intermediate results that are not yet
    /// recognizable, so several redundant folder layers or a nested archive below them are
    /// stripped as well. The original file is returned when no recognizable modpack archive is
    /// found. The temporary files are deleted when the application exits.
    ///
    /// @param file the user-selected archive
    /// @return the archive the installation should read; possibly `file` itself
    /// @throws IOException if an intermediate archive cannot be read or written
    public static Path resolveModpackArchive(Path file) throws IOException {
        Path current = file;
        for (int depth = 0; depth < MAX_MODPACK_UNWRAP_DEPTH; depth++) {
            if (isRecognizedModpackArchive(current)) {
                return current;
            }

            Path unwrapped = unwrapModpackArchive(current);
            // The intermediate archive has been fully copied into `unwrapped`, so it is no
            // longer needed.
            if (current != file) {
                deleteTempModpackArchive(current);
            }
            if (unwrapped == null) {
                // No further wrapping layer; report the user-selected file to the caller.
                return file;
            }
            current = unwrapped;
        }

        // The last unwrapping result still needs the recognition check.
        if (isRecognizedModpackArchive(current)) {
            return current;
        }
        deleteTempModpackArchive(current);
        return file;
    }

    /// Returns whether the archive can be read as some kind of modpack.
    ///
    /// @param file the archive to check
    /// @return `true` when a manifest or a manually created modpack is recognized
    private static boolean isRecognizedModpackArchive(Path file) {
        try {
            readModpackManifest(file);
            return true;
        } catch (ManuallyCreatedModpackException e) {
            // A manually created modpack is installable as well, so it counts as recognized.
            return true;
        } catch (UnsupportedModpackException e) {
            return false;
        }
    }

    /// Strips one wrapping layer from the archive.
    ///
    /// @param file the wrapped archive
    /// @return the unwrapped archive, which may not be recognizable yet, or `null` when no
    ///         wrapping layer is found
    /// @throws IOException if the archive cannot be read or a temporary file cannot be written
    private static @Nullable Path unwrapModpackArchive(Path file) throws IOException {
        try (ZipArchiveReader zip = CompressingUtils.openZipFile(file)) {
            Path extracted = extractSingleInnerArchive(zip);
            if (extracted != null && isRecognizedModpackArchive(extracted)) {
                return extracted;
            }

            // The extracted archive may be an ordinary ZIP payload rather than the modpack
            // itself, so folder stripping is still tried before unwrapping the candidate.
            Path repacked = repackWithoutCommonRootFolder(zip);
            if (repacked != null && isRecognizedModpackArchive(repacked)) {
                if (extracted != null) {
                    deleteTempModpackArchive(extracted);
                }
                return repacked;
            }

            // Neither candidate is recognizable yet. Prefer the folder-stripped candidate:
            // it may still contain redundant folder layers to unwrap, while the extracted
            // archive is likely just an unrelated ZIP payload such as a resource pack.
            if (repacked != null) {
                if (extracted != null) {
                    deleteTempModpackArchive(extracted);
                }
                return repacked;
            }
            return extracted;
        }
    }

    /// Extracts the only archive entry inside the archive to a temporary file.
    ///
    /// @param zip the opened wrapper archive
    /// @return the extracted archive, or `null` when the archive does not contain exactly one
    ///         entry ending in `.zip` or `.mrpack`
    /// @throws IOException if the entry cannot be read or the temporary file cannot be written
    private static @Nullable Path extractSingleInnerArchive(ZipArchiveReader zip) throws IOException {
        ZipArchiveEntry innerArchive = null;
        for (ZipArchiveEntry entry : zip.getEntries()) {
            if (entry.isDirectory()) {
                continue;
            }
            String name = entry.getName();
            String fileName = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
            if (!fileName.endsWith(".zip") && !fileName.endsWith(".mrpack")) {
                continue;
            }
            // Two inner archives are ambiguous, so none of them is extracted.
            if (innerArchive != null) {
                return null;
            }
            innerArchive = entry;
        }
        if (innerArchive == null) {
            return null;
        }

        Path target = newTempModpackArchive();
        try (InputStream in = zip.getInputStream(innerArchive)) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }

    /// Repacks the entries of the archive without their common top-level folder.
    ///
    /// @param zip the opened archive
    /// @return the repacked archive, or `null` when the entries do not all sit below one and the
    ///         same top-level folder
    /// @throws IOException if the entries cannot be read or the temporary file cannot be written
    private static @Nullable Path repackWithoutCommonRootFolder(ZipArchiveReader zip) throws IOException {
        String prefix = null;
        for (ZipArchiveEntry entry : zip.getEntries()) {
            if (entry.isDirectory()) {
                continue;
            }
            String name = entry.getName();
            int index = name.indexOf('/');
            // An entry at the root means there is no redundant folder to strip.
            if (index < 0) {
                return null;
            }
            String topLevelFolder = name.substring(0, index + 1);
            if (prefix == null) {
                prefix = topLevelFolder;
            } else if (!prefix.equals(topLevelFolder)) {
                return null;
            }
        }
        if (prefix == null) {
            return null;
        }

        Path target = newTempModpackArchive();
        try (Zipper zipper = new Zipper(target)) {
            for (ZipArchiveEntry entry : zip.getEntries()) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (!name.startsWith(prefix)) {
                    // Defensive: cannot happen because `prefix` covers every file entry.
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    zipper.putStream(in, name.substring(prefix.length()));
                }
            }
        }
        return target;
    }

    /// Creates an empty temporary archive deleted when the application exits.
    ///
    /// @return the path of the created file
    /// @throws IOException if the temporary file cannot be created
    private static Path newTempModpackArchive() throws IOException {
        Path target = Files.createTempFile("hmcl-modpack-", ".zip");
        target.toFile().deleteOnExit();
        return target;
    }

    /// Deletes a temporary archive created by [ModpackHelper#newTempModpackArchive].
    ///
    /// @param file the temporary archive
    private static void deleteTempModpackArchive(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            // The file is deleted when the application exits anyway.
        }
    }

    public static String findMinecraftDirectoryInManuallyCreatedModpack(String modpackName, Path zipPath)
            throws IOException, UnsupportedModpackException {

        try (ArchiveFileTree<?, ?> tree = ArchiveFileTree.open(zipPath)) {
            ArchiveFileTree.Dir<?> rootDir = tree.getRoot();

            if (isMinecraftDirectory(rootDir)) {
                return "";
            }


            for (ArchiveFileTree.Dir<?> firstLayer : rootDir.getSubDirs().values()) {
                if (isMinecraftDirectory(firstLayer)) {
                    return firstLayer.getName();
                }

                for (ArchiveFileTree.Dir<?> secondLayer : firstLayer.getSubDirs().values()) {
                    if (isMinecraftDirectory(secondLayer)) {
                        return firstLayer.getName() + "/" + secondLayer.getName();
                    }
                }
            }
        }

        throw new UnsupportedModpackException(modpackName);
    }

    private static boolean isMinecraftDirectory(ArchiveFileTree.Dir<?> dir) {
        return dir.getSubDirs().containsKey("versions") && (dir.isRoot() || ".minecraft".equals(dir.getName()));
    }

    public static ModpackConfiguration<?> readModpackConfiguration(Path file) throws IOException {
        try {
            return JsonUtils.fromJsonFile(file, ModpackConfiguration.class);
        } catch (JsonParseException e) {
            throw new IOException("Malformed modpack configuration");
        }
    }

    public static Task<?> getInstallTask(HMCLGameRepository repository, ServerModpackManifest manifest, GameInstanceID instanceId, Modpack modpack) {
        return new ServerModpackRemoteInstallTask(repository.getDependency(), manifest, instanceId)
                .whenCompleteAsync((ignored, failure) -> finishInstall(repository, instanceId, failure))
                .withStage(InstallStage.MODPACK)
                .withStageHints(MODPACK_STAGE_HINTS);
    }

    /// Enables isolation after successful installation or a recoverable completion failure.
    private static void finishInstall(HMCLGameRepository repository, GameInstanceID instanceId, @Nullable Throwable failure) throws IOException {
        if (failure == null || (failure instanceof ModpackCompletionException && !(failure.getCause() instanceof FileNotFoundException))) {
            repository.refresh();
            repository.getInstance(instanceId).enableIsolation();
        }
    }

    public static boolean isExternalGameNameConflicts(String name) {
        return Files.exists(Paths.get("externalgames").resolve(name));
    }

    /// Extracts a manually created modpack and selects its new external game directory.
    public static Task<?> getInstallManuallyCreatedModpackTask(Path zipFile, String name) {
        if (isExternalGameNameConflicts(name)) {
            throw new IllegalArgumentException("name existing");
        }

        return new ManuallyCreatedModpackInstallTask(zipFile, name)
                .thenAcceptAsync(Schedulers.javafx(), location -> {
                    GameDirectory newGameDirectory = new GameDirectory(
                            GameDirectoryManager.newGameDirectoryId(),
                            LocalizedText.plain(name),
                            PortablePath.fromPath(location));
                    GameDirectoryManager.addLocalGameDirectory(newGameDirectory);
                    GameDirectoryManager.setSelectedGameDirectory(newGameDirectory);
                })
                .withStage(InstallStage.MODPACK)
                .withStageHints(InstallStage.MODPACK);
    }

    public static Task<?> getInstallTask(HMCLGameRepository repository, Path zipFile, GameInstanceID instanceId, Modpack modpack, @Nullable String iconUrl) {
        return getInstallTask(repository, zipFile, instanceId, modpack, iconUrl, null);
    }

    /// Creates an install task that respects optional-file selection.
    ///
    /// @param repository      the target repository
    /// @param zipFile         the modpack archive
    /// @param instanceId      the new instance id
    /// @param modpack         the parsed modpack
    /// @param iconUrl         the optional icon URL, or `null`
    /// @param excludedFiles keys of optional files the user chose not to install; `null` means install all.
    ///                        When non-null, must not contain `null` elements.
    /// @return the install task
    public static Task<?> getInstallTask(
            HMCLGameRepository repository,
            Path zipFile,
            GameInstanceID instanceId,
            Modpack modpack,
            @Nullable String iconUrl,
            @Nullable Set<String> excludedFiles) {
        Task<?> installTask = modpack.getInstallTask(repository.getDependency(), zipFile, instanceId, iconUrl, excludedFiles)
                .whenCompleteAsync((ignored, failure) -> finishInstall(repository, instanceId, failure));
        if (modpack.getManifest() instanceof MultiMCInstanceConfiguration)
            return installTask
                    .thenCompose(createMultiMCPostInstallTask(repository, (MultiMCInstanceConfiguration) modpack.getManifest(), instanceId))
                    .withStage(InstallStage.MODPACK)
                    .withStageHints(MODPACK_STAGE_HINTS);
        else if (modpack.getManifest() instanceof McbbsModpackManifest)
            return installTask
                    .thenCompose(createMcbbsPostInstallTask(repository, (McbbsModpackManifest) modpack.getManifest(), instanceId))
                    .withStage(InstallStage.MODPACK)
                    .withStageHints(MODPACK_STAGE_HINTS);
        else
            return installTask
                    .withStage(InstallStage.MODPACK)
                    .withStageHints(MODPACK_STAGE_HINTS);
    }

    /// Updates a server modpack with backup, repository refresh, and modpack stage hints.
    public static Task<Void> getUpdateTask(HMCLGameRepository repository, ServerModpackManifest manifest, GameInstanceID instanceId, ModpackConfiguration<?> configuration) throws UnsupportedModpackException {
        switch (configuration.getType()) {
            case ServerModpackRemoteInstallTask.MODPACK_TYPE: {
                HMCLGameInstance instance = repository.getInstance(instanceId);
                return new ModpackUpdateTask(
                        instance,
                        new ServerModpackRemoteInstallTask(repository.getDependency(), manifest, instance))
                        .thenCompose(repository.refreshAsync())
                        .withStage(InstallStage.MODPACK)
                        .withStageHints(MODPACK_STAGE_HINTS);
            }
            default:
                throw new UnsupportedModpackException();
        }
    }

    public static Task<?> getUpdateTask(HMCLGameRepository repository, Path zipFile, GameInstanceID instanceId, ModpackConfiguration<?> configuration) throws UnsupportedModpackException, ManuallyCreatedModpackException, MismatchedModpackTypeException {
        return getUpdateTask(repository, zipFile, instanceId, configuration, null);
    }

    /// Creates an update task that respects optional-file selection.
    ///
    /// @param repository      the target repository
    /// @param zipFile         the modpack archive
    /// @param instanceId      the instance to update
    /// @param configuration   the existing modpack configuration
    /// @param excludedFiles keys of optional files the user chose not to install; `null` means install all.
    ///                        When non-null, must not contain `null` elements.
    /// @return the update task
    public static Task<?> getUpdateTask(
            HMCLGameRepository repository,
            Path zipFile,
            GameInstanceID instanceId,
            ModpackConfiguration<?> configuration,
            @Nullable Set<String> excludedFiles)
            throws UnsupportedModpackException, ManuallyCreatedModpackException, MismatchedModpackTypeException {
        Modpack modpack = ModpackHelper.readModpackManifest(zipFile);
        @Nullable ModpackProvider provider = getProviderByType(configuration.getType());
        if (provider == null) {
            throw new UnsupportedModpackException();
        }
        if (modpack.getManifest() instanceof MultiMCInstanceConfiguration)
            return provider.createUpdateTask(repository.getDependency(), repository.getInstance(instanceId), zipFile, modpack, excludedFiles)
                    .thenComposeAsync(() -> createMultiMCPostUpdateTask(repository, (MultiMCInstanceConfiguration) modpack.getManifest(), instanceId))
                    .thenCompose(repository.refreshAsync())
                    .withStage(InstallStage.MODPACK)
                    .withStageHints(MODPACK_STAGE_HINTS);
        else
            return provider.createUpdateTask(repository.getDependency(), repository.getInstance(instanceId), zipFile, modpack, excludedFiles)
                    .thenCompose(repository.refreshAsync())
                    .withStage(InstallStage.MODPACK)
                    .withStageHints(MODPACK_STAGE_HINTS);
    }

    public static void toGameSettings(MultiMCInstanceConfiguration c, GameSettings.Instance setting) {
        setting.getOverrideProperties().add(GameSettings.PROPERTY_RUNNING_DIRECTORY);

        if (c.isOverrideJavaLocation()) {
            setting.getOverrideProperties().add(GameSettings.PROPERTY_JAVA_TYPE);
            setting.getOverrideProperties().add(GameSettings.PROPERTY_CUSTOM_JAVA_PATH);
            setting.javaTypeProperty().setValue(JavaVersionType.CUSTOM);
            setting.customJavaPathProperty().setValue(Objects.requireNonNullElse(c.getJavaPath(), ""));
        }

        if (c.isOverrideMemory()) {
            setting.getOverrideProperties().addAll(List.of(
                    GameSettings.PROPERTY_AUTO_MEMORY,
                    GameSettings.PROPERTY_PERM_SIZE,
                    GameSettings.PROPERTY_MAX_MEMORY,
                    GameSettings.PROPERTY_MIN_MEMORY
            ));
            setting.permSizeProperty().setValue(Optional.ofNullable(c.getPermGen()).map(Object::toString).orElse(""));
            if (c.getMaxMemory() != null)
                setting.maxMemoryProperty().setValue(c.getMaxMemory());
            setting.minMemoryProperty().setValue(c.getMinMemory());
        }

        if (c.isOverrideCommands()) {
            setting.getOverrideProperties().addAll(List.of(
                    GameSettings.PROPERTY_COMMAND_WRAPPER,
                    GameSettings.PROPERTY_PRE_LAUNCH_COMMAND
            ));
            setting.commandWrapperProperty().setValue(Objects.requireNonNullElse(c.getWrapperCommand(), ""));
            setting.preLaunchCommandProperty().setValue(Objects.requireNonNullElse(c.getPreLaunchCommand(), ""));
        }

        if (c.isOverrideJavaArgs()) {
            setting.getOverrideProperties().add(GameSettings.PROPERTY_JVM_OPTIONS);
            setting.jvmOptionsProperty().setValue(Objects.requireNonNullElse(c.getJvmArgs(), ""));
        }

        if (c.isOverrideConsole()) {
            setting.getOverrideProperties().add(GameSettings.PROPERTY_SHOW_LOGS);
            setting.showLogsProperty().setValue(c.isShowConsole());
        }

        if (c.isOverrideWindow()) {
            setting.getOverrideProperties().addAll(List.of(
                    GameSettings.PROPERTY_WINDOW_TYPE,
                    GameSettings.PROPERTY_WIDTH,
                    GameSettings.PROPERTY_HEIGHT
            ));
            setting.windowTypeProperty().setValue(c.isFullscreen() ? GameWindowType.FULLSCREEN : GameWindowType.WINDOWED);
            if (c.getWidth() != null)
                setting.widthProperty().setValue(c.getWidth().doubleValue());
            if (c.getHeight() != null)
                setting.heightProperty().setValue(c.getHeight().doubleValue());
        }
    }

    private static void applyCommandAndJvmSettings(MultiMCInstanceConfiguration c, GameSettings.Instance setting) {
        if (c.isOverrideCommands()) {
            setting.getOverrideProperties().addAll(List.of(
                    GameSettings.PROPERTY_COMMAND_WRAPPER,
                    GameSettings.PROPERTY_PRE_LAUNCH_COMMAND
            ));
            setting.commandWrapperProperty().setValue(Lang.nonNull(c.getWrapperCommand(), ""));
            setting.preLaunchCommandProperty().setValue(Lang.nonNull(c.getPreLaunchCommand(), ""));
        }

        if (c.isOverrideJavaArgs()) {
            setting.getOverrideProperties().add(GameSettings.PROPERTY_JVM_OPTIONS);
            setting.jvmOptionsProperty().setValue(Lang.nonNull(c.getJvmArgs(), ""));
        }
    }

    private static Task<Void> createMultiMCPostUpdateTask(HMCLGameRepository repository, MultiMCInstanceConfiguration manifest, GameInstanceID instanceId) {
        return Task.runAsync(Schedulers.javafx(), () -> {
            GameSettings.Instance setting = Objects.requireNonNull(repository.getInstanceGameSettingsOrCreate(instanceId));
            ModpackHelper.applyCommandAndJvmSettings(manifest, setting);
        });
    }

    private static Task<Void> createMultiMCPostInstallTask(HMCLGameRepository repository, MultiMCInstanceConfiguration manifest, GameInstanceID instanceId) {
        return Task.runAsync(Schedulers.javafx(), () -> {
            GameSettings.Instance setting = Objects.requireNonNull(repository.getInstanceGameSettingsOrCreate(instanceId));
            ModpackHelper.toGameSettings(manifest, setting);
        });
    }

    private static Task<Void> createMcbbsPostInstallTask(HMCLGameRepository repository, McbbsModpackManifest manifest, GameInstanceID instanceId) {
        return Task.runAsync(Schedulers.javafx(), () -> {
            GameSettings.Effective effective = repository.getEffectiveGameSettings(instanceId);
            if (manifest.getLaunchInfo().getMinMemory() > effective.getMaxMemory()) {
                GameSettings.Instance setting = Objects.requireNonNull(repository.getInstanceGameSettingsOrCreate(instanceId));
                setting.getOverrideProperties().addAll(List.of(
                        GameSettings.PROPERTY_AUTO_MEMORY,
                        GameSettings.PROPERTY_MIN_MEMORY,
                        GameSettings.PROPERTY_MAX_MEMORY,
                        GameSettings.PROPERTY_PERM_SIZE
                ));
                setting.autoMemoryProperty().setValue(effective.getInheritable(GameSettings::autoMemoryProperty));
                setting.minMemoryProperty().setValue(effective.getInheritable(GameSettings::minMemoryProperty));
                setting.maxMemoryProperty().setValue(manifest.getLaunchInfo().getMinMemory());
                setting.permSizeProperty().setValue(effective.getInheritable(GameSettings::permSizeProperty));
            }
        });
    }
}

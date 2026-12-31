// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.gradle.l10n;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.TaskAction;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/// Fails when any translation file is not synchronized with the reference file.
///
/// Unlike [SyncTranslations], this task never modifies translation files. It reports
/// the files whose contents would change so that contributors can run
/// `./gradlew syncTranslations` and commit the result.
@NotNullByDefault
public abstract class CheckSyncTranslations extends DefaultTask {

    /// Returns the UTF-8 reference file that defines the expected layout.
    @InputFile
    public abstract RegularFileProperty getSourceFile();

    /// Returns the UTF-8 translation files to inspect; the reference file must not be included.
    @InputFiles
    public abstract ConfigurableFileCollection getTranslationFiles();

    /// Verifies that every translation file already matches its synchronized form.
    ///
    /// @throws IOException if an input cannot be read
    /// @throws GradleException if any translation file is not synchronized, the reference has
    /// duplicate keys, or the reference file is also listed as a translation
    @TaskAction
    public void run() throws IOException {
        check(getSourceFile().get().getAsFile().toPath(), getTranslationFiles().getFiles());
    }

    /// Fails if synchronizing the given files would change any of them.
    ///
    /// @param source the UTF-8 reference file that defines the expected layout
    /// @param translationFiles the UTF-8 translation files to inspect; the reference file must
    /// not be included
    /// @throws IOException if an input cannot be read
    /// @throws GradleException if any translation file is not synchronized or the inputs are invalid
    static void check(Path source, Iterable<File> translationFiles) throws IOException {
        Map<Path, String> updates = SyncTranslations.findUpdates(source, translationFiles);
        if (!updates.isEmpty()) {
            @Unmodifiable List<String> names = updates.keySet().stream()
                    .map(path -> path.getFileName().toString())
                    .toList();
            throw new GradleException("Translation files are not synchronized: " + String.join(", ", names)
                    + ". Run ./gradlew syncTranslations and commit the changes.");
        }
    }
}

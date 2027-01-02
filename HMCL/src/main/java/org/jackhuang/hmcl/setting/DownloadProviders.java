// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.setting;

import javafx.beans.InvalidationListener;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.HMCLDownloadProvider;
import org.jackhuang.hmcl.task.FetchTask;
import org.jackhuang.hmcl.ui.FXUtils;

import static org.jackhuang.hmcl.setting.SettingsManager.settings;
import static org.jackhuang.hmcl.task.FetchTask.DEFAULT_CONCURRENCY;

/// Synchronizes the shared download provider and concurrency limit with launcher settings.
public final class DownloadProviders {
    /// Prevents instantiation.
    private DownloadProviders() {
    }

    /// Launcher download provider, including any BMCLAPI address override.
    private static final HMCLDownloadProvider PROVIDER = createProvider();

    /// Builds the launcher provider with trailing slashes removed from the BMCLAPI root.
    private static HMCLDownloadProvider createProvider() {
        String root = DownloadProvider.BMCLAPI_ROOT.href();
        int end = root.length();
        while (end > 0 && root.charAt(end - 1) == '/')
            end--;
        return new HMCLDownloadProvider(root.substring(0, end));
    }

    /// Initializes download provider settings and synchronizes download thread settings.
    public static void init() {
        InvalidationListener onChangeDownloadThreads = observable -> {
            FetchTask.setDownloadExecutorConcurrency(settings().autoDownloadThreadsProperty().get()
                    ? DEFAULT_CONCURRENCY
                    : settings().downloadThreadsProperty().get());
        };
        settings().autoDownloadThreadsProperty().addListener(onChangeDownloadThreads);
        settings().downloadThreadsProperty().addListener(onChangeDownloadThreads);
        onChangeDownloadThreads.invalidated(null);

        FXUtils.onChangeAndOperate(settings().versionListSourceProperty(), PROVIDER::setVersionListSource);
        FXUtils.onChangeAndOperate(settings().fileDownloadSourceProperty(), PROVIDER::setFileSource);
    }

    /// Returns the shared provider with the current source preferences.
    public static DownloadProvider getDownloadProvider() {
        return PROVIDER;
    }

}

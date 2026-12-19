// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import javafx.application.Platform;
import org.jackhuang.hmcl.countly.CrashReport;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.ui.CrashWindow;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/**
 * @author huangyuhui
 */
public final class CrashReporter implements Thread.UncaughtExceptionHandler {
    private final boolean showCrashWindow;

    public CrashReporter(boolean showCrashWindow) {
        this.showCrashWindow = showCrashWindow;
    }

    @Override
    public void uncaughtException(Thread t, Throwable e) {
        LOG.error("Uncaught exception in thread " + t.getName(), e);

        try {
            CrashReport report = new CrashReport(t, e);
            if (!report.shouldBeReport())
                return;

            LOG.error(report.getDisplayText());
            Platform.runLater(() -> {
                if (showCrashWindow) {
                    var window = CrashWindow.getInstance();
                    window.addCrashReport(report);
                    window.show();
                }
            });
        } catch (Throwable handlingException) {
            LOG.error("Unable to handle uncaught exception", handlingException);
            SettingsManager.shutdown();
            LOG.shutdown();
        }
    }
}

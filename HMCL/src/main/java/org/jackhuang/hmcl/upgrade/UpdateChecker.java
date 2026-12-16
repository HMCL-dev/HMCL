// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.upgrade;

import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.BooleanBinding;
import javafx.beans.property.*;
import javafx.beans.value.ObservableBooleanValue;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.PackageInfo;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.LinkedHashMap;

import static org.jackhuang.hmcl.setting.SettingsManager.settings;
import static org.jackhuang.hmcl.util.Lang.*;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public final class UpdateChecker {
    private UpdateChecker() {
    }

    /// Holds the most recently fetched remote version, or `null` before a successful check.
    private static final ObjectProperty<@Nullable RemoteVersion> latestVersion = new SimpleObjectProperty<>();
    /// Tracks whether [#latestVersion] represents an actionable update over [Metadata#VERSION].
    private static final BooleanBinding outdated = Bindings.createBooleanBinding(
            () -> {
                @Nullable RemoteVersion latest = latestVersion.get();
                if (latest == null || isDevelopmentVersion(Metadata.VERSION)) {
                    return false;
                } else if (latest.force()
                        || Metadata.isNightly()
                        || latest.channel() == UpdateChannel.NIGHTLY
                        || latest.channel() != UpdateChannel.getChannel()) {
                    return !latest.version().equals(Metadata.VERSION);
                } else {
                    return VersionNumber.compare(Metadata.VERSION, latest.version()) < 0;
                }
            },
            latestVersion);
    private static final ReadOnlyBooleanWrapper checkingUpdate = new ReadOnlyBooleanWrapper(false);
    private static final ReadOnlyObjectWrapper<@Nullable Throwable> error = new ReadOnlyObjectWrapper<>();

    /// Returns whether background update checking is enabled under the active packaging policy.
    public static boolean isCheckEnabled() {
        @Nullable PackageInfo packageInfo = PackageInfo.getCurrent();
        return packageInfo == null || packageInfo.update().check();
    }

    /// Returns whether startup update bubbles and automatic update dialogs are allowed.
    public static boolean isAutoPromptEnabled() {
        @Nullable PackageInfo packageInfo = PackageInfo.getCurrent();
        return packageInfo == null || packageInfo.update().autoPrompt();
    }

    /// Returns whether switching update channels is locked by the active packaging policy.
    public static boolean isChannelLocked() {
        @Nullable PackageInfo packageInfo = PackageInfo.getCurrent();
        return packageInfo != null && packageInfo.update().channelLocked();
    }

    /// Triggers the initial update check when permitted by the active packaging policy.
    public static void init() {
        if (!isCheckEnabled()) {
            return;
        }
        boolean preview = !isChannelLocked() && settings().acceptPreviewUpdateProperty().get();
        requestCheckUpdate(UpdateChannel.getChannel(), preview);
    }

    /// Returns the most recently fetched remote version, or `null` if none is available.
    public static @Nullable RemoteVersion getLatestVersion() {
        return latestVersion.get();
    }

    /// Returns the observable property holding the latest fetched remote version.
    public static ReadOnlyObjectProperty<@Nullable RemoteVersion> latestVersionProperty() {
        return latestVersion;
    }

    public static boolean isOutdated() {
        return outdated.get();
    }

    public static ObservableBooleanValue outdatedProperty() {
        return outdated;
    }

    public static boolean isCheckingUpdate() {
        return checkingUpdate.get();
    }

    public static ReadOnlyBooleanProperty checkingUpdateProperty() {
        return checkingUpdate.getReadOnlyProperty();
    }

    public static ReadOnlyObjectProperty<@Nullable Throwable> errorProperty() {
        return error.getReadOnlyProperty();
    }

    private static RemoteVersion checkUpdate(UpdateChannel channel, boolean preview) throws IOException {
        if (!IntegrityChecker.DISABLE_SELF_INTEGRITY_CHECK && !IntegrityChecker.isSelfVerified()) {
            throw new SelfVerificationException();
        }

        var query = new LinkedHashMap<String, String>();
        query.put("version", Metadata.VERSION);
        query.put("channel", preview ? channel.channelName + "-preview" : channel.channelName);

        String url = NetworkUtils.withQuery(Metadata.HMCL_UPDATE_URL, query);
        return RemoteVersion.fetch(channel, preview, url);
    }

    private static boolean isDevelopmentVersion(String version) {
        return version.contains("@") || // eg. @develop@
                version.contains("SNAPSHOT"); // eg. 3.5.SNAPSHOT
    }

    /// Asynchronously checks for updates on `channel` when update checking is enabled.
    ///
    /// When [#isChannelLocked()] is `true`, the build's own channel is enforced and preview builds
    /// are excluded regardless of the supplied arguments.
    public static void requestCheckUpdate(UpdateChannel channel, boolean preview) {
        if (!isCheckEnabled()) {
            return;
        }
        UpdateChannel effectiveChannel = isChannelLocked() ? UpdateChannel.getChannel() : channel;
        boolean effectivePreview = !isChannelLocked() && preview;

        Platform.runLater(() -> {
            if (isCheckingUpdate() || error.get() instanceof SelfVerificationException)
                return;

            if (!IntegrityChecker.DISABLE_SELF_INTEGRITY_CHECK && Boolean.FALSE.equals(IntegrityChecker.getSelfVerified())) {
                latestVersion.set(null);
                error.set(new SelfVerificationException());
                return;
            }

            checkingUpdate.set(true);

            thread(() -> {
                @Nullable RemoteVersion result = null;
                @Nullable Throwable t = null;
                try {
                    result = checkUpdate(effectiveChannel, effectivePreview);
                    LOG.info("Latest version (" + effectiveChannel + ", preview=" + effectivePreview + ") is " + result);
                } catch (Throwable e) {
                    t = e;
                    LOG.warning("Failed to check for update", e);
                }
                @Nullable Throwable throwable = t;

                @Nullable RemoteVersion finalResult = result;
                Platform.runLater(() -> {
                    if (throwable != null) {
                        latestVersion.set(null);
                        error.set(throwable);
                    } else {
                        error.set(null);
                        latestVersion.set(finalResult);
                    }
                    checkingUpdate.set(false);
                });
            }, "Update Checker", true);
        });
    }
}

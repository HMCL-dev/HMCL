// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.terracotta;

import com.google.gson.JsonParseException;
import com.google.gson.annotations.SerializedName;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyDoubleProperty;
import javafx.beans.property.ReadOnlyDoubleWrapper;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.terracotta.profile.TerracottaProfile;
import org.jackhuang.hmcl.terracotta.provider.AbstractTerracottaProvider;
import org.jackhuang.hmcl.util.InvocationDispatcher;
import org.jackhuang.hmcl.util.ProgressThrottle;
import org.jackhuang.hmcl.util.gson.JsonSubtype;
import org.jackhuang.hmcl.util.gson.JsonType;
import org.jackhuang.hmcl.util.gson.TolerableValidationException;
import org.jackhuang.hmcl.util.gson.Validation;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

public abstract sealed class TerracottaState {
    protected TerracottaState() {
    }

    public boolean isUIFakeState() {
        return false;
    }

    public boolean isForkOf(TerracottaState state) {
        return false;
    }

    public static final class Bootstrap extends TerracottaState {
        static final Bootstrap INSTANCE = new Bootstrap();

        private Bootstrap() {
        }
    }

    public static final class Uninitialized extends TerracottaState {
        private final boolean hasLegacy;

        Uninitialized(boolean hasLegacy) {
            this.hasLegacy = hasLegacy;
        }

        public boolean hasLegacy() {
            return hasLegacy;
        }
    }

    /// Tracks a bundle download and coordinates installation with a local archive.
    public static final class Preparing extends TerracottaState implements AbstractTerracottaProvider.DownloadContext {
        /// Latest download progress visible to the UI, initially indeterminate.
        private final ReadOnlyDoubleWrapper progress = new ReadOnlyDoubleWrapper(-1);
        /// The download selected by the provider before its body starts.
        private volatile @Nullable Task<?> downloadTask;

        /// Whether the pending download still owns the right to install the bundle.
        private final AtomicBoolean hasInstallFence;

        /// Creates the preparation state for a download or local installation.
        Preparing(boolean hasInstallFence) {
            this.hasInstallFence = new AtomicBoolean(hasInstallFence);
        }

        /// Returns the JavaFX download fraction, initially indeterminate.
        public ReadOnlyDoubleProperty progressProperty() {
            return progress.getReadOnlyProperty();
        }

        /// Claims the right to install once, returning false if it is no longer available.
        public boolean requestInstallFence() {
            return hasInstallFence.compareAndSet(true, false);
        }

        /// Returns whether the right to install is still available.
        public boolean hasInstallFence() {
            return hasInstallFence.get();
        }

        /// {@inheritDoc}
        @Override
        public void trackDownload(Task<?> task) {
            downloadTask = task;
        }

        /// Publishes throttled progress from the selected download on the JavaFX thread.
        TaskListener downloadListener() {
            return new TaskListener() {
                /// Limits progress submissions for this download.
                private final ProgressThrottle throttle = new ProgressThrottle();
                /// Coalesces accepted updates until the JavaFX thread consumes them.
                private final InvocationDispatcher<Double> updates = InvocationDispatcher.runOn(Platform::runLater, progress::set);

                /// {@inheritDoc}
                @Override
                public synchronized void onTaskProgress(Task<?> task, double fraction) {
                    if (task == downloadTask && throttle.shouldReport(fraction))
                        updates.accept(fraction);
                }
            };
        }

        /// {@inheritDoc}
        @Override
        public void checkCancellation() {
            if (!hasInstallFence()) {
                throw new CancellationException("User has installed terracotta from local archives.");
            }
        }
    }

    public static final class Launching extends TerracottaState {
        Launching() {
        }
    }

    static abstract sealed class PortSpecific extends TerracottaState {
        transient int port;

        protected PortSpecific(int port) {
            this.port = port;
        }
    }

    @JsonType(
            property = "state",
            subtypes = {
                    @JsonSubtype(clazz = Waiting.class, name = "waiting"),
                    @JsonSubtype(clazz = HostScanning.class, name = "host-scanning"),
                    @JsonSubtype(clazz = HostStarting.class, name = "host-starting"),
                    @JsonSubtype(clazz = HostOK.class, name = "host-ok"),
                    @JsonSubtype(clazz = GuestConnecting.class, name = "guest-connecting"),
                    @JsonSubtype(clazz = GuestStarting.class, name = "guest-starting"),
                    @JsonSubtype(clazz = GuestOK.class, name = "guest-ok"),
                    @JsonSubtype(clazz = Exception.class, name = "exception"),
            }
    )
    static abstract sealed class Ready extends PortSpecific {
        @SerializedName("index")
        final int index;

        @SerializedName("state")
        private final String state;

        Ready(int port, int index, String state) {
            super(port);
            this.index = index;
            this.state = state;
        }

        @Override
        public boolean isUIFakeState() {
            return this.index == -1;
        }
    }

    public static final class Unknown extends PortSpecific {
        Unknown(int port) {
            super(port);
        }
    }

    public static final class Waiting extends Ready {
        Waiting(int port, int index, String state) {
            super(port, index, state);
        }
    }

    public static final class HostScanning extends Ready {
        HostScanning(int port, int index, String state) {
            super(port, index, state);
        }
    }

    public static final class HostStarting extends Ready {
        HostStarting(int port, int index, String state) {
            super(port, index, state);
        }
    }

    public static final class HostOK extends Ready implements Validation {
        @SerializedName("room")
        private final String code;

        @SerializedName("profile_index")
        private final int profileIndex;

        @SerializedName("profiles")
        private final List<TerracottaProfile> profiles;

        HostOK(int port, int index, String state, String code, int profileIndex, List<TerracottaProfile> profiles) {
            super(port, index, state);
            this.code = code;
            this.profileIndex = profileIndex;
            this.profiles = profiles;
        }

        @Override
        public void validate() throws JsonParseException, TolerableValidationException {
            if (code == null) {
                throw new JsonParseException("code is null");
            }
            if (profiles == null) {
                throw new JsonParseException("profiles is null");
            }
        }

        public String getCode() {
            return code;
        }

        public List<TerracottaProfile> getProfiles() {
            return profiles;
        }

        @Override
        public boolean isForkOf(TerracottaState state) {
            return state instanceof HostOK hostOK && this.index - hostOK.index <= profileIndex;
        }
    }

    public static final class GuestConnecting extends Ready {
        GuestConnecting(int port, int index, String state) {
            super(port, index, state);
        }
    }

    public static final class GuestStarting extends Ready {
        public enum Difficulty {
            UNKNOWN,
            EASIEST,
            SIMPLE,
            MEDIUM,
            TOUGH
        }

        @SerializedName("difficulty")
        private final Difficulty difficulty;

        GuestStarting(int port, int index, String state, Difficulty difficulty) {
            super(port, index, state);
            this.difficulty = difficulty;
        }

        public Difficulty getDifficulty() {
            return difficulty;
        }
    }

    public static final class GuestOK extends Ready implements Validation {
        @SerializedName("url")
        private final String url;

        @SerializedName("profile_index")
        private final int profileIndex;

        @SerializedName("profiles")
        private final List<TerracottaProfile> profiles;

        GuestOK(int port, int index, String state, String url, int profileIndex, List<TerracottaProfile> profiles) {
            super(port, index, state);
            this.url = url;
            this.profileIndex = profileIndex;
            this.profiles = profiles;
        }

        @Override
        public void validate() throws JsonParseException, TolerableValidationException {
            if (profiles == null) {
                throw new JsonParseException("profiles is null");
            }
        }

        public String getUrl() {
            return url;
        }

        public List<TerracottaProfile> getProfiles() {
            return profiles;
        }

        @Override
        public boolean isForkOf(TerracottaState state) {
            return state instanceof GuestOK guestOK && this.index - guestOK.index <= profileIndex;
        }
    }

    public static final class Exception extends Ready implements Validation {
        public enum Type {
            PING_HOST_FAIL,
            PING_HOST_RST,
            GUEST_ET_CRASH,
            HOST_ET_CRASH,
            PING_SERVER_RST,
            SCAFFOLDING_INVALID_RESPONSE
        }

        private static final TerracottaState.Exception.Type[] LOOKUP = Type.values();

        @SerializedName("type")
        private final int type;

        Exception(int port, int index, String state, int type) {
            super(port, index, state);
            this.type = type;
        }

        @Override
        public void validate() throws JsonParseException, TolerableValidationException {
            if (type < 0 || type >= LOOKUP.length) {
                throw new JsonParseException(String.format("Type must between [0, %s)", LOOKUP.length));
            }
        }

        public Type getType() {
            return LOOKUP[type];
        }
    }

    public static final class Fatal extends TerracottaState {
        public enum Type {
            OS,
            NETWORK,
            INSTALL,
            TERRACOTTA,
            UNKNOWN;
        }

        private final Type type;

        public Fatal(Type type) {
            this.type = type;
        }

        public Type getType() {
            return type;
        }

        public boolean isRecoverable() {
            return this.type != Type.UNKNOWN;
        }
    }
}

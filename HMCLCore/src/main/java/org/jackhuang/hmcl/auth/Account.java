// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.auth;

import com.google.gson.JsonObject;
import com.google.gson.annotations.SerializedName;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.beans.Observable;

import javafx.beans.binding.Bindings;
import javafx.beans.binding.ObjectBinding;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import org.jackhuang.hmcl.auth.yggdrasil.Texture;
import org.jackhuang.hmcl.auth.yggdrasil.TextureType;
import org.jackhuang.hmcl.util.ToStringBuilder;
import org.jackhuang.hmcl.util.gson.JsonSerializable;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.gson.Validation;
import org.jackhuang.hmcl.util.javafx.ObservableHelper;
import org.jetbrains.annotations.MustBeInvokedByOverriders;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 *
 * @author huangyuhui
 */
@NotNullByDefault
public abstract class Account implements Observable {
    /// The serialized account ID property name.
    public static final String PROPERTY_ACCOUNT_ID = "accountID";

    /// The stable ID of this account entry.
    private final AccountID accountID;

    /// Creates an account.
    ///
    /// @param accountID the stable account entry ID
    protected Account(AccountID accountID) {
        this.accountID = Objects.requireNonNull(accountID);
    }

    /// Returns the stable ID of this account entry.
    public AccountID getAccountID() {
        return accountID;
    }

    /**
     * @return the profile name
     */
    public abstract String getProfileName();

    /**
     * @return the profile ID
     */
    public abstract UUID getProfileID();

    /**
     * Login with stored credentials.
     *
     * @throws CredentialExpiredException when the stored credentials has expired, in which case a password login will be performed
     */
    public abstract AuthInfo logIn() throws AuthenticationException;

    /**
     * Play offline.
     *
     * @return the specific offline player's info.
     */
    public abstract AuthInfo playOffline() throws AuthenticationException;

    public boolean canUploadSkin() {
        return false;
    }

    public void uploadSkin(boolean isSlim, Path file) throws AuthenticationException, UnsupportedOperationException {
        throw new UnsupportedOperationException("Unsupported Operation");
    }

    /// Writes public account metadata into the target JSON object.
    ///
    /// Metadata is stored in `accounts.json` and must not contain credentials or cached private profile data.
    ///
    /// The target object is owned by the caller. Implementations may only mutate it during this method call and must
    /// not retain a reference to it.
    @MustBeInvokedByOverriders
    public void writeMetadata(JsonObject metadata) {
        metadata.addProperty(PROPERTY_ACCOUNT_ID, accountID.toString());
    }

    /// Writes private account data into the target JSON object.
    ///
    /// Private data is stored outside `accounts.json` and may contain credentials or cached profile data.
    ///
    /// The target object is owned by the caller. Implementations may only mutate it during this method call and must
    /// not retain a reference to it.
    @MustBeInvokedByOverriders
    public void writePrivateData(JsonObject privateData) {
    }

    public void clearCache() {
    }

    private final BooleanProperty portable = new SimpleBooleanProperty(false);

    public BooleanProperty portableProperty() {
        return portable;
    }

    public boolean isPortable() {
        return portable.get();
    }

    public void setPortable(boolean value) {
        this.portable.set(value);
    }

    /// Returns the stable account ID for the given serialized account record.
    ///
    /// @param storage the serialized account record
    /// @return the stable account ID, or `null` if the account record has no valid account ID
    public static @Nullable AccountID getAccountID(JsonObject storage) {
        @Nullable String accountID = JsonUtils.getString(storage, PROPERTY_ACCOUNT_ID);
        if (accountID == null) {
            return null;
        }

        try {
            return AccountID.parse(accountID);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /// Reads an account ID from serialized account storage.
    ///
    /// @param storage the account storage object
    /// @return the parsed account ID
    /// @throws IllegalArgumentException if the storage has no valid account ID
    public static AccountID readAccountID(JsonObject storage) {
        @Nullable String accountID = JsonUtils.getString(storage, PROPERTY_ACCOUNT_ID);
        if (accountID == null) {
            throw new IllegalArgumentException("accountID is missing");
        }

        return AccountID.parse(accountID);
    }

    private final ObservableHelper helper = new ObservableHelper(this);

    @Override
    public void addListener(InvalidationListener listener) {
        helper.addListener(listener);
    }

    @Override
    public void removeListener(InvalidationListener listener) {
        helper.removeListener(listener);
    }

    /**
     * Called when the account has changed.
     * This method can be called from any thread.
     */
    protected void invalidate() {
        Platform.runLater(helper::invalidate);
    }

    public ObjectBinding<Optional<Map<TextureType, Texture>>> getTextures() {
        return Bindings.createObjectBinding(Optional::empty);
    }

    @Override
    public final int hashCode() {
        return Objects.hash(portable.get(), accountID);
    }

    @Override
    public final boolean equals(@Nullable Object obj) {
        if (this == obj)
            return true;
        if (!(obj instanceof Account))
            return false;

        Account another = (Account) obj;
        return isPortable() == another.isPortable() && accountID.equals(another.accountID);
    }

    @Override
    public String toString() {
        return new ToStringBuilder(this)
                .append("accountID", accountID)
                .append("profileName", getProfileName())
                .append("profileID", getProfileID())
                .append("portable", isPortable())
                .toString();
    }

    /// Provides access to an authenticated account's friendships and presence.
    @NotNullByDefault
    public interface FriendControl {
        /// Fetches friends and pending requests.
        FriendResponse getFriendList() throws IOException;

        /// Updates the relationship with a player identified by name or profile UUID.
        FriendResponse updateFriend(@Nullable String name, @Nullable UUID uuid, FriendUpdateType updateType) throws IOException;

        /// The friendship and pending request lists returned by the server.
        ///
        /// @param friends the confirmed friendships
        /// @param incomingRequests the requests received by this account
        /// @param outgoingRequests the requests sent by this account
        /// @param empty whether the server reports that all three lists are empty
        @JsonSerializable
        @NotNullByDefault
        record FriendResponse(
                @SerializedName("friends") List<FriendItem> friends,
                @SerializedName("incomingRequests") List<FriendItem> incomingRequests,
                @SerializedName("outgoingRequests") List<FriendItem> outgoingRequests,
                @SerializedName("empty") boolean empty) implements Validation {
            /// Treats omitted lists from the service as empty lists.
            public FriendResponse(@Nullable List<FriendItem> friends, @Nullable List<FriendItem> incomingRequests,
                                  @Nullable List<FriendItem> outgoingRequests, boolean empty) {
                this.friends = Objects.requireNonNullElse(friends, List.of());
                this.incomingRequests = Objects.requireNonNullElse(incomingRequests, List.of());
                this.outgoingRequests = Objects.requireNonNullElse(outgoingRequests, List.of());
                this.empty = empty;
            }

            @Override
            public void validate() {
                for (var items : List.of(friends, incomingRequests, outgoingRequests)) {
                    for (var item : items) Validation.requireNonNull(item, "Missing friend entry");
                }
            }
        }

        /// Identifies a friend or the other player in a pending request.
        ///
        /// @param profileId the player's profile UUID
        /// @param name the player's display name
        @JsonSerializable
        @NotNullByDefault
        record FriendItem(
                @SerializedName("profileId") UUID profileId,
                @SerializedName("name") String name) implements Validation {
            @Override
            public void validate() {
                Validation.requireNonNull(profileId, "Missing friend profile ID");
                Validation.requireNonNull(name, "Missing friend name");
            }
        }

        /// Operations supported by the friend update endpoint.
        @NotNullByDefault
        enum FriendUpdateType {
            /// Sends or accepts a friend request.
            ADD,
            /// Removes a friend, rejects a request, or revokes a request.
            REMOVE,
        }
    }
}

// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXDialogLayout;
import com.jfoenix.controls.JFXSpinner;
import javafx.geometry.Insets;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.text.TextFlow;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.construct.DialogCloseEvent;
import org.jackhuang.hmcl.ui.construct.JFXHyperlink;
import org.jackhuang.hmcl.upgrade.RemoteVersion;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.parser.Parser;
import org.jsoup.parser.StreamParser;
import org.jsoup.select.Selector;

import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.jackhuang.hmcl.Metadata.CHANGELOG_URL;
import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Displays the changes for a proposed launcher update and asks whether to install it.
@NotNullByDefault
public final class UpgradeDialog extends JFXDialogLayout {

    /// Loads the changelog for the target channel asynchronously and runs `updateRunnable` on acceptance.
    public UpgradeDialog(RemoteVersion remoteVersion, Runnable updateRunnable) {
        Label heading = new Label(i18n("update.changelog"));
        heading.setPadding(new Insets(0, 0, 8, 0));
        setHeading(heading);
        setBody(new JFXSpinner());

        String url = CHANGELOG_URL + remoteVersion.channel().channelName + ".html";

        Task.<@Nullable TextFlow>supplyAsync(Schedulers.io(), () -> {
            VersionNumber targetVersion = VersionNumber.asVersion(remoteVersion.version());
            VersionNumber currentVersion = VersionNumber.asVersion(Metadata.VERSION);
            if (targetVersion.compareTo(currentVersion) <= 0)
                // Downgrade update, no need to display changelog
                return null;

            @Unmodifiable List<Node> changes;
            var connection = WebURL.toURL(url).openConnection();
            connection.setConnectTimeout(30 * 1000);
            connection.setReadTimeout(30 * 1000);
            connection.setRequestProperty("Accept-Encoding", "gzip");
            connection.setRequestProperty("Connection", "close");
            try (var response = connection.getInputStream();
                 var reader = new InputStreamReader("gzip".equalsIgnoreCase(connection.getContentEncoding())
                         ? IOUtils.wrapFromGZip(response) : response, UTF_8);
                 var parser = new StreamParser(Parser.htmlParser()).parse(reader, connection.getURL().toExternalForm())) {
                changes = readChangelog(parser, currentVersion, targetVersion);
            }

            HTMLRenderer renderer = new HTMLRenderer(uri -> {
                LOG.info("Open link: " + uri);
                FXUtils.openLink(uri.toString());
            });

            if (changes.isEmpty()) {
                LOG.warning("Changelog not found for " + targetVersion + " at " + url);
                Element list = new Element("ul");
                list.appendElement("li").text(i18n("update.changelog.empty"));
                return renderer.appendNode(list).mergeLineBreaks().render();
            }

            changes.forEach(renderer::appendNode);

            renderer.mergeLineBreaks();
            return renderer.render();
        }).whenCompleteAsync(Schedulers.javafx(), (@Nullable TextFlow result, @Nullable Throwable exception) -> {
            if (exception == null) {
                if (result != null) {
                    ScrollPane scrollPane = new ScrollPane(result);
                    scrollPane.setFitToWidth(true);
                    ScrollUtils.installSmoothScrolling(scrollPane);
                    setBody(scrollPane);
                } else {
                    setBody();
                }
            } else {
                LOG.warning("Failed to load update log, trying to open it in browser", exception);
                FXUtils.openLink(url);
                setBody();
            }
        }).start();

        JFXHyperlink openInBrowser = new JFXHyperlink(i18n("web.view_in_browser"));
        openInBrowser.setExternalLink(url);

        JFXButton updateButton = new JFXButton(i18n("update.accept"));
        updateButton.getStyleClass().add("dialog-accept");
        updateButton.setOnAction(e -> updateRunnable.run());

        JFXButton cancelButton = new JFXButton(i18n("button.cancel"));
        cancelButton.getStyleClass().add("dialog-cancel");
        cancelButton.setOnAction(e -> fireEvent(new DialogCloseEvent()));

        setActions(openInBrowser, updateButton, cancelButton);
        onEscPressed(this, cancelButton::fire);
    }

    /// Reads changelog entries from `targetVersion` down to, but excluding, `currentVersion`.
    /// Derives the heading level from the target heading and stops streaming at the first peer heading
    /// with a blank/missing version or a version no newer than `currentVersion`.
    /// Returns an empty list if `targetVersion` is not found.
    ///
    /// @throws IOException if reading the changelog fails
    static @Unmodifiable List<Node> readChangelog(StreamParser parser,
                                                  VersionNumber currentVersion,
                                                  VersionNumber targetVersion) throws IOException {
        String target = targetVersion.toString();
        if (target.isBlank())
            return List.of();

        var versionedHeadings = Selector.evaluatorOf(":is(h1, h2, h3, h4, h5, h6)[data-version]");
        @Nullable Element first = null;
        for (@Nullable Element heading = parser.selectNext(versionedHeadings); heading != null; heading = parser.selectNext(versionedHeadings)) {
            if (target.equals(heading.attr("data-version"))) {
                first = heading;
                break;
            }
        }
        if (first == null)
            return List.of();

        @Nullable Element parent = first.parent();
        boolean inSection = parent != null && parent.nameIs("section");
        Element start = inSection ? parent : first;
        @Nullable Element container = start.parent();

        var peerHeadings = Selector.evaluatorOf(inSection ? "section > " + first.normalName() : first.normalName());
        @Nullable Element end = null;
        for (@Nullable Element heading = parser.selectNext(peerHeadings); heading != null; heading = parser.selectNext(peerHeadings)) {
            @Nullable Element entry = inSection ? heading.parent() : heading;
            if (entry == null || entry == start || entry.parent() != container)
                continue;

            String version = heading.attr("data-version");
            if (version.isBlank() || currentVersion.compareTo(version) >= 0) {
                end = entry;
                break;
            }
        }

        List<Node> changes = new ArrayList<>();
        if (inSection) {
            for (@Nullable Element node = start; node != null && node != end; node = node.nextElementSibling())
                changes.add(node);
        } else {
            for (@Nullable Node node = start; node != null && node != end; node = node.nextSibling())
                changes.add(node);
        }
        return List.copyOf(changes);
    }
}

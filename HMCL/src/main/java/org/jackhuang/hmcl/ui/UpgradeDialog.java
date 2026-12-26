// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXDialogLayout;
import com.jfoenix.controls.JFXSpinner;
import javafx.geometry.Insets;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.construct.DialogCloseEvent;
import org.jackhuang.hmcl.ui.construct.JFXHyperlink;
import org.jackhuang.hmcl.upgrade.RemoteVersion;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.parser.Parser;
import org.jsoup.parser.StreamParser;
import org.jsoup.select.Selector;

import java.io.InputStreamReader;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.jackhuang.hmcl.Metadata.CHANGELOG_URL;
import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public final class UpgradeDialog extends JFXDialogLayout {

    public UpgradeDialog(RemoteVersion remoteVersion, Runnable updateRunnable) {
        Label heading = new Label(i18n("update.changelog"));
        heading.setPadding(new Insets(0, 0, 8, 0));
        setHeading(heading);
        setBody(new JFXSpinner());

        String url = CHANGELOG_URL + remoteVersion.channel().channelName + ".html";

        Task.supplyAsync(Schedulers.io(), () -> {
            VersionNumber targetVersion = VersionNumber.asVersion(remoteVersion.version());
            VersionNumber currentVersion = VersionNumber.asVersion(Metadata.VERSION);
            if (targetVersion.compareTo(currentVersion) <= 0)
                // Downgrade update, no need to display changelog
                return null;

            String selector = "section.hmcl-changelog-item:has(> h2[data-version=\"%s\"])".formatted(targetVersion);
            Element start;
            Element end = null;
            var connection = WebURL.toURL(url).openConnection();
            connection.setConnectTimeout(30 * 1000);
            connection.setReadTimeout(30 * 1000);
            connection.setRequestProperty("Accept-Encoding", "gzip");
            connection.setRequestProperty("Connection", "close");
            try (var response = connection.getInputStream();
                 var reader = new InputStreamReader("gzip".equalsIgnoreCase(connection.getContentEncoding())
                         ? IOUtils.wrapFromGZip(response) : response, UTF_8);
                 var parser = new StreamParser(Parser.htmlParser()).parse(reader, connection.getURL().toExternalForm())) {
                start = parser.selectNext(selector);
                if (start != null) {
                    var headings = Selector.evaluatorOf(selector + " ~ section.hmcl-changelog-item");
                    for (Element next = parser.selectNext(headings); next != null; next = parser.selectNext(headings)) {
                        Element nextHeading = next.selectFirst("h2[data-version]");
                        String version = nextHeading != null ? nextHeading.attr("data-version") : null;
                        if (StringUtils.isBlank(version) || currentVersion.compareTo(version) >= 0) {
                            end = next;
                            break;
                        }
                    }
                }
            }

            HTMLRenderer renderer = new HTMLRenderer(uri -> {
                LOG.info("Open link: " + uri);
                FXUtils.openLink(uri.toString());
            });

            if (start == null) {
                LOG.warning("Changelog not found");
                Element list = new Element("ul");
                list.appendElement("li").text(i18n("update.changelog.empty"));
                return renderer.appendNode(list).mergeLineBreaks().render();
            }

            for (Node node = start; node != null && node != end; node = node.nextSibling()) {
                renderer.appendNode(node);
            }

            renderer.mergeLineBreaks();
            return renderer.render();
        }).whenCompleteAsync(Schedulers.javafx(), (result, exception) -> {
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
                LOG.warning("Failed to load update log, trying to open it in browser");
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
}

// SPDX-FileCopyrightText: Copyright (C) 2025 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl;

import org.jackhuang.hmcl.util.UTF8Control;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Properties;
import java.util.ResourceBundle;

final class BootProperties {

    private static ResourceBundle resourceBundle;

    /// Reads the minimum Java feature version required to run this build of HMCL.
    ///
    /// @throws IOException if the build metadata cannot be read
    /// @throws NullPointerException if the build metadata resource is missing
    /// @throws NumberFormatException if the version property is missing or is not a decimal integer
    static int getMinimumJavaVersion() throws IOException {
        InputStream input = Objects.requireNonNull(BootProperties.class.getResourceAsStream("/assets/hmcl.properties"),
                "Missing /assets/hmcl.properties");
        Properties properties = new Properties();
        try (InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return Integer.parseInt(properties.getProperty("hmcl.java.version.minimum"));
    }

    static ResourceBundle getResourceBundle() {
        if (resourceBundle == null) {
            resourceBundle = ResourceBundle.getBundle("assets.lang.boot", new UTF8Control());
        }

        return resourceBundle;
    }

    private BootProperties() {
    }
}

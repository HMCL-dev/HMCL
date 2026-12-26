// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.construct;

import com.jfoenix.controls.JFXRadioButton;
import javafx.geometry.Insets;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ToggleGroup;
import org.jackhuang.hmcl.ui.FXUtils;

public final class LineRadioButton extends LineButtonBase {
    private static final String DEFAULT_STYLE_CLASS = "line-radio-button";

    private final JFXRadioButton radioButton;

    public LineRadioButton(ToggleGroup group) {
        this.getStyleClass().add(DEFAULT_STYLE_CLASS);

        this.radioButton = new JFXRadioButton();
        this.radioButton.setToggleGroup(group);
        FXUtils.setLimitHeight(radioButton, 30);
        setLeading(radioButton);
        container.setPadding(Insets.EMPTY);
    }

    @Override
    public void fire() {
        radioButton.fire();
        super.fire();
    }

    public RadioButton getRadioButton() {
        return radioButton;
    }
}

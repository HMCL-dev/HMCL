// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.platform.linux;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import org.jackhuang.hmcl.util.platform.NativeUtils;

public interface CLibrary extends Library {
    CLibrary INSTANCE = NativeUtils.USE_JNA && com.sun.jna.Platform.isLinux() ? Native.load(Platform.C_LIBRARY_NAME, CLibrary.class) : null;

    // int setenv(const char *name, const char *value, int overwrite);
    int setenv(String name, String value, int overwrite);
}

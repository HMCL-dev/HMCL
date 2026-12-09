// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/// Tests class file offsets and version checks in ASM reader factories.
@NotNullByDefault
class ASMUtilsTest {
    /// A future major version and its preview minor version survive parsing.
    @Test
    void readsFutureClassVersion() {
        int version = Opcodes.V_PREVIEW | 0x7FFF;
        byte[] bytes = exampleClass("Example", version);

        assertThrows(IllegalArgumentException.class, () -> new ClassReader(bytes));
        var reader = ASMUtils.newClassReaderWithoutVersionCheck(bytes);
        assertEquals("Example", reader.getClassName());
        assertEquals(version, reader.readInt(4));
    }

    /// Builds a minimal class file with the given name and version.
    private static byte[] exampleClass(String name, int version) {
        var writer = new ClassWriter(0);
        writer.visit(version, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        writer.visitEnd();
        return writer.toByteArray();
    }

    /// Invalid constant pool tags still raise ASM's original exception.
    @Test
    void rejectsUnknownConstantPoolTag() {
        byte[] bytes = { (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 52, 0, 2, 0 };
        assertThrows(IllegalArgumentException.class, () -> ASMUtils.newClassReaderWithoutVersionCheck(bytes));
    }
}

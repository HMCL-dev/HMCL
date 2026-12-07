// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util;

import org.jetbrains.annotations.NotNullByDefault;
import org.objectweb.asm.ClassReader;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/// Utilities for reading class files with ASM.
@NotNullByDefault
public final class ASMUtils {
    /// The ASM constructor that accepts the version-check flag.
    private static final MethodHandle CLASS_READER_CONSTRUCTOR;

    static {
        try {
            var lookup = MethodHandles.privateLookupIn(ClassReader.class, MethodHandles.lookup());
            CLASS_READER_CONSTRUCTOR = lookup.findConstructor(ClassReader.class,
                    MethodType.methodType(void.class, byte[].class, int.class, boolean.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /// Reads the class starting at the given byte offset. If `checkClassVersion` is false,
    /// ASM skips the version check but must still understand the class file structures.
    private static ClassReader newClassReader(byte[] classFileBuffer, int classFileOffset, boolean checkClassVersion) {
        try {
            return (ClassReader) CLASS_READER_CONSTRUCTOR.invokeExact(classFileBuffer, classFileOffset, checkClassVersion);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new AssertionError(e);
        }
    }

    /// Reads a class starting at the given byte offset without checking its version.
    public static ClassReader newClassReaderWithoutVersionCheck(byte[] classFileBuffer, int classFileOffset) {
        return newClassReader(classFileBuffer, classFileOffset, false);
    }

    /// Reads a class starting at byte zero without checking its version.
    public static ClassReader newClassReaderWithoutVersionCheck(byte[] classFile) {
        return newClassReaderWithoutVersionCheck(classFile, 0);
    }

    /// Prevents instantiation.
    private ASMUtils() {
    }
}

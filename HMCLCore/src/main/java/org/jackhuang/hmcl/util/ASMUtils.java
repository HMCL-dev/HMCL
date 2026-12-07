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
    /// The tag value of CONSTANT\_Class\_info JVMS structures.
    public static final int CONSTANT_CLASS_TAG = 7;

    /// The tag value of CONSTANT\_Fieldref\_info JVMS structures.
    public static final int CONSTANT_FIELDREF_TAG = 9;

    /// The tag value of CONSTANT\_Methodref\_info JVMS structures.
    public static final int CONSTANT_METHODREF_TAG = 10;

    /// The tag value of CONSTANT\_InterfaceMethodref\_info JVMS structures.
    public static final int CONSTANT_INTERFACE_METHODREF_TAG = 11;

    /// The tag value of CONSTANT\_String\_info JVMS structures.
    public static final int CONSTANT_STRING_TAG = 8;

    /// The tag value of CONSTANT\_Integer\_info JVMS structures.
    public static final int CONSTANT_INTEGER_TAG = 3;

    /// The tag value of CONSTANT\_Float\_info JVMS structures.
    public static final int CONSTANT_FLOAT_TAG = 4;

    /// The tag value of CONSTANT\_Long\_info JVMS structures.
    public static final int CONSTANT_LONG_TAG = 5;

    /// The tag value of CONSTANT\_Double\_info JVMS structures.
    public static final int CONSTANT_DOUBLE_TAG = 6;

    /// The tag value of CONSTANT\_NameAndType\_info JVMS structures.
    public static final int CONSTANT_NAME_AND_TYPE_TAG = 12;

    /// The tag value of CONSTANT\_Utf8\_info JVMS structures.
    public static final int CONSTANT_UTF8_TAG = 1;

    /// The tag value of CONSTANT\_MethodHandle\_info JVMS structures.
    public static final int CONSTANT_METHOD_HANDLE_TAG = 15;

    /// The tag value of CONSTANT\_MethodType\_info JVMS structures.
    public static final int CONSTANT_METHOD_TYPE_TAG = 16;

    /// The tag value of CONSTANT\_Dynamic\_info JVMS structures.
    public static final int CONSTANT_DYNAMIC_TAG = 17;

    /// The tag value of CONSTANT\_InvokeDynamic\_info JVMS structures.
    public static final int CONSTANT_INVOKE_DYNAMIC_TAG = 18;

    /// The tag value of CONSTANT\_Module\_info JVMS structures.
    public static final int CONSTANT_MODULE_TAG = 19;

    /// The tag value of CONSTANT\_Package\_info JVMS structures.
    public static final int CONSTANT_PACKAGE_TAG = 20;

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

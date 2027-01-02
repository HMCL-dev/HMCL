// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.addon.mod.parse;

import org.jetbrains.annotations.NotNullByDefault;

import java.nio.ByteBuffer;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;

/// A read-only [SeekableByteChannel] over an in-memory array.
///
/// The zip reader needs random access, which an entry stream of the parent archive cannot offer,
/// so embedded jars are decompressed once and then read through this channel.
@NotNullByDefault
final class MemoryByteChannel implements SeekableByteChannel {
    /// The content.
    private final byte[] content;
    /// The current position.
    private int position;
    /// Whether the channel is open.
    private boolean open = true;

    MemoryByteChannel(byte[] content) {
        this.content = content;
    }

    @Override
    public int read(ByteBuffer destination) {
        if (!open)
            throw new IllegalStateException("Channel is closed");

        int length = Math.min(destination.remaining(), content.length - position);
        if (length <= 0)
            return -1;

        destination.put(content, position, length);
        position += length;
        return length;
    }

    @Override
    public int write(ByteBuffer source) {
        throw new NonWritableChannelException();
    }

    @Override
    public long position() {
        return position;
    }

    @Override
    public SeekableByteChannel position(long newPosition) {
        if (newPosition < 0 || newPosition > content.length)
            throw new IllegalArgumentException("Position out of range: " + newPosition);
        position = (int) newPosition;
        return this;
    }

    @Override
    public long size() {
        return content.length;
    }

    @Override
    public SeekableByteChannel truncate(long size) {
        throw new NonWritableChannelException();
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public void close() {
        open = false;
    }
}

/*
 * Copyright 2015 Austin Keener, Michael Ritter, Florian Spieß, and the JDA contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.dv8tion.jda.api.utils;

import io.netty.channel.IoHandlerFactory;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import net.dv8tion.jda.internal.utils.JDALogger;
import org.slf4j.Logger;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Socket and I/O event loop transport backends supported by JDA.
 *
 * <p>When left {@code null} in {@link NettyConfig} (the default), JDA selects the highest-priority
 * supported transport ({@link #EPOLL} &gt; {@link #KQUEUE} &gt; {@link #IO_URING} &gt; {@link #NIO}).
 */
public enum SocketTransport {
    EPOLL("Epoll (Linux native)", 300, "io.netty.channel.epoll.Epoll"),
    KQUEUE("KQueue (macOS/BSD native)", 200, "io.netty.channel.kqueue.KQueue"),
    IO_URING("io_uring (Linux native)", 100, "io.netty.channel.uring.IoUring"),
    NIO("NIO (standard Java)", 0, null);

    private static final Logger LOG = JDALogger.getLog(SocketTransport.class);
    // 2 bits per ordinal: 0 = unchecked, 1 = false, 2 = true
    private static final AtomicInteger AVAILABILITY_BITS = new AtomicInteger();
    private static final AtomicReferenceArray<Backend> BACKENDS = new AtomicReferenceArray<>(values().length);
    private static final Backend NIO_BACKEND =
            new Backend(NioSocketChannel.class, NioDatagramChannel.class, NioIoHandler.newFactory());

    private static final class Backend {
        final Class<? extends SocketChannel> socketChannel;
        final Class<? extends DatagramChannel> datagramChannel;
        final IoHandlerFactory ioHandlerFactory;

        Backend(
                Class<? extends SocketChannel> socketChannel,
                Class<? extends DatagramChannel> datagramChannel,
                IoHandlerFactory ioHandlerFactory) {
            this.socketChannel = socketChannel;
            this.datagramChannel = datagramChannel;
            this.ioHandlerFactory = ioHandlerFactory;
        }
    }

    private static final class AutoDetectedHolder {
        static final SocketTransport BEST = detectBest();

        private static SocketTransport detectBest() {
            SocketTransport[] ordered = values();
            Arrays.sort(ordered, (a, b) -> Integer.compare(b.priority, a.priority));
            for (SocketTransport candidate : ordered) {
                if (candidate.isAvailable()) {
                    return candidate;
                }
            }
            return NIO;
        }
    }

    private final String displayName;
    private final int priority;
    private final String baseClassName;

    SocketTransport(@Nonnull String displayName, int priority, @Nullable String baseClassName) {
        this.displayName = displayName;
        this.priority = priority;
        this.baseClassName = baseClassName;
    }

    /**
     * Resolves the transport to use: returns the cached highest-priority supported transport for
     * {@code null}, or falls back to {@link #NIO} with an error log when unsupported.
     */
    @Nonnull
    public static SocketTransport resolve(@Nullable SocketTransport requested) {
        if (requested == null) {
            return AutoDetectedHolder.BEST;
        }
        if (requested.isAvailable()) {
            return requested;
        }
        LOG.error(
                "Requested socket transport '{}' is not supported on this platform; falling back to NIO.",
                requested.displayName);
        return NIO;
    }

    @Nonnull
    public String getDisplayName() {
        return displayName;
    }

    public boolean isNative() {
        return baseClassName != null;
    }

    public int getPriority() {
        return priority;
    }

    public boolean isAvailable() {
        if (baseClassName == null) {
            return true;
        }
        int shift = ordinal() << 1;
        int state = (AVAILABILITY_BITS.get() >>> shift) & 0b11;
        if (state != 0) {
            return state == 2;
        }
        synchronized (AVAILABILITY_BITS) {
            int bits = AVAILABILITY_BITS.get();
            state = (bits >>> shift) & 0b11;
            if (state == 0) {
                state = probeAvailability() ? 2 : 1;
                AVAILABILITY_BITS.set((bits & ~(0b11 << shift)) | (state << shift));
            }
        }
        return state == 2;
    }

    @Nonnull
    public Class<? extends SocketChannel> getSocketChannelClass() {
        return backend().socketChannel;
    }

    @Nonnull
    public Class<? extends DatagramChannel> getDatagramChannelClass() {
        return backend().datagramChannel;
    }

    @Nonnull
    public IoHandlerFactory createIoHandlerFactory() {
        return backend().ioHandlerFactory;
    }

    @Nonnull
    @SuppressWarnings("unchecked")
    private Backend backend() {
        if (baseClassName == null) {
            return NIO_BACKEND;
        }
        int idx = ordinal();
        Backend cached = BACKENDS.get(idx);
        if (cached != null) {
            return cached;
        }
        Backend created;
        try {
            created = new Backend(
                    (Class<? extends SocketChannel>) Class.forName(baseClassName + "SocketChannel"),
                    (Class<? extends DatagramChannel>) Class.forName(baseClassName + "DatagramChannel"),
                    (IoHandlerFactory) Class.forName(baseClassName + "IoHandler")
                            .getMethod("newFactory")
                            .invoke(null));
        } catch (Throwable t) {
            LOG.error("Failed to initialize socket transport '{}'; falling back to NIO.", displayName, t);
            created = NIO_BACKEND;
        }
        return BACKENDS.compareAndSet(idx, null, created) ? created : BACKENDS.get(idx);
    }

    private boolean probeAvailability() {
        try {
            Class<?> clazz = Class.forName(baseClassName);
            boolean available = (boolean) clazz.getMethod("isAvailable").invoke(null);
            if (!available && LOG.isDebugEnabled()) {
                Throwable cause =
                        (Throwable) clazz.getMethod("unavailabilityCause").invoke(null);
                LOG.debug(
                        "Netty {} transport is not available: {}",
                        displayName,
                        cause != null ? cause.getMessage() : "unknown");
            }
            return available;
        } catch (Throwable t) {
            LOG.debug("Netty {} transport check failed: {}", displayName, t.getMessage());
            return false;
        }
    }
}

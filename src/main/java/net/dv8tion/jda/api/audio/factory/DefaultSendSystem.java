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

package net.dv8tion.jda.api.audio.factory;

import io.netty.buffer.ByteBuf;
import io.netty.channel.socket.DatagramChannel;
import io.netty.util.ReferenceCountUtil;
import net.dv8tion.jda.internal.audio.AudioConnection;
import net.dv8tion.jda.internal.utils.JDALogger;
import org.slf4j.MDC;

import java.net.*;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

import javax.annotation.CheckForNull;
import javax.annotation.Nonnull;

import static net.dv8tion.jda.api.audio.OpusPacket.OPUS_FRAME_TIME_AMOUNT;

/**
 * The default implementation of the {@link IAudioSendSystem}.
 * <br>This implementation uses a Java thread, named based on: {@link IPacketProvider#getIdentifier()} + " Sending Thread".
 */
public class DefaultSendSystem implements IAudioSendSystem {
    private final IPacketProvider packetProvider;
    private Thread sendThread;
    private ConcurrentMap<String, String> contextMap;
    private volatile boolean shutdown = false;

    public DefaultSendSystem(@Nonnull IPacketProvider packetProvider) {
        this.packetProvider = packetProvider;
    }

    @Override
    public void setContextMap(@CheckForNull ConcurrentMap<String, String> contextMap) {
        this.contextMap = contextMap;
    }

    @Override
    @SuppressWarnings("ThreadPriorityCheck")
    public void start() {
        shutdown = false;
        DatagramChannel nettyChannel = packetProvider.getDatagramChannel();
        DatagramSocket udpSocket;
        try {
            udpSocket = (nettyChannel == null) ? packetProvider.getUdpSocket() : null;
        } catch (Exception e) {
            udpSocket = null;
        }
        final DatagramSocket finalUdpSocket = udpSocket;
        final InetSocketAddress remoteAddress = packetProvider.getSocketAddress();

        final long frameIntervalNanos = TimeUnit.MILLISECONDS.toNanos(OPUS_FRAME_TIME_AMOUNT);
        final long maxDriftNanos = TimeUnit.MILLISECONDS.toNanos(60);

        sendThread = new Thread(() -> {
            if (contextMap != null) {
                MDC.setContextMap(contextMap);
            }
            long lastFrameSent = System.nanoTime();
            boolean sentPacket = true;
            Thread currentThread = Thread.currentThread();
            while (!shutdown
                    && ((nettyChannel != null && nettyChannel.isActive())
                            || (finalUdpSocket != null && !finalUdpSocket.isClosed()))
                    && !currentThread.isInterrupted()) {
                try {
                    boolean changeTalking = !sentPacket || (System.nanoTime() - lastFrameSent) > frameIntervalNanos;

                    if (nettyChannel != null) {
                        ByteBuf buf = packetProvider.getNextPacketByteBuf(changeTalking);
                        sentPacket = buf != null;
                        if (sentPacket) {
                            io.netty.channel.socket.DatagramPacket packet;
                            try {
                                packet = new io.netty.channel.socket.DatagramPacket(buf, remoteAddress);
                            } catch (Throwable t) {
                                ReferenceCountUtil.safeRelease(buf);
                                throw t;
                            }
                            nettyChannel.writeAndFlush(packet, nettyChannel.voidPromise());
                        }
                    } else {
                        DatagramPacket packet = packetProvider.getNextPacket(changeTalking);
                        sentPacket = packet != null;
                        if (sentPacket) {
                            finalUdpSocket.send(packet);
                        }
                    }
                } catch (NoRouteToHostException e) {
                    packetProvider.onConnectionLost();
                } catch (SocketException e) {
                    // Most likely the socket has been closed due to the audio connection be closed.
                    // Next iteration will kill loop.
                } catch (Exception e) {
                    AudioConnection.LOG.error("Error while sending udp audio data", e);
                } finally {
                    long now = System.nanoTime();
                    long sleepNanos = frameIntervalNanos - (now - lastFrameSent);
                    if (sleepNanos > 0) {
                        try {
                            TimeUnit.NANOSECONDS.sleep(sleepNanos);
                        } catch (InterruptedException e) {
                            // We've been asked to stop.
                            Thread.currentThread().interrupt();
                        }
                        now = System.nanoTime();
                    }
                    if (now - lastFrameSent < maxDriftNanos) {
                        // If the sending didn't take longer than 60ms (3 times the time frame)
                        lastFrameSent += frameIntervalNanos;
                    } else {
                        // else reset lastFrameSent to current time
                        lastFrameSent = now;
                    }
                }
            }
        });
        sendThread.setUncaughtExceptionHandler((thread, throwable) -> {
            JDALogger.getLog(DefaultSendSystem.class).error("Uncaught exception in audio send thread", throwable);
            if (!shutdown) {
                start();
            }
        });
        sendThread.setDaemon(true);
        sendThread.setName(packetProvider.getIdentifier() + " Sending Thread");
        sendThread.setPriority((Thread.NORM_PRIORITY + Thread.MAX_PRIORITY) / 2);
        sendThread.start();
    }

    @Override
    public void shutdown() {
        shutdown = true;
        Thread thread = sendThread;
        if (thread != null) {
            thread.interrupt();
            if (thread != Thread.currentThread()) {
                try {
                    thread.join(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}

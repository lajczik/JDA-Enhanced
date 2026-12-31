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

package net.dv8tion.jda.internal.audio;

import io.github.lajczik.opus4j.Opus;
import io.github.lajczik.opus4j.OpusException;
import io.netty.buffer.ByteBuf;
import io.netty.channel.socket.DatagramChannel;
import it.unimi.dsi.fastutil.ints.Int2LongMap;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.dv8tion.jda.api.audio.*;
import net.dv8tion.jda.api.audio.dave.DaveSession;
import net.dv8tion.jda.api.audio.factory.IAudioSendFactory;
import net.dv8tion.jda.api.audio.factory.IAudioSendSystem;
import net.dv8tion.jda.api.audio.factory.IPacketProvider;
import net.dv8tion.jda.api.audio.hooks.ConnectionStatus;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.events.ExceptionEvent;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.managers.AudioManagerImpl;
import net.dv8tion.jda.internal.utils.IOUtil;
import net.dv8tion.jda.internal.utils.JDALogger;
import net.dv8tion.jda.internal.utils.ResizingByteBuf;
import org.slf4j.Logger;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import javax.annotation.Nonnull;

public class AudioConnection {
    public static final Logger LOG = JDALogger.getLog(AudioConnection.class);

    public static final long MAX_UINT_32 = 4294967295L;

    static final ByteBuffer silenceBytes = ByteBuffer.wrap(new byte[] {(byte) 0xF8, (byte) 0xFF, (byte) 0xFE});
    private static final short[] SILENCE_PCM = new short[1920];
    private static final CombinedAudio SILENCE_COMBINED_AUDIO = new CombinedAudio(List.of(), SILENCE_PCM);
    private static boolean printedError = false;
    protected final ReentrantLock readyLock = new ReentrantLock();
    protected final Condition readyCondvar = readyLock.newCondition();
    final Object receiveLock = new Object();
    private final ReentrantLock systemLock = new ReentrantLock();
    private final Object ssrcLock = new Object();
    private final ResizingByteBuf decryptBuffer = new ResizingByteBuf(1024);
    private final Int2LongMap ssrcMap;
    private final Int2ObjectMap<Decoder> opusDecoders = new Int2ObjectOpenHashMap<>();
    private final Map<User, Queue<AudioData>> combinedQueue = new ConcurrentHashMap<>();
    private final String threadIdentifier;
    private final AudioWebSocket webSocket;
    private final JDAImpl api;
    protected volatile DatagramChannel udpChannel;
    private ShortBuffer opusInputBuffer = null;
    private ByteBuffer opusOutputBuffer = null;
    private AudioChannel channel;
    private long opusEncoder;
    private ScheduledExecutorService combinedAudioExecutor;
    private IAudioSendSystem sendSystem;
    private PacketProvider packetProvider;
    private long queueTimeout;
    private volatile boolean shutdown = false;

    private volatile AudioSendHandler sendHandler = null;
    private volatile AudioReceiveHandler receiveHandler = null;

    @SuppressWarnings("unused") // it is used by a nested class!
    private volatile boolean couldReceive = false;

    private volatile int speakingMode = SpeakingMode.VOICE.getRaw();

    public AudioConnection(
            AudioManagerImpl manager, String endpoint, String sessionId, String token, AudioChannel channel) {
        this.api = (JDAImpl) channel.getJDA();
        this.channel = channel;
        Int2LongOpenHashMap ssrcMapInit = new Int2LongOpenHashMap();
        ssrcMapInit.defaultReturnValue(0L);
        this.ssrcMap = ssrcMapInit;
        JDAImpl api = (JDAImpl) channel.getJDA();
        this.threadIdentifier = api.getIdentifierString() + " AudioConnection Guild: "
                + channel.getGuild().getId();

        this.webSocket = new AudioWebSocket(
                this,
                manager.getListenerProxy(),
                endpoint,
                channel.getGuild(),
                sessionId,
                token,
                manager.isAutoReconnect());

        DaveSession daveSession = manager.getJDA()
                .getAudioModuleConfig()
                .getDaveSessionFactory()
                .createDaveSession(webSocket, manager.getJDA().getSelfUser().getIdLong(), channel.getIdLong());
        webSocket.setDaveSession(daveSession);
    }

    /* Used by AudioManagerImpl */

    public void startConnection() {
        webSocket.startConnection();
    }

    public ConnectionStatus getConnectionStatus() {
        return webSocket.getConnectionStatus();
    }

    public void setAutoReconnect(boolean shouldReconnect) {
        webSocket.setAutoReconnect(shouldReconnect);
    }

    public void setSendingHandler(AudioSendHandler handler) {
        this.sendHandler = handler;
        if (webSocket.isReady()) {
            setupSendSystem();
        }
    }

    public void setReceivingHandler(AudioReceiveHandler handler) {
        this.receiveHandler = handler;
        if (webSocket.isReady()) {
            setupReceiveSystem();
        }
    }

    public void setSpeakingMode(EnumSet<SpeakingMode> mode) {
        int raw = SpeakingMode.getRaw(mode);
        if (raw != this.speakingMode && webSocket.isReady()) {
            setSpeaking(raw);
        }
        this.speakingMode = raw;
    }

    public void setQueueTimeout(long queueTimeout) {
        this.queueTimeout = queueTimeout;
    }

    public AudioChannel getChannel() {
        return channel;
    }

    public void setChannel(AudioChannel channel) {
        this.channel = channel;
    }

    public JDAImpl getJDA() {
        return api;
    }

    public Guild getGuild() {
        return getChannel().getGuild();
    }

    public void close(ConnectionStatus closeStatus) {
        shutdown();
        webSocket.close(closeStatus);
    }

    public void shutdown() {
        systemLock.lock();
        try {
            shutdown = true;
            if (sendSystem != null) {
                sendSystem.shutdown();
                sendSystem = null;
            }
            if (packetProvider != null) {
                packetProvider.release();
                packetProvider = null;
            }
            if (udpChannel != null) {
                udpChannel.close();
                udpChannel = null;
            }
            if (combinedAudioExecutor != null) {
                combinedAudioExecutor.shutdownNow();
                combinedAudioExecutor = null;
            }
            if (opusEncoder != 0L) {
                Opus.destroyEncoder(opusEncoder);
                opusEncoder = 0L;
            }

            synchronized (receiveLock) {
                decryptBuffer.release();
            }

            synchronized (ssrcLock) {
                ssrcMap.clear();
                opusDecoders.values().forEach(Decoder::close);
                opusDecoders.clear();
            }
            combinedQueue.clear();

            MiscUtil.locked(readyLock, readyCondvar::signalAll);
        } finally {
            systemLock.unlock();
        }
    }

    public AudioWebSocket getWebSocket() {
        return webSocket;
    }

    /* Used by AudioWebSocket */

    protected void prepareReady() {
        Thread.ofVirtual()
                .name(threadIdentifier + " Ready Thread")
                .uncaughtExceptionHandler((thread, throwable) -> {
                    LOG.error("Uncaught exception in Audio ready-thread", throwable);
                    JDAImpl api = getJDA();
                    api.handleEvent(new ExceptionEvent(api, throwable, true));
                })
                .start(() -> {
                    getJDA().setContext();

                    AtomicBoolean timedOut = new AtomicBoolean();
                    boolean ready = MiscUtil.locked(readyLock, () -> {
                        long timeout = getGuild().getAudioManager().getConnectTimeout();
                        while (!webSocket.isReady()) {
                            if (shutdown) {
                                return false;
                            }
                            try {
                                boolean activated = readyCondvar.await(timeout, TimeUnit.MILLISECONDS);
                                if (!activated) {
                                    timedOut.set(true);
                                    return false;
                                }
                                if (shutdown) {
                                    return false;
                                }
                            } catch (InterruptedException e) {
                                LOG.error("AudioConnection ready thread got interrupted while sleeping", e);
                                return false;
                            }
                        }

                        return true;
                    });

                    if (timedOut.get()) {
                        webSocket.close(ConnectionStatus.ERROR_CONNECTION_TIMEOUT);
                        shutdown = true;
                        return;
                    }
                    if (ready && !shutdown) {
                        setupSendSystem();
                        setupReceiveSystem();
                    }
                });
    }

    protected void removeUserSSRC(long userId) {
        Decoder removedDecoder = null;
        synchronized (ssrcLock) {
            for (Int2LongMap.Entry entry : ssrcMap.int2LongEntrySet()) {
                if (entry.getLongValue() == userId) {
                    int ssrc = entry.getIntKey();
                    ssrcMap.remove(ssrc);
                    removedDecoder = opusDecoders.remove(ssrc);
                    break;
                }
            }
        }
        if (removedDecoder != null) { // cleanup decoder
            removedDecoder.close();
        }
        combinedQueue.keySet().removeIf(u -> u.getIdLong() == userId);
    }

    protected void updateUserSSRC(int ssrc, long userId) {
        synchronized (ssrcLock) {
            if (ssrcMap.containsKey(ssrc)) {
                long previousId = ssrcMap.get(ssrc);
                if (previousId != userId) {
                    // Different User already existed with this ssrc. What should we do? Just
                    // replace?
                    // Probably should nuke the old opusDecoder.
                    // Log for now and see if any user report the error.
                    LOG.error(
                            "Yeah.. So.. JDA received a UserSSRC update for an ssrc that already had a User set. Inform"
                                    + " devs.\n"
                                    + "ChannelId: {} SSRC: {} oldId: {} newId: {}",
                            channel.getId(),
                            ssrc,
                            previousId,
                            userId);
                }
            } else {
                ssrcMap.put(ssrc, userId);

                // Only create a decoder if we are actively handling received audio.
                if (receiveHandler != null && AudioNatives.ensureOpus()) {
                    opusDecoders.put(ssrc, new Decoder(ssrc));
                }
            }
        }
    }

    /* Internals */

    private void setupSendSystem() {
        systemLock.lock();
        try {
            if (udpChannel != null && udpChannel.isActive() && sendHandler != null && sendSystem == null) {
                setSpeaking(speakingMode);
                IAudioSendFactory factory = getJDA().getAudioSendFactory();
                packetProvider = new PacketProvider();
                sendSystem = factory.createSendSystem(packetProvider);
                sendSystem.setContextMap(getJDA().getContextMap());
                sendSystem.start();
            } else if (sendHandler == null && sendSystem != null) {
                sendSystem.shutdown();
                sendSystem = null;
                if (packetProvider != null) {
                    packetProvider.release();
                    packetProvider = null;
                }

                if (opusEncoder != 0L) {
                    Opus.destroyEncoder(opusEncoder);
                    opusEncoder = 0L;
                }
            }
        } finally {
            systemLock.unlock();
        }
    }

    private void setupReceiveSystem() {
        systemLock.lock();
        try {
            if (shutdown) {
                return;
            }
            if (receiveHandler != null && receiveHandler.canReceiveCombined()) {
                setupCombinedExecutor();
            } else if (receiveHandler == null || !receiveHandler.canReceiveCombined()) {
                if (combinedAudioExecutor != null) {
                    combinedAudioExecutor.shutdownNow();
                    combinedAudioExecutor = null;
                }
                combinedQueue.clear();
                if (receiveHandler == null) {
                    synchronized (ssrcLock) {
                        opusDecoders.values().forEach(Decoder::close);
                        opusDecoders.clear();
                    }
                }
            }
        } finally {
            systemLock.unlock();
        }
    }

    public void handleReceivedPacket(ByteBuf buffer) {
        AudioReceiveHandler handler = this.receiveHandler;
        boolean shouldDecode = handler != null && (handler.canReceiveUser() || handler.canReceiveCombined());
        boolean canReceive = handler != null
                && (handler.canReceiveUser() || handler.canReceiveCombined() || handler.canReceiveEncoded());
        if (!shutdown && canReceive && webSocket.getSecretKey() != null && buffer.readableBytes() >= 12) {
            couldReceive = true;

            int ssrc = AudioPacket.readSSRC(buffer);
            long userId;
            Decoder decoder;
            synchronized (ssrcLock) {
                userId = ssrcMap.getOrDefault(ssrc, 0L);
                if (userId == 0L) {
                    return;
                }
                boolean canReceiveEncoded = handler.canReceiveEncoded();
                decoder = opusDecoders.get(ssrc);
                if (decoder == null && (shouldDecode || canReceiveEncoded)) {
                    if (AudioNatives.ensureOpus()) {
                        decoder = new Decoder(ssrc);
                        opusDecoders.put(ssrc, decoder);
                    } else if (!canReceiveEncoded) {
                        LOG.error("Unable to decode audio due to missing opus binaries!");
                        return;
                    }
                }
            }

            boolean canReceiveEncoded = handler.canReceiveEncoded();
            short[] decodedAudio = null;
            OpusPacket opusPacket = null;
            User user = null;
            // This guards the crypto and the decrypt buffer. It must not be held while calling the handler,
            // otherwise a slow handler would block closing or reconnecting the connection.
            synchronized (receiveLock) {
                if (shutdown || webSocket.crypto == null) {
                    return;
                }
                if (canReceiveEncoded) {
                    AudioPacket audioPacket = new AudioPacket(buffer);
                    AudioPacket decryptedPacket =
                            audioPacket.asDecryptAudioPacket(webSocket.crypto, userId, decryptBuffer);
                    if (decryptedPacket == null) {
                        return;
                    }
                    // This copies the audio out of the decrypt buffer
                    opusPacket = new OpusPacket(decryptedPacket, userId, decoder);
                } else {
                    char seq = AudioPacket.readSequence(buffer);
                    if (!shouldDecode || decoder == null || !decoder.isInOrder(seq)) {
                        return;
                    }
                    user = getJDA().getUserById(userId);
                    if (user == null) {
                        LOG.warn("Received audio data with a known SSRC, but the userId associate with the SSRC"
                                + " is unknown to JDA! You likely need to cache members.");
                        return;
                    }
                    ByteBuffer decrypted = AudioPacket.decryptPacket(buffer, webSocket.crypto, userId, decryptBuffer);
                    if (decrypted == null) {
                        return;
                    }
                    int timestamp = AudioPacket.readTimestamp(buffer);
                    decodedAudio = decoder.decodeFromOpus(seq, timestamp, decrypted);
                }
            }
            if (opusPacket != null) {
                handler.handleEncodedAudio(opusPacket);
                if (!shouldDecode || !opusPacket.canDecode()) {
                    return;
                }
                user = getJDA().getUserById(userId);
                if (user == null) {
                    LOG.warn("Received audio data with a known SSRC, but the userId associate with the SSRC"
                            + " is unknown to JDA! You likely need to cache members.");
                    return;
                }
                decodedAudio = opusPacket.decode();
            }
            if (decodedAudio == null) {
                return;
            }
            if (handler.canReceiveUser()) {
                handler.handleUserAudio(new UserAudio(user, decodedAudio));
            }
            if (handler.canReceiveCombined() && handler.includeUserInCombinedAudio(user)) {
                Queue<AudioData> queue = combinedQueue.get(user);
                if (queue == null) {
                    queue = new ConcurrentLinkedQueue<>();
                    combinedQueue.put(user, queue);
                }
                queue.add(new AudioData(decodedAudio));
            }
        } else {
            couldReceive = false;
        }
    }

    private void setupCombinedExecutor() {
        systemLock.lock();
        try {
            if (combinedAudioExecutor == null) {
                combinedAudioExecutor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                        .daemon(true)
                        .name(threadIdentifier + " Combined Thread")
                        .uncaughtExceptionHandler((thread, throwable) -> {
                            LOG.error(
                                    "I have no idea how, but there was an uncaught exception in the combinedAudioExecutor",
                                    throwable);
                            JDAImpl api = getJDA();
                            api.handleEvent(new ExceptionEvent(api, throwable, true));
                        })
                        .factory());
                final List<short[]> reusableParts = new ArrayList<>(4);
                combinedAudioExecutor.scheduleAtFixedRate(
                        () -> {
                            getJDA().setContext();
                            try {
                                AudioReceiveHandler handler = receiveHandler;
                                if (handler != null && handler.canReceiveCombined()) {
                                    if (combinedQueue.isEmpty()) {
                                        handler.handleCombinedAudio(SILENCE_COMBINED_AUDIO);
                                        return;
                                    }
                                    int queueCount = combinedQueue.size();
                                    List<User> users = null;
                                    reusableParts.clear();
                                    long currentTime = System.currentTimeMillis();
                                    for (Map.Entry<User, Queue<AudioData>> entry : combinedQueue.entrySet()) {
                                        Queue<AudioData> queue = entry.getValue();

                                        if (queue.isEmpty()) {
                                            continue;
                                        }

                                        AudioData audioData = queue.poll();
                                        // Make sure the audio packet is younger than 100ms
                                        while (audioData != null && currentTime - audioData.time > queueTimeout) {
                                            audioData = queue.poll();
                                        }

                                        // If none of the audio packets were younger than 100ms, then
                                        // there is nothing to add.
                                        if (audioData == null) {
                                            continue;
                                        }
                                        if (users == null) {
                                            users = new ArrayList<>(queueCount);
                                        }
                                        users.add(entry.getKey());
                                        reusableParts.add(audioData.data);
                                    }

                                    int partCount = reusableParts.size();
                                    if (partCount > 0) {
                                        short[] mix = new short[1920]; // 960 PCM samples for each channel
                                        if (partCount == 1) {
                                            short[] src = reusableParts.get(0);
                                            System.arraycopy(src, 0, mix, 0, Math.min(src.length, 1920));
                                        } else {
                                            int audioLength = 0;
                                            for (int p = 0; p < partCount; p++) {
                                                int len = reusableParts.get(p).length;
                                                if (len > audioLength) {
                                                    audioLength = len;
                                                }
                                            }
                                            int activeCount = partCount;
                                            for (int i = 0; i < audioLength; i++) {
                                                int sample = 0;
                                                for (int p = 0; p < activeCount; ) {
                                                    short[] audio = reusableParts.get(p);
                                                    if (i < audio.length) {
                                                        sample += audio[i];
                                                        p++;
                                                    } else {
                                                        int lastIdx = --activeCount;
                                                        if (p != lastIdx) {
                                                            reusableParts.set(p, reusableParts.get(lastIdx));
                                                        }
                                                    }
                                                }
                                                if (sample > Short.MAX_VALUE) {
                                                    mix[i] = Short.MAX_VALUE;
                                                } else if (sample < Short.MIN_VALUE) {
                                                    mix[i] = Short.MIN_VALUE;
                                                } else {
                                                    mix[i] = (short) sample;
                                                }
                                            }
                                        }
                                        reusableParts.clear();
                                        handler.handleCombinedAudio(new CombinedAudio(users, mix));
                                    } else {
                                        // No audio to mix, provide 20 MS of silence.
                                        // (960 PCM samples for each channel)
                                        handler.handleCombinedAudio(SILENCE_COMBINED_AUDIO);
                                    }
                                }
                            } catch (Exception e) {
                                LOG.error("There was some unexpected exception in the combinedAudioExecutor!", e);
                            }
                        },
                        0,
                        20,
                        TimeUnit.MILLISECONDS);
            }
        } finally {
            systemLock.unlock();
        }
    }

    private ByteBuffer encodeToOpus(ByteBuffer rawAudio) {
        ShortBuffer inputShorts;
        if (rawAudio.isDirect()) {
            inputShorts = rawAudio.asShortBuffer();
        } else {
            int samples = rawAudio.remaining() / 2;
            if (opusInputBuffer == null || opusInputBuffer.capacity() < samples) {
                opusInputBuffer = ByteBuffer.allocateDirect(samples * 2).asShortBuffer();
            } else {
                opusInputBuffer.clear();
            }
            opusInputBuffer.put(rawAudio.asShortBuffer());
            ((Buffer) opusInputBuffer).flip();
            inputShorts = opusInputBuffer;
        }

        if (opusOutputBuffer == null) {
            opusOutputBuffer = ByteBuffer.allocateDirect(4096);
        } else {
            opusOutputBuffer.clear();
        }

        int result;
        try {
            result = Opus.encode(opusEncoder, inputShorts, OpusPacket.OPUS_FRAME_SIZE, opusOutputBuffer);
        } catch (OpusException ex) {
            LOG.error("Received error code from opus_encode(...): {}", ex.getErrorCode(), ex);
            return null;
        }
        if (result <= 0) {
            LOG.error("Received error code from opus_encode(...): {}", result);
            return null;
        }

        ((Buffer) opusOutputBuffer).position(0).limit(result);
        return opusOutputBuffer;
    }

    private void setSpeaking(int raw) {
        DataObject obj = DataObject.empty()
                .put("speaking", raw)
                .put("ssrc", webSocket.getSSRC())
                .put("delay", 0);
        webSocket.send(VoiceCode.USER_SPEAKING_UPDATE, obj);
    }

    private static class AudioData {
        private final long time;
        private final short[] data;

        private AudioData(short[] data) {
            this.time = System.currentTimeMillis();
            this.data = data;
        }
    }

    private class PacketProvider implements IPacketProvider {
        private final ResizingByteBuf buffer = new ResizingByteBuf(2048);
        private char seq = 0; // Sequence of audio packets. Used to determine the order of the packets.
        private int timestamp = 0; // Used to sync up our packets within the same timeframe of other people
        // talking.
        private ByteBuffer temporaryDirectBuffer = null;
        private final Object packetLock = new Object();
        private ByteBuffer datagramBuffer = null;
        private boolean released = false;

        @Nonnull
        @Override
        public String getIdentifier() {
            return threadIdentifier;
        }

        @Nonnull
        @Override
        public AudioChannel getConnectedChannel() {
            return getChannel();
        }

        @Override
        public DatagramChannel getDatagramChannel() {
            return udpChannel;
        }

        @Nonnull
        @Override
        public DatagramSocket getUdpSocket() {
            throw new UnsupportedOperationException(
                    "JDA Audio uses Netty DatagramChannel instead of java.net.DatagramSocket. Use IPacketProvider.getDatagramChannel().");
        }

        @Nonnull
        @Override
        public InetSocketAddress getSocketAddress() {
            return webSocket.getAddress();
        }

        @Override
        public DatagramPacket getNextPacket(boolean unused) {
            ByteBuffer buffer = getNextPacketRaw(unused);
            return buffer == null ? null : getDatagramPacket(buffer);
        }

        private boolean provideNextPacket() {
            try {
                if (sendHandler != null && sendHandler.canProvide()) {
                    ByteBuffer rawAudio = sendHandler.provide20MsAudio();
                    if (rawAudio != null && rawAudio.hasRemaining()) {
                        if (!sendHandler.isOpus()) {
                            rawAudio = encodeAudio(rawAudio);
                            if (rawAudio == null) {
                                return false;
                            }
                        }

                        loadEncryptedPacketData(ensureDirect(rawAudio));

                        if (seq + 1 > Character.MAX_VALUE) {
                            seq = 0;
                        } else {
                            seq++;
                        }
                        timestamp += OpusPacket.OPUS_FRAME_SIZE;
                        return true;
                    }
                }
            } catch (Exception e) {
                LOG.error("There was an error while getting next audio packet", e);
            }
            return false;
        }

        @Override
        public ByteBuffer getNextPacketRaw(boolean unused) {
            synchronized (packetLock) {
                return (!shutdown && !released && provideNextPacket()) ? buffer.nioBuffer() : null;
            }
        }

        @Override
        public ByteBuf getNextPacketByteBuf(boolean unused) {
            synchronized (packetLock) {
                if (shutdown || released || !provideNextPacket()) {
                    return null;
                }
                ByteBuf src = buffer.buffer();
                int len = src.readableBytes();
                DatagramChannel ch = udpChannel;
                ByteBuf packetBuf = (ch != null ? ch.alloc() : src.alloc()).ioBuffer(len);
                try {
                    packetBuf.writeBytes(src, src.readerIndex(), len);
                    return packetBuf;
                } catch (Throwable t) {
                    packetBuf.release();
                    throw t;
                }
            }
        }

        public void release() {
            synchronized (packetLock) {
                released = true;
                buffer.release();
            }
        }

        private ByteBuffer ensureDirect(ByteBuffer buffer) {
            if (buffer.isDirect()) {
                return buffer;
            }

            if (temporaryDirectBuffer == null) {
                temporaryDirectBuffer = ByteBuffer.allocateDirect(Math.max(1024, buffer.remaining()));
            }

            temporaryDirectBuffer = IOUtil.replace(temporaryDirectBuffer, buffer);
            return temporaryDirectBuffer;
        }

        private ByteBuffer encodeAudio(ByteBuffer rawAudio) {
            if (opusEncoder == 0L) {
                if (!AudioNatives.ensureOpus()) {
                    if (!printedError) {
                        LOG.error("Unable to process PCM audio without opus binaries!");
                    }
                    printedError = true;
                    return null;
                }
                try {
                    opusEncoder = Opus.createEncoder(
                            OpusPacket.OPUS_SAMPLE_RATE, OpusPacket.OPUS_CHANNEL_COUNT, Opus.APPLICATION_AUDIO);
                } catch (OpusException ex) {
                    LOG.error("{}", ex.getMessage());
                    return null;
                }
            }
            return encodeToOpus(rawAudio);
        }

        private DatagramPacket getDatagramPacket(ByteBuffer b) {
            if (datagramBuffer == null) {
                datagramBuffer = ByteBuffer.allocate(b.remaining());
            }

            datagramBuffer = IOUtil.replace(datagramBuffer, b);

            byte[] data = datagramBuffer.array();
            int offset = datagramBuffer.arrayOffset() + datagramBuffer.position();
            int length = datagramBuffer.remaining();
            return new DatagramPacket(data, offset, length, webSocket.getAddress());
        }

        private void loadEncryptedPacketData(ByteBuffer rawAudio) {
            AudioPacket.writeEncryptedPacket(seq, timestamp, webSocket.getSSRC(), rawAudio, webSocket.crypto, buffer);
        }

        @Override
        public void onConnectionError(@Nonnull ConnectionStatus status) {
            LOG.warn("IAudioSendSystem reported a connection error of: {}", status);
            LOG.warn("Shutting down AudioConnection.");
            webSocket.close(status);
        }

        @Override
        public void onConnectionLost() {
            LOG.warn("Closing AudioConnection due to inability to send audio packets.");
            LOG.warn("Cannot send audio packet because JDA cannot navigate the route to Discord.\n"
                    + "Are you sure you have internet connection? It is likely that you've lost connection.");
            webSocket.close(ConnectionStatus.ERROR_LOST_CONNECTION);
        }
    }
}

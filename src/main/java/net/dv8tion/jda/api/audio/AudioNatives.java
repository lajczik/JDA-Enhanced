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

package net.dv8tion.jda.api.audio;

import io.github.lajczik.opus4j.Opus;
import net.dv8tion.jda.internal.utils.JDALogger;
import org.slf4j.Logger;

import java.io.IOException;

/**
 * Controller used by JDA to ensure the native
 * binaries for opus en-/decoding are available.
 */
public final class AudioNatives {
    private static final Logger LOG = JDALogger.getLog(AudioNatives.class);
    private static volatile boolean initialized;
    private static volatile boolean audioSupported;

    private AudioNatives() {}

    /**
     * Whether the opus library is loaded or not.
     * <br>This is initialized by the first call to {@link #ensureOpus()}.
     *
     * @return True, opus library is loaded.
     */
    public static boolean isAudioSupported() {
        return audioSupported;
    }

    /**
     * Whether this class was already initialized or not.
     *
     * @return True, if this class was already initialized.
     *
     * @see    #ensureOpus()
     */
    public static boolean isInitialized() {
        return initialized;
    }

    /**
     * Checks whether the opus binary was loaded, if not it will be initialized here.
     * <br>This is used by JDA to check at runtime whether the opus library is available or not.
     *
     * @return True, if the library could be loaded.
     */
    public static synchronized boolean ensureOpus() {
        if (initialized) {
            return audioSupported;
        }
        initialized = true;
        String backendInfo = null;
        try {
            Opus.ensureLoaded();
            backendInfo = Opus.getBackendName() + " (" + Opus.getVersionString() + ")";
            audioSupported = true;
        } catch (Throwable e) {
            handleException(e);
        } finally {
            if (audioSupported) {
                LOG.info("Audio System successfully setup using {}!", backendInfo);
            } else {
                LOG.info("Audio System encountered problems while loading, thus, is disabled.");
            }
        }
        return audioSupported;
    }

    private static void handleException(Throwable e) {
        switch (e) {
            case UnsupportedOperationException ex ->
                LOG.error("Sorry, JDA's audio system doesn't support this system.\n{}", ex.getMessage());
            case NoClassDefFoundError ex -> LOG.error("Missing opus dependency, unable to initialize audio!");
            case IOException ex -> LOG.error("There was an IO Exception when setting up the temp files for audio.", ex);
            case UnsatisfiedLinkError ex ->
                LOG.error("JDA encountered a problem when attempting to load the Native libraries. Contact a DEV.", ex);
            case IllegalCallerException ex ->
                LOG.error(
                        "Native access is restricted when initializing audio! Pass --enable-native-access=ALL-UNNAMED.",
                        ex);
            case Error err -> throw err;
            default -> LOG.error("An unknown exception occurred while attempting to setup JDA's audio system!", e);
        }
    }
}

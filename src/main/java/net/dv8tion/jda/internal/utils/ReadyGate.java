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

package net.dv8tion.jda.internal.utils;

import java.util.ArrayList;
import java.util.List;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Collects callbacks until the gate is either opened or failed.
 *
 * <p>The callbacks are always executed without holding a lock, in the order they were added.
 */
public final class ReadyGate {
    private List<Runnable> pending;
    // The thread which is currently executing the pending callbacks in open()
    private Thread opener;
    private volatile boolean ready;
    private volatile Throwable failure;

    public ReadyGate() {
        this(false);
    }

    public ReadyGate(boolean ready) {
        this.ready = ready;
    }

    public boolean isReady() {
        return ready;
    }

    /**
     * The reason why the gate will not open, or null if it did not fail.
     */
    @Nullable
    public Throwable getFailure() {
        return failure;
    }

    /**
     * Runs the callback once the gate is opened or failed.
     * This runs it immediately, if that already happened.
     */
    public void onReady(@Nonnull Runnable callback) {
        synchronized (this) {
            // Nested callbacks can't wait for the callback that is adding them
            if (!ready && failure == null && opener != Thread.currentThread()) {
                if (pending == null) {
                    pending = new ArrayList<>(2);
                }
                pending.add(callback);
                return;
            }
        }
        callback.run();
    }

    /**
     * Runs all pending callbacks and opens the gate.
     *
     * <p>The gate only counts as ready once there are no more pending callbacks,
     * otherwise a callback added by another thread could overtake the pending ones.
     */
    public void open() {
        Throwable error = null;
        while (true) {
            List<Runnable> callbacks;
            synchronized (this) {
                callbacks = pending;
                pending = null;
                if (callbacks == null) {
                    ready = true;
                    opener = null;
                    break;
                }
                opener = Thread.currentThread();
            }
            error = runAll(callbacks, error);
        }
        rethrow(error);
    }

    /**
     * Fails the gate and runs all pending callbacks. Does nothing if the gate was already opened or failed.
     *
     * @return The number of callbacks that were pending
     */
    public int fail(@Nonnull Throwable reason) {
        List<Runnable> callbacks;
        synchronized (this) {
            if (ready || failure != null || opener != null) {
                return 0;
            }
            failure = reason;
            callbacks = pending;
            pending = null;
        }
        if (callbacks == null) {
            return 0;
        }
        rethrow(runAll(callbacks, null));
        return callbacks.size();
    }

    @SuppressWarnings("ReferenceEquality") // an exception can't suppress itself
    private static Throwable runAll(List<Runnable> callbacks, Throwable error) {
        for (Runnable callback : callbacks) {
            try {
                callback.run();
            } catch (Throwable t) {
                if (error == null) {
                    error = t;
                } else if (error != t) {
                    error.addSuppressed(t);
                }
            }
        }
        return error;
    }

    private static void rethrow(Throwable error) {
        if (error instanceof Error e) {
            throw e;
        }
        // Runnables can only throw unchecked exceptions
        if (error instanceof RuntimeException e) {
            throw e;
        }
    }
}

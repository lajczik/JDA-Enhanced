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

package net.dv8tion.jda.internal.handle;

import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;

public abstract class SocketHandler {
    public static final ThreadLocal<DataObject> CURRENT_EVENT = new ThreadLocal<>();

    protected final JDAImpl api;

    public SocketHandler(JDAImpl api) {
        this.api = api;
    }

    public final void handle(long responseTotal, DataObject o) {
        handle(responseTotal, o, o.getObject("d"));
    }

    public final void handle(long responseTotal, DataObject o, DataObject content) {
        boolean passthrough = getJDA().isEventPassthrough();
        // Events can be nested, if handling this event causes the event cache to replay another one
        DataObject previousEvent = null;
        if (passthrough) {
            previousEvent = CURRENT_EVENT.get();
            CURRENT_EVENT.set(o);
        }
        try {
            Long guildId = handleInternally(content, responseTotal, o);
            if (guildId != null) {
                getJDA().getGuildSetupController().cacheEvent(guildId, o);
            }
        } finally {
            if (previousEvent != null) {
                CURRENT_EVENT.set(previousEvent);
            } else if (passthrough) {
                CURRENT_EVENT.remove();
            }
        }
    }

    protected JDAImpl getJDA() {
        return api;
    }

    /**
     * Handles a given data-json of the Event handled by this Handler.
     *
     * <p>Handlers can be called by multiple threads at once, for example when an event is replayed by the {@link EventCache}.
     * State which belongs to a single event has to be passed along instead of being stored in the handler.
     *
     * @param content
     *      the content of the event to handle
     * @param responseNumber
     *      the sequence number of the event
     * @param allContent
     *      the entire payload of the event
     *
     * @return
     *      Guild-id if that guild has a lock, or null if successful
     */
    protected abstract Long handleInternally(DataObject content, long responseNumber, DataObject allContent);

    public static class NOPHandler extends SocketHandler {
        public NOPHandler(JDAImpl api) {
            super(api);
        }

        @Override
        protected Long handleInternally(DataObject content, long responseNumber, DataObject allContent) {
            return null;
        }
    }
}

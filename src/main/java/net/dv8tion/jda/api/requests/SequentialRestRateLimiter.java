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

package net.dv8tion.jda.api.requests;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.util.AsciiString;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.internal.utils.JDALogger;
import org.slf4j.Logger;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

import javax.annotation.CheckReturnValue;
import javax.annotation.Nonnull;

/**
 * A bucket is determined via the Path+Method+Major in the following way:
 * <ol>
 *     <li>Get Hash from Path+Method (we call this route)</li>
 *     <li>Get bucket from Hash+Major (we call this bucketid)</li>
 * </ol>
 *
 * <p>If no hash is known we default to the constant "uninit" hash. The hash is loaded from HTTP responses using the "X-RateLimit-Bucket" response header.
 * This hash is per Method+Path and can be stored indefinitely once received.
 * Some endpoints don't return a hash, this means that the endpoint is <b>uninit</b> and will be in queue with only the major parameter.
 *
 * <p>To explain this further, lets look at the example of message history. The endpoint to fetch message history is {@code GET/channels/{channel.id}/messages}.
 * This endpoint does not have any rate limit (uninit) and will thus use the hash {@code uninit+GET/channels/{channel.id}/messages}.
 * The bucket id for this will be {@code uninit+GET/channels/{channel.id}/messages:channel_id={channel.id}} where {@code {channel.id}} would be replaced with the respective id.
 * This means you can fetch history concurrently for multiple channels, but it will be in sequence for the same channel.
 *
 * <p>If the endpoint is not uninit we will receive a hash on the first response.
 * Once this happens every uninit bucket will start moving its queue to the correct bucket.
 * This is done during the queue work iteration so many requests to one endpoint would be moved correctly.
 *
 * <p>For example, the first message sending:
 * {@snippet lang = "java":
 * public void onReady(ReadyEvent event) {
 *   TextChannel channel = event.getJDA().getTextChannelById("123");
 *   for (int i = 1; i <= 100; i++) {
 *     channel.sendMessage("Message: " + i).queue();
 *   }
 * }
 *}
 *
 * <p>This will send 100 messages on startup. At this point we don't yet know the hash for this route, so we put them all in {@code uninit+POST/channels/{channel.id}/messages:channel_id=123}.
 * The bucket iterates the requests in sync and gets the first response. This response provides the hash for this route, and we create a bucket for it.
 * Once the response is handled we continue with the next request in the uninit bucket and notice the new bucket. We then move all related requests to this bucket.
 */
public final class SequentialRestRateLimiter implements RestRateLimiter {
    private static final Logger log = JDALogger.getLog(RestRateLimiter.class);

    private static final AsciiString GLOBAL_HEADER_ASCII = AsciiString.cached(GLOBAL_HEADER);
    private static final AsciiString HASH_HEADER_ASCII = AsciiString.cached(HASH_HEADER);
    private static final AsciiString SCOPE_HEADER_ASCII = AsciiString.cached(SCOPE_HEADER);
    private static final AsciiString LIMIT_HEADER_ASCII = AsciiString.cached(LIMIT_HEADER);
    private static final AsciiString REMAINING_HEADER_ASCII = AsciiString.cached(REMAINING_HEADER);
    private static final AsciiString RESET_AFTER_HEADER_ASCII = AsciiString.cached(RESET_AFTER_HEADER);
    private static final AsciiString RESET_HEADER_ASCII = AsciiString.cached(RESET_HEADER);
    private static final Future<?> IMMEDIATE_MARKER = CompletableFuture.completedFuture(null);

    private final CompletableFuture<?> shutdownHandle;

    private final Future<?> cleanupWorker;
    private final RateLimitConfig config;
    private final ReentrantLock lock = new ReentrantLock();
    // Route -> Should we print warning for 429? AKA did we already hit it once before
    private final Set<Route> hitRatelimit = new HashSet<>(5);
    // Route -> Hash
    private final Map<Route, String> hashes = new HashMap<>();
    // Hash -> (Major Parameter -> Bucket)
    private final Map<String, Map<String, Bucket>> bucketsByHash = new HashMap<>();
    // Bucket -> Rate-Limit Worker
    private final Map<Bucket, Future<?>> rateLimitQueue = new HashMap<>();
    private int totalBuckets = 0;
    // Only modified while holding the lock, but also read without it
    private volatile boolean isStopped, isShutdown;

    public SequentialRestRateLimiter(@Nonnull RateLimitConfig config) {
        this.config = config;
        this.shutdownHandle = new RateLimitFuture<>(config.getScheduler());
        this.cleanupWorker = config.getScheduler().scheduleAtFixedRate(this::cleanup, 30, 30, TimeUnit.SECONDS);
    }

    @Override
    public void enqueue(@Nonnull RestRateLimiter.Work task) {
        Bucket bucket;
        boolean runNow;
        MiscUtil.tryLock(lock);
        try {
            bucket = getBucketLocked(task.getRoute());
            bucket.enqueue(task);
            runNow = runBucketLocked(bucket);
        } finally {
            lock.unlock();
        }
        if (runNow) {
            scheduleElastic(bucket);
        }
    }

    @Override
    public void stop(boolean shutdown, @Nonnull Runnable callback) {
        MiscUtil.tryLock(lock);
        try {
            boolean doShutdown = shutdown;
            if (!isStopped) {
                isStopped = true;
                shutdownHandle.thenRun(callback);
                if (!doShutdown) {
                    int count = 0;
                    for (Map<String, Bucket> byMajor : bucketsByHash.values()) {
                        for (Bucket bucket : byMajor.values()) {
                            count += bucket.getRequests().size();
                        }
                    }

                    if (count > 0) {
                        log.info("Waiting for {} requests to finish.", count);
                    }
                    doShutdown = count == 0;
                }
            }
            if (doShutdown && !isShutdown) {
                shutdown();
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isStopped() {
        return isStopped;
    }

    @Override
    public int cancelRequests() {
        MiscUtil.tryLock(lock);
        try {
            // Empty buckets will be removed by the cleanup worker,
            // which also checks for rate limit parameters
            int cancelled = 0;
            for (Map<String, Bucket> byMajor : bucketsByHash.values()) {
                for (Bucket bucket : byMajor.values()) {
                    for (Work request : bucket.getRequests()) {
                        if (!request.isPriority() && !request.isCancelled()) {
                            request.cancel();
                            cancelled++;
                        }
                    }
                }
            }

            if (cancelled == 1) {
                log.warn("Cancelled 1 request!");
            } else if (cancelled > 1) {
                log.warn("Cancelled {} requests!", cancelled);
            }
            return cancelled;
        } finally {
            lock.unlock();
        }
    }

    private void shutdown() {
        isShutdown = true;
        cleanupWorker.cancel(false);
        cleanup();
        shutdownHandle.complete(null);
    }

    private void cleanup() {
        // This will remove buckets that are no longer needed every 30 seconds
        // to avoid memory leakage
        // We will keep the hashes in memory since they are very limited
        // (by the amount of possible routes)
        MiscUtil.tryLock(lock);
        try {
            int removed = 0;
            Iterator<Map.Entry<String, Map<String, Bucket>>> outerEntries =
                    bucketsByHash.entrySet().iterator();

            while (outerEntries.hasNext()) {
                Map<String, Bucket> byMajor = outerEntries.next().getValue();
                Iterator<Bucket> entries = byMajor.values().iterator();
                while (entries.hasNext()) {
                    Bucket bucket = entries.next();
                    if (!bucket.requests.isEmpty()) {
                        if (isShutdown) {
                            bucket.requests.forEach(Work::cancel); // Cancel all requests
                        }
                        bucket.requests.removeIf(Work::isSkipped); // Remove cancelled requests
                    }

                    // Check if the bucket is empty
                    if (bucket.requests.isEmpty() && !rateLimitQueue.containsKey(bucket)) {
                        // remove uninit if requests are empty
                        if (bucket.isUninit() || bucket.reset <= getNow() || isStopped) {
                            entries.remove();
                            totalBuckets--;
                            removed++;
                        }
                    }
                }
                if (byMajor.isEmpty()) {
                    outerEntries.remove();
                }
            }

            if (removed > 0) {
                log.debug("Removed {} expired buckets", removed);
            } else if (isStopped && !isShutdown) {
                shutdown();
            }
        } finally {
            lock.unlock();
        }
    }

    private Bucket getBucketLocked(Route.CompiledRoute route) {
        Route baseRoute = route.getBaseRoute();
        String knownHash = hashes.get(baseRoute);
        boolean uninit = knownHash == null;
        String hash = uninit ? baseRoute.getUninitHash() : knownHash;
        String majorParams = route.getMajorParameters();
        Map<String, Bucket> byMajor = bucketsByHash.computeIfAbsent(hash, k -> new HashMap<>(2));
        Bucket bucket = byMajor.get(majorParams);
        if (bucket == null) {
            bucket = baseRoute.isInteractionBucket()
                    ? new InteractionBucket(hash, majorParams, uninit)
                    : new ClassicBucket(hash, majorParams, uninit);
            byMajor.put(majorParams, bucket);
            totalBuckets++;
        }
        return bucket;
    }

    private void removeBucketLocked(Bucket bucket) {
        Map<String, Bucket> byMajor = bucketsByHash.get(bucket.hash);
        if (byMajor != null && byMajor.remove(bucket.majorParams, bucket)) {
            totalBuckets--;
            if (byMajor.isEmpty()) {
                bucketsByHash.remove(bucket.hash);
            }
        }
    }

    @SuppressWarnings("ReferenceEquality")
    private void scheduleElastic(Bucket bucket) {
        if (isShutdown) {
            return;
        }

        ExecutorService elastic = config.getElastic();
        ScheduledExecutorService scheduler = config.getScheduler();

        try {
            // Avoid context switch if unnecessary
            if (elastic == scheduler) {
                bucket.run();
            } else {
                elastic.execute(bucket);
            }
        } catch (RejectedExecutionException ex) {
            MiscUtil.tryLock(lock);
            try {
                rateLimitQueue.remove(bucket);
            } finally {
                lock.unlock();
            }
            if (!isShutdown) {
                log.error("Failed to execute bucket worker", ex);
            }
        } catch (Throwable t) {
            log.error("Caught throwable in bucket worker", t);
            if (t instanceof Error) {
                throw t;
            }
        }
    }

    private boolean runBucketLocked(Bucket bucket) {
        if (isShutdown) {
            return false;
        }
        // Schedule a new bucket worker if no worker is running
        if (!rateLimitQueue.containsKey(bucket)) {
            long delay = bucket.getRateLimit();
            if (delay <= 0L) {
                rateLimitQueue.put(bucket, IMMEDIATE_MARKER);
                return true;
            } else {
                rateLimitQueue.put(
                        bucket,
                        config.getScheduler().schedule(() -> scheduleElastic(bucket), delay, TimeUnit.MILLISECONDS));
            }
        }
        return false;
    }

    private long parseLong(String input) {
        if (input == null) {
            return 0L;
        }
        try {
            return Long.parseLong(input.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private long parseDouble(String input) {
        // The header value is using a double to represent milliseconds and seconds:
        // 5.250 this is 5 seconds and 250 milliseconds (5250 milliseconds)
        if (input == null) {
            return 0L;
        }
        try {
            double seconds = Double.parseDouble(input.trim());
            if (!Double.isFinite(seconds) || seconds <= 0.0) {
                return 0L;
            }
            return Math.max(0L, (long) Math.ceil(seconds * 1000.0));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private long getNow() {
        return System.currentTimeMillis();
    }

    private void updateBucket(Route.CompiledRoute route, Response response) {
        MiscUtil.tryLock(lock);
        try {
            try {
                Bucket bucket = getBucketLocked(route);
                HttpHeaders headers = response.getHeaders();
                if (headers == null) {
                    return;
                }

                boolean global = headers.get(GLOBAL_HEADER_ASCII) != null;
                boolean cloudflare = headers.get(HttpHeaderNames.VIA) == null;
                String hash = headers.get(HASH_HEADER_ASCII);
                String scope = headers.get(SCOPE_HEADER_ASCII);
                long now = getNow();

                // Create a new bucket for the hash if needed
                Route baseRoute = route.getBaseRoute();
                if (hash != null) {
                    String existing = this.hashes.putIfAbsent(baseRoute, hash);
                    if (existing == null) {
                        log.debug("Caching bucket hash {} -> {}", baseRoute, hash);
                        bucket = getBucketLocked(route);
                    } else if (!existing.equals(hash)) {
                        this.hashes.put(baseRoute, hash);
                        bucket = getBucketLocked(route);
                    }
                }

                if (response.code == 429) {
                    String retryAfterHeader = headers.get(HttpHeaderNames.RETRY_AFTER);
                    long retryAfter = response.retryAfter > 0 ? response.retryAfter : parseDouble(retryAfterHeader);
                    // Handle global rate limit if necessary
                    if (global) {
                        config.getGlobalRateLimit().setClassic(now + retryAfter);
                        log.error("Encountered global rate limit! Retry-After: {} ms Scope: {}", retryAfter, scope);
                    }
                    // Handle cloudflare rate limits,
                    // this applies to all routes and uses seconds for retry-after
                    else if (cloudflare) {
                        config.getGlobalRateLimit().setCloudflare(now + retryAfter);
                        log.error("Encountered cloudflare rate limit! Retry-After: {} s", retryAfter / 1000);
                    }
                    // Handle hard rate limit, pretty much just log that it happened
                    else {
                        boolean firstHit = hitRatelimit.add(baseRoute) && retryAfter < 60000;
                        // Update the bucket to the new information
                        bucket.remaining = 0;
                        bucket.reset = now + retryAfter;
                        // don't log warning if we hit the rate limit for the first time,
                        // likely due to initialization of the bucket
                        // unless its a long retry-after delay (more than a minute)
                        if (firstHit) {
                            log.debug(
                                    "Encountered 429 on route {} with bucket {} Retry-After: {} ms Scope: {}",
                                    baseRoute,
                                    bucket.getBucketId(),
                                    retryAfter,
                                    scope);
                        } else {
                            log.warn(
                                    "Encountered 429 on route {} with bucket {} Retry-After: {} ms Scope: {}",
                                    baseRoute,
                                    bucket.getBucketId(),
                                    retryAfter,
                                    scope);
                        }
                    }

                    if (log.isTraceEnabled()) {
                        log.trace("Updated bucket {} to retry after {}", bucket.getBucketId(), bucket.reset - now);
                    }
                    return;
                }

                // If hash is null this means we didn't get enough information to update a bucket
                if (hash == null) {
                    return;
                }

                // Update the bucket parameters with new information
                String remainingHeader = headers.get(REMAINING_HEADER_ASCII);
                String resetAfterHeader = headers.get(RESET_AFTER_HEADER_ASCII);
                String resetHeader = headers.get(RESET_HEADER_ASCII);

                bucket.remaining = (int) parseLong(remainingHeader);
                if (config.isRelative()) {
                    bucket.reset = now + parseDouble(resetAfterHeader);
                } else {
                    bucket.reset = parseDouble(resetHeader);
                }
                if (log.isTraceEnabled()) {
                    String limitHeader = headers.get(LIMIT_HEADER_ASCII);
                    log.trace(
                            "Updated bucket {} to ({}/{}, {})",
                            bucket.getBucketId(),
                            bucket.remaining,
                            limitHeader,
                            bucket.reset - now);
                }
            } catch (Exception e) {
                Bucket bucket = getBucketLocked(route);
                log.error(
                        "Encountered Exception while updating a bucket. Route: {} Bucket: {} Code: {} Headers:\n{}",
                        route.getBaseRoute(),
                        bucket,
                        response.code,
                        response.getHeaders(),
                        e);
            }
        } finally {
            lock.unlock();
        }
    }

    private static class RateLimitFuture<T> extends CompletableFuture<T> {
        private final ScheduledExecutorService scheduler;

        private RateLimitFuture(ScheduledExecutorService scheduler) {
            this.scheduler = scheduler;
        }

        @Nonnull
        @Override
        public Executor defaultExecutor() {
            return scheduler;
        }

        @Nonnull
        @CheckReturnValue
        @Override
        public <U> CompletableFuture<U> newIncompleteFuture() {
            return new RateLimitFuture<>(scheduler);
        }
    }

    private abstract class Bucket implements Runnable {
        protected final String hash;
        protected final String majorParams;
        protected final boolean uninit;
        private final int hashCode;
        protected final Deque<Work> requests = new ConcurrentLinkedDeque<>();
        private String bucketId;

        protected long reset = 0;
        protected int remaining = 1;

        public Bucket(@Nonnull String hash, @Nonnull String majorParams, boolean uninit) {
            this.hash = hash;
            this.majorParams = majorParams;
            this.uninit = uninit;
            this.hashCode = 31 * hash.hashCode() + majorParams.hashCode();
        }

        @Nonnull
        public String getBucketId() {
            String id = this.bucketId;
            if (id == null) {
                this.bucketId = id = hash + ':' + majorParams;
            }
            return id;
        }

        public boolean isUninit() {
            return uninit;
        }

        public void enqueue(@Nonnull Work request) {
            requests.addLast(request);
        }

        public void retry(@Nonnull Work request) {
            if (!moveRequest(request)) {
                requests.addFirst(request);
            }
        }

        public long getReset() {
            return reset;
        }

        public int getRemaining() {
            return remaining;
        }

        public abstract long getGlobalRateLimit(long now);

        public long getRateLimit() {
            long now = getNow();

            long global = getGlobalRateLimit(now);

            // Check if the bucket reset time has expired
            if (reset <= now) {
                // Update the remaining uses to the limit (we don't know better)
                remaining = 1;
            }

            // If there are remaining requests we don't need to do anything,
            // otherwise return backoff in milliseconds
            return Math.max(global, remaining < 1 ? reset - now : 0L);
        }

        protected boolean isGlobalRateLimit() {
            return getGlobalRateLimit(getNow()) > 0;
        }

        protected void backoff() {
            // Schedule backoff if requests are not done
            boolean runNow = false;
            MiscUtil.tryLock(lock);
            try {
                rateLimitQueue.remove(this);
                if (!requests.isEmpty()) {
                    runNow = runBucketLocked(this);
                } else if (isStopped) {
                    removeBucketLocked(this);
                }
                if (isStopped && totalBuckets == 0) {
                    shutdown();
                }
            } finally {
                lock.unlock();
            }
            if (runNow) {
                scheduleElastic(this);
            }
        }

        @Nonnull
        public Queue<Work> getRequests() {
            return requests;
        }

        @SuppressWarnings("ReferenceEquality")
        protected boolean moveRequest(@Nonnull Work request) {
            Bucket bucket;
            boolean moved;
            boolean runNow = false;
            MiscUtil.tryLock(lock);
            try {
                // Attempt moving request to correct bucket if it has been created
                bucket = getBucketLocked(request.getRoute());
                moved = bucket != this;
                if (moved) {
                    bucket.enqueue(request);
                    runNow = runBucketLocked(bucket);
                }
            } finally {
                lock.unlock();
            }
            if (runNow) {
                scheduleElastic(bucket);
            }
            return moved;
        }

        protected boolean execute(@Nonnull Work request) {
            Response response = null;
            try {
                response = request.execute();
                if (response != null) {
                    updateBucket(request.getRoute(), response);
                }
                if (!request.isDone()) {
                    retry(request);
                }
            } catch (Throwable ex) {
                log.error("Encountered exception trying to execute request", ex);
                if (ex instanceof Error) {
                    throw (Error) ex;
                }
                return true;
            } finally {
                if (response != null && !request.isDone()) {
                    response.close();
                }
            }
            return false;
        }

        @Override
        public void run() {
            try {
                processRequests();
            } finally {
                // This must always run, otherwise the bucket is considered busy forever and never works again
                backoff();
            }
        }

        private void processRequests() {
            if (log.isTraceEnabled()) {
                log.trace("Bucket {} is running {} requests", getBucketId(), requests.size());
            }
            while (!requests.isEmpty()) {
                long rateLimit = getRateLimit();
                if (rateLimit > 0L) {
                    // We need to backoff since we ran out of remaining uses
                    // or hit the global rate limit
                    boolean highRateLimit = !isGlobalRateLimit() && rateLimit >= 1000 * 60 * 30;
                    if (highRateLimit || log.isDebugEnabled()) {
                        Work request = requests.peekFirst(); // this *should* not be null
                        String baseRoute = request != null
                                ? request.getRoute().getBaseRoute().toString()
                                : "N/A";
                        if (highRateLimit) { // 30 minutes
                            log.warn(
                                    "Encountered long {} minutes Rate-Limit on route {}",
                                    TimeUnit.MILLISECONDS.toMinutes(rateLimit),
                                    baseRoute);
                        }
                        log.debug("Backing off {} ms for bucket {} on route {}", rateLimit, getBucketId(), baseRoute);
                    }
                    break;
                }

                Work request = requests.pollFirst();
                if (request == null) {
                    // The cleanup worker can concurrently remove cancelled requests
                    break;
                }
                if (request.isSkipped()) {
                    continue;
                }

                if (isUninit() && moveRequest(request)) {
                    continue;
                }

                if (execute(request)) {
                    break;
                }
            }
        }

        @Override
        public String toString() {
            return getBucketId();
        }

        @Override
        public int hashCode() {
            return hashCode;
        }

        @Override
        public boolean equals(Object obj) {
            if (obj == this) {
                return true;
            }
            if (!(obj instanceof Bucket other)) {
                return false;
            }
            return this.hash.equals(other.hash) && this.majorParams.equals(other.majorParams);
        }
    }

    private class ClassicBucket extends Bucket {
        public ClassicBucket(String hash, String majorParams, boolean uninit) {
            super(hash, majorParams, uninit);
        }

        @Override
        public long getGlobalRateLimit(long now) {
            GlobalRateLimit holder = config.getGlobalRateLimit();
            long global = Math.max(holder.getClassic(), holder.getCloudflare());
            return global - now;
        }
    }

    private class InteractionBucket extends Bucket {
        public InteractionBucket(@Nonnull String hash, @Nonnull String majorParams, boolean uninit) {
            super(hash, majorParams, uninit);
        }

        @Override
        public long getGlobalRateLimit(long now) {
            // Only cloudflare bans apply to interactions
            return config.getGlobalRateLimit().getCloudflare() - now;
        }
    }
}

package io.appform.dropwizard.actors.base;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ShutdownSignalException;
import io.appform.dropwizard.actors.connectivity.RMQConnection;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** Replaces lost subscriptions while their consumer run is active. */
@Slf4j
final class ConsumerChannelRecovery {

    private static final long INITIAL_REPLACEMENT_DELAY_MS = 3_000;
    private static final long MAX_REPLACEMENT_DELAY_MS = 30_000;

    private final RMQConnection connection;
    private final Predicate<Object> isActiveRun;
    private final Subscription subscription;
    private final Set<PendingReplacement> pendingReplacements = ConcurrentHashMap.newKeySet();

    @FunctionalInterface
    interface Subscription {
        void subscribe(String queue, Object run, Channel channel) throws Exception;
    }

    private record PendingReplacement(String queue, Object run, Channel channel) {
    }

    ConsumerChannelRecovery(final RMQConnection connection, final Predicate<Object> isActiveRun,
                            final Subscription subscription) {
        this.connection = connection;
        this.isActiveRun = isActiveRun;
        this.subscription = subscription;
    }

    void scheduleReplacement(final String queue, final Object run, final Channel channel) {
        schedule(new PendingReplacement(queue, run, channel), 0, INITIAL_REPLACEMENT_DELAY_MS);
    }

    void cancelForRun(final Object run) {
        for (final PendingReplacement pending : pendingReplacements) {
            if (pending.run() == run) {
                cancel(pending);
            }
        }
    }

    private void schedule(final PendingReplacement pending, final long delayMs, final long delayLimitMs) {
        pendingReplacements.add(pending);
        // stop() may have swept the pending set before this entry was added. If so, cancel it here.
        if (!isActiveRun.test(pending.run())) {
            cancel(pending);
            return;
        }
        CompletableFuture.runAsync(() -> attemptReplacement(pending, delayLimitMs),
                CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS));
    }

    private void cancel(final PendingReplacement pending) {
        if (pendingReplacements.remove(pending)) {
            connection.retireChannel(pending.channel());
        }
    }

    private void attemptReplacement(final PendingReplacement pending, final long delayLimitMs) {
        // Only the thread that removes the entry can act on it: either stop() cancels it or this attempt runs.
        if (!pendingReplacements.remove(pending)) {
            return;
        }
        if (!isActiveRun.test(pending.run())) {
            connection.retireChannel(pending.channel());
            return;
        }

        Channel replacement = null;
        try {
            replacement = connection.replaceChannel(pending.channel());
            subscription.subscribe(pending.queue(), pending.run(), replacement);
        } catch (Exception e) {
            handleFailure(pending, replacement, delayLimitMs, e);
        }
    }

    private void handleFailure(final PendingReplacement pending, final Channel replacement, final long delayLimitMs,
                               final Exception failure) {
        final Channel channel = replacement == null ? pending.channel() : replacement;
        if (!isActiveRun.test(pending.run())) {
            connection.retireChannel(channel);
            return;
        }
        if (!isRetryable(failure)) {
            connection.retireChannel(channel);
            log.error("Error replacing consumer channel for queue {}; stopping replacement attempts",
                    pending.queue(), failure);
            return;
        }
        if (replacement != null) {
            // Discard an open channel after an unsuccessful subscription, but keep a closed wrapper
            // eligible for reuse if the connection recovers it before the next attempt.
            abortQuietly(replacement);
        }
        final long delayMs = ThreadLocalRandom.current().nextLong(delayLimitMs / 2, delayLimitMs + 1);
        final long nextLimitMs = Math.min(delayLimitMs * 2, MAX_REPLACEMENT_DELAY_MS);
        log.warn("Could not replace consumer channel for queue {}; retrying in {} ms", pending.queue(), delayMs, failure);
        // With the old subscription removed, connection recovery alone cannot restore this consumer.
        schedule(new PendingReplacement(pending.queue(), pending.run(), channel), delayMs, nextLimitMs);
    }

    private static boolean isRetryable(final Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ShutdownSignalException signal) {
                // Retrying a channel-level protocol rejection won't fix the broker's rejection.
                return signal.isHardError();
            }
        }
        return failure instanceof IOException;
    }

    private static void abortQuietly(final Channel channel) {
        try {
            if (channel.isOpen()) {
                channel.abort();
            }
        } catch (Exception e) {
            log.warn("Error discarding a consumer channel", e);
        }
    }
}

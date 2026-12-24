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
final class ConsumerChannelRecovery<R> {

    private static final long INITIAL_REPLACEMENT_DELAY_MS = 3_000;
    private static final long MAX_REPLACEMENT_DELAY_MS = 30_000;

    private final RMQConnection connection;
    // UnmanagedConsumer supplies this check so delayed work can detect both shutdown and restart.
    private final Predicate<R> isActiveRun;
    private final Subscription<R> subscription;
    private final Set<PendingReplacement<R>> pendingReplacements = ConcurrentHashMap.newKeySet();

    @FunctionalInterface
    interface Subscription<R> {
        void subscribe(String queue, R run, Channel channel) throws IOException;
    }

    private record PendingReplacement<R>(String queue, R run, Channel channel) {
    }

    ConsumerChannelRecovery(final RMQConnection connection, final Predicate<R> isActiveRun,
                            final Subscription<R> subscription) {
        this.connection = connection;
        this.isActiveRun = isActiveRun;
        this.subscription = subscription;
    }

    void scheduleReplacement(final String queue, final R run, final Channel channel) {
        schedule(new PendingReplacement<>(queue, run, channel), 0, INITIAL_REPLACEMENT_DELAY_MS);
    }

    void cancelForRun(final R run) {
        for (final PendingReplacement<R> pending : pendingReplacements) {
            if (pending.run() == run) {
                cancel(pending);
            }
        }
    }

    private void schedule(final PendingReplacement<R> pending, final long delayMs, final long delayLimitMs) {
        pendingReplacements.add(pending);
        // stop() may have swept the pending set before this entry was added. If so, cancel it here.
        if (!isActiveRun.test(pending.run())) {
            cancel(pending);
            return;
        }
        CompletableFuture.runAsync(() -> attemptReplacement(pending, delayLimitMs),
                CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS));
    }

    private void cancel(final PendingReplacement<R> pending) {
        if (pendingReplacements.remove(pending)) {
            connection.retireChannel(pending.channel());
        }
    }

    private void attemptReplacement(final PendingReplacement<R> pending, final long delayLimitMs) {
        // Only the thread that removes the entry can act on it: either stop() cancels it or this attempt runs.
        if (!pendingReplacements.remove(pending)) {
            return;
        }
        // The run may have ended after this attempt claimed the entry, leaving nothing for stop() to cancel.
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

    private void handleFailure(final PendingReplacement<R> pending, final Channel replacement, final long delayLimitMs,
                               final Exception failure) {
        final Channel channel = replacement == null ? pending.channel() : replacement;
        // If the run ended during allocation or subscription, retire its channel instead of retrying.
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
            connection.abortChannelIfOpen(replacement);
        }
        final long delayMs = ThreadLocalRandom.current().nextLong(delayLimitMs / 2, delayLimitMs + 1);
        final long nextLimitMs = Math.min(delayLimitMs * 2, MAX_REPLACEMENT_DELAY_MS);
        log.warn("Could not replace consumer channel for queue {}; retrying in {} ms", pending.queue(), delayMs, failure);
        // With the old subscription removed, connection recovery alone cannot restore this consumer.
        schedule(new PendingReplacement<>(pending.queue(), pending.run(), channel), delayMs, nextLimitMs);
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
}

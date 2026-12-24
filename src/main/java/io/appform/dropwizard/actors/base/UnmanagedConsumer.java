package io.appform.dropwizard.actors.base;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ShutdownListener;
import com.rabbitmq.client.ShutdownSignalException;
import com.rabbitmq.client.impl.recovery.AutorecoveringChannel;
import io.appform.dropwizard.actors.actor.ConsumerConfig;
import io.appform.dropwizard.actors.actor.MessageHandlingFunction;
import io.appform.dropwizard.actors.base.utils.NamingUtils;
import io.appform.dropwizard.actors.connectivity.RMQConnection;
import io.appform.dropwizard.actors.exceptionhandler.handlers.ExceptionHandler;
import io.appform.dropwizard.actors.observers.RMQObserver;
import io.appform.dropwizard.actors.retry.RetryStrategy;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

@Slf4j
public class UnmanagedConsumer<Message> {

    private static final long INITIAL_REPLACEMENT_DELAY_MS = 3_000;
    private static final long MAX_REPLACEMENT_DELAY_MS = 30_000;

    @Getter
    private final String queueName;
    private final int prefetchCount;
    private final int concurrency;
    private final boolean isSharded;
    private final int shardCount;
    private final ConsumerConfig consumerConfig;
    private final RMQConnection connection;
    private final ObjectMapper mapper;
    private final Class<? extends Message> clazz;
    private final MessageHandlingFunction<Message, Boolean> handlerFunction;
    private final MessageHandlingFunction<Message, Boolean> expiredMessageHandlingFunction;
    private final Function<Throwable, Boolean> errorCheckFunction;
    private final RetryStrategy retryStrategy;
    private final ExceptionHandler exceptionHandler;
    private final RMQObserver observer;
    private final List<Handler<Message>> handlers = new CopyOnWriteArrayList<>();
    private final Set<PendingReplacement> pendingReplacements = ConcurrentHashMap.newKeySet();
    private final AtomicInteger consumerIndex = new AtomicInteger(1);
    private final Object retryLifecycle = new Object();
    // Each start on this instance gets a fresh token; stop clears it. Comparing identities rejects callbacks
    // and delayed replacements from a previous run even after a new run is active.
    private volatile Object activeRun;

    private record PendingReplacement(String queue, Object run, Channel channel) {
    }

    public UnmanagedConsumer(final String queueName,
                             final int prefetchCount,
                             final int concurrency,
                             final boolean isSharded,
                             final int shardCount,
                             final ConsumerConfig consumerConfig,
                             final RMQConnection connection,
                             final ObjectMapper mapper,
                              final RetryStrategy retryStrategy,
                             final ExceptionHandler exceptionHandler,
                             final Class<? extends Message> clazz,
                             final MessageHandlingFunction<Message, Boolean> handlerFunction,
                             final MessageHandlingFunction<Message, Boolean> expiredMessageHandlingFunction,
                             final Function<Throwable, Boolean> errorCheckFunction) {
        this.connection = connection;
        this.mapper = mapper;
        this.clazz = clazz;
        this.prefetchCount = prefetchCount;
        this.handlerFunction = handlerFunction;
        this.expiredMessageHandlingFunction = expiredMessageHandlingFunction;
        this.errorCheckFunction = errorCheckFunction;
        this.concurrency = concurrency;
        this.isSharded = isSharded;
        this.shardCount = shardCount;
        this.consumerConfig = consumerConfig;
        this.queueName = queueName;
        this.retryStrategy = retryStrategy;
        this.exceptionHandler = exceptionHandler;
        this.observer = connection.getRootObserver();
    }

    public void start() throws Exception {
        final Object run = new Object();
        // Set the token before retry initialization so stop() can invalidate a start still in progress.
        activeRun = run;
        try {
            synchronized (retryLifecycle) {
                if (activeRun != run) {
                    return;
                }
                retryStrategy.start();
            }
            for (int i = 1; i <= concurrency && activeRun == run; i++) {
                final String queue = isSharded ? NamingUtils.getShardedQueueName(queueName, i % shardCount) : queueName;
                subscribeInitialChannel(queue, run);
            }
        } catch (Exception e) {
            if (activeRun == run) {
                stop();
            }
            throw e;
        }
    }

    public void stop() {
        // Set before closing anything: closing a consumer channel fires its shutdown listener, which must not
        // subscribe again.
        final Object stoppedRun = activeRun;
        activeRun = null;
        for (final PendingReplacement pending : pendingReplacements) {
            if (pending.run() == stoppedRun) {
                cancelReplacement(pending);
            }
        }
        handlers.forEach(handler -> {
            try {
                final Channel channel = handler.getChannel();
                if (channel.isOpen()) {
                    channel.basicCancel(handler.getTag());
                    //Wait till the handler completes consuming and ack'ing the current message.
                    log.info("Waiting for handler to complete processing the current message..");
                    handler.awaitCompletion();
                    channel.close();
                    log.info("Consumer channel closed for queue [{}]", queueName);
                } else {
                    // A disconnected channel may still be restored. Drop its subscription before retiring it.
                    forgetConsumer(channel, handler.getTag());
                    connection.retireChannel(channel);
                    log.warn("Consumer channel already closed for queue [{}]", queueName);
                }
            } catch (final Exception e) {
                log.error(String.format("Error closing consumer channel [%s] for queue [%s]", handler.getTag(),
                        queueName), e);
            } finally {
                handlers.remove(handler);
            }
        });
        try {
            synchronized (retryLifecycle) {
                if (activeRun == null) {
                    retryStrategy.stop();
                }
            }
        } catch (Exception e) {
            log.error("Error stopping retry scheduler for queue {}", queueName, e);
        }
    }

    private String getConsumerTag(int consumerIndex) {
        return Optional.ofNullable(consumerConfig)
                .map(ConsumerConfig::getTagPrefix)
                .filter(StringUtils::isNotBlank)
                .map(tagPrefix -> tagPrefix + "_" + consumerIndex)
                .orElse(StringUtils.EMPTY);
    }

    private void scheduleReplacement(final PendingReplacement pending, final long delayMs, final long delayLimitMs) {
        pendingReplacements.add(pending);
        // stop() may have swept the pending set before this entry was added. If so, cancel it here.
        if (activeRun != pending.run()) {
            cancelReplacement(pending);
            return;
        }
        CompletableFuture.runAsync(() -> replaceChannel(pending, delayLimitMs),
                CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS));
    }

    private void cancelReplacement(final PendingReplacement pending) {
        if (pendingReplacements.remove(pending)) {
            connection.retireChannel(pending.channel());
        }
    }

    private void replaceChannel(final PendingReplacement pending, final long delayLimitMs) {
        // Only the thread that removes the pending entry can act on it: either stop() cancels it or this attempt runs.
        if (!pendingReplacements.remove(pending)) {
            return;
        }
        final Object run = pending.run();
        final String subscriptionQueue = pending.queue();
        if (activeRun != run) {
            connection.retireChannel(pending.channel());
            return;
        }
        Channel replacement = null;
        try {
            replacement = connection.replaceChannel(pending.channel());
            subscribe(subscriptionQueue, run, replacement);
        } catch (Exception e) {
            final Channel channel = replacement == null ? pending.channel() : replacement;
            if (activeRun != run) {
                connection.retireChannel(channel);
                return;
            }
            final ShutdownSignalException signal = shutdownSignal(e);
            // A protocol rejection closes just the channel. Retrying it won't fix the broker's rejection.
            final boolean retryable = signal == null ? e instanceof IOException : signal.isHardError();
            if (!retryable) {
                connection.retireChannel(channel);
                log.error("Error replacing consumer channel for queue {}; stopping replacement attempts",
                        subscriptionQueue, e);
                return;
            }
            if (replacement != null) {
                // Discard an open channel after an unsuccessful subscription, but keep a closed wrapper
                // eligible for reuse if the connection recovers it before the next attempt.
                abortQuietly(replacement);
            }
            final long delayMs = ThreadLocalRandom.current().nextLong(delayLimitMs / 2, delayLimitMs + 1);
            final long nextLimitMs = Math.min(delayLimitMs * 2, MAX_REPLACEMENT_DELAY_MS);
            log.warn("Could not replace consumer channel for queue {}; retrying in {} ms", subscriptionQueue, delayMs, e);
            // With the old subscription removed, connection recovery alone cannot restore this consumer.
            scheduleReplacement(new PendingReplacement(subscriptionQueue, run, channel), delayMs, nextLimitMs);
        }
    }

    private static ShutdownSignalException shutdownSignal(final Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ShutdownSignalException signal) {
                return signal;
            }
        }
        return null;
    }

    private void subscribeInitialChannel(final String subscriptionQueue, final Object run) throws Exception {
        final Channel channel = connection.newChannel();
        try {
            subscribe(subscriptionQueue, run, channel);
        } catch (Exception e) {
            if (channel != null) {
                // A failed initial subscription has no tracked handler or pending replacement to clean up its channel.
                // It can still be registered for recovery even if the broker already closed it.
                connection.retireChannel(channel);
            }
            throw e;
        }
    }

    private void subscribe(final String queueName, final Object run, final Channel consumeChannel) throws Exception {
        if (consumeChannel == null) {
            throw new IOException("No RabbitMQ channel available for queue " + queueName);
        }
        if (activeRun != run) {
            // The run ended while acquiring the channel. stop() cannot see it yet, and RabbitMQ could recover it idle.
            connection.retireChannel(consumeChannel);
            return;
        }
        final Handler<Message> handler = new Handler<>(consumeChannel, mapper, clazz, prefetchCount, errorCheckFunction,
                retryStrategy, exceptionHandler, handlerFunction, expiredMessageHandlingFunction, observer, queueName);
        if (activeRun != run) {
            // Handler setup calls basicQos(); the run may have ended while waiting for the broker.
            // Retire this channel before basicConsume() because the handler still is not tracked by stop().
            connection.retireChannel(consumeChannel);
            return;
        }
        final String tag = consumeChannel.basicConsume(queueName, false, getConsumerTag(consumerIndex.getAndIncrement()),
                handler);
        handler.setTag(tag);
        handlers.add(handler);
        if (activeRun != run) {
            // stop() ran while this channel was being created and did not see it: cancel it here.
            log.info("Consumer for queue {} started while stopping; cancelling it", queueName);
            handlers.remove(handler);
            closeQuietly(consumeChannel, tag);
            return;
        }
        // Register after basicConsume succeeds: setup failures must not trigger an endless replacement loop.
        // RabbitMQ immediately notifies listeners added to an already closed channel.
        consumeChannel.addShutdownListener(new ShutdownListener() {
            @Override
            public void shutdownCompleted(final ShutdownSignalException cause) {
                // RabbitMQ restores subscriptions after a connection loss. For a channel-only close, the
                // application-initiated flag cannot distinguish a callback failure from an intentional close.
                if (activeRun == run && !cause.isHardError() && handlers.remove(handler)) {
                    // Closing this wrapper could unregister a different channel now using its number.
                    forgetConsumer(consumeChannel, tag);
                    consumeChannel.removeShutdownListener(this);
                    log.warn("Replacing a closed consumer channel for queue {}", queueName, cause);
                    scheduleReplacement(new PendingReplacement(queueName, run, consumeChannel), 0,
                            INITIAL_REPLACEMENT_DELAY_MS);
                }
            }
        });
        log.info("Started consumer for queue {} with tag {}", queueName, tag);
    }

    private static void forgetConsumer(final Channel channel, final String tag) {
        if (channel instanceof AutorecoveringChannel recoverable) {
            recoverable.deleteRecordedConsumer(tag);
        }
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

    private void closeQuietly(final Channel channel, final String tag) {
        try {
            if (channel.isOpen()) {
                channel.basicCancel(tag);
                channel.close();
            } else {
                forgetConsumer(channel, tag);
                connection.retireChannel(channel);
            }
        } catch (Exception e) {
            log.warn("Error closing consumer channel {}", tag, e);
        }
    }

}

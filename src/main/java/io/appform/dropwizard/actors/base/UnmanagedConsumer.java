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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

@Slf4j
public class UnmanagedConsumer<Message> {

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
    private final ConsumerChannelRecovery<ConsumerRun<Message>> channelRecovery;
    private final AtomicInteger consumerIndex = new AtomicInteger(1);
    private final Object retryLifecycle = new Object();
    // Each start on this instance gets a fresh token; stop clears it. Comparing identities rejects callbacks
    // and delayed replacements from a previous run even after a new run is active.
    private final AtomicReference<ConsumerRun<Message>> activeRun = new AtomicReference<>();

    private static final class ConsumerRun<M> {
        private final List<Handler<M>> handlers = new CopyOnWriteArrayList<>();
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
        // Recovery checks the current token when its queued work runs, rather than capturing the running state here.
        this.channelRecovery = new ConsumerChannelRecovery<>(connection, run -> activeRun.get() == run, this::subscribe);
    }

    public void start() throws Exception {
        final ConsumerRun<Message> run = new ConsumerRun<>();
        // Claim the run before retry initialization so stop() can invalidate it. A repeated start leaves it alone.
        if (!activeRun.compareAndSet(null, run)) {
            return;
        }
        try {
            synchronized (retryLifecycle) {
                // stop() may have invalidated this run while startup was waiting for the lock.
                if (activeRun.get() != run) {
                    return;
                }
                retryStrategy.start();
            }
            // If shutdown or a restart interrupted the previous subscription, don't open another channel for this run.
            for (int i = 1; i <= concurrency && activeRun.get() == run; i++) {
                final String queue = isSharded ? NamingUtils.getShardedQueueName(queueName, i % shardCount) : queueName;
                subscribeInitialChannel(queue, run);
            }
        } catch (Exception e) {
            // Roll back subscriptions started by this failed run only if it is still current.
            if (activeRun.compareAndSet(run, null)) {
                stopRun(run);
            }
            throw e;
        }
    }

    public void stop() {
        // Invalidate it before closing channels, since their shutdown listeners can otherwise subscribe again.
        final ConsumerRun<Message> run = activeRun.getAndSet(null);
        if (run != null) {
            stopRun(run);
        }
    }

    private void stopRun(final ConsumerRun<Message> run) {
        channelRecovery.cancelForRun(run);
        run.handlers.forEach(handler -> {
            if (run.handlers.remove(handler)) {
                closeSubscription(handler, true);
            }
        });
        try {
            synchronized (retryLifecycle) {
                // A new run may have started while we were closing channels. Don't stop its retry strategy.
                if (activeRun.get() == null) {
                    retryStrategy.stop();
                }
            }
        } catch (Exception e) {
            log.error("Error stopping retry scheduler for queue {}", queueName, e);
        }
    }

    private void closeSubscription(final Handler<Message> handler, final boolean drain) {
        final Channel channel = handler.getChannel();
        try {
            if (channel.isOpen()) {
                channel.basicCancel(handler.getTag());
                if (drain) {
                    log.info("Waiting for handler to complete processing the current message..");
                    handler.awaitCompletion();
                }
                if (connection.closeChannelIfOpen(channel)) {
                    log.info("Consumer channel closed for queue [{}]", queueName);
                    return;
                }
            }
        } catch (final Exception e) {
            log.error("Error closing consumer channel [{}] for queue [{}]", handler.getTag(), queueName, e);
        }
        // Cancellation can fail after a disconnect. The handler is no longer tracked, so retire the channel
        // here even if RabbitMQ only reopens it during recovery.
        forgetConsumer(channel, handler.getTag());
        connection.retireChannel(channel);
    }

    private String getConsumerTag(int consumerIndex) {
        return Optional.ofNullable(consumerConfig)
                .map(ConsumerConfig::getTagPrefix)
                .filter(StringUtils::isNotBlank)
                .map(tagPrefix -> tagPrefix + "_" + consumerIndex)
                .orElse(StringUtils.EMPTY);
    }

    private void subscribeInitialChannel(final String subscriptionQueue, final ConsumerRun<Message> run)
            throws IOException {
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
    private void subscribe(final String queueName, final ConsumerRun<Message> run, final Channel consumeChannel)
            throws IOException {
        if (consumeChannel == null) {
            throw new IOException("No RabbitMQ channel available for queue " + queueName);
        }
        // If stop() ran while we were acquiring this channel, it missed it because no handler was registered yet.
        // Retire it here so it won't stay open without a consumer, even if RabbitMQ recovers it later.
        if (activeRun.get() != run) {
            connection.retireChannel(consumeChannel);
            return;
        }
        final Handler<Message> handler = new Handler<>(consumeChannel, mapper, clazz, prefetchCount, errorCheckFunction,
                retryStrategy, exceptionHandler, handlerFunction, expiredMessageHandlingFunction, observer, queueName);
        // Setting the prefetch count waits for the broker. If the run ends during that wait, retire the channel
        // here because the shutdown code cannot see the unregistered handler yet.
        if (activeRun.get() != run) {
            connection.retireChannel(consumeChannel);
            return;
        }
        final String tag = consumeChannel.basicConsume(queueName, false, getConsumerTag(consumerIndex.getAndIncrement()), handler);
        handler.setTag(tag);
        run.handlers.add(handler);
        // If basicConsume() succeeded after the run ended, stop() may have missed it. Cancel that subscription here.
        if (activeRun.get() != run) {
            if (run.handlers.remove(handler)) {
                log.info("Consumer for queue {} started while stopping; cancelling it", queueName);
                closeSubscription(handler, false);
            }
            return;
        }
        // Register after basicConsume succeeds: setup failures must not trigger an endless replacement loop.
        // RabbitMQ immediately notifies listeners added to an already closed channel.
        consumeChannel.addShutdownListener(new ShutdownListener() {
            @Override
            public void shutdownCompleted(final ShutdownSignalException cause) {
                // Only a listener from the current run may replace its subscription.
                // RabbitMQ restores subscriptions after a connection loss. For a channel-only close, the
                // application-initiated flag cannot distinguish a callback failure from an intentional close.
                if (activeRun.get() == run && !cause.isHardError() && run.handlers.remove(handler)) {
                    // Closing this wrapper could unregister a different channel now using its number.
                    forgetConsumer(consumeChannel, tag);
                    consumeChannel.removeShutdownListener(this);
                    log.warn("Replacing a closed consumer channel for queue {}", queueName, cause);
                    channelRecovery.scheduleReplacement(queueName, run, consumeChannel);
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

}

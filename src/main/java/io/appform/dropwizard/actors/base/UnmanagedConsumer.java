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
import java.util.concurrent.CompletableFuture;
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
    private final AtomicInteger consumerIndex = new AtomicInteger(1);
    private final Object retryLifecycle = new Object();
    // A pending replacement belongs to one start/stop cycle and must not subscribe after a restart.
    private volatile Object activeRun;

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
                subscribe(queue, run, connection.newChannel());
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
        activeRun = null;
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
                    forgetConsumer(channel, handler.getTag());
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

    private void replaceChannel(final String queueName, final Object run, final Channel previous,
                                final long delayLimitMs) {
        if (activeRun != run) {
            return;
        }
        Channel channel = previous;
        try {
            final Channel replacement = connection.replaceChannel(previous);
            if (replacement != null) {
                channel = replacement;
            }
            subscribe(queueName, run, replacement);
        } catch (Exception e) {
            if (activeRun != run) {
                return;
            }
            final ShutdownSignalException signal = shutdownSignal(e);
            final boolean retryable = signal == null ? e instanceof IOException : signal.isHardError();
            if (!retryable) {
                log.error("Error replacing consumer channel for queue {}; stopping replacement attempts", queueName, e);
                return;
            }
            final long delayMs = ThreadLocalRandom.current().nextLong(delayLimitMs / 2, delayLimitMs + 1);
            final long nextLimitMs = Math.min(delayLimitMs * 2, MAX_REPLACEMENT_DELAY_MS);
            final Channel retryChannel = channel;
            log.warn("Could not replace consumer channel for queue {}; retrying in {} ms", queueName, delayMs, e);
            CompletableFuture.runAsync(() -> replaceChannel(queueName, run, retryChannel, nextLimitMs),
                    CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS));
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

    private void subscribe(final String queueName, final Object run, final Channel consumeChannel) throws Exception {
        if (consumeChannel == null) {
            throw new IOException("No RabbitMQ channel available for queue " + queueName);
        }
        if (activeRun != run) {
            abortQuietly(consumeChannel);
            return;
        }
        final Handler<Message> handler;
        final String tag;
        try {
            handler = new Handler<>(consumeChannel, mapper, clazz, prefetchCount, errorCheckFunction,
                    retryStrategy, exceptionHandler, handlerFunction, expiredMessageHandlingFunction, observer,
                    queueName);
            if (activeRun != run) {
                abortQuietly(consumeChannel);
                return;
            }
            tag = consumeChannel.basicConsume(queueName, false, getConsumerTag(consumerIndex.getAndIncrement()),
                    handler);
        } catch (Exception e) {
            abortQuietly(consumeChannel);
            throw e;
        }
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
                if (activeRun == run && !cause.isHardError() && handlers.remove(handler)) {
                    // Closing this wrapper could unregister a different channel now using its number.
                    forgetConsumer(consumeChannel, tag);
                    consumeChannel.removeShutdownListener(this);
                    log.warn("Replacing a closed consumer channel for queue {}", queueName, cause);
                    CompletableFuture.runAsync(() -> replaceChannel(queueName, run, consumeChannel,
                            INITIAL_REPLACEMENT_DELAY_MS));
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

    private static void closeQuietly(final Channel channel, final String tag) {
        try {
            if (channel.isOpen()) {
                channel.basicCancel(tag);
                channel.close();
            } else {
                forgetConsumer(channel, tag);
            }
        } catch (Exception e) {
            log.warn("Error closing consumer channel {}", tag, e);
        }
    }

}

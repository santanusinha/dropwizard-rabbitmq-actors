package io.appform.dropwizard.actors.base;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

@Slf4j
public class UnmanagedConsumer<Message> {

    private static final long CHANNEL_REPLACEMENT_DELAY_SECONDS = 3;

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
        retryStrategy.start();
        final Object run = new Object();
        activeRun = run;
        for (int i = 1; i <= concurrency; i++) {
            String queueNameForConsumption;
            if (isSharded) {
                queueNameForConsumption = NamingUtils.getShardedQueueName(queueName, i % shardCount);
            } else {
                queueNameForConsumption = queueName;
            }
            createChannel(queueNameForConsumption, run);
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
            }
        });
        try {
            retryStrategy.stop();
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

    private void replaceChannel(final String queueName, final Object run) {
        try {
            createChannel(queueName, run);
        } catch (IOException | ShutdownSignalException e) {
            if (activeRun == run) {
                log.warn("Could not replace consumer channel for queue {}; retrying in {} seconds",
                        queueName, CHANNEL_REPLACEMENT_DELAY_SECONDS, e);
                CompletableFuture.runAsync(() -> replaceChannel(queueName, run),
                        CompletableFuture.delayedExecutor(CHANNEL_REPLACEMENT_DELAY_SECONDS, TimeUnit.SECONDS));
            }
        } catch (Exception e) {
            log.error("Error replacing consumer channel for queue {}", queueName, e);
        }
    }

    private void createChannel(final String queueName, final Object run) throws Exception {
        if (activeRun != run) {
            return;
        }
        final Channel consumeChannel = connection.newChannel();
        if (consumeChannel == null) {
            throw new IOException("No RabbitMQ channel available for queue " + queueName);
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
        consumeChannel.addShutdownListener(cause -> {
            if (activeRun == run && !cause.isHardError() && handlers.remove(handler)) {
                // Callback failures also look application-initiated. Forget only this subscription: the old channel
                // number may already belong to another live channel, so closing the wrapper can unregister that channel.
                forgetConsumer(consumeChannel, tag);
                log.warn("Replacing a closed consumer channel for queue {}", queueName, cause);
                // Channel operations must run outside the client's shutdown callback to avoid deadlock.
                CompletableFuture.runAsync(() -> replaceChannel(queueName, run));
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

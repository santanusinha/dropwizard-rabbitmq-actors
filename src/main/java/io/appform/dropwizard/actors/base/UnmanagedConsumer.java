package io.appform.dropwizard.actors.base;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ShutdownSignalException;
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

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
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
    private final List<Handler<Message>> handlers = new CopyOnWriteArrayList<>();
    private final AtomicInteger consumerIndex = new AtomicInteger(1);
    /**
     * Set by {@link #stop()} (reset by {@link #start()}): closed consumer channels are no longer re-created.
     */
    private volatile boolean stopping;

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
        stopping = false;
        retryStrategy.start();
        for (int i = 1; i <= concurrency; i++) {
            String queueNameForConsumption;
            if (isSharded) {
                queueNameForConsumption = NamingUtils.getShardedQueueName(queueName, i % shardCount);
            } else {
                queueNameForConsumption = queueName;
            }
            createChannel(queueNameForConsumption);
        }
    }

    public void stop() {
        // Set before closing anything: closing a consumer channel fires its shutdown listener, which must not
        // subscribe again.
        stopping = true;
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

    private void replaceChannel(final String queueName, final Channel channel, final ShutdownSignalException cause) {
        log.warn("Replacing a closed consumer channel for queue {}", queueName, cause);
        // The client can close the underlying channel without clearing its automatic recovery registrations.
        // Retire the channel before subscribing again so a future connection recovery cannot restore both consumers.
        abortQuietly(channel);
        try {
            createChannel(queueName);
        } catch (Exception e) {
            log.error("Error replacing consumer channel for queue {}", queueName, e);
        }
    }

    private void createChannel(String queueName) throws Exception {
        if (stopping) {
            return;
        }
        final Channel consumeChannel = connection.newChannel();
        final Handler<Message> handler;
        final String tag;
        try {
            handler = new Handler<>(consumeChannel, mapper, clazz, prefetchCount, errorCheckFunction,
                    retryStrategy, exceptionHandler, handlerFunction, expiredMessageHandlingFunction, observer,
                    queueName);
            if (stopping) {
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
        if (stopping) {
            // stop() ran while this channel was being created and did not see it: cancel it here.
            log.info("Consumer for queue {} started while stopping; cancelling it", queueName);
            handlers.remove(handler);
            closeQuietly(consumeChannel, tag);
            return;
        }
        // Register after basicConsume succeeds: setup failures must not trigger an endless replacement loop.
        // RabbitMQ immediately notifies listeners added to an already closed channel.
        consumeChannel.addShutdownListener(cause -> {
            if (shouldRecreate(cause) && handlers.remove(handler)) {
                // Channel operations must run outside the client's shutdown callback to avoid deadlock.
                CompletableFuture.runAsync(() -> replaceChannel(queueName, consumeChannel, cause));
            }
        });
        log.info("Started consumer for queue {} with tag {}", queueName, tag);
    }

    private boolean shouldRecreate(final ShutdownSignalException cause) {
        if (stopping) {
            return false;
        }
        if (cause.isHardError()) {
            log.info("Connection closed for queue {}; leaving channel recovery to the RabbitMQ client: {}",
                    queueName, cause.getMessage());
            return false;
        }
        // RabbitMQ also marks callback-exception closes as application-initiated. Use stop() for deliberate shutdown.
        return true;
    }

    private static void abortQuietly(final Channel channel) {
        try {
            channel.abort();
        } catch (Exception e) {
            log.warn("Error discarding a consumer channel", e);
        }
    }

    private static void closeQuietly(final Channel channel, final String tag) {
        try {
            if (channel.isOpen()) {
                channel.basicCancel(tag);
                channel.close();
            }
        } catch (Exception e) {
            log.warn("Error closing consumer channel {}", tag, e);
        }
    }

}

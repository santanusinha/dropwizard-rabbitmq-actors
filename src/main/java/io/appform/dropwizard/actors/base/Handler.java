package io.appform.dropwizard.actors.base;


import static io.appform.dropwizard.actors.common.Constants.MESSAGE_EXPIRY_TEXT;
import static io.appform.dropwizard.actors.common.Constants.MESSAGE_PUBLISHED_TEXT;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.DefaultConsumer;
import com.rabbitmq.client.Envelope;
import io.appform.dropwizard.actors.actor.MessageHandlingFunction;
import io.appform.dropwizard.actors.actor.MessageMetadata;
import io.appform.dropwizard.actors.common.RabbitmqActorException;
import io.appform.dropwizard.actors.exceptionhandler.handlers.ExceptionHandler;
import io.appform.dropwizard.actors.observers.ConsumeObserverContext;
import io.appform.dropwizard.actors.observers.RMQObserver;
import io.appform.dropwizard.actors.retry.DeliveryAction;
import io.appform.dropwizard.actors.retry.RetryStrategy;
import java.io.IOException;
import java.time.Instant;
import java.util.function.Function;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import lombok.val;

@Slf4j
public class Handler<Message> extends DefaultConsumer {

    private final ObjectMapper mapper;
    private final Class<? extends Message> clazz;
    private final Function<Throwable, Boolean> errorCheckFunction;
    private final RetryStrategy retryStrategy;
    private final ExceptionHandler exceptionHandler;
    private final MessageHandlingFunction<Message, Boolean> messageHandlingFunction;
    private final MessageHandlingFunction<Message, Boolean> expiredMessageHandlingFunction;
    private final RMQObserver observer;
    private final String queueName;

    @Getter
    private volatile boolean running;

    @Getter
    @Setter
    private String tag;

    public Handler(final Channel channel,
                   final ObjectMapper mapper,
                   final Class<? extends Message> clazz,
                   final int prefetchCount,
                   final Function<Throwable, Boolean> errorCheckFunction,
                   final RetryStrategy retryStrategy,
                   final ExceptionHandler exceptionHandler,
                   final MessageHandlingFunction<Message, Boolean> messageHandlingFunction,
                   final MessageHandlingFunction<Message, Boolean> expiredMessageHandlingFunction,
                   final RMQObserver observer,
                   final String queueName) throws Exception {
        super(channel);
        this.mapper = mapper;
        this.clazz = clazz;
        this.observer = observer;
        this.queueName = queueName;
        getChannel().basicQos(prefetchCount);
        this.errorCheckFunction = errorCheckFunction;
        this.retryStrategy = retryStrategy;
        this.exceptionHandler = exceptionHandler;
        this.messageHandlingFunction = messageHandlingFunction;
        this.expiredMessageHandlingFunction = expiredMessageHandlingFunction;
    }

    private boolean handle(final Message message, final MessageMetadata messageMetadata, final boolean expired) {
        val context = ConsumeObserverContext.builder()
                .queueName(queueName)
                .redelivered(messageMetadata.isRedelivered())
                .messageMetadata(messageMetadata)
                .build();
        return observer.executeConsume(context, messageDetails -> {
            try {
                return expired
                        ? expiredMessageHandlingFunction.apply(message, messageDetails.getMessageMetadata())
                        : messageHandlingFunction.apply(message, messageDetails.getMessageMetadata());
            } catch (Exception e) {
                log.error("Error while handling message: ", e);
                throw RabbitmqActorException.propagate(e);
            }
        });
    }

    @Override
    public void handleDelivery(final String consumerTag,
                               final Envelope envelope,
                               final AMQP.BasicProperties properties,
                               final byte[] body) throws IOException {
        running = true;
        try {
            final long deliveryTag = envelope.getDeliveryTag();
            switch (processDelivery(envelope, properties, body)) {
                case ACK -> getChannel().basicAck(deliveryTag, false);
                case REJECT -> getChannel().basicReject(deliveryTag, false);
                case REQUEUE -> getChannel().basicNack(deliveryTag, false, true);
            }
        } finally {
            synchronized (this) {
                running = false;
                notifyAll();
            }
        }
    }

    protected DeliveryAction processDelivery(final Envelope envelope,
                                             final AMQP.BasicProperties properties,
                                             final byte[] body) {
        try {
            var message = mapper.readValue(body, clazz);
            return retryStrategy.executeForDelivery(
                    () -> handle(message, populateMessageMeta(envelope, properties), isExpired(properties)),
                    queueName, body, properties);
        } catch (Throwable failure) {
            return handleProcessingFailure(failure);
        }
    }

    private DeliveryAction handleProcessingFailure(final Throwable failure) {
        log.error("Error processing message...", failure);
        if (Boolean.TRUE.equals(errorCheckFunction.apply(failure))) {
            log.warn("Acknowledging message due to exception: ", failure);
            return DeliveryAction.ACK;
        }
        if (exceptionHandler.handle()) {
            log.warn("Acknowledging message due to exception handling strategy: ", failure);
            return DeliveryAction.ACK;
        }
        return DeliveryAction.REJECT;
    }

    public synchronized void awaitCompletion() throws InterruptedException {
        while (running) {
            wait();
        }
    }

    private long getDelayInMs(final AMQP.BasicProperties properties) {
        if (properties.getHeaders() != null
                && properties.getHeaders().containsKey(MESSAGE_PUBLISHED_TEXT)) {
            val publishedAt = (long) properties.getHeaders().get(MESSAGE_PUBLISHED_TEXT);
            return Math.max(Instant.now().toEpochMilli() - publishedAt, 0);
        }
        return -1;
    }

    private boolean isExpired(final AMQP.BasicProperties properties) {
        if (properties.getHeaders() != null
                && properties.getHeaders().containsKey(MESSAGE_EXPIRY_TEXT)) {
            val expiresAt = (long) properties.getHeaders().get(MESSAGE_EXPIRY_TEXT);
            return Instant.now().toEpochMilli() >= expiresAt;
        }
        return false;
    }

    private MessageMetadata populateMessageMeta(final Envelope envelope, final AMQP.BasicProperties properties) {
        val delayInMs = getDelayInMs(properties);
        return new MessageMetadata(envelope.isRedeliver(), delayInMs, properties.getHeaders());
    }
}

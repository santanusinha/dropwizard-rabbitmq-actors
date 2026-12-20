package io.appform.dropwizard.actors.retry.async;

import com.rabbitmq.client.AMQP;
import io.appform.dropwizard.actors.retry.DeliveryAction;
import io.appform.dropwizard.actors.retry.WaitMode;
import java.util.concurrent.Callable;

@FunctionalInterface
public interface ActorRetryer {

    default void start() throws Exception {
    }

    default void stop() throws Exception {
    }

    boolean call(Callable<Boolean> callable, String queueName, byte[] body, AMQP.BasicProperties properties) throws Exception;

    default DeliveryAction callForDelivery(Callable<Boolean> callable, String queueName, byte[] body,
                                           AMQP.BasicProperties properties) throws Exception {
        return call(callable, queueName, body, properties) ? DeliveryAction.ACK : DeliveryAction.REJECT;
    }

    default WaitMode getRetryMode() {
        return WaitMode.SYNC;
    }

}

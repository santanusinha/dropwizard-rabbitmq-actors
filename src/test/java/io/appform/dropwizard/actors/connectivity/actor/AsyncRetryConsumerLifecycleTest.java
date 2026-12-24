package io.appform.dropwizard.actors.connectivity.actor;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.ShutdownSignalException;
import io.appform.dropwizard.actors.TtlConfig;
import io.appform.dropwizard.actors.actor.ActorConfig;
import io.appform.dropwizard.actors.actor.ConsumerConfig;
import io.appform.dropwizard.actors.actor.MessageHandlingFunction;
import io.appform.dropwizard.actors.actor.UnmanagedBaseActor;
import io.appform.dropwizard.actors.base.RandomShardIdCalculator;
import io.appform.dropwizard.actors.base.UnmanagedConsumer;
import io.appform.dropwizard.actors.base.utils.NamingUtils;
import io.appform.dropwizard.actors.connectivity.RMQConnection;
import io.appform.dropwizard.actors.connectivity.strategy.DefaultConnectionStrategy;
import io.appform.dropwizard.actors.exceptionhandler.ExceptionHandlingFactory;
import io.appform.dropwizard.actors.exceptionhandler.handlers.MessageSidelineHandler;
import io.appform.dropwizard.actors.junit.extension.RabbitMQExtension;
import io.appform.dropwizard.actors.observers.TerminalRMQObserver;
import io.appform.dropwizard.actors.retry.RetryStrategy;
import io.appform.dropwizard.actors.retry.RetryStrategyFactory;
import io.appform.dropwizard.actors.retry.WaitMode;
import io.appform.dropwizard.actors.retry.async.RetrySchedulingException;
import io.appform.dropwizard.actors.retry.async.TtlRequeueRetryScheduler;
import io.appform.dropwizard.actors.retry.config.CountLimitedFixedWaitRetryConfig;
import io.appform.dropwizard.actors.retry.impl.NoRetryStrategy;
import io.appform.dropwizard.actors.utils.RMQTestUtils;
import io.dropwizard.testing.junit5.DropwizardAppExtension;
import io.dropwizard.util.Duration;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.SneakyThrows;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.RabbitMQContainer;

/**
 * Real-broker regression for {@code UnmanagedConsumer}'s stop and recovery handling with ASYNC (TTL requeue) retries:
 * <ul>
 *   <li>stopping a consumer while a retry waits in its delay queue neither re-subscribes nor loses the message, and a
 *       restarted consumer processes it exactly once;</li>
 *   <li>a failed retry handoff requeues the original delivery and restores the consumer;</li>
 *   <li>a connection failure is left to automatic recovery: exactly the configured consumers come back (no extra
 *       re-created channel), and the pending retry is delivered once.</li>
 * </ul>
 */
@ExtendWith(RabbitMQExtension.class)
class AsyncRetryConsumerLifecycleTest {

    public static final DropwizardAppExtension<RabbitMQBundleTestAppConfiguration> app =
            new DropwizardAppExtension<>(RabbitMQBundleTestApplication.class);

    private static final String EXCHANGE = "async-retry-lc-exchange";
    private static final String PREFIX = "async.retry.lc";
    private static final String CONNECTION_NAME = "async-retry-lc-conn";

    private final ObjectMapper mapper = new ObjectMapper();
    private RabbitMQContainer broker;
    private RMQConnection connection;
    private Connection admin;

    static class TestMessage {
        public String id;

        public TestMessage() {
        }

        TestMessage(final String id) {
            this.id = id;
        }
    }

    @BeforeAll
    @SneakyThrows
    static void beforeAll() {
        System.setProperty("dw." + "server.applicationConnectors[0].port", "0");
        System.setProperty("dw." + "server.adminConnectors[0].port", "0");
        app.before();
    }

    @AfterAll
    @SneakyThrows
    static void afterAll() {
        app.after();
    }

    @BeforeEach
    void beforeEach(final RabbitMQContainer rabbitMQContainer) throws Exception {
        broker = rabbitMQContainer;
        connection = spy(new RMQConnection(CONNECTION_NAME, RMQTestUtils.getRMQConfig(rabbitMQContainer),
                Executors.newFixedThreadPool(4), app.getEnvironment(), TtlConfig.builder().build(),
                new TerminalRMQObserver()));
        connection.start();
        final ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(broker.getHost());
        factory.setPort(broker.getAmqpPort());
        factory.setUsername(broker.getAdminUsername());
        factory.setPassword(broker.getAdminPassword());
        admin = factory.newConnection("async-retry-lc-admin");
    }

    @AfterEach
    void afterEach() throws Exception {
        admin.close();
        connection.stop();
    }

    private UnmanagedBaseActor<TestMessage> startActor(final String name,
                                                        final String exchange,
                                                        final int concurrency,
                                                       final long retryWaitMs,
                                                       final MessageHandlingFunction<TestMessage, Boolean> handler)
            throws Exception {
        final CountLimitedFixedWaitRetryConfig retry = new CountLimitedFixedWaitRetryConfig();
        retry.setWaitMode(WaitMode.ASYNC);
        retry.setMaxAttempts(3);
        retry.setWaitTime(Duration.milliseconds(retryWaitMs));
        final ActorConfig config = ActorConfig.builder()
                .exchange(exchange)
                .prefix(PREFIX)
                .concurrency(concurrency)
                .prefetchCount(1)
                .retryConfig(retry)
                .consumer(ConsumerConfig.builder().connectionIsolationStrategy(new DefaultConnectionStrategy()).build())
                .build();
        final UnmanagedBaseActor<TestMessage> actor = new UnmanagedBaseActor<>(name, config, connection, connection,
                connection, mapper, new RandomShardIdCalculator<>(config), new RetryStrategyFactory(),
                new ExceptionHandlingFactory(), TestMessage.class, handler,
                (message, metadata) -> true, (message, metadata) -> true, (message, metadata) -> true,
                error -> false);
        actor.start();
        return actor;
    }

    private int consumers(final String queue) throws Exception {
        try (Channel channel = admin.createChannel()) {
            return (int) channel.consumerCount(queue);
        }
    }

    private int messages(final String queue) throws Exception {
        try (Channel channel = admin.createChannel()) {
            return (int) channel.messageCount(queue);
        }
    }

    @Test
    void stopDuringPendingAsyncRetryKeepsTheMessageAndRestartProcessesItOnce() throws Exception {
        final String name = "lc-stop-actor";
        final String queue = NamingUtils.queueName(PREFIX, name);
        final AtomicInteger attempts = new AtomicInteger();
        final UnmanagedBaseActor<TestMessage> first = startActor(name, EXCHANGE, 1, 3_000, (message, metadata) -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("fail; retry later");
        });
        first.publish(new TestMessage("m1"));
        await().atMost(15, TimeUnit.SECONDS).until(() -> attempts.get() == 1);

        // Stop while the retry waits in its delay queue: nothing re-subscribes, nothing is consumed.
        first.stop();
        await().atMost(5, TimeUnit.SECONDS).until(() -> consumers(queue) == 0);
        // After the delay the retry is dead-lettered back to the main queue and stays there.
        await().atMost(15, TimeUnit.SECONDS).until(() -> messages(queue) == 1);
        // ...and nothing picks it up while the consumer is stopped.
        await().during(1, TimeUnit.SECONDS).atMost(3, TimeUnit.SECONDS)
                .until(() -> consumers(queue) == 0 && attempts.get() == 1);

        final AtomicInteger restartAttempts = new AtomicInteger();
        final UnmanagedBaseActor<TestMessage> restarted = startActor(name, EXCHANGE, 1, 3_000, (message, metadata) -> {
            restartAttempts.incrementAndGet();
            return true;
        });
        try {
            await().atMost(10, TimeUnit.SECONDS).until(() -> restartAttempts.get() == 1);
            // Processed exactly once: no further delivery, nothing left, one consumer.
            await().during(2, TimeUnit.SECONDS).atMost(4, TimeUnit.SECONDS)
                    .until(() -> restartAttempts.get() == 1 && messages(queue) == 0 && consumers(queue) == 1);
        } finally {
            restarted.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedRetryHandoffRequeuesTheDeliveryAndRestoresTheConsumer(final boolean disconnectDuringReplacement)
            throws Exception {
        final String exchange = EXCHANGE + "-failed-handoff";
        final String name = "lc-failed-handoff-actor";
        final String queue = NamingUtils.queueName(PREFIX, name);
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger redeliveries = new AtomicInteger();
        final CompletableFuture<Void> replacementFailed = new CompletableFuture<>();
        final UnmanagedBaseActor<TestMessage> actor = startActor(name, exchange, 1, 4_000, (message, metadata) -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("schedule a retry");
            }
            if (metadata.isRedelivered()) {
                redeliveries.incrementAndGet();
            }
            return true;
        });
        try {
            final int baselineChannels = openChannels(CONNECTION_NAME);
            // Make the retry publish unroutable without introducing a second broker-closed channel from the publisher.
            final String delayQueue = TtlRequeueRetryScheduler.getQueuePrefix(exchange, "classic") + "_4000";
            try (Channel channel = admin.createChannel()) {
                channel.queueUnbind(delayQueue, delayQueue, "");
            }
            if (disconnectDuringReplacement) {
                disconnectDuringNextReplacement(replacementFailed);
            }
            actor.publish(new TestMessage("m1"));
            await().atMost(20, TimeUnit.SECONDS)
                    .until(() -> redeliveries.get() == 1 && consumers(queue) == 1);
            assertEquals(disconnectDuringReplacement, replacementFailed.isDone());

            // The old consumer must not be resurrected during subsequent automatic connection recovery.
            closeConnectionsNamed(CONNECTION_NAME);
            await().pollDelay(4, TimeUnit.SECONDS).during(2, TimeUnit.SECONDS).atMost(15, TimeUnit.SECONDS)
                    .until(() -> attempts.get() == 2 && messages(queue) == 0 && consumers(queue) == 1);
            assertEquals(baselineChannels, openChannels(CONNECTION_NAME), "recovery leaked an open channel");
        } finally {
            actor.stop();
        }
    }

    @Test
    void failureInErrorCheckDoesNotPermanentlyRemoveTheConsumer() throws Exception {
        final String queue = "lc-error-check-failure";
        final int baselineChannels = openChannels(CONNECTION_NAME);
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger errorChecks = new AtomicInteger();
        final UnmanagedConsumer<TestMessage> consumer = new UnmanagedConsumer<>(queue, 1, 1, false, 0, null,
                connection, mapper, new NoRetryStrategy(), new MessageSidelineHandler(null), TestMessage.class,
                (message, metadata) -> {
                    if (attempts.incrementAndGet() == 1) {
                        throw new IllegalStateException("message processing failed");
                    }
                    return true;
                }, (message, metadata) -> true, error -> {
                    errorChecks.incrementAndGet();
                    throw new IllegalStateException("error check failed", error);
                });

        try (Channel publisher = admin.createChannel()) {
            publisher.queueDeclare(queue, false, false, false, null);
            consumer.start();
            try {
                publisher.basicPublish("", queue, null, mapper.writeValueAsBytes(new TestMessage("m1")));
                await().during(1, TimeUnit.SECONDS).atMost(10, TimeUnit.SECONDS).until(() ->
                        attempts.get() == 2 && errorChecks.get() == 1 && consumers(queue) == 1
                                && messages(queue) == 0 && openChannels(CONNECTION_NAME) == baselineChannels + 1);
            } finally {
                consumer.stop();
            }
        }
    }

    @Test
    void rejectedInitialSubscriptionDoesNotLeaveAChannelAfterReconnect() throws Exception {
        final int baselineChannels = openChannels(CONNECTION_NAME);
        final UnmanagedConsumer<TestMessage> consumer = unmanagedConsumer("lc-missing-queue", new NoRetryStrategy());

        assertThrows(IOException.class, consumer::start);
        closeConnectionsNamed(CONNECTION_NAME);

        await().atMost(2, TimeUnit.SECONDS).until(() -> !connection.channel().isOpen());
        await().atMost(10, TimeUnit.SECONDS).until(() -> connection.channel().isOpen());
        await().during(2, TimeUnit.SECONDS).atMost(10, TimeUnit.SECONDS)
                .until(() -> openChannels(CONNECTION_NAME) == baselineChannels);
    }

    @Test
    void stopDuringReplacementOutageRetiresTheRecoveredChannel() throws Exception {
        final String queue = "lc-stop-pending-channel";
        final int baselineChannels = openChannels(CONNECTION_NAME);
        final RetryStrategy retry = mock(RetryStrategy.class);
        doThrow(new RetrySchedulingException("retry handoff failed", null)).when(retry)
                .execute(any(), eq(queue), any(), any());
        final UnmanagedConsumer<TestMessage> consumer = unmanagedConsumer(queue, retry);

        try (Channel publisher = admin.createChannel()) {
            publisher.queueDeclare(queue, false, false, false, null);
            consumer.start();
            try {
                final CompletableFuture<Void> replacementFailed = new CompletableFuture<>();
                disconnectDuringNextReplacement(replacementFailed);
                publisher.basicPublish("", queue, null, mapper.writeValueAsBytes(new TestMessage("m1")));
                replacementFailed.get(10, TimeUnit.SECONDS);

                await().pollDelay(200, TimeUnit.MILLISECONDS).atMost(2, TimeUnit.SECONDS)
                        .until(() -> !connection.channel().isOpen());
                consumer.stop();

                await().atMost(10, TimeUnit.SECONDS).until(() -> connection.channel().isOpen());
                await().during(2, TimeUnit.SECONDS).atMost(10, TimeUnit.SECONDS).until(() ->
                        consumers(queue) == 0 && messages(queue) == 1 && openChannels(CONNECTION_NAME) == baselineChannels);
            } finally {
                consumer.stop();
            }
        }
    }

    private UnmanagedConsumer<TestMessage> unmanagedConsumer(final String queue, final RetryStrategy retry) {
        return new UnmanagedConsumer<>(queue, 1, 1, false, 0, null, connection, mapper, retry,
                new MessageSidelineHandler(null), TestMessage.class, (message, metadata) -> true,
                (message, metadata) -> true, error -> false);
    }

    private void disconnectDuringNextReplacement(final CompletableFuture<Void> replacementFailed) throws IOException {
        final AtomicBoolean disconnect = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (disconnect.getAndSet(false)) {
                closeConnectionsNamed(CONNECTION_NAME);
                await().atMost(2, TimeUnit.SECONDS).until(() -> !connection.channel().isOpen());
                try {
                    return invocation.callRealMethod();
                } catch (IOException | ShutdownSignalException e) {
                    replacementFailed.complete(null);
                    throw e;
                }
            }
            return invocation.callRealMethod();
        }).when(connection).replaceChannel(any(Channel.class));
    }

    @Test
    void channelAllocationWaitsForGracefulClose() throws Exception {
        final Channel closing = spy(connection.newChannel());
        final CompletableFuture<Void> closeEntered = new CompletableFuture<>();
        final CompletableFuture<Void> finishClose = new CompletableFuture<>();
        final CompletableFuture<Void> allocationStarted = new CompletableFuture<>();
        doAnswer(invocation -> {
            invocation.callRealMethod();
            closeEntered.complete(null);
            finishClose.get(5, TimeUnit.SECONDS);
            return null;
        }).when(closing).close();

        final var executor = Executors.newFixedThreadPool(2);
        try {
            final var close = executor.submit(() -> connection.closeChannelIfOpen(closing));
            closeEntered.get(5, TimeUnit.SECONDS);
            final var allocation = executor.submit(() -> {
                allocationStarted.complete(null);
                return connection.newChannel();
            });
            allocationStarted.get(5, TimeUnit.SECONDS);
            assertThrows(TimeoutException.class, () -> allocation.get(200, TimeUnit.MILLISECONDS));

            finishClose.complete(null);
            assertTrue(close.get(5, TimeUnit.SECONDS));
            try (Channel allocated = allocation.get(5, TimeUnit.SECONDS)) {
                assertTrue(allocated.isOpen());
            }
        } finally {
            finishClose.complete(null);
            executor.shutdownNow();
        }
    }

    @Test
    void replacementLeavesAReusedChannelNumberRegisteredForRecovery() throws Exception {
        final Channel retired = connection.newChannel();
        final int number = retired.getChannelNumber();
        connection.abortChannelIfOpen(retired);
        assertFalse(retired.isOpen());

        try (Channel live = connection.replaceChannel(retired);
             Channel replacement = connection.replaceChannel(retired)) {
            assertEquals(number, live.getChannelNumber());
            assertNotEquals(number, replacement.getChannelNumber());

            connection.abortChannelIfOpen(retired);
            connection.retireChannel(retired);
            closeConnectionsNamed(CONNECTION_NAME);

            await().pollDelay(4, TimeUnit.SECONDS).atMost(15, TimeUnit.SECONDS)
                    .until(() -> live.isOpen() && replacement.isOpen());
        }
    }

    @Test
    void connectionFailureIsLeftToRecoveryAndThePendingRetryIsDeliveredOnce() throws Exception {
        final String name = "lc-recovery-actor";
        final String queue = NamingUtils.queueName(PREFIX, name);
        final AtomicInteger attempts = new AtomicInteger();
        final UnmanagedBaseActor<TestMessage> actor = startActor(name, EXCHANGE, 2, 4_000, (message, metadata) -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("fail; retry later");
            }
            return true;
        });
        try {
            await().atMost(10, TimeUnit.SECONDS).until(() -> consumers(queue) == 2);
            actor.publish(new TestMessage("m1"));
            await().atMost(15, TimeUnit.SECONDS).until(() -> attempts.get() == 1);

            // The broker drops the actor's connection while the retry waits in its delay queue.
            closeConnectionsNamed(CONNECTION_NAME);

            // Automatic recovery restores exactly the configured consumers; no extra channel is re-created.
            await().atMost(30, TimeUnit.SECONDS).pollDelay(4, TimeUnit.SECONDS).until(() -> consumers(queue) == 2);
            // ...and stays there: no extra consumer shows up later.
            await().during(5, TimeUnit.SECONDS).atMost(8, TimeUnit.SECONDS).until(() -> consumers(queue) == 2);

            // The pending retry is delivered exactly once.
            await().atMost(20, TimeUnit.SECONDS).until(() -> attempts.get() == 2);
            await().during(2, TimeUnit.SECONDS).atMost(4, TimeUnit.SECONDS)
                    .until(() -> attempts.get() == 2 && messages(queue) == 0);
        } finally {
            actor.stop();
        }
    }

    private void closeConnectionsNamed(final String connectionName) throws Exception {
        final HttpClient http = HttpClient.newHttpClient();
        final String auth = brokerAuth();
        final URI uri = connectionUri(http, auth, connectionName);
        final HttpResponse<Void> response = http.send(HttpRequest.newBuilder(uri)
                .header("Authorization", auth).DELETE().build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(204, response.statusCode(), "expected the broker to close the named connection");
    }

    private int openChannels(final String connectionName) throws Exception {
        final HttpClient http = HttpClient.newHttpClient();
        final String auth = brokerAuth();
        final URI uri = URI.create(connectionUri(http, auth, connectionName) + "/channels");
        final HttpResponse<String> response = http.send(HttpRequest.newBuilder(uri)
                .header("Authorization", auth).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "expected the channel list for the named connection");
        return mapper.readTree(response.body()).size();
    }

    private String brokerAuth() {
        return "Basic " + Base64.getEncoder().encodeToString(
                (broker.getAdminUsername() + ":" + broker.getAdminPassword()).getBytes(StandardCharsets.UTF_8));
    }

    private URI connectionUri(final HttpClient http, final String auth, final String connectionName) {
        final String api = broker.getHttpUrl() + "/api";
        // The management API lists a new connection after a short delay.
        final List<String> names = await().atMost(10, TimeUnit.SECONDS).pollInterval(500, TimeUnit.MILLISECONDS)
                .until(() -> connectionsNamed(http, api, auth, connectionName), found -> !found.isEmpty());
        assertEquals(1, names.size(), "expected exactly one connection named " + connectionName);
        final String encoded = URLEncoder.encode(names.get(0), StandardCharsets.UTF_8).replace("+", "%20");
        return URI.create(api + "/connections/" + encoded);
    }

    private List<String> connectionsNamed(final HttpClient http,
                                          final String api,
                                          final String auth,
                                          final String connectionName) throws Exception {
        final HttpResponse<String> list = http.send(HttpRequest.newBuilder(URI.create(api + "/connections"))
                .header("Authorization", auth).build(), HttpResponse.BodyHandlers.ofString());
        final List<String> names = new ArrayList<>();
        for (final JsonNode node : mapper.readTree(list.body())) {
            if (connectionName.equals(node.path("client_properties").path("connection_name").asText())) {
                names.add(node.get("name").asText());
            }
        }
        return names;
    }
}

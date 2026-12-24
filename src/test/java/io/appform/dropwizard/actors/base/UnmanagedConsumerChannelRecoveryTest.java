package io.appform.dropwizard.actors.base;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Consumer;
import com.rabbitmq.client.ShutdownListener;
import com.rabbitmq.client.ShutdownSignalException;
import com.rabbitmq.client.impl.AMQImpl;
import com.rabbitmq.client.impl.recovery.AutorecoveringChannel;
import io.appform.dropwizard.actors.connectivity.RMQConnection;
import io.appform.dropwizard.actors.exceptionhandler.handlers.MessageSidelineHandler;
import io.appform.dropwizard.actors.observers.TerminalRMQObserver;
import io.appform.dropwizard.actors.retry.RetryStrategy;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Channel-level shutdowns are replaced while running. An explicit stop and connection-level shutdowns are not.
 */
class UnmanagedConsumerChannelRecoveryTest {

    private static final int RECREATION_WAIT_MS = 500;

    private RMQConnection connection;
    private RetryStrategy retryStrategy;
    private final List<Channel> channels = new CopyOnWriteArrayList<>();
    private final List<ShutdownListener> listeners = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        connection = mock(RMQConnection.class);
        retryStrategy = mock(RetryStrategy.class);
        when(connection.getRootObserver()).thenReturn(new TerminalRMQObserver());
        when(connection.newChannel()).thenAnswer(invocation -> newChannel());
        when(connection.replaceChannel(any())).thenAnswer(invocation -> connection.newChannel());
        when(connection.closeChannelIfOpen(any())).thenAnswer(invocation -> {
            final Channel channel = invocation.getArgument(0);
            if (!channel.isOpen()) {
                return false;
            }
            channel.close();
            return true;
        });
    }

    private Channel newChannel() throws Exception {
        final Channel channel = mock(AutorecoveringChannel.class);
        when(channel.isOpen()).thenReturn(true);
        when(channel.basicConsume(anyString(), anyBoolean(), anyString(), any(Consumer.class)))
                .thenReturn("tag-" + channels.size());
        doAnswer(invocation -> {
            listeners.add(invocation.getArgument(0));
            return null;
        }).when(channel).addShutdownListener(any());
        doAnswer(invocation -> {
            // A real close notifies the channel's shutdown listeners, as initiated by the application.
            when(channel.isOpen()).thenReturn(false);
            fire(listeners.get(channels.indexOf(channel)), true, false);
            return null;
        }).when(channel).close();
        channels.add(channel);
        return channel;
    }

    private static void fire(final ShutdownListener listener, final boolean byApplication, final boolean hardError) {
        listener.shutdownCompleted(new ShutdownSignalException(hardError, byApplication, null, null));
    }

    private UnmanagedConsumer<String> startedConsumer(final int concurrency) throws Exception {
        final UnmanagedConsumer<String> consumer = consumer(concurrency);
        consumer.start();
        return consumer;
    }

    private UnmanagedConsumer<String> consumer(final int concurrency) {
        return new UnmanagedConsumer<>("q", 1, concurrency, false, 0, null,
                connection, new ObjectMapper(), retryStrategy,
                new MessageSidelineHandler(null), String.class, (message, metadata) -> true,
                (message, metadata) -> true, t -> false);
    }

    @Test
    void stopDuringRetryInitializationPreventsSubscription() throws Exception {
        final UnmanagedConsumer<String> consumer = consumer(1);
        doAnswer(invocation -> {
            consumer.stop();
            return null;
        }).when(retryStrategy).start();

        consumer.start();

        verify(retryStrategy).stop();
        verify(connection, never()).newChannel();
    }

    @Test
    void failedRetryInitializationCleansUpWithoutSubscribing() throws Exception {
        doThrow(new IOException("retry topology failed")).when(retryStrategy).start();

        assertThrows(IOException.class, () -> consumer(1).start());

        verify(retryStrategy).stop();
        verify(connection, never()).newChannel();
    }

    @Test
    void stopOfOldRunLeavesRestartedHandlersOpen() throws Exception {
        final UnmanagedConsumer<String> consumer = startedConsumer(1);
        final Channel oldChannel = channels.get(0);
        doThrow(new IOException("connection unavailable")).when(connection).replaceChannel(oldChannel);
        final CompletableFuture<Void> cancelling = new CompletableFuture<>();
        final CompletableFuture<Void> resumeStop = new CompletableFuture<>();
        doAnswer(invocation -> {
            cancelling.complete(null);
            resumeStop.get(5, TimeUnit.SECONDS);
            return null;
        }).when(connection).retireChannel(oldChannel);

        fire(listeners.get(0), true, false);
        // Let the first failure queue a retry before stopping, but stop before the retry is due.
        verify(connection, after(300).times(1)).replaceChannel(oldChannel);
        final CompletableFuture<Void> stopping = CompletableFuture.runAsync(consumer::stop);
        try {
            cancelling.get(5, TimeUnit.SECONDS);
            assertFalse(stopping.isDone());
            consumer.start();
        } finally {
            resumeStop.complete(null);
        }
        stopping.get(5, TimeUnit.SECONDS);

        final Channel restartedChannel = channels.get(1);
        verify(restartedChannel).basicConsume(eq("q"), anyBoolean(), anyString(), any(Consumer.class));
        verify(restartedChannel, never()).basicCancel(anyString());
        verify(connection, never()).closeChannelIfOpen(restartedChannel);
        verify(retryStrategy, never()).stop();
        consumer.stop();
    }

    @Test
    void failedStartupDoesNotRollBackANewerRun() throws Exception {
        final UnmanagedConsumer<String> consumer = consumer(1);
        final Channel failed = mock(Channel.class);
        doReturn(failed).doAnswer(invocation -> newChannel()).when(connection).newChannel();
        doAnswer(invocation -> {
            consumer.stop();
            consumer.start();
            throw new IOException("old subscription failed");
        }).when(failed).basicConsume(anyString(), anyBoolean(), anyString(), any(Consumer.class));

        assertThrows(IOException.class, consumer::start);

        final Channel restartedChannel = channels.get(0);
        verify(connection).retireChannel(failed);
        verify(restartedChannel).basicConsume(eq("q"), anyBoolean(), anyString(), any(Consumer.class));
        verify(connection, never()).closeChannelIfOpen(restartedChannel);
        consumer.stop();
    }

    @Test
    void stopRetiresChannelWhenConnectionDropsDuringBasicCancel() throws Exception {
        final UnmanagedConsumer<String> consumer = startedConsumer(1);
        final AutorecoveringChannel channel = (AutorecoveringChannel) channels.get(0);
        doAnswer(invocation -> {
            when(channel.isOpen()).thenReturn(false);
            throw new IOException("connection lost during basicCancel");
        }).when(channel).basicCancel("tag-0");

        consumer.stop();

        verify(channel).basicCancel("tag-0");
        verify(channel).deleteRecordedConsumer("tag-0");
        verify(connection).retireChannel(channel);
        verify(connection, never()).closeChannelIfOpen(channel);
    }

    @Test
    void stopDoesNotSubscribeAgain() throws Exception {
        final UnmanagedConsumer<String> consumer = startedConsumer(2);
        verify(connection, times(2)).newChannel();

        consumer.stop();

        for (final Channel channel : channels) {
            verify(channel).close();
        }
        verify(connection, after(RECREATION_WAIT_MS).times(2)).newChannel();
        // No channel opened after stop(), and each consumer channel subscribed once (at start), never again.
        assertEquals(2, channels.size());
        for (final Channel channel : channels) {
            verify(channel, times(1)).basicConsume(anyString(), anyBoolean(), anyString(), any(Consumer.class));
        }
    }

    @Test
    void channelClosedByBrokerIsRecreated() throws Exception {
        startedConsumer(1);

        fire(listeners.get(0), false, false);

        await().atMost(RECREATION_WAIT_MS, TimeUnit.MILLISECONDS).until(() -> channels.size() == 2);
        verify(channels.get(1), timeout(RECREATION_WAIT_MS))
                .basicConsume(eq("q"), anyBoolean(), anyString(), any(Consumer.class));
    }

    @Test
    void channelClosedByConnectionFailureIsLeftToAutomaticRecovery() throws Exception {
        startedConsumer(1);

        fire(listeners.get(0), false, true);

        verify(connection, after(RECREATION_WAIT_MS).times(1)).newChannel();
    }

    @Test
    void applicationInitiatedChannelShutdownIsRecreatedOnlyOnce() throws Exception {
        startedConsumer(1);

        final ShutdownListener listener = listeners.get(0);
        fire(listener, true, false);
        fire(listener, true, false);

        await().atMost(RECREATION_WAIT_MS, TimeUnit.MILLISECONDS).until(() -> channels.size() == 2);
        final AutorecoveringChannel retired = (AutorecoveringChannel) channels.get(0);
        verify(retired).deleteRecordedConsumer("tag-0");
        verify(retired, never()).abort();
        verify(retired, never()).close();
        verify(channels.get(1), timeout(RECREATION_WAIT_MS))
                .basicConsume(eq("q"), anyBoolean(), anyString(), any(Consumer.class));
        verify(connection, after(RECREATION_WAIT_MS).times(2)).newChannel();
    }

    @Test
    void failedSubscriptionDiscardsTheChannelWithoutSchedulingAnotherAttempt() throws Exception {
        final Channel channel = mock(Channel.class);
        when(channel.isOpen()).thenReturn(true);
        when(connection.newChannel()).thenReturn(channel);
        doThrow(new IOException("subscription failed")).when(channel)
                .basicConsume(anyString(), anyBoolean(), anyString(), any(Consumer.class));

        assertThrows(IOException.class, () -> consumer(1).start());

        verify(connection).retireChannel(channel);
        verify(channel, never()).abort();
        verify(channel, never()).addShutdownListener(any());
        verify(connection, times(1)).newChannel();
    }

    @Test
    void replacementRemainsPendingWhenItsSubscriptionFails() throws Exception {
        startedConsumer(1);
        final Channel failed = mock(Channel.class);
        final Channel replacement = mock(Channel.class);
        doThrow(new IOException("connection lost during basicConsume")).when(failed)
                .basicConsume(anyString(), anyBoolean(), anyString(), any(Consumer.class));
        when(connection.newChannel()).thenReturn(failed, replacement);

        fire(listeners.get(0), true, false);

        verify(replacement, timeout(5_000))
                .basicConsume(eq("q"), anyBoolean(), anyString(), any(Consumer.class));
        verify(connection, times(3)).newChannel();
        verify(connection).abortChannelIfOpen(failed);
        verify(connection).replaceChannel(failed);
        verify(connection, never()).retireChannel(failed);
    }

    @Test
    void brokerRejectionDoesNotKeepRetryingTheSubscription() throws Exception {
        startedConsumer(1);
        final Channel failed = mock(Channel.class);
        final ShutdownSignalException denied = new ShutdownSignalException(false, false,
                new AMQImpl.Channel.Close(403, "ACCESS_REFUSED", 60, 20), failed);
        doThrow(new IOException(denied)).when(failed)
                .basicConsume(anyString(), anyBoolean(), anyString(), any(Consumer.class));
        doReturn(failed).when(connection).replaceChannel(channels.get(0));

        fire(listeners.get(0), true, false);

        verify(failed, timeout(RECREATION_WAIT_MS))
                .basicConsume(eq("q"), anyBoolean(), anyString(), any(Consumer.class));
        verify(connection, after(3_200).times(1)).replaceChannel(any());
    }

    @Test
    void closeAfterStopIsIgnored() throws Exception {
        final UnmanagedConsumer<String> consumer = startedConsumer(1);
        consumer.stop();

        fire(listeners.get(0), false, false);

        verify(connection, after(RECREATION_WAIT_MS).times(1)).newChannel();
    }

    @Test
    void stopDuringChannelCreationPreventsSubscription() throws Exception {
        final UnmanagedConsumer<String> consumer = startedConsumer(1);
        final Channel late = mock(Channel.class);
        when(late.isOpen()).thenReturn(true);
        when(connection.newChannel()).thenAnswer(invocation -> {
            consumer.stop();
            return late;
        });

        fire(listeners.get(0), true, false);

        verify(connection, timeout(RECREATION_WAIT_MS)).retireChannel(late);
        verify(late, never()).basicConsume(anyString(), anyBoolean(), anyString(), any(Consumer.class));
    }

    @Test
    void channelRecreatedWhileStoppingIsCancelled() throws Exception {
        final AtomicReference<UnmanagedConsumer<String>> consumer = new AtomicReference<>();
        consumer.set(startedConsumer(1));

        // The broker closes the channel; while it is being re-created, stop() runs and can't see the new channel yet.
        final Channel late = mock(Channel.class);
        when(late.isOpen()).thenReturn(true);
        when(late.basicConsume(anyString(), anyBoolean(), anyString(), any(Consumer.class))).thenAnswer(invocation -> {
            consumer.get().stop();
            return "late-tag";
        });
        when(connection.newChannel()).thenReturn(late);
        fire(listeners.get(0), false, false);

        verify(late, timeout(RECREATION_WAIT_MS)).basicCancel("late-tag");
        verify(late, timeout(RECREATION_WAIT_MS)).close();
    }
}

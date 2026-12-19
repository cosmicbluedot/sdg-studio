package dev.sdg.server.jobs;

import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RedisRunEventRelayTest {

    @Test
    void authenticatesSubscribesPublishesAndReceivesMessagesOverResp2() throws Exception {
        CopyOnWriteArrayList<OutputStream> subscribers = new CopyOnWriteArrayList<>();
        CountDownLatch subscribedLatch = new CountDownLatch(1);
        CountDownLatch receivedLatch = new CountDownLatch(1);
        AtomicReference<String> receivedPayload = new AtomicReference<>();
        AtomicReference<String> seenAuth = new AtomicReference<>();

        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread serverLoop = Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket client = server.accept();
                        Thread.ofVirtual().start(() -> handleMockRedisClient(client, subscribers, subscribedLatch, seenAuth));
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });

            String url = "redis://:secret-redis-pass@127.0.0.1:" + server.getLocalPort() + "/2";
            try (RedisRunEventRelay relay = new RedisRunEventRelay(url, "sdg_run_events", msg -> {
                receivedPayload.set(msg);
                receivedLatch.countDown();
            })) {
                assertThat(subscribedLatch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(seenAuth.get()).isEqualTo("secret-redis-pass");

                String payload = "{\"origin\":\"pod-a\",\"runId\":\"run-99\",\"status\":\"RUNNING\"}";
                relay.publish(payload);

                assertThat(receivedLatch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(receivedPayload.get()).isEqualTo(payload);
            }
            serverLoop.interrupt();
        }
    }

    private static void handleMockRedisClient(
            Socket sock,
            CopyOnWriteArrayList<OutputStream> subscribers,
            CountDownLatch subscribedLatch,
            AtomicReference<String> seenAuth
    ) {
        try (sock) {
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            while (!sock.isClosed()) {
                Object raw = RedisRunEventRelay.readRespValue(in);
                if (!(raw instanceof List<?> cmd) || cmd.isEmpty()) break;
                String op = String.valueOf(cmd.get(0)).toUpperCase();
                switch (op) {
                    case "AUTH" -> {
                        seenAuth.set(String.valueOf(cmd.get(cmd.size() - 1)));
                        out.write("+OK\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    }
                    case "SELECT" -> {
                        out.write("+OK\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    }
                    case "SUBSCRIBE" -> {
                        String ch = String.valueOf(cmd.get(1));
                        subscribers.add(out);
                        RedisRunEventRelay.writeCommand(out, "subscribe", ch, "1");
                        subscribedLatch.countDown();
                    }
                    case "PUBLISH" -> {
                        String ch = String.valueOf(cmd.get(1));
                        String msg = String.valueOf(cmd.get(2));
                        for (OutputStream sub : subscribers) {
                            RedisRunEventRelay.writeCommand(sub, "message", ch, msg);
                        }
                        out.write((":" + subscribers.size() + "\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    }
                    default -> {
                        out.write("+OK\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    }
                }
            }
        } catch (IOException ignored) {
            // client disconnected
        }
    }
}

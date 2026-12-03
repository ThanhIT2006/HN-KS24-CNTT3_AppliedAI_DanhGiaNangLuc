package vn.rikkei.jobmatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import vn.rikkei.jobmatch.ai.LlmProperties;
import vn.rikkei.jobmatch.ai.OpenAiLlmClient;
import vn.rikkei.jobmatch.common.BusinessException;

class OpenAiLlmClientTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void httpErrorBecomesAiUnavailableWithoutLeakingCredentials() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        startServer(500, 0, authorization);

        BusinessException error = assertThrows(BusinessException.class,
                () -> client(2).complete("{\"model\":\"test\"}"));

        assertEquals(503, error.getStatus().value());
        assertEquals("AI_UNAVAILABLE", error.getCode());
        org.junit.jupiter.api.Assertions.assertFalse(error.getMessage().contains("test-secret"));
        assertEquals("Bearer test-secret", authorization.get());
    }

    @Test
    void requestTimeoutBecomesAiUnavailable() throws Exception {
        startServer(200, 1500, new AtomicReference<>());

        BusinessException error = assertThrows(BusinessException.class,
                () -> client(1).complete("{\"model\":\"test\"}"));

        assertEquals(503, error.getStatus().value());
        assertEquals("AI_UNAVAILABLE", error.getCode());
    }

    private void startServer(int status, long delayMillis, AtomicReference<String> authorization) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            try {
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            } catch (IOException ignored) {
                // Client may close the exchange after its configured timeout.
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    private OpenAiLlmClient client(long timeoutSeconds) {
        LlmProperties properties = new LlmProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("test-secret");
        properties.setModel("test-model");
        properties.setTimeoutSeconds(timeoutSeconds);
        return new OpenAiLlmClient(properties);
    }
}

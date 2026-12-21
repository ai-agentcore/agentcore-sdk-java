package io.agentcore.langchain4j;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import io.agentcore.AgentCore;
import io.agentcore.model.ModelClient;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class ModelHttpClientBuilderTest {
    private final AgentCore core = AgentCore.auto();
    private HttpServer gateway;
    private HttpClient client;
    private HttpRequest request;

    @BeforeEach void startGateway() throws Exception {
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                var headers = exchange.getRequestHeaders();
                boolean upgrade = headers.containsKey("Upgrade") || headers.containsKey("HTTP2-Settings");
                String reply = upgrade ? "protocol upgrades are not supported by this proxy" : "data: ok\n\n";
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", upgrade ? "text/plain" : "text/event-stream");
                exchange.sendResponseHeaders(upgrade ? 426 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        gateway.start();
        URI base = URI.create("http://127.0.0.1:" + gateway.getAddress().getPort() + "/v1");
        var model = core.directModel("fixture", base, ModelClient.Protocol.OPENAI,
            () -> Mono.just(Map.of("Authorization", "Bearer fixture")));
        client = new ModelHttpClientBuilder(model).readTimeout(Duration.ofSeconds(5)).build();
        request = HttpRequest.builder().url(base + "/chat/completions").method(HttpMethod.POST).body("{}").build();
    }

    @AfterEach void close() {
        gateway.stop(0);
        core.close();
    }

    @Test void httpsPreservesConfiguredProtocolAndBuilder() {
        var model = core.directModel("fixture", URI.create("https://example.invalid/v1"),
            ModelClient.Protocol.OPENAI, () -> Mono.just(Map.of()));
        var original = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_2);
        var jdk = new JdkHttpClientBuilder().httpClientBuilder(original);
        new ModelHttpClientBuilder(model, jdk).build();
        assertSame(original, jdk.httpClientBuilder());
        assertEquals(java.net.http.HttpClient.Version.HTTP_2, original.build().version());
    }

    @Test void cleartextRequestSkipsH2cUpgrade() {
        assertEquals(200, client.execute(request).statusCode());
    }

    @Test void cleartextAsyncRequestSkipsH2cUpgrade() throws Exception {
        assertEquals(200, client.executeAsync(request).get(5, TimeUnit.SECONDS).statusCode());
    }

    @Test void cleartextStreamSkipsH2cUpgrade() throws Exception {
        var data = new CompletableFuture<String>();
        client.execute(request, new ServerSentEventListener() {
            @Override public void onEvent(ServerSentEvent event) { data.complete(event.data()); }
            @Override public void onError(Throwable error) { data.completeExceptionally(error); }
        });
        assertEquals("ok", data.get(5, TimeUnit.SECONDS));
    }
}

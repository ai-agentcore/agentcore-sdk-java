package io.agentcore.mcp;

import io.agentcore.Headers;
import io.agentcore.runtime.RequestContext;
import io.agentcore.tool.Tool;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;

/** Legacy sessions and stateless Modern MCP calls with per-request headers. */
public final class MCPClient implements AutoCloseable {
    public enum Transport { STREAMABLE_HTTP, SSE }
    private final Supplier<Mono<McpClientTransport>> transport;
    private final Duration metadataTimeout;
    private final Duration toolTimeout;
    private Mono<McpAsyncClient> connection;
    private McpAsyncClient active;
    private HttpClientMcpTransport modernTransport;
    private io.modelcontextprotocol.modern.client.McpAsyncClient modern;
    private boolean closed;
    private boolean managed;
    private URI managedUrl;
    private Transport managedProtocol;
    private Supplier<Mono<Map<String, String>>> managedHeaders;
    private static final Object CALL_HEADERS = new Object();
    private final java.util.Map<RequestContext, MCPClient> scoped = new java.util.IdentityHashMap<>();
    private final reactor.core.publisher.Sinks.Empty<Void> closing = reactor.core.publisher.Sinks.empty();

    public MCPClient(URI url, Transport protocol, Supplier<Mono<Map<String, String>>> headers) {
        this(() -> Mono.fromSupplier(() -> {
            io.modelcontextprotocol.client.transport.customizer.McpAsyncHttpClientRequestCustomizer customizer =
                (request, method, uri, body, transportContext) -> Mono.deferContextual(context ->
                    Mono.defer(headers).map(values -> {
                        Map<String, String> additions = context.getOrDefault(CALL_HEADERS, Map.of());
                        Headers.merge(values, additions).forEach(request::setHeader);
                        return request;
                    }));
            String base = url.getScheme() + "://" + url.getAuthority();
            String path = url.getRawPath() + (url.getRawQuery() == null ? "" : "?" + url.getRawQuery());
            return protocol == Transport.STREAMABLE_HTTP
                ? HttpClientStreamableHttpTransport.builder(base).endpoint(path).asyncHttpRequestCustomizer(customizer)
                    .connectTimeout(Duration.ofSeconds(10)).build()
                : HttpClientSseClientTransport.builder(base).sseEndpoint(path).asyncHttpRequestCustomizer(customizer)
                    .connectTimeout(Duration.ofSeconds(10)).build();
        }), Duration.ofSeconds(60), Duration.ofMinutes(10));
    }
    private MCPClient(Supplier<Mono<McpClientTransport>> transport, Duration metadataTimeout, Duration toolTimeout) {
        this.transport = transport; this.metadataTimeout = metadataTimeout; this.toolTimeout = toolTimeout;
    }
    public static MCPClient platform(URI url, Transport protocol, Supplier<Mono<Map<String, String>>> headers) {
        return platform(url, protocol, headers, false);
    }
    public static MCPClient platform(URI url, Transport protocol, Supplier<Mono<Map<String, String>>> headers,
            boolean modern) {
        if (modern && protocol != Transport.STREAMABLE_HTTP)
            throw new IllegalArgumentException("Modern MCP requires Streamable HTTP");
        Supplier<Mono<Map<String, String>>> checked = () -> Mono.defer(headers).map(base -> {
            if (base.keySet().stream().anyMatch(name -> name.toLowerCase(java.util.Locale.ROOT).startsWith("x-agentcore-accessor-")))
                throw new IllegalArgumentException("Accessor headers must come from the request context");
            return base;
        });
        var result = new MCPClient(url, protocol, checked);
        if (modern) result.modernTransport = modernTransport(url, checked);
        result.managed = true;
        result.managedUrl = url; result.managedProtocol = protocol; result.managedHeaders = checked;
        return result;
    }
    private static HttpClientMcpTransport modernTransport(
            URI url, Supplier<Mono<Map<String, String>>> headers) {
        return HttpClientMcpTransport.builder(url).connectTimeout(Duration.ofSeconds(10))
            .requestCustomizer((request, target, ignored) -> Mono.deferContextual(context ->
                Mono.defer(headers).doOnNext(base -> {
                    Map<String, String> additions = context.getOrDefault(CALL_HEADERS, Map.of());
                    Headers.merge(base, additions).forEach(target::set);
                    String wat = RequestContext.accessorWat(context);
                    if (wat != null && !wat.isEmpty()) target.set(RequestContext.ACCESSOR_WAT, wat);
                }).then())).build();
    }
    public static MCPClient stdio(String command, List<String> args, Map<String, String> env) {
        return new MCPClient(() -> Mono.fromSupplier(() -> new StdioClientTransport(
            ServerParameters.builder(command).args(args).env(env).build(), McpJsonDefaults.getMapper())),
            Duration.ofSeconds(60), Duration.ofMinutes(10));
    }
    public Mono<List<Tool>> listTools() {
        return execute(client -> client.listTools().expand(page -> page.nextCursor() == null ? Mono.empty()
            : client.listTools(page.nextCursor())).flatMapIterable(McpSchema.ListToolsResult::tools)
            .map(tool -> tool(tool.name(), tool.description(), tool.inputSchema())).collectList(),
            client -> client.listTools().skipCache().roundTimeout(metadataTimeout).list().map(page -> page.tools().stream()
                .map(tool -> tool(tool.name(), tool.description(), tool.inputSchema())).toList()), metadataTimeout);
    }
    private Tool tool(String name, String description, Map<String, Object> schema) {
        return new Tool(name, description == null ? "" : description, schema, args -> callTool(name, args).cast(Object.class));
    }
    public Mono<McpSchema.CallToolResult> callTool(String name, Map<String, Object> arguments) {
        return execute(client -> client.callTool(new McpSchema.CallToolRequest(name, arguments, null)),
            client -> client.tool(name).arguments(arguments).roundTimeout(toolTimeout).call()
                .map(result -> McpJsonDefaults.getMapper().convertValue(result, McpSchema.CallToolResult.class)), toolTimeout);
    }
    public Mono<List<Tool>> listTools(Map<String, String> headers) {
        return listTools().contextWrite(context -> context.put(CALL_HEADERS, Headers.merge(Map.of(), headers)));
    }
    public Mono<McpSchema.CallToolResult> callTool(String name, Map<String, Object> arguments, Map<String, String> headers) {
        return callTool(name, arguments).contextWrite(context -> context.put(CALL_HEADERS, Headers.merge(Map.of(), headers)));
    }
    private <T> Mono<T> execute(Function<McpAsyncClient, Mono<T>> operation,
            Function<io.modelcontextprotocol.modern.client.McpAsyncClient, Mono<T>> modernOperation, Duration timeout) {
        return Mono.deferContextual(context -> {
            String wat = managed ? RequestContext.accessorWat(context) : null;
            if (wat != null && !wat.isEmpty()) {
                RequestContext scope = context.get(RequestContext.class);
                MCPClient child;
                synchronized (this) {
                    if (closed) return Mono.error(new IllegalStateException("MCP client is closed"));
                    child = scoped.get(scope);
                    if (child == null) {
                        Supplier<Mono<Map<String, String>>> scopedHeaders = () -> Mono.defer(managedHeaders).map(base -> {
                            var values = new java.util.LinkedHashMap<>(base);
                            values.put(RequestContext.ACCESSOR_WAT, wat);
                            return values;
                        });
                        child = new MCPClient(managedUrl, managedProtocol, scopedHeaders);
                        // Each caller keeps a separate tool catalog over the same stateless HTTP transport.
                        child.modernTransport = modernTransport;
                        scoped.put(scope, child);
                        MCPClient resource = child;
                        scope.onClose(() -> resource.closeAsync().doFinally(signal -> {
                            synchronized (this) { scoped.remove(scope); }
                        }));
                    }
                }
                return child.execute(operation, modernOperation, timeout);
            }
            if (modernTransport != null) {
                synchronized (this) {
                    if (closed) return Mono.error(new IllegalStateException("MCP client is closed"));
                    if (modern == null) modern = io.modelcontextprotocol.modern.client.McpClient.async(modernTransport).build();
                }
                return modernOperation.apply(modern).timeout(timeout);
            }
            return Mono.defer(this::connect).flatMap(client -> operation.apply(client).timeout(timeout)
            // A request deadline does not mean the shared Session has disconnected.
            .onErrorResume(error -> error instanceof McpError || error instanceof TimeoutException ? Mono.error(error)
                : invalidate(client).then(Mono.error(error))));
        });
    }
    private synchronized Mono<McpAsyncClient> connect() {
        if (closed) return Mono.error(new IllegalStateException("MCP client is closed"));
        if (connection == null) connection = Mono.defer(transport).flatMap(value -> {
            var client = McpClient.async(value).requestTimeout(toolTimeout)
                .initializationTimeout(Duration.ofSeconds(30)).build();
            synchronized (this) {
                if (closed) { client.close(); return Mono.error(new IllegalStateException("MCP client is closed")); }
                active = client;
            }
            return Mono.usingWhen(Mono.just(client), valueClient -> valueClient.initialize().thenReturn(valueClient),
                valueClient -> Mono.empty(), (valueClient, error) -> invalidate(valueClient), this::invalidate);
        }).takeUntilOther(closing.asMono()).switchIfEmpty(Mono.error(new IllegalStateException("MCP client is closed")))
            .cacheInvalidateIf(value -> false);
        return connection;
    }
    private Mono<Void> invalidate(McpAsyncClient client) {
        synchronized (this) {
            if (active != client) return Mono.empty();
            connection = null; active = null;
        }
        return client.closeGracefully().onErrorComplete();
    }
    public Mono<Void> closeAsync() {
        return Mono.defer(() -> {
            McpAsyncClient client;
            List<MCPClient> scopedClients;
            synchronized (this) { closed = true; client = active; active = null; connection = null; scopedClients = List.copyOf(scoped.values()); scoped.clear(); }
            closing.tryEmitEmpty();
            return Mono.whenDelayError(reactor.core.publisher.Flux.fromIterable(scopedClients).flatMap(MCPClient::closeAsync).then(),
                client == null ? Mono.empty() : client.closeGracefully());
        });
    }
    @Override public void close() { closeAsync().block(); }
}

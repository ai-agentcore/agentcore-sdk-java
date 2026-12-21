package io.agentcore.collaboration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.agentcore.HttpTransport;
import io.agentcore.Json;
import io.agentcore.controlplane.ControlPlane;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import reactor.core.publisher.Mono;

/** Task Service remains authoritative. Uncertain writes are never automatically replayed. */
public final class TaskServiceClient {
    private static final Pattern LIST_PATH = Pattern.compile("/v1/(?:sub-tasks|tasks/[^/]+/(?:events|results))");
    private static final ObjectReader LIST_RESPONSE = new ObjectMapper().readerFor(Object.class)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Supplier<Mono<Map<String, String>>> environment;
    private final Supplier<Mono<String>> matrixTokens;
    private final HttpTransport http = new HttpTransport();
    public TaskServiceClient(Supplier<Mono<Map<String, String>>> environment) { this(environment, null); }
    public TaskServiceClient(Supplier<Mono<Map<String, String>>> environment, Supplier<Mono<String>> matrixTokens) {
        this.environment = environment; this.matrixTokens = matrixTokens;
    }
    MatrixFileClient roomFiles(CollaborationFiles files) {
        return new MatrixFileClient(environment, snapshot -> headers(snapshot, null), files);
    }
    public Mono<Map<String, Object>> request(TeamsProvider.Snapshot teams, String method, String path, Map<String, String> query, Map<String, Object> body, String key) {
        // Core 0.1.3 only supports objects in json(). Read the three array endpoints once, using the same auth.
        if ("GET".equals(method) && body == null && LIST_PATH.matcher(path).matches()) {
            return endpoint(path, query).flatMap(uri -> http.bytes("Task Service", uri, () -> headers(teams, key)))
                .map(TaskServiceClient::listResponse);
        }
        return endpoint(path, query).flatMap(uri -> http.json("Task Service", method, uri,
            () -> headers(teams, key), body, Duration.ofSeconds(30)));
    }
    private static Map<String, Object> listResponse(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.isBlank()) return Map.of();
        try {
            Object value = LIST_RESPONSE.readValue(text);
            if (value instanceof List<?> items) return Map.of("items", items);
            return Json.object(value);
        } catch (JsonProcessingException e) {
            // Jackson diagnostics can contain the response body.
            throw new IllegalArgumentException("Invalid JSON list response");
        }
    }
    public Mono<Map<String, Object>> getTask(TeamsProvider.Snapshot teams, String taskId) {
        return request(teams, "GET", "/v1/tasks/" + id(taskId), Map.of(), null, null);
    }
    public Mono<Map<String, Object>> startTask(TeamsProvider.Snapshot teams, String taskId, String eventId) {
        return postTask(teams, taskId, "start", eventId, Map.of());
    }
    public Mono<Map<String, Object>> reportTaskProgress(TeamsProvider.Snapshot teams, String taskId,
            Map<String, Object> content, String eventId) {
        return postTask(teams, taskId, "events", eventId, Map.of("type", "task_progressed", "content", content));
    }
    public Mono<Map<String, Object>> blockTask(TeamsProvider.Snapshot teams, String taskId, String reason,
            String eventId, Map<String, Object> evidence) {
        return postTask(teams, taskId, "block", eventId, reasonBody(reason, evidence));
    }
    public Mono<Map<String, Object>> failTask(TeamsProvider.Snapshot teams, String taskId, String reason,
            String eventId, Map<String, Object> evidence) {
        return postTask(teams, taskId, "fail", eventId, reasonBody(reason, evidence));
    }
    private static Map<String, Object> reasonBody(String reason, Map<String, Object> evidence) {
        var content = new LinkedHashMap<String, Object>();
        content.put("reason", Json.text(reason, "reason"));
        if (evidence != null) content.put("evidence", evidence);
        return Map.of("content", content);
    }
    public Mono<Map<String, Object>> submitTaskResult(TeamsProvider.Snapshot teams, String taskId, String summary,
            List<String> fileRefs, String eventId) {
        return postTask(teams, taskId, "results", eventId,
            Map.of("summary", Json.text(summary, "summary"), "fileRefs", List.copyOf(fileRefs)));
    }
    private Mono<Map<String, Object>> postTask(TeamsProvider.Snapshot teams, String taskId, String action,
            String eventId, Map<String, Object> fields) {
        // Task Service checks both the key and the request digest. Keep field order stable.
        var body = orderedFields(fields);
        body.put("relatedRoomMessageId", Json.text(eventId, "eventId"));
        return request(teams, "POST", "/v1/tasks/" + id(taskId) + "/" + action, Map.of(), body,
            idempotencyKey("task-" + action, taskId, eventId, body));
    }
    private static Map<String, Object> orderedFields(Map<String, Object> fields) {
        var sorted = new TreeMap<String, Object>();
        fields.forEach((key, value) -> sorted.put(key, orderedValue(value)));
        return sorted;
    }
    private static Object orderedValue(Object value) {
        if (value instanceof Map<?, ?>) return orderedFields(Json.object(value));
        if (value instanceof Object[] array) value = Arrays.asList(array);
        if (value instanceof List<?> list) return list.stream().map(TaskServiceClient::orderedValue).toList();
        return value;
    }
    public Mono<Map<String, Object>> writeTaskFile(TeamsProvider.Snapshot teams, String taskId, String path,
            byte[] content, String contentType) {
        var filename = java.nio.file.Path.of(path).getFileName();
        if (filename == null || filename.toString().isBlank())
            throw new IllegalArgumentException("Task file path must include a filename");
        return upload(teams, "/v1/tasks/" + id(taskId) + "/files", path, filename.toString(),
            contentType, java.net.http.HttpRequest.BodyPublishers.ofByteArray(content));
    }
    public Mono<Map<String, Object>> writeTaskFileFromPath(TeamsProvider.Snapshot teams, String taskId, String path,
            java.nio.file.Path source, String contentType) {
        return Mono.fromCallable(() -> java.net.http.HttpRequest.BodyPublishers.ofFile(source))
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .flatMap(body -> upload(teams, "/v1/tasks/" + id(taskId) + "/files", path,
                source.getFileName().toString(), contentType, body));
    }
    public Mono<byte[]> readFile(TeamsProvider.Snapshot teams, String path, Map<String, String> query) {
        return endpoint(path, query).flatMap(uri -> http.bytes("Task Service file", uri, () -> headers(teams, null)));
    }
    public Mono<Map<String, Object>> upload(TeamsProvider.Snapshot teams, String path, String remotePath,
            String filename, String contentType, java.net.http.HttpRequest.BodyPublisher body) {
        return endpoint(path, Map.of("path", remotePath)).flatMap(uri ->
            http.upload("Task Service upload", uri, () -> headers(teams, null), filename, contentType, body));
    }
    public Mono<Long> download(TeamsProvider.Snapshot teams, String path, String fileRef, java.nio.file.Path output) {
        return request(teams, "GET", path, Map.of("fileRef", fileRef), null, null).flatMap(reference -> {
            URI url = URI.create(Json.text(reference.get("downloadUrl"), "downloadUrl"));
            if (!("http".equals(url.getScheme()) || "https".equals(url.getScheme())) || url.getHost() == null || url.getUserInfo() != null)
                return Mono.error(new IllegalArgumentException("Invalid file download URL"));
            // The signed URL is neither returned to the model nor sent the Matrix credential.
            return http.downloadTo(url, output);
        });
    }
    private Mono<URI> endpoint(String path, Map<String, String> query) {
        return Mono.defer(environment).flatMap(env -> {
            String endpoint = env.get("AGENTCORE_TASK_SERVICE_ENDPOINT");
            if (endpoint == null) {
                endpoint = Json.text(env.getOrDefault("AGENTCORE_MATRIX_URL", env.get("AGENTTEAMS_MATRIX_URL")), "Matrix URL").replaceAll("/+$", "");
                if (!endpoint.endsWith("/agentteams-app")) endpoint += "/agentteams-app";
            }
            var url = new StringBuilder(io.agentcore.runtime.AgentConfig.httpUrl(endpoint).toString().replaceAll("/+$", "") + path);
            if (!query.isEmpty()) url.append('?').append(String.join("&", query.entrySet().stream()
                .map(e -> ControlPlane.encode(e.getKey()) + "=" + ControlPlane.encode(e.getValue())).toList()));
            return Mono.just(URI.create(url.toString()));
        });
    }
    /** Translate explicit service rejection without exposing raw response bodies to the model. */
    static Map<String, Object> errorResult(io.agentcore.AgentCoreException error) {
        String code = switch (error.status()) {
            case 401, 403 -> "TASK_UNAUTHORIZED";
            case 400, 422 -> "TASK_INVALID";
            case 404 -> "TASK_NOT_FOUND";
            case 409 -> "TASK_CONFLICT";
            case 413 -> "FILE_TOO_LARGE";
            default -> "TASK_UNAVAILABLE";
        };
        return Map.of("ok", false, "code", "COLLABORATION_" + code, "retryable", code.equals("TASK_UNAVAILABLE"),
            "message", error.summary());
    }
    private Mono<Map<String, String>> headers(TeamsProvider.Snapshot teams, String key) {
        if (teams.tokenEnv() == null) return Mono.error(new IllegalStateException("Collaboration identity is not configured"));
        Mono<String> token = matrixTokens == null ? Mono.defer(environment).map(current -> Json.text(current.get(teams.tokenEnv()), "Matrix token"))
            : Mono.defer(matrixTokens);
        return token.map(current -> {
                var headers = new java.util.LinkedHashMap<String, String>();
                headers.put("Authorization", "Bearer " + current);
                if (key != null) headers.put("Idempotency-Key", key);
                return headers;
            });
    }
    public static String id(String value) { return ControlPlane.encode(Json.text(value, "resource ID")); }
    public static String idempotencyKey(String operation, String target, String eventId, Map<String, Object> body) {
        try {
            String value = operation + "\0" + target + "\0" + eventId + "\0" + Json.write(new TreeMap<>(body));
            return "agentcore-" + java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
}

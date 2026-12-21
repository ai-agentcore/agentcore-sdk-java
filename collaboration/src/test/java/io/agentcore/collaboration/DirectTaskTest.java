package io.agentcore.collaboration;

import com.sun.net.httpserver.HttpServer;
import io.agentcore.Json;
import io.agentcore.tool.Tool;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.*;

class DirectTaskTest {
    private static final String USER = "@worker:server";
    private static final String TEAM = "[{name: alpha, membership: {role: worker}}]";
    private static final String CONFIG = """
        apiVersion: agentteams.io/v1alpha1
        kind: TeamsConfig
        metadata: {runtimeName: runtime}
        spec:
          self: {name: worker, runtimeName: runtime, matrixUserId: '@worker:server'}
          matrix: {tokenEnv: TOKEN}
          teams: %s
        """;
    private static final CollaborationContext LEGACY = new CollaborationContext("s", "alpha", "!room", "$event", "task");
    private static final CollaborationContext WORKSPACE = new CollaborationContext("s", null, "!room", "$event", "task", "workspace");
    private static final String DENIED = "COLLABORATION_TASK_UNAUTHORIZED";
    private static final String CONFLICT = "COLLABORATION_TASK_CONFLICT";
    private final Map<String, Object> task = new HashMap<>(Map.of("taskId", "t", "roomId", "!room",
        "executionMode", "direct", "assignedTo", Map.of("userId", USER), "status", "pending"));
    private record Request(String route, String key, String body) {}
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final Map<String, String> responses = new ConcurrentHashMap<>();
    private HttpServer server;
    private Collaboration worker;
    private Map<String, Tool> tools;
    @TempDir Path workspace;

    private static CollaborationContext parse(String fields) {
        String json = "{\"version\":1,\"roomId\":\"!room\",\"eventId\":\"$event\"," + fields + "}";
        return CollaborationContext.fromHeaders(Map.of("X-AgentCore-Session-ID", "s",
            "X-AgentCore-Collaboration-Context", Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8))));
    }

    @Test void legacyConstructorAndHeadersRequireExplicitWorkspaceScope() {
        String taskRoom = "\"roomKind\":\"task\",";
        assertEquals(LEGACY, parse(taskRoom + "\"teamId\":\"alpha\""));
        assertEquals(LEGACY, parse(taskRoom + "\"teamId\":\"alpha\",\"taskScope\":\"team\""));
        assertEquals(WORKSPACE, parse(taskRoom + "\"taskScope\":\"workspace\""));
        assertEquals(WORKSPACE, parse(taskRoom + "\"taskScope\":\"workspace\",\"teamId\":null"));
        assertNull(parse("\"roomKind\":\"dm\"").taskScope());
        assertNull(CollaborationContext.fromHeaders(Map.of()));
        assertFalse(WORKSPACE.toString().contains("!room"));
        assertNull(new TeamsProvider.Snapshot("r", "self", null, List.of()).selfMatrixUserId());
        for (String invalid : List.of("\"teamId\":null", "\"teamId\":\" \"", "\"taskScope\":\"team\"",
                "\"taskScope\":null,\"teamId\":\"alpha\"", "\"taskScope\":\"other\"", "\"taskScope\":\"workspace\",\"teamId\":3",
                "\"taskScope\":\"workspace\",\"teamId\":\"\"", "\"taskScope\":\"workspace\",\"teamId\":\"alpha\""))
            assertThrows(IllegalArgumentException.class, () -> parse(taskRoom + invalid));
        assertThrows(IllegalArgumentException.class, () -> parse("\"roomKind\":\"group\",\"taskScope\":\"team\""));
    }

    private void start(String config) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", e -> {
            String route = e.getRequestMethod() + " " + e.getRequestURI();
            requests.add(new Request(route, e.getRequestHeaders().getFirst("Idempotency-Key"),
                new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] body = responses.getOrDefault(route, route.equals("GET /v1/tasks/t") ? Json.write(task)
                : "{\"fileRef\":\"ref\"}").getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders("Bearer secret".equals(e.getRequestHeaders().getFirst("Authorization")) ? 200 : 401, body.length);
            e.getResponseBody().write(body);
            e.close();
        });
        server.start();
        worker = new Collaboration(new TeamsProvider(() -> Mono.just(config)),
            new TaskServiceClient(() -> Mono.just(Map.of("TOKEN", "secret", "AGENTCORE_TASK_SERVICE_ENDPOINT",
                "http://127.0.0.1:" + server.getAddress().getPort()))), workspace);
        tools = worker.tools().block().stream().collect(Collectors.toMap(Tool::name, t -> t));
        assertEquals(33, tools.size());
    }

    @AfterEach void close() throws Exception {
        if (server != null) server.stop(0);
        if (worker != null) worker.close();
    }

    private Map<String, Object> call(CollaborationContext context, String tool, Map<String, Object> args) {
        var metadata = context == null ? Map.<String, Object>of() : Map.<String, Object>of(CollaborationContext.KEY, context);
        return Json.object(tools.get("agentteams_" + tool).call(args, metadata).block(Duration.ofSeconds(5)));
    }

    private void write(CollaborationContext context, String tool, Map<String, Object> fields) {
        var args = new HashMap<>(fields);
        args.put("task_id", "t");
        assertEquals(true, call(context, tool, args).get("ok"), tool);
    }

    @Test void teamAndWorkspaceUseTheSameDirectContract() throws Exception {
        start(CONFIG.formatted(TEAM));
        assertTrue(worker.composePrompt("Assistant").contains("agentteams_start_task"));
        var skill = worker.skills().block().stream().filter(value -> value.name().equals("task-execution")).findFirst().orElseThrow();
        for (String marker : List.of("agentteams_get_subtask", "agentteams_get_task", "task_revision_required",
                "self.matrixUserId", "event_type=review_rejected", "content.resultId", "content.version", "eventId", "cursor"))
            assertTrue(skill.instruction().contains(marker), marker);
        Files.writeString(workspace.resolve("answer.txt"), "local-answer");
        for (var context : List.of(LEGACY, WORKSPACE)) {
            requests.clear();
            task.put("teamId", context.workspaceTask() ? null : "tm-123");
            task.put("status", "pending");
            write(context, "start_task", Map.of());
            write(context, "start_task", Map.of());
            task.put("status", "running");
            write(context, "report_task_progress", Map.of("content", Map.of("summary", "progress")));
            write(context, "block_task", Map.of("reason", "missing", "evidence", Map.of("field", "month")));
            write(context, "fail_task", Map.of("reason", "fatal"));
            write(context, "write_task_file", Map.of("path", "a.txt", "content", "inline-answer"));
            write(context, "write_task_file_from_path", Map.of("path", "b.txt", "local_path", "answer.txt"));
            write(context, "submit_task_result", Map.of("summary", "done", "file_refs", List.of("ref")));
            var writes = requests.stream().filter(r -> !r.route.startsWith("GET ")).toList();
            assertEquals(List.of("POST /v1/tasks/t/start", "POST /v1/tasks/t/start", "POST /v1/tasks/t/events",
                "POST /v1/tasks/t/block", "POST /v1/tasks/t/fail", "PUT /v1/tasks/t/files?path=a.txt",
                "PUT /v1/tasks/t/files?path=b.txt", "POST /v1/tasks/t/results"), writes.stream().map(Request::route).toList());
            assertEquals(writes.get(0).key, writes.get(1).key);
            for (Request r : writes) if (r.route.startsWith("POST ")) {
                assertTrue(r.key.startsWith("agentcore-"));
                assertEquals("$event", Json.read(r.body).get("relatedRoomMessageId"));
            }
            assertEquals("task_progressed", Json.read(writes.get(2).body).get("type"));
            assertEquals(Map.of("reason", "missing", "evidence", Map.of("field", "month")), Json.read(writes.get(3).body).get("content"));
            assertEquals(Map.of("reason", "fatal"), Json.read(writes.get(4).body).get("content"));
            assertTrue(writes.get(5).body.contains("inline-answer"));
            assertTrue(writes.get(6).body.contains("local-answer"));
            assertEquals(List.of("ref"), Json.read(writes.get(7).body).get("fileRefs"));
            assertEquals("COLLABORATION_ARGUMENT_INVALID", call(context, "write_task_file_from_path",
                Map.of("task_id", "t", "path", "x", "local_path", "../outside")).get("code"));
            assertEquals("COLLABORATION_ARGUMENT_INVALID", call(context, "submit_task_result",
                Map.of("task_id", "t", "file_refs", "bad", "summary", "done")).get("code"));
            assertEquals(8, requests.stream().filter(r -> !r.route.startsWith("GET ")).count());
        }
    }

    @Test void directProgressUsesStableKeysAndBodiesWithoutReorderingArrays() throws Exception {
        start(CONFIG.formatted(TEAM));
        task.put("status", "running");
        var counts = new LinkedHashMap<String, Object>();
        counts.put("done", 2);
        counts.put("total", 3);
        var reversed = new LinkedHashMap<String, Object>();
        reversed.put("total", 3);
        reversed.put("done", 2);
        for (var context : List.of(LEGACY, WORKSPACE)) {
            requests.clear();
            task.put("teamId", context.workspaceTask() ? null : "tm-123");
            for (var steps : List.of(List.of(counts, "next"), List.of(reversed, "next"),
                    List.of(Map.of("done", 3, "total", 3), "next"), List.of("next", counts))) {
                write(context, "report_task_progress", Map.of("content", Map.of("steps", steps)));
            }
            var posts = requests.stream().filter(r -> r.route.equals("POST /v1/tasks/t/events")).toList();
            assertEquals(4, posts.size());
            assertNotNull(posts.get(0).key);
            assertEquals(posts.get(0).key, posts.get(1).key);
            assertEquals(posts.get(0).body, posts.get(1).body);
            assertEquals(Map.of("steps", List.of(counts, "next")), Json.read(posts.get(0).body).get("content"));
            assertNotEquals(posts.get(0).key, posts.get(2).key);
            assertNotEquals(posts.get(0).key, posts.get(3).key);
        }
        assertEquals(List.of("total", "done"), List.copyOf(reversed.keySet()));
    }

    @Test void inlineTaskUploadRejectsRootPathWithoutSendingPut() throws Exception {
        start(CONFIG.formatted("[]"));
        task.put("status", "running");
        var result = call(WORKSPACE, "write_task_file", Map.of("task_id", "t", "path", "/", "content", "text"));
        assertEquals(false, result.get("ok"));
        assertEquals("COLLABORATION_ARGUMENT_INVALID", result.get("code"));
        assertEquals(false, result.get("retryable"));
        assertEquals(List.of("GET /v1/tasks/t"), requests.stream().map(Request::route).toList());
    }

    @Test void teamDirectRequiresTheConfiguredWorkerAndOwningTaskRoom() throws Exception {
        start(CONFIG.formatted("[{name: alpha, membership: {role: worker}}, {name: beta, membership: {role: leader}}]"));
        task.put("teamId", "tm-123");
        var args = Map.<String, Object>of("task_id", "t");
        var leader = new CollaborationContext("s", "beta", "!room", "$event", "task");
        var group = new CollaborationContext("s", "alpha", "!room", "$event", "group");
        assertEquals("COLLABORATION_ROLE_UNSUPPORTED", call(leader, "start_task", args).get("code"));
        assertEquals(DENIED, call(group, "start_task", args).get("code"));
        assertTrue(requests.isEmpty());
        task.put("assignedTo", Map.of("userId", "@worker:different"));
        assertEquals(DENIED, call(LEGACY, "start_task", args).get("code"));
        assertEquals(1, requests.size());
        assertEquals("GET /v1/tasks/t", requests.get(0).route);
    }

    @Test void workspaceWithNoTeamsReadsOnlyItsOwnTaskAndHandlesMissingBinding() throws Exception {
        start(CONFIG.formatted("[]"));
        var args = Map.<String, Object>of("task_id", "t");
        task.put("status", "completed");
        assertEquals(task, call(WORKSPACE, "get_task", args).get("data"));
        assertEquals(1, requests.size());
        for (String name : List.of("list_task_events", "list_results", "list_task_files"))
            assertEquals(true, call(WORKSPACE, name, args).get("ok"));
        assertEquals(CONFLICT, call(WORKSPACE, "start_task", args).get("code"));
        task.remove("roomId");
        var unavailable = call(WORKSPACE, "get_task", args);
        assertEquals("COLLABORATION_TASK_UNAVAILABLE", unavailable.get("code"));
        assertEquals(true, unavailable.get("retryable"));
        task.put("roomId", "!room");
        task.put("status", "pending");
        write(WORKSPACE, "start_task", Map.of());
    }

    @Test void historyListsAcceptArraysInTeamAndWorkspaceWithoutReplayingRequests() throws Exception {
        start(CONFIG.formatted(TEAM));
        var events = List.of(Map.of("type", "task_failed", "content", Map.of("reason", "MOCK_FAIL_1")),
            Map.of("type", "task_retried"), Map.of("type", "task_failed", "content", Map.of("reason", "MOCK_FAIL_2")),
            Map.of("type", "task_retried"));
        String history = "GET /v1/tasks/t/events?limit=50";
        String results = "GET /v1/tasks/t/results";
        responses.put(history, " \n" + Json.write(events));
        responses.put(results, "[]");
        for (var context : List.of(LEGACY, WORKSPACE)) {
            requests.clear();
            task.put("teamId", context.workspaceTask() ? null : "tm-123");
            assertEquals(Map.of("ok", true, "data", Map.of("items", events)),
                call(context, "list_task_events", Map.of("task_id", "t", "limit", 50)));
            assertEquals(Map.of("ok", true, "data", Map.of("items", List.of())),
                call(context, "list_results", Map.of("task_id", "t")));
            assertEquals(context.workspaceTask() ? List.of("GET /v1/tasks/t", history, "GET /v1/tasks/t", results)
                : List.of(history, results), requests.stream().map(Request::route).toList());
        }
    }

    @Test void teamSubtaskListsAndLegacyPageObjectsKeepTheirFields() throws Exception {
        start(CONFIG.formatted(TEAM));
        var subtasks = List.of(Map.of("subTaskId", "s", "taskId", "t"));
        responses.put("GET /v1/sub-tasks?taskId=t", Json.write(subtasks));
        assertEquals(Map.of("items", subtasks), call(LEGACY, "list_subtasks", Map.of("task_id", "t")).get("data"));
        var page = Map.of("items", List.of(Map.of("version", 1, "summary", "初稿")), "nextCursor", "next", "total", 2);
        responses.put("GET /v1/tasks/t/results?subTaskId=s", Json.write(page));
        assertEquals(page, call(LEGACY, "list_results", Map.of("task_id", "t", "subtask_id", "s")).get("data"));
        responses.put("GET /v1/tasks/t/results", "  ");
        assertEquals(Map.of(), call(LEGACY, "list_results", Map.of("task_id", "t")).get("data"));
    }

    @Test void historyRejectionKeepsTheRequestIdAndNeverLeaksTheBody() throws Exception {
        start(CONFIG.formatted("[]"));
        server.createContext("/v1/tasks/t/events", e -> {
            byte[] body = "{\"code\":\"Denied\",\"message\":\"PRIVATE\"}".getBytes(StandardCharsets.UTF_8);
            e.getResponseHeaders().set("X-Acs-Request-Id", "req-history");
            e.getResponseHeaders().set("Content-Type", "application/json");
            e.sendResponseHeaders(403, body.length);
            e.getResponseBody().write(body);
            e.close();
        });
        var result = call(WORKSPACE, "list_task_events", Map.of("task_id", "t"));
        assertEquals(false, result.get("ok"));
        assertEquals(DENIED, result.get("code"));
        assertEquals(false, result.get("retryable"));
        assertTrue(result.get("message").toString().contains("req-history"));
        assertFalse(result.toString().contains("PRIVATE"));
    }

    @Test void malformedHistoryIsNeverReportedAsEmptyAndNonListOperationsStayStrict() throws Exception {
        start(CONFIG.formatted(TEAM));
        var args = Map.<String, Object>of("task_id", "t");
        for (String invalid : List.of("[\"PRIVATE\"", "null", "true", "\"PRIVATE\"", "[] {}")) {
            responses.put("GET /v1/tasks/t/events", invalid);
            var error = assertThrows(IllegalArgumentException.class, () -> call(LEGACY, "list_task_events", args));
            assertFalse(error.getMessage().contains("PRIVATE"));
        }
        responses.put("GET /v1/tasks/t", "[]");
        assertThrows(IllegalArgumentException.class, () -> call(LEGACY, "get_task", args));
        responses.remove("GET /v1/tasks/t");
        responses.put("POST /v1/tasks/t/results", "[]");
        task.put("status", "running");
        assertThrows(IllegalArgumentException.class, () -> call(WORKSPACE, "submit_task_result",
            Map.of("task_id", "t", "summary", "done")));
        assertEquals(1, requests.stream().filter(r -> r.route.startsWith("POST ")).count());
    }

    @Test void workspaceNeverInheritsTeamMembershipOrRoomFileAccess() throws Exception {
        start(CONFIG.formatted(TEAM));
        var identities = reactor.core.publisher.Flux.just(LEGACY, WORKSPACE)
            .flatMapSequential(c -> tools.get("agentteams_get_team_context").call(Map.of(), Map.of(CollaborationContext.KEY, c)))
            .map(value -> Json.object(Json.object(value).get("data"))).collectList().block();
        assertEquals(1, ((List<?>) identities.get(0).get("teams")).size());
        assertEquals(List.of(), identities.get(1).get("teams"));
        assertEquals(USER, Json.object(identities.get(1).get("self")).get("matrixUserId"));
        for (String name : List.of("list_tasks", "list_subtasks", "ack_subtask", "get_subtask", "list_subtask_files",
                "list_results", "list_task_events", "filesync_list", "send_room_file", "download_room_file"))
            assertEquals(DENIED, call(WORKSPACE, name, Map.of("task_id", "t", "subtask_id", "s")).get("code"));
        assertTrue(requests.isEmpty());
    }

    @Test void noMatrixIdentityCannotUseWorkspace() throws Exception {
        start(CONFIG.formatted(TEAM).replace("matrix: {tokenEnv: TOKEN}", ""));
        assertEquals(DENIED, call(WORKSPACE, "get_task", Map.of("task_id", "t")).get("code"));
        assertTrue(requests.isEmpty());
    }

    @Test void staleNotificationsAndMismatchedAssignmentsCannotWrite() throws Exception {
        start(CONFIG.formatted(TEAM));
        var args = Map.<String, Object>of("task_id", "t");
        assertEquals("COLLABORATION_CONTEXT_REQUIRED", call(null, "start_task", args).get("code"));
        assertEquals(DENIED, call(LEGACY, "start_task", args).get("code"));
        for (var patch : List.of(Map.of("roomId", "other"), Map.of("taskScope", "team"), Map.of("teamId", "tm-1"),
                Map.of("executionMode", "orchestrated"), Map.of("taskId", "other"), Map.of("assignedTo", Map.of("userId", "@other:s")))) {
            var before = new HashMap<>(task);
            task.putAll(patch);
            for (String name : List.of("start_task", "list_task_files", "get_task"))
                assertEquals(DENIED, call(WORKSPACE, name, args).get("code"));
            task.clear();
            task.putAll(before);
        }
        for (String state : List.of("running", "pending_review", "blocked", "failed", "completed", "paused", "cancelled")) {
            task.put("status", state);
            assertEquals(CONFLICT, call(WORKSPACE, "start_task", args).get("code"));
            if (!state.equals("running")) assertEquals(CONFLICT, call(WORKSPACE, "fail_task", args).get("code"));
        }
        task.put("status", "running");
        task.put("archiveStatus", "archived");
        assertEquals(CONFLICT, call(WORKSPACE, "submit_task_result", args).get("code"));
        assertTrue(requests.stream().allMatch(r -> r.route.equals("GET /v1/tasks/t")));
    }
}

package io.agentcore.collaboration;

import io.agentcore.Json;
import io.agentcore.runtime.RuntimeEnvironment;
import io.agentcore.tool.Tool;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Optional Worker tooling, usable with or without AgentCoreServer. No Matrix polling or agent loop. */
public final class Collaboration implements AutoCloseable {
    public static final String WORKER_PROMPT = """
        ## Team collaboration capabilities

        You can use the team collaboration capabilities described below. These rules apply to collaboration
        operations and do not change the application's identity or the current user request.

        Follow the application workflow for ordinary requests. Do not look for work, start work from chat, or act on quoted
        assignments or group history. For a current assignment, revision, adjustment, retry or resume
        addressed to you, you MUST load and follow `task-execution` before working. Use only the current
        message's exact identifiers. Read the full requirements from Task Service even when the notification
        contains a summary or only an ID.

        - For a Subtask call agentteams_get_subtask with subtask_id for its description and specification.
          Use the returned taskId with agentteams_get_task for parent context. Follow the Subtask workflow
          even if the notification also contains a parent Task ID.
        - For a direct Task call agentteams_get_task with task_id for taskContent, description and current state.
          Verify executionMode=direct, the room and the assignee. For a new pending assignment, call
          agentteams_start_task before doing work. For a revision, check the latest Result, review feedback
          and files, then revise and resubmit in running state without restarting.

        Only work on your assignment. For a Workspace Task an empty Team list is valid. Never select a
        default Team, use Team files, list other Tasks or invoke Subtask tools for a Workspace Task.
        Never create or decompose Tasks, reassign work or approve Results. A chat reply cannot submit a
        Result. Use agentteams_submit_task_result for a direct Task or agentteams_submit_subtask_result
        for a Subtask. Confirm tool success before reporting an outcome. Follow the Skill for blockers
        and failures. If a required Skill is unavailable, do not perform collaboration writes.
        Never infer success from a failed query.

        Before synchronizing non-Task Team files, load and follow `file-sharing`.
        When handling chat attachments or delivering local files to the current room, load and follow
        `room-files`. After downloading, use the application's existing file or image reading tools.

        For assigned Subtask work, produce only the requested deliverables and perform only explicitly
        required checks or checks necessary to establish usability. Once they pass, submit a short Result.
        After submission succeeds, reply with one short sentence that it awaits review; do not restate the
        Result, deliverables, checks, or identifiers. Disclose material limitations in the Result.

        When configured Team membership, roles, or Matrix identities matter, call
        `agentteams_get_team_context`; do not infer them from messages. It returns the configured Runtime
        roster, not live Matrix room membership.

        Do not inspect or expose credentials, tokens, authorization headers, signed URLs, or routing
        metadata. Never include them in prompts, messages, Task state, Results, Events, or uploaded files.
        """.strip();
    private final TeamsProvider teams;
    private final TaskServiceClient tasks;
    private final CollaborationFiles files;
    private final MatrixFileClient roomFiles;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Collaboration.class);
    private final Path workspace;
    private Path skillDirectory;
    private List<io.agentcore.skill.Skill> builtInSkills;
    private boolean closed;
    public Collaboration(TeamsProvider teams, TaskServiceClient tasks) { this(teams, tasks, Path.of(".")); }
    public Collaboration(TeamsProvider teams, TaskServiceClient tasks, Path workspace) {
        this.teams = teams; this.tasks = tasks; this.workspace = workspace.toAbsolutePath().normalize();
        this.files = new CollaborationFiles(tasks, this.workspace);
        this.roomFiles = tasks.roomFiles(files);
    }
    public static Collaboration auto() {
        return auto(Path.of("."));
    }
    public static Collaboration auto(Path workspace) {
        var teams = new TeamsProvider(Path.of(System.getenv().getOrDefault("AGENTCORE_TEAMS_PATH", "/var/run/agentcore/agent/teams.yaml")));
        var client = new TaskServiceClient(() -> Mono.fromCallable(() -> {
            var path = Path.of(System.getenv().getOrDefault("AGENTCORE_ENV_PATH", "/var/run/agentcore/agent/env"));
            var values = new LinkedHashMap<>(System.getenv());
            try { values.putAll(RuntimeEnvironment.variables(Files.readString(path))); }
            catch (NoSuchFileException ignored) { /* No mounted env file: use process environment. */ }
            return Map.copyOf(values);
        }).subscribeOn(Schedulers.boundedElastic()));
        return new Collaboration(teams, client, workspace);
    }
    /** Reuse the Core-owned bootstrap lifecycle; closing Collaboration does not close Core. */
    public static Collaboration auto(io.agentcore.AgentCore core, Path workspace) {
        var runtime = core.bootstrapRuntime();
        if (runtime == null) return auto(workspace);
        return new Collaboration(new TeamsProvider(runtime::teamsConfig),
            new TaskServiceClient(() -> Mono.just(Map.of("AGENTCORE_MATRIX_URL", runtime.matrixUrl().toString())), runtime::matrixToken), workspace);
    }
    /** Append collaboration instructions without replacing the application's identity or querying team state. */
    public String composePrompt(String userPrompt) {
        String collaborationPrompt = WORKER_PROMPT + "\n\n## Collaboration Workspace\n\n"
            + "The local collaboration workspace is `" + workspace + "`. Pass `local_path` and "
            + "`output_path` relative to this directory unless an absolute path is already known. "
            + "Before uploading an artifact created elsewhere, stage it in this workspace using "
            + "only filesystem capabilities already provided by the application.";
        return userPrompt.isBlank() ? collaborationPrompt : userPrompt.stripTrailing() + "\n\n" + collaborationPrompt;
    }
    /** Reusable tools; request context and team membership are resolved at invocation time. */
    public Mono<List<Tool>> tools() {
        return Mono.fromSupplier(() -> {
            checkOpen();
            var result = new ArrayList<Tool>();
            add(result, "get_team_context", Map.of(), List.of(), Mode.IDENTITY,
                (s, args, context) -> Mono.just(identity(s, context)));
            add(result, "list_tasks", paging(fields("status", "team_id", "assigned_to", "search", "cursor")), List.of(), Mode.TEAM,
                (s, args, context) -> tasks.request(s, "GET", "/v1/tasks", query(args, Map.of("status", "status", "team_id", "teamId", "assigned_to", "assignedTo", "search", "search", "cursor", "cursor", "limit", "limit")), null, null));
            add(result, "list_subtasks", fields("task_id", "status", "assigned_to"), List.of(), Mode.TEAM,
                (s, args, context) -> tasks.request(s, "GET", "/v1/sub-tasks", query(args, Map.of("task_id", "taskId", "status", "status", "assigned_to", "assignedTo")), null, null));
            add(result, "get_task", fields("task_id"), List.of("task_id"), Mode.TASK_READ,
                (s, args, context) -> tasks.getTask(s, taskId(args)));
            addDirectTools(result);
            add(result, "get_subtask", fields("subtask_id"), List.of("subtask_id"), Mode.TEAM,
                (s, args, context) -> tasks.request(s, "GET", "/v1/sub-tasks/" + id(args, "subtask_id"), Map.of(), null, null));
            for (String operation : List.of("ack", "heartbeat", "block")) {
                var parameters = fields("subtask_id"); if (operation.equals("block")) { parameters.put("reason", Map.of("type", "string")); parameters.put("evidence", Map.of("type", "object")); }
                add(result, operation + "_subtask", parameters, operation.equals("block") ? List.of("subtask_id", "reason") : List.of("subtask_id"), Mode.SUBTASK_WRITE,
                    (s, args, context) -> {
                        var body = new LinkedHashMap<String, Object>();
                        if (!operation.equals("heartbeat")) body.put("relatedRoomMessageId", context.eventId());
                        if (operation.equals("block")) body.put("reason", Json.text(args.get("reason"), "reason"));
                        if (operation.equals("block") && args.get("evidence") != null) body.put("evidence", Json.object(args.get("evidence")));
                        String id = id(args, "subtask_id");
                        return tasks.request(s, "POST", "/v1/sub-tasks/" + id + "/" + operation, Map.of(), body,
                            operation.equals("heartbeat") ? null : TaskServiceClient.idempotencyKey(operation, id, context.eventId(), body));
                    });
            }
            var submission = fields("subtask_id", "summary"); submission.put("file_refs", Map.of("type", "array", "items", Map.of("type", "string")));
            add(result, "submit_subtask_result", submission, List.of("subtask_id", "summary"), Mode.SUBTASK_WRITE, (s, args, context) -> {
                var body = Map.<String, Object>of("summary", Json.text(args.get("summary"), "summary"), "fileRefs", args.getOrDefault("file_refs", List.of()), "relatedRoomMessageId", context.eventId());
                String id = id(args, "subtask_id");
                return tasks.request(s, "POST", "/v1/sub-tasks/" + id + "/results", Map.of(), body, TaskServiceClient.idempotencyKey("result", id, context.eventId(), body));
            });
            var progress = fields("subtask_id"); progress.put("content", Map.of("type", "object"));
            add(result, "report_subtask_progress", progress, List.of("subtask_id", "content"), Mode.SUBTASK_WRITE, (s, args, context) ->
                tasks.request(s, "POST", "/v1/sub-tasks/" + id(args, "subtask_id") + "/progress", Map.of(),
                    Map.of("content", Json.object(args.get("content")), "relatedRoomMessageId", context.eventId()), null));
            for (String target : List.of("task", "subtask")) {
                String key = target + "_id";
                Mode readMode = target.equals("task") ? Mode.TASK_READ : Mode.TEAM;
                String root = "/v1/" + (target.equals("task") ? "tasks" : "sub-tasks") + "/";
                add(result, "list_" + target + "_files", paging(fields(key, "prefix", "cursor")), List.of(key), readMode,
                    (s, args, context) -> tasks.request(s, "GET", root + id(args, key) + "/files", query(args, Map.of("prefix", "prefix", "cursor", "cursor", "limit", "limit")), null, null));
                add(result, "read_" + target + "_file", fields(key, "file_ref"), List.of(key, "file_ref"), readMode,
                    (s, args, context) -> files.read(s, root + id(args, key) + "/files", Json.text(args.get("file_ref"), "file_ref")));
                var parameters = fields(key, "file_ref", "output_path"); parameters.put("overwrite", Map.of("type", "boolean"));
                add(result, "download_" + target + "_file", parameters, List.of(key, "file_ref", "output_path"), readMode,
                    (s, args, context) -> files.download(s, root + id(args, key) + "/files", args));
            }
            var inline = fields("subtask_id", "path", "content", "content_type"); inline.put("encoding", Map.of("type", "string", "enum", List.of("utf-8", "base64")));
            add(result, "write_subtask_file", inline, List.of("subtask_id", "path", "content"), Mode.SUBTASK_WRITE, (s, args, context) -> files.upload(s, args, false));
            add(result, "write_subtask_file_from_path", fields("subtask_id", "path", "local_path", "content_type"), List.of("subtask_id", "path", "local_path"), Mode.SUBTASK_WRITE,
                (s, args, context) -> files.upload(s, args, true));
            add(result, "list_results", fields("task_id", "subtask_id"), List.of("task_id"), Mode.TASK_READ,
                (s, args, context) -> tasks.request(s, "GET", "/v1/tasks/" + id(args, "task_id") + "/results", query(args, Map.of("subtask_id", "subTaskId")), null, null));
            add(result, "list_task_events", paging(fields("task_id", "subtask_id", "event_type", "cursor")), List.of("task_id"), Mode.TASK_READ,
                (s, args, context) -> tasks.request(s, "GET", "/v1/tasks/" + id(args, "task_id") + "/events", query(args, Map.of("subtask_id", "subTaskId", "event_type", "type", "cursor", "cursor", "limit", "limit")), null, null));
            for (String operation : List.of("push", "pull", "list", "stat")) {
                var parameters = fields("path"); boolean transfer = operation.equals("push") || operation.equals("pull");
                if (transfer) parameters.put("local_path", Map.of("type", "string"));
                if (operation.equals("pull")) parameters.put("overwrite", Map.of("type", "boolean"));
                if (operation.equals("list")) { parameters.put("cursor", Map.of("type", "string")); paging(parameters); }
                add(result, "filesync_" + operation, parameters, transfer ? List.of("path", "local_path") : List.of("path"), Mode.TEAM,
                    (s, args, context) -> files.sync(s, team(s, context), operation, args));
            }
            addRoomTool(result, "download_room_file", "Download an attachment by exact event_id into the workspace. Use existing reading tools to inspect it.",
                fields("event_id"), List.of("event_id"),
                (s, args, context) -> roomFiles.download(s, context, Json.text(args.get("event_id"), "event_id")));
            addRoomTool(result, "send_room_file", "Send a workspace file or image to the current chat. Report delivery only after success.",
                fields("local_path", "caption"), List.of("local_path"),
                (s, args, context) -> roomFiles.send(s, context, Json.text(args.get("local_path"), "local_path"),
                    args.get("caption") == null ? null : Json.text(args.get("caption"), "caption")));
            return List.copyOf(result);
        });
    }
    private enum Mode { IDENTITY, TEAM, TASK_READ, TASK_WRITE, SUBTASK_WRITE }

    private static Map<String, Object> identity(TeamsProvider.Snapshot snapshot, CollaborationContext context) {
        var self = new LinkedHashMap<String, Object>();
        self.put("name", snapshot.selfName());
        self.put("runtimeName", snapshot.runtimeName());
        if (snapshot.selfMatrixUserId() != null) self.put("matrixUserId", snapshot.selfMatrixUserId());
        return Map.of("self", self, "teams", context != null && context.workspaceTask() ? List.of() : snapshot.teams());
    }

    private void addDirectTools(List<Tool> tools) {
        add(tools, "start_task", fields("task_id"), List.of("task_id"), Mode.TASK_WRITE,
            (s, args, c) -> tasks.startTask(s, taskId(args), c.eventId()));
        var progress = fields("task_id");
        progress.put("content", Map.of("type", "object"));
        add(tools, "report_task_progress", progress, List.of("task_id", "content"), Mode.TASK_WRITE,
            (s, args, c) -> tasks.reportTaskProgress(s, taskId(args), Json.object(args.get("content")), c.eventId()));
        var reason = fields("task_id", "reason");
        reason.put("evidence", Map.of("type", "object"));
        add(tools, "block_task", reason, List.of("task_id", "reason"), Mode.TASK_WRITE,
            (s, args, c) -> tasks.blockTask(s, taskId(args), Json.text(args.get("reason"), "reason"), c.eventId(), evidence(args)));
        add(tools, "fail_task", reason, List.of("task_id", "reason"), Mode.TASK_WRITE,
            (s, args, c) -> tasks.failTask(s, taskId(args), Json.text(args.get("reason"), "reason"), c.eventId(), evidence(args)));
        var submission = fields("task_id", "summary");
        submission.put("file_refs", Map.of("type", "array", "items", Map.of("type", "string")));
        add(tools, "submit_task_result", submission, List.of("task_id", "summary"), Mode.TASK_WRITE,
            (s, args, c) -> tasks.submitTaskResult(s, taskId(args), Json.text(args.get("summary"), "summary"), fileRefs(args), c.eventId()));
        var inline = fields("task_id", "path", "content", "content_type");
        inline.put("encoding", Map.of("type", "string", "enum", List.of("utf-8", "base64")));
        add(tools, "write_task_file", inline, List.of("task_id", "path", "content"), Mode.TASK_WRITE,
            (s, args, c) -> files.uploadTask(s, args, false));
        add(tools, "write_task_file_from_path", fields("task_id", "path", "local_path", "content_type"),
            List.of("task_id", "path", "local_path"), Mode.TASK_WRITE, (s, args, c) -> files.uploadTask(s, args, true));
    }
    private static String taskId(Map<String, Object> args) { return Json.text(args.get("task_id"), "task_id"); }
    private static Map<String, Object> evidence(Map<String, Object> args) {
        return args.get("evidence") == null ? null : Json.object(args.get("evidence"));
    }
    private static List<String> fileRefs(Map<String, Object> args) {
        if (!(args.getOrDefault("file_refs", List.of()) instanceof List<?> refs))
            throw new IllegalArgumentException("file_refs must be a list");
        return refs.stream().map(ref -> Json.text(ref, "file_ref")).toList();
    }

    private void addRoomTool(List<Tool> tools, String name, String description, Map<String, Object> properties,
            List<String> required, CollaborationCall call) {
        tools.add(new Tool("agentteams_" + name, description,
            Map.of("type", "object", "properties", properties, "required", required, "additionalProperties", false),
            (args, metadata) -> Mono.defer(() -> {
                checkOpen();
                var context = (CollaborationContext) metadata.get(CollaborationContext.KEY);
                if (context == null) return Mono.error(new MatrixFileClient.Failure(
                    "CONTEXT_REQUIRED", "A current Matrix room context is required.", false));
                if (context.workspaceTask()) return Mono.error(new MatrixFileClient.Failure(
                    "TASK_UNAUTHORIZED", "Use Task files in a Workspace Task Room.", false));
                long started = System.nanoTime();
                LOG.info("agentcore.room_file.started operation={} roomId={} requestEventId={} attachmentEventId={}",
                    name, context.roomId(), context.eventId(), args.get("event_id"));
                // Room membership is checked by Matrix, not Task Service or Team role checks.
                return teams.snapshot().switchIfEmpty(Mono.error(new MatrixFileClient.Failure(
                    "DISABLED", "Collaboration identity is unavailable.", false)))
                    .flatMap(snapshot -> call.apply(snapshot, args, context))
                    .doOnSuccess(data -> LOG.info("agentcore.room_file.completed operation={} roomId={} requestEventId={} eventId={} bytes={} durationMs={}",
                        name, context.roomId(), context.eventId(), data.get("event_id"), data.get("size"),
                        (System.nanoTime() - started) / 1_000_000))
                    .doOnError(error -> LOG.warn("agentcore.room_file.failed operation={} roomId={} requestEventId={} code={} durationMs={}",
                        name, context.roomId(), context.eventId(),
                        error instanceof MatrixFileClient.Failure failure ? failure.code : "COLLABORATION_ARGUMENT_INVALID",
                        (System.nanoTime() - started) / 1_000_000))
                    .map(data -> (Object) Map.of("ok", true, "data", data));
            }).onErrorResume(MatrixFileClient.Failure.class, error -> Mono.just(Map.of(
                "ok", false, "code", error.code, "retryable", error.retryable, "message", error.getMessage())))
                .onErrorResume(error -> error instanceof IllegalArgumentException || error instanceof java.nio.file.FileSystemException,
                    error -> Mono.just(Map.of("ok", false, "code", "COLLABORATION_ARGUMENT_INVALID", "retryable", false,
                        "message", "Check the attachment event_id and workspace file arguments.")))));
    }
    private void add(List<Tool> tools, String name, Map<String, Object> properties, List<String> required,
            Mode mode, CollaborationCall call) {
        String description = switch (name) {
            case "start_task" -> "Start your pending direct Task before doing work.";
            case "report_task_progress" -> "Record meaningful progress on your running direct Task.";
            case "block_task" -> "Block your running direct Task when input or a decision is missing.";
            case "fail_task" -> "Report an unrecoverable execution failure of your running direct Task.";
            case "submit_task_result" -> "Submit the answer and exact Task fileRefs for your running direct Task.";
            case "write_task_file" -> "Upload UTF-8 or base64 content to your running direct Task.";
            case "write_task_file_from_path" -> "Upload a workspace file to your running direct Task.";
            default -> name.replace('_', ' ') + " using authoritative Task Service state";
        };
        tools.add(new Tool("agentteams_" + name, description,
            Map.of("type", "object", "properties", properties, "required", required, "additionalProperties", false), (args, metadata) -> {
                var context = (CollaborationContext) metadata.get(CollaborationContext.KEY);
                return Mono.defer(() -> { checkOpen(); return teams.snapshot(); })
                    .switchIfEmpty(Mono.error(new ToolFailure("COLLABORATION_DISABLED", "Collaboration identity is unavailable")))
                    .flatMap(snapshot -> authorize(snapshot, context, mode, name, args, call))
                    .map(data -> (Object) Map.of("ok", true, "data", data))
                    .onErrorResume(ToolFailure.class, error -> Mono.just(Map.of(
                        "ok", false, "code", error.code, "retryable", error.code.equals("COLLABORATION_TASK_UNAVAILABLE"), "message", error.getMessage())))
                    .onErrorResume(io.agentcore.AgentCoreException.class, error ->
                        error.operation().startsWith("Task Service") ? Mono.just(TaskServiceClient.errorResult(error)) : Mono.error(error));
            }));
    }
    private Mono<Map<String, Object>> authorize(TeamsProvider.Snapshot snapshot, CollaborationContext context,
            Mode mode, String name, Map<String, Object> args, CollaborationCall call) {
        boolean workspaceTask = context != null && context.workspaceTask();
        if (workspaceTask) {
            if (snapshot.selfMatrixUserId() == null || snapshot.tokenEnv() == null)
                throw denied("Workspace Tasks require a Matrix identity");
            if (mode == Mode.IDENTITY) return call.apply(snapshot, args, context);
            if ((mode != Mode.TASK_READ && mode != Mode.TASK_WRITE) || args.get("subtask_id") != null)
                throw denied("Only the assigned Workspace Task is available in this room");
        } else {
            String teamId = context == null ? null : context.teamId();
            if (!snapshot.workerIn(teamId)) {
                boolean member = snapshot.teams().stream().anyMatch(team -> teamId == null || teamId.equals(team.get("name")));
                throw new ToolFailure(member ? "COLLABORATION_ROLE_UNSUPPORTED" : "COLLABORATION_TEAM_UNAVAILABLE",
                    member ? "The current Agent is not a Worker in this Team" : "Team membership is unavailable");
            }
            // Team queries also read parent Tasks and dependencies of legacy Subtasks.
            if (mode != Mode.TASK_WRITE && mode != Mode.SUBTASK_WRITE) return call.apply(snapshot, args, context);
        }
        if (context == null) throw new ToolFailure("COLLABORATION_CONTEXT_REQUIRED", "This operation requires a Task Room");
        if (!"task".equals(context.roomKind())) throw denied("This operation requires a Task Room");
        if (mode == Mode.SUBTASK_WRITE) {
            return tasks.request(snapshot, "GET", "/v1/sub-tasks/" + id(args, "subtask_id"), Map.of(), null, null)
                .flatMap(subtask -> tasks.getTask(snapshot, Json.text(subtask.get("taskId"), "taskId")))
                .flatMap(task -> {
                    if (!context.roomId().equals(task.get("roomId"))) throw denied("The Subtask belongs to another Task Room");
                    return call.apply(snapshot, args, context);
                });
        }
        if (!(args.get("task_id") instanceof String taskId) || taskId.isBlank()) throw invalidArguments();
        return tasks.getTask(snapshot, taskId).flatMap(task -> {
            requireDirectAssignment(task, taskId, snapshot, context);
            if (mode == Mode.TASK_WRITE) {
                String expected = name.equals("start_task") ? "pending" : "running";
                if (!expected.equals(task.get("status")) || (task.get("archiveStatus") != null && !"none".equals(task.get("archiveStatus"))))
                    throw new ToolFailure("COLLABORATION_TASK_CONFLICT", "Reload the Task. Expected an unarchived " + expected + " Task.");
            }
            if (name.equals("get_task")) return Mono.just(task);
            if (mode == Mode.TASK_WRITE) {
                try { return call.apply(snapshot, args, context); }
                catch (IllegalArgumentException error) { throw invalidArguments(); }
            }
            return call.apply(snapshot, args, context);
        });
    }

    private static void requireDirectAssignment(Map<String, Object> task, String taskId, TeamsProvider.Snapshot snapshot,
            CollaborationContext context) {
        // The header uses a Team name. Task Service may return a tm-* identifier instead.
        boolean scopeMatches = context.workspaceTask() ? task.get("teamId") == null
            : task.get("teamId") instanceof String team && !team.isBlank();
        if (!scopeMatches || (task.containsKey("taskScope") && !context.taskScope().equals(task.get("taskScope")))
                || !taskId.equals(task.get("taskId")) || !"direct".equals(task.get("executionMode"))
                || !(task.get("assignedTo") instanceof Map<?, ?> assignee) || snapshot.selfMatrixUserId() == null
                || !snapshot.selfMatrixUserId().equals(assignee.get("userId")))
            throw denied("The direct Task must match your assignment and room scope");
        if (context.workspaceTask() && task.get("roomId") == null)
            throw new ToolFailure("COLLABORATION_TASK_UNAVAILABLE", "Task Room binding is not ready");
        if (!context.roomId().equals(task.get("roomId"))) throw denied("The Task belongs to another Task Room");
    }
    static RuntimeException invalidArguments() {
        return new ToolFailure("COLLABORATION_ARGUMENT_INVALID", "Check direct Task arguments and workspace paths.");
    }
    private static ToolFailure denied(String message) {
        return new ToolFailure("COLLABORATION_TASK_UNAUTHORIZED", message);
    }

    /** Expected collaboration precondition failures, not programming or infrastructure errors. */
    private static final class ToolFailure extends RuntimeException {
        private final String code;
        private ToolFailure(String code, String message) { super(message); this.code = code; }
    }
    @FunctionalInterface
    private interface CollaborationCall {
        Mono<Map<String, Object>> apply(TeamsProvider.Snapshot snapshot, Map<String, Object> arguments, CollaborationContext context);
    }
    private static LinkedHashMap<String, Object> fields(String... names) {
        var result = new LinkedHashMap<String, Object>(); for (String name : names) result.put(name, Map.of("type", "string")); return result;
    }
    private static String id(Map<String, Object> args, String key) { return TaskServiceClient.id(Json.text(args.get(key), key)); }
    private static Map<String, String> query(Map<String, Object> args, Map<String, String> keys) {
        var result = new LinkedHashMap<String, String>(); keys.forEach((from, to) -> { if (args.get(from) != null) result.put(to, String.valueOf(args.get(from))); }); return result;
    }
    private static LinkedHashMap<String, Object> paging(LinkedHashMap<String, Object> fields) {
        fields.put("limit", Map.of("type", "integer", "minimum", 1, "maximum", 100)); return fields;
    }
    private static String team(TeamsProvider.Snapshot snapshot, CollaborationContext context) {
        if (context == null) throw new ToolFailure("COLLABORATION_CONTEXT_REQUIRED", "Team file operations require a collaboration request context");
        if (context.teamId() != null) return context.teamId();
        var workers = snapshot.teams().stream().filter(t -> "worker".equals(Json.object(t.get("membership")).get("role"))).toList();
        if (workers.size() != 1) throw new ToolFailure("COLLABORATION_CONTEXT_REQUIRED", "Cannot select a unique Team");
        return Json.text(workers.get(0).get("name"), "team.name");
    }
    public Mono<List<io.agentcore.skill.Skill>> skills() {
        return Mono.fromCallable(this::loadSkills).subscribeOn(Schedulers.boundedElastic());
    }
    private synchronized List<io.agentcore.skill.Skill> loadSkills() throws java.io.IOException {
        checkOpen();
        if (builtInSkills != null) return builtInSkills;
        if (skillDirectory == null) skillDirectory = Files.createTempDirectory("agentcore-worker-skills-");
        var result = new ArrayList<io.agentcore.skill.Skill>();
        for (String name : List.of("task-execution", "file-sharing", "room-files")) {
            Path root = Files.createDirectories(skillDirectory.resolve(name));
            try (var input = Collaboration.class.getResourceAsStream("/worker-skills/" + name + "/SKILL.md")) {
                if (input == null) throw new java.io.IOException("Missing packaged Worker Skill: " + name);
                Files.copy(input, root.resolve("SKILL.md"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            result.add(io.agentcore.skill.Skill.local(name, root));
        }
        builtInSkills = List.copyOf(result); return builtInSkills;
    }
    private synchronized void checkOpen() { if (closed) throw new IllegalStateException("Collaboration client is closed"); }
    @Override public synchronized void close() throws java.io.IOException {
        closed = true;
        if (skillDirectory != null) try (var paths = Files.walk(skillDirectory)) {
            for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
        skillDirectory = null; builtInSkills = null;
    }
}

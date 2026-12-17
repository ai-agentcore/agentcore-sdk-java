package io.agentcore.collaboration;

import io.agentcore.Json;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/** Request-local routing metadata. This is not an authentication mechanism. */
public record CollaborationContext(String sessionId, String teamId, String roomId, String eventId, String roomKind,
                                   String taskScope) {
    /** Key used in the framework's native per-invocation context. Never a tool argument. */
    public static final String KEY = "agentcore.collaboration.context";

    /** Existing integrations supply five arguments and a Team for Task Rooms. */
    public CollaborationContext(String sessionId, String teamId, String roomId, String eventId, String roomKind) {
        this(sessionId, teamId, roomId, eventId, roomKind, null);
    }

    public CollaborationContext {
        if ("task".equals(roomKind)) {
            if (taskScope == null) taskScope = "team";
            if ("team".equals(taskScope)) Json.text(teamId, "teamId");
            else if (!"workspace".equals(taskScope) || teamId != null)
                throw new IllegalArgumentException("Inconsistent Task scope and Team");
        } else if (taskScope != null) throw new IllegalArgumentException("Task scope requires a Task Room");
    }

    public static CollaborationContext fromHeaders(Map<String, String> headers) {
        String encoded = headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("x-agentcore-collaboration-context"))
            .map(Map.Entry::getValue).findFirst().orElse(null);
        if (encoded == null) return null;
        try {
            if (encoded.length() > 8192) throw new IllegalArgumentException();
            var bytes = Base64.getDecoder().decode(encoded.replace('-', '+').replace('_', '/'));
            var value = Json.read(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
            if (value == null || !(value.get("version") instanceof Number n) || n.doubleValue() != 1) throw new IllegalArgumentException();
            String kind = field(value, "roomKind");
            if (!java.util.List.of("dm", "group", "task").contains(kind)) throw new IllegalArgumentException();
            String team = value.get("teamId") == null ? null : field(value, "teamId");
            String scope = value.containsKey("taskScope") ? Json.text(value.get("taskScope"), "taskScope") : null;
            String session = headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("x-agentcore-session-id")).map(Map.Entry::getValue).findFirst().orElse(null);
            return new CollaborationContext(session, team, field(value, "roomId"), field(value, "eventId"), kind, scope);
        } catch (IllegalArgumentException | CharacterCodingException error) {
            throw new IllegalArgumentException("Invalid collaboration context header");
        }
    }

    private static String field(Map<String, Object> value, String key) {
        String text = Json.text(value.get(key), key);
        if (text.length() > 1024) throw new IllegalArgumentException();
        return text.strip();
    }

    boolean workspaceTask() { return "workspace".equals(taskScope); }
    @Override public String toString() { return "CollaborationContext(<redacted>)"; }
}

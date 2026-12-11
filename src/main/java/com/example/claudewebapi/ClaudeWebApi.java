package com.example.claudewebapi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;

/**
 * Claude.ai web protocol shapes (pure, unit-tested).
 *
 * Auth is the browser session cookie jar (sessionKey + cf_clearance +
 * __cf_bm + anthropic-device-id; sessionKey alone gets 403). Sending is
 * two POSTs with no per-request anti-bot token (unlike ChatGPT sentinel):
 *   POST /api/organizations/{org}/chat_conversations          (create)
 *   POST /api/organizations/{org}/chat_conversations/{id}/completion (SSE)
 * The minimal completion body below was live-validated by a 2026 capture
 * (prompt/model/timezone/rendering_mode + empty arrays).
 *
 * Claude has NO guest mode: a signed-in session is required. This class
 * only builds/parses payloads; transport lives in ClaudeWebTransport.
 */
public final class ClaudeWebApi {
    private ClaudeWebApi() {}

    /** Fallback slug if runtime model discovery finds nothing. */
    public static final String DEFAULT_MODEL = "claude-sonnet-4-6";

    /** Create-conversation body. is_temporary keeps it out of history. */
    public static JSONObject buildCreateConversation(String uuid, String name,
                                                     String model) throws Exception {
        JSONObject body = new JSONObject();
        body.put("uuid", uuid);
        body.put("name", name != null ? name : "");
        body.put("is_temporary", true);
        if (model != null && !model.trim().isEmpty()) body.put("model", model.trim());
        return body;
    }

    /**
     * Completion body. fileUuids may be null/empty (text-only).
     * turn_message_uuids are fresh client UUIDs, as the web client sends.
     */
    public static JSONObject buildCompletion(String prompt, String model,
                                             String timezone, String locale,
                                             JSONArray fileUuids) throws Exception {
        JSONObject body = new JSONObject();
        body.put("prompt", prompt);
        body.put("model", model != null && !model.trim().isEmpty()
                ? model.trim() : DEFAULT_MODEL);
        body.put("timezone", timezone != null && !timezone.isEmpty()
                ? timezone : "Asia/Hong_Kong");
        body.put("locale", locale != null && !locale.isEmpty() ? locale : "en-US");
        body.put("rendering_mode", "messages");
        body.put("attachments", new JSONArray());
        body.put("files", fileUuids != null ? fileUuids : new JSONArray());
        body.put("sync_sources", new JSONArray());
        body.put("tools", new JSONArray());
        JSONObject turn = new JSONObject();
        turn.put("human_message_uuid", UUID.randomUUID().toString());
        turn.put("assistant_message_uuid", UUID.randomUUID().toString());
        body.put("turn_message_uuids", turn);
        return body;
    }

    /** First organization UUID from GET /api/organizations, or null. */
    public static String firstOrgUuid(String organizationsJson) {
        try {
            JSONArray arr = new JSONArray(organizationsJson);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject org = arr.optJSONObject(i);
                if (org == null) continue;
                String uuid = org.optString("uuid", "");
                if (!uuid.isEmpty()) return uuid;
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * A current model slug from GET .../chat_conversations (each
     * conversation carries "model"), so no slug has to be hardcoded.
     * Accepts a bare array or an object wrapping one. Null if none.
     */
    public static String discoverModel(String conversationsJson) {
        try {
            JSONArray arr;
            String trimmed = conversationsJson.trim();
            if (trimmed.startsWith("[")) {
                arr = new JSONArray(trimmed);
            } else {
                JSONObject obj = new JSONObject(trimmed);
                arr = obj.optJSONArray("conversations");
                if (arr == null) arr = obj.optJSONArray("data");
                if (arr == null) return null;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject conv = arr.optJSONObject(i);
                if (conv == null) continue;
                String model = conv.optString("model", "");
                if (!model.isEmpty()) return model;
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Aggregate assistant text from a completion SSE stream.
     * Handles both event shapes seen in 2026 captures:
     *  - content_block_delta / delta {type:"text_delta", text:"..."}
     *    (thinking_delta / summary deltas are excluded)
     *  - legacy completion events {type:"completion", completion:"..."}
     * Also accepts a plain JSON error body, returning "" (caller shows
     * the snippet). Pure; unit-tested.
     */
    public static String parseSse(String body) {
        if (body == null || body.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (String line : body.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("data:")) continue;
            String data = trimmed.substring(5).trim();
            if (data.isEmpty() || "[DONE]".equals(data)) continue;
            JSONObject event;
            try {
                event = new JSONObject(data);
            } catch (Exception e) {
                continue;
            }
            String type = event.optString("type", "");
            if ("content_block_delta".equals(type)) {
                JSONObject delta = event.optJSONObject("delta");
                if (delta == null) continue;
                String deltaType = delta.optString("type", "");
                if ("text_delta".equals(deltaType) || deltaType.isEmpty()) {
                    out.append(delta.optString("text", ""));
                }
                // thinking_delta etc.: reasoning, not answer text — skip.
            } else if ("completion".equals(type)) {
                out.append(event.optString("completion", ""));
            } else if ("content_block_start".equals(type)) {
                JSONObject block = event.optJSONObject("content_block");
                if (block != null && "text".equals(block.optString("type", ""))) {
                    out.append(block.optString("text", ""));
                }
            }
        }
        return out.toString();
    }

    /** Error message from an SSE error event or JSON error body, or "". */
    public static String parseError(String body) {
        if (body == null || body.isEmpty()) return "";
        for (String line : body.split("\n")) {
            String trimmed = line.trim();
            String data = trimmed.startsWith("data:")
                    ? trimmed.substring(5).trim() : trimmed;
            if (!data.startsWith("{")) continue;
            try {
                JSONObject obj = new JSONObject(data);
                if ("error".equals(obj.optString("type", ""))) {
                    JSONObject err = obj.optJSONObject("error");
                    if (err != null) {
                        String msg = err.optString("message", "");
                        if (!msg.isEmpty()) return msg;
                    }
                    String detail = obj.optString("detail", "");
                    if (!detail.isEmpty()) return detail;
                }
                String detail = obj.optString("detail", "");
                if (!detail.isEmpty() && obj.has("error")) return detail;
            } catch (Exception ignored) {}
        }
        return "";
    }

    /**
     * Event-type counts of an SSE body, for diagnostics only.
     * Contains no message text, cookies or identifiers — safe to show
     * in an error message, e.g. "message_start×1, ping×3".
     */
    public static String summarizeSse(String body) {
        if (body == null || body.isEmpty()) return "empty";
        java.util.LinkedHashMap<String, Integer> counts =
                new java.util.LinkedHashMap<>();
        for (String line : body.split("\n")) {
            String trimmed = line.trim();
            String type = null;
            if (trimmed.startsWith("event:")) {
                type = trimmed.substring(6).trim();
            } else if (trimmed.startsWith("data:")) {
                String data = trimmed.substring(5).trim();
                if ("[DONE]".equals(data)) {
                    type = "[DONE]";
                } else if (data.startsWith("{")) {
                    try {
                        JSONObject event = new JSONObject(data);
                        type = event.optString("type", "");
                        JSONObject delta = event.optJSONObject("delta");
                        if (delta != null && !delta.optString("type", "").isEmpty()) {
                            type += "/" + delta.optString("type", "");
                        }
                        if (type.isEmpty()) type = "json";
                    } catch (Exception ignored) {
                        type = "unparsed";
                    }
                }
            }
            if (type != null && !type.isEmpty()) {
                Integer n = counts.get(type);
                counts.put(type, n == null ? 1 : n + 1);
            }
        }
        if (counts.isEmpty()) return "no SSE events";
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> e : counts.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.getKey()).append('\u00d7').append(e.getValue());
        }
        return sb.toString();
    }
}

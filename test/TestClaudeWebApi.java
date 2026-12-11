import com.example.claudewebapi.ClaudeWebApi;

import org.json.JSONArray;
import org.json.JSONObject;

/** JVM test for Claude WebAPI protocol shapes. No login, no network. */
public class TestClaudeWebApi {
    static int passed = 0, failed = 0;
    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    public static void main(String[] args) throws Exception {
        JSONObject create = ClaudeWebApi.buildCreateConversation(
                "11111111-2222-4333-8444-555555555555", "WebAPI Chat", "claude-sonnet-4-6");
        check("create uuid", "11111111-2222-4333-8444-555555555555".equals(create.getString("uuid")));
        check("create temporary", create.getBoolean("is_temporary"));
        check("create model", "claude-sonnet-4-6".equals(create.getString("model")));
        check("create no model when blank",
                !ClaudeWebApi.buildCreateConversation("u", "n", "").has("model"));

        JSONObject completion = ClaudeWebApi.buildCompletion(
                "hello", "", "Asia/Hong_Kong", "en-US", null);
        check("completion prompt", "hello".equals(completion.getString("prompt")));
        check("completion default model",
                ClaudeWebApi.DEFAULT_MODEL.equals(completion.getString("model")));
        check("completion rendering_mode",
                "messages".equals(completion.getString("rendering_mode")));
        check("completion empty arrays",
                completion.getJSONArray("attachments").length() == 0
                        && completion.getJSONArray("files").length() == 0
                        && completion.getJSONArray("sync_sources").length() == 0
                        && completion.getJSONArray("tools").length() == 0);
        check("completion turn uuids",
                completion.getJSONObject("turn_message_uuids")
                        .getString("human_message_uuid").length() == 36);
        JSONArray files = new JSONArray().put("file-uuid-1");
        check("completion files passthrough",
                "file-uuid-1".equals(ClaudeWebApi.buildCompletion(
                        "look", "m", "UTC", "en-US", files)
                        .getJSONArray("files").getString(0)));

        check("first org uuid", "org-1".equals(ClaudeWebApi.firstOrgUuid(
                "[{\"uuid\":\"org-1\",\"name\":\"x\"},{\"uuid\":\"org-2\"}]")));
        check("first org uuid empty", ClaudeWebApi.firstOrgUuid("[]") == null);
        check("first org uuid garbage", ClaudeWebApi.firstOrgUuid("<html>") == null);

        check("discover model array", "claude-opus-4-8".equals(
                ClaudeWebApi.discoverModel("[{\"model\":\"claude-opus-4-8\"}]")));
        check("discover model wrapped", "claude-sonnet-5".equals(
                ClaudeWebApi.discoverModel(
                        "{\"conversations\":[{\"model\":\"claude-sonnet-5\"}]}")));
        check("discover model none", ClaudeWebApi.discoverModel("[]") == null);

        String sse = "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\"}}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"secret reasoning\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":1,"
                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello \"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":1,"
                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"from Claude\"}}\n\n"
                + "event: message_stop\n"
                + "data: {\"type\":\"message_stop\"}\n\n";
        check("sse text deltas, thinking excluded",
                "Hello from Claude".equals(ClaudeWebApi.parseSse(sse)));

        String legacy = "event: completion\n"
                + "data: {\"type\":\"completion\",\"completion\":\"Legacy \"}\n\n"
                + "event: completion\n"
                + "data: {\"type\":\"completion\",\"completion\":\"shape\"}\n\n";
        check("sse legacy completion", "Legacy shape".equals(ClaudeWebApi.parseSse(legacy)));
        check("sse empty", ClaudeWebApi.parseSse("").isEmpty());
        check("sse ping only", ClaudeWebApi.parseSse(
                "event: ping\ndata: {\"type\":\"ping\"}\n\n").isEmpty());

        check("error event", "rate limited".equals(ClaudeWebApi.parseError(
                "event: error\ndata: {\"type\":\"error\",\"error\":"
                        + "{\"type\":\"rate_limit_error\",\"message\":\"rate limited\"}}\n\n")));
        check("error none", ClaudeWebApi.parseError(sse).isEmpty());

        String summary = ClaudeWebApi.summarizeSse(sse);
        check("sse summary counts types, no text",
                summary.contains("content_block_delta/text_delta")
                        && !summary.contains("Hello")
                        && !summary.contains("secret"));
        check("sse summary empty", "empty".equals(ClaudeWebApi.summarizeSse("")));
        check("sse summary ping", ClaudeWebApi.summarizeSse(
                "event: ping\ndata: {\"type\":\"ping\"}\n\n").contains("ping"));

        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}

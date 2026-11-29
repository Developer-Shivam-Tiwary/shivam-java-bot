package com.shivam.chatbot;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import java.nio.charset.StandardCharsets;

import java.net.URLEncoder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.time.Duration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "*")
public class ChatbotController {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    private static final Pattern EMAIL_RX     = Pattern.compile("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Pattern NAME_RX      = Pattern.compile("^[A-Za-z][A-Za-z\\s.'-]{1,60}$");
    private static final Pattern GIBBERISH_RX = Pattern.compile("(?i).*[bcdfghjklmnpqrstvwxyz]{6,}.*");
    private static final Pattern PHONE_RX     = Pattern.compile("^\\+?[0-9]{10,15}$");

	@Value("${NVIDIA_MAX_TOKENS:}")
    private int nvidiaMaxTokens;


	@Value("${NVIDIA_TTS_API_KEY:}")
    private String nvidiaTtsKey;

    @Value("${NVIDIA_TTS_URL:}")
    private String nvidiaTtsUrl;

    @Value("${NVIDIA_TTS_VOICE:}")
    private String nvidiaTtsVoice;

    @Value("${NVIDIA_TTS_LANG:}")
    private String nvidiaTtsLang;

    @Value("${NVIDIA_TTS_SAMPLE_RATE:}")
    private String nvidiaTtsSampleRate;

	
	
  	@Value("${NVIDIA_MAX_TOKENS:}")
        private int maxChatTokens;	

    @Value("${NVIDIA_API_KEY:}")
    private String nvidiaKey;

    @Value("${NVIDIA_MODEL:}")
    private String nvidiaModel;

    @Value("${RESEND_API_KEY:}")
    private String resendKey;

    @Value("${NOTIFY_EMAIL:}")
    private String notifyEmail;


	@Value("${GITHUB_KB_REPO:}")
    private String githubKbRepo;

    @Value("${GITHUB_KB_BRANCH:main}")
    private String githubKbBranch;

    @Value("${GITHUB_KB_CACHE_MIN:}")
    private long githubKbCacheMin;

    private volatile String cachedKb = "";
    private volatile long cachedKbAt = 0L;
    private volatile int cachedKbFiles = 0;

	
    public ChatbotController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "ok", "model", nvidiaModel);
    }

    // Diagnostic endpoint: browser me exact NVIDIA status aur raw reply dikhayega
    @GetMapping("/test-ai")
    public Map<String, Object> testAi() {
        Map<String, Object> resMap = new LinkedHashMap<>();
        resMap.put("model", nvidiaModel);
        resMap.put("hasKey", nvidiaKey != null && !nvidiaKey.isBlank());
        resMap.put("maxTokens", nvidiaMaxTokens);

        if (nvidiaKey == null || nvidiaKey.isBlank()) {
            resMap.put("ok", false);
            resMap.put("error", "NVIDIA_API_KEY env variable is missing or empty in Render");
            return resMap;
        }

        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", nvidiaModel);
            payload.put("messages", List.of(
                Map.of("role", "system", "content", "/no_think\nReply in clear English."),
                Map.of("role", "user", "content", "Say hello in one short sentence.")
            ));
            payload.put("max_tokens", nvidiaMaxTokens);
            payload.put("temperature", 0.3);
            payload.put("chat_template_kwargs", Map.of("enable_thinking", false));

            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://integrate.api.nvidia.com/v1/chat/completions"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + nvidiaKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                .build();

            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            resMap.put("statusCode", res.statusCode());
            resMap.put("rawResponse", res.body());

            if (res.statusCode() < 400) {
                JsonNode contentNode = mapper.readTree(res.body())
                    .path("choices").path(0).path("message").path("content");
                String reply = contentNode.isNull() ? "" : contentNode.asText("")
                    .replaceAll("(?s)<think>.*?</think>", "").trim();
                resMap.put("ok", !reply.isEmpty());
                resMap.put("reply", reply);
            } else {
                resMap.put("ok", false);
            }
        } catch (Exception e) {
            resMap.put("ok", false);
            resMap.put("exception", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return resMap;
    }

    // 1. Verify Input (Regex + TiDB Duplicate Check + AI Model Verification)
    @PostMapping("/verify-input")
    public Map<String, Object> verifyInput(@RequestBody Map<String, String> body) {
        String field = clean(body.get("field")).toLowerCase();
        String value = clean(body.get("value"));

        switch (field) {
            case "email": {
                String email = value.toLowerCase();
                if (!EMAIL_RX.matcher(email).matches()) {
                    return Map.of("valid", false, "message",
                        "That does not look like a valid email address. Please enter a real email (e.g., john@example.com).");
                }
                List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT full_name FROM visitors WHERE email = ? LIMIT 1", email
                );
                if (!rows.isEmpty()) {
                    String oldName = String.valueOf(rows.get(0).get("full_name"));
                    return Map.of(
                        "valid", true,
                        "returning", true,
                        "name", oldName,
                        "message", "Welcome back, " + oldName + "! Great to see you again. How can I assist you today?"
                    );
                }
                String aiCheck = verifyWithAI("email", email);
                if (aiCheck != null) {
                    return Map.of("valid", false, "message", aiCheck);
                }
                return Map.of("valid", true, "returning", false);
            }

            case "name": {
                if (!NAME_RX.matcher(value).matches() || value.trim().length() < 2 || GIBBERISH_RX.matcher(value).matches()) {
                    return Map.of("valid", false, "message",
                        "That doesn't look like a real name. Please enter your actual full name (e.g., Rahul Sharma).");
                }
                String aiCheck = verifyWithAI("name", value);
                if (aiCheck != null) {
                    return Map.of("valid", false, "message", aiCheck);
                }
                return Map.of("valid", true);
            }

            case "phone": {
                if (value.equalsIgnoreCase("skip")) {
                    return Map.of("valid", true, "skipped", true, "returning", false);
                }
                String phone = value.replaceAll("[\\s()-]", "");
                if (!PHONE_RX.matcher(phone).matches()) {
                    return Map.of("valid", false, "message",
                        "Please enter a valid 10 to 15 digit phone number, or type 'skip' to continue.");
                }
                List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT full_name FROM visitors WHERE phone = ? LIMIT 1", phone
                );
                if (!rows.isEmpty()) {
                    String oldName = String.valueOf(rows.get(0).get("full_name"));
                    return Map.of(
                        "valid", true,
                        "returning", true,
                        "name", oldName,
                        "message", "Welcome back, " + oldName + "! Your phone number is already registered. How can I help you today?"
                    );
                }
                return Map.of("valid", true, "returning", false, "cleaned", phone);
            }

            case "work": {
                if (value.length() < 4 || GIBBERISH_RX.matcher(value).matches()) {
                    return Map.of("valid", false, "message",
                        "Please briefly describe your project, job inquiry, or why you are contacting Shivam.");
                }
                String aiCheck = verifyWithAI("work", value);
                if (aiCheck != null) {
                    return Map.of("valid", false, "message", aiCheck);
                }
                return Map.of("valid", true);
            }

            default:
                return Map.of("valid", true);
        }
    }

    // 2. Save Verified Visitor in TiDB + Send Email Alert
    @PostMapping("/save-visitor")
    public Map<String, Object> saveVisitor(@RequestBody Map<String, String> body) {
        String name = clean(body.get("name"));
        String email = clean(body.get("email")).toLowerCase();
        String phone = clean(body.get("phone")).replaceAll("[\\s()-]", "");
        String work = clean(body.get("work"));

        List<Map<String, Object>> existing = jdbc.queryForList(
            "SELECT id, full_name FROM visitors " +
            "WHERE (? <> '' AND email = ?) OR (? <> '' AND phone = ?) LIMIT 1",
            email, email, phone, phone
        );

        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            String oldName = String.valueOf(existing.get(0).get("full_name"));
            jdbc.update(
                "UPDATE visitors SET work_details = ?, visit_count = visit_count + 1 WHERE id = ?",
                work, id
            );
            sendEmailAlert(oldName + " (Returning)", email, phone, work);
            return Map.of("returning", true, "name", oldName, "saved", true);
        }

        jdbc.update(
            "INSERT INTO visitors (full_name, email, phone, work_details) VALUES (?, ?, ?, ?)",
            name,
            email.isEmpty() ? null : email,
            phone.isEmpty() ? null : phone,
            work
        );

        sendEmailAlert(name, email, phone, work);
        return Map.of("returning", false, "name", name, "saved", true);
    }

   // 3. Full English AI Chat (With Detailed Context + History + Increased Tokens)
    @PostMapping("/chat")
    public Map<String, String> chat(@RequestBody Map<String, Object> body) {
        String msg = str(body.get("message"));
        String visitorName = str(body.get("visitorName"));
        String work = str(body.get("work"));

       String liveKnowledge = loadGithubKnowledge(false);
        String profileSection = !liveKnowledge.isEmpty()
            ? "--- SHIVAM TIWARY OFFICIAL KNOWLEDGE BASE (FROM GITHUB) ---\n" + liveKnowledge + "\n"
            : "--- ABOUT SHIVAM TIWARY ---\n" +
              "Role: Full Stack Developer & MCA Student (NIET Greater Noida, 8.24/10 CGPA).\n" +
              "Technical Skills: Core Java, JDBC, Spring Boot, Python, C, HTML5, CSS3, JavaScript, MySQL, TiDB Cloud, Git, GitHub.\n" +
              "Contact Email: shivamtiwaryniet@gmail.com.\n";

        String systemPrompt =
            "/no_think\n" +
            "You are Shivam Tiwary's official portfolio AI assistant. Always reply in clear, polite, professional English.\n" +
            profileSection +
            "--- CURRENT VISITOR ---\n" +
            "Name: " + (visitorName.isEmpty() ? "Guest" : visitorName) + "\n" +
            (work.isEmpty() ? "" : "Stated Purpose: " + work + "\n") +
            "Use exact facts, project details, and URLs from the knowledge base above when asked; never invent fake links. " +
            "You have a built-in voice playback feature on this site, so never say you cannot speak or produce audio. " +
            "Answer helpfully in plain clean English (avoid markdown symbols like ** or #). Use 2-5 sentences normally, or full length when the user asks for a longer response.";

        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));

        Object rawHistory = body.get("history");
        if (rawHistory instanceof List<?> list) {
            int start = Math.max(0, list.size() - 10);
            for (int i = start; i < list.size(); i++) {
                if (list.get(i) instanceof Map<?, ?> item) {
                    String role = str(item.get("role"));
                    String content = str(item.get("content"));
                    if (("user".equals(role) || "assistant".equals(role)) && !content.isEmpty()) {
                        messages.add(Map.of("role", role, "content", content));
                    }
                }
            }
        }
        messages.add(Map.of("role", "user", "content", msg));

        String reply = callNemotronMessages(messages, maxChatTokens, 0.5);
        if (reply == null || reply.isEmpty() || "null".equalsIgnoreCase(reply)) {
            reply = "Thank you for your message, " + (visitorName.isEmpty() ? "friend" : visitorName) +
                    "! Shivam will review your request and follow up via email shortly.";
        }
        return Map.of("reply", reply);
    }

    private String verifyWithAI(String field, String value) {
        if (nvidiaKey == null || nvidiaKey.isEmpty()) return null;

        String rule;
        if ("name".equals(field)) {
            rule = "The user was asked for their Full Name. Decide if \"" + value + "\" is a real human name. " +
                   "Reject greetings (hi, hello, hey), keyboard smash/gibberish (asdf, Johkjskjdkjf, qwert), test words (test, admin, nobody), or non-names.";
        } else if ("email".equals(field)) {
            rule = "The user was asked for their Email Address. Decide if \"" + value + "\" looks like a genuine personal or work email (reject obvious fake gibberish like asdf@asdf.com or fake@fake.com).";
        } else {
            rule = "The user was asked why they are contacting Shivam Tiwary (a software developer). " +
                   "Decide if \"" + value + "\" is a meaningful project/job/contact reason (reject gibberish like 'asdfgh', 'hi', 'nothing', 'idk', '1234').";
        }

        String sys = "/no_think\nYou are a strict form validator. " +
            "Reply ONLY with the single word VALID if it passes, OR reply starting with INVALID: followed by a polite 1-sentence English message asking for a genuine " + field + ".";

        String aiRes = callNemotron(sys, rule, 300, 0.1);
        if (aiRes != null && aiRes.toUpperCase().startsWith("INVALID:")) {
            return aiRes.substring(8).trim();
        }
        return null;
    }

    private String callNemotron(String systemPrompt, String userPrompt, int maxTokens, double temp) {
        return callNemotronMessages(
            List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)
            ),
            maxTokens,
            temp
        );
    }

    private String callNemotronMessages(List<Map<String, String>> messages, int maxTokens, double temp) {
        if (nvidiaKey == null || nvidiaKey.isEmpty()) return null;
        try {
           Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", nvidiaModel);
            payload.put("messages", messages);
            payload.put("max_tokens", maxTokens);
            payload.put("temperature", temp);
            payload.put("chat_template_kwargs", Map.of("enable_thinking", false));

            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://integrate.api.nvidia.com/v1/chat/completions"))
                .header("Authorization", "Bearer " + nvidiaKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                .build();

            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 400) {
                System.err.println("NVIDIA API Error " + res.statusCode() + ": " + res.body());
                return null;
            }

            JsonNode msgNode = mapper.readTree(res.body()).path("choices").path(0).path("message");
            JsonNode contentNode = msgNode.path("content");
            if (contentNode.isMissingNode() || contentNode.isNull()) {
                return null;
            }
            String content = contentNode.asText("").replaceAll("(?s)<think>.*?</think>", "").trim();
            return (content.isEmpty() || "null".equalsIgnoreCase(content)) ? null : content;
        } catch (Exception e) {
            System.err.println("NVIDIA Call Exception: " + e.getMessage());
            return null;
        }
    }

    private void sendEmailAlert(String name, String email, String phone, String work) {
        if (resendKey == null || resendKey.isEmpty()) return;
        try {
            String html = "<h3>New Verified Portfolio Inquiry</h3>" +
                "<p><b>Name:</b> " + esc(name) + "</p>" +
                "<p><b>Email:</b> " + esc(email) + "</p>" +
                "<p><b>Phone:</b> " + esc(phone.isEmpty() ? "N/A" : phone) + "</p>" +
                "<p><b>Work / Purpose:</b> " + esc(work) + "</p>";

            Map<String, Object> mail = Map.of(
                "from", "Portfolio Bot <onboarding@resend.dev>",
                "to", List.of(notifyEmail),
                "subject", "Verified Portfolio Lead: " + name,
                "html", html
            );

            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://api.resend.com/emails"))
                .header("Authorization", "Bearer " + resendKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(mail)))
                .build();

            http.sendAsync(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ignored) {}
    }

    private String clean(String s) { return s == null ? "" : s.trim(); }
    private String str(Object o) { return o == null ? "" : clean(String.valueOf(o)); }
    private String esc(String s) {
        return clean(s).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }





@GetMapping("/test-tts")
    public Map<String, Object> testTts() {
        Map<String, Object> resMap = new LinkedHashMap<>();
        String keyToUse = (nvidiaTtsKey != null && !nvidiaTtsKey.isBlank()) ? nvidiaTtsKey : nvidiaKey;
        resMap.put("hasSeparateTtsKey", nvidiaTtsKey != null && !nvidiaTtsKey.isBlank());
        resMap.put("ttsUrl", nvidiaTtsUrl);
        resMap.put("voice", nvidiaTtsVoice);

        if (keyToUse == null || keyToUse.isBlank()) {
            resMap.put("ok", false);
            resMap.put("error", "NVIDIA_TTS_API_KEY is missing in Render Environment");
            return resMap;
        }

        try {
            HttpResponse<byte[]> res = callNvidiaTts("Hello, I am Shivam's AI assistant.", keyToUse);
            resMap.put("statusCode", res.statusCode());
            resMap.put("ok", res.statusCode() < 400 && res.body().length > 100);
            resMap.put("audioBytes", res.body().length);
            if (res.statusCode() >= 400) {
                resMap.put("errorBody", new String(res.body(), StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            resMap.put("ok", false);
            resMap.put("exception", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return resMap;
    }

    @PostMapping("/tts")
    public ResponseEntity<byte[]> textToSpeech(@RequestBody Map<String, String> body) {
        String text = clean(body.get("text"));
        String keyToUse = (nvidiaTtsKey != null && !nvidiaTtsKey.isBlank()) ? nvidiaTtsKey : nvidiaKey;
        if (text.isEmpty() || keyToUse == null || keyToUse.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
       text = text.replaceAll("[*_`#]+", " ").replaceAll("\\s+", " ").trim();
        if (text.length() > 600) {
            text = text.substring(0, 600);
        }

        try {
            HttpResponse<byte[]> res = callNvidiaTts(text, keyToUse);
            if (res.statusCode() >= 400) {
                System.err.println("NVIDIA TTS Error " + res.statusCode() + ": " + new String(res.body(), StandardCharsets.UTF_8));
                return ResponseEntity.status(res.statusCode()).build();
            }
            return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("audio/wav"))
                .body(res.body());
        } catch (Exception e) {
            System.err.println("NVIDIA TTS Exception: " + e.getMessage());
            return ResponseEntity.internalServerError().build();
        }
    }

    private HttpResponse<byte[]> callNvidiaTts(String text, String apiKey) throws Exception {
        String boundary = "----ShivamTtsBoundary" + System.currentTimeMillis();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("text", text);
        fields.put("language", nvidiaTtsLang);
        fields.put("voice", nvidiaTtsVoice);
        fields.put("encoding", "LINEAR_PCM");
        fields.put("sample_rate_hz", nvidiaTtsSampleRate);

        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            sb.append("--").append(boundary).append("\r\n");
            sb.append("Content-Disposition: form-data; name=\"").append(entry.getKey()).append("\"\r\n\r\n");
            sb.append(entry.getValue()).append("\r\n");
        }
        sb.append("--").append(boundary).append("--\r\n");

        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(nvidiaTtsUrl))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer " + apiKey)
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .POST(HttpRequest.BodyPublishers.ofString(sb.toString(), StandardCharsets.UTF_8))
            .build();

        return http.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }
	

@GetMapping("/kb-status")
    public Map<String, Object> kbStatus() {
        String kb = loadGithubKnowledge(false);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("configured", githubKbRepo != null && !githubKbRepo.isBlank());
        res.put("repo", githubKbRepo);
        res.put("branch", githubKbBranch);
        res.put("filesLoaded", cachedKbFiles);
        res.put("totalChars", kb.length());
        return res;
    }

    @GetMapping("/refresh-kb")
    public Map<String, Object> refreshKb() {
        String kb = loadGithubKnowledge(true);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("refreshed", true);
        res.put("filesLoaded", cachedKbFiles);
        res.put("totalChars", kb.length());
        return res;
    }

    private String loadGithubKnowledge(boolean forceRefresh) {
        if (githubKbRepo == null || githubKbRepo.isBlank()) return "";
        long cacheMs = Math.max(1L, githubKbCacheMin) * 60_000L;
        long now = System.currentTimeMillis();
        if (!forceRefresh && !cachedKb.isEmpty() && (now - cachedKbAt) < cacheMs) {
            return cachedKb;
        }

        synchronized (this) {
            now = System.currentTimeMillis();
            if (!forceRefresh && !cachedKb.isEmpty() && (now - cachedKbAt) < cacheMs) {
                return cachedKb;
            }
            try {
                String repoSlug = githubKbRepo.trim()
                    .replaceAll("^https?://github\\.com/", "")
                    .replaceAll("\\.git$", "")
                    .replaceAll("/+$", "");
                String branch = (githubKbBranch == null || githubKbBranch.isBlank()) ? "main" : githubKbBranch.trim();
                String baseRaw = "https://raw.githubusercontent.com/" + repoSlug + "/" + branch + "/";

                HttpRequest idxReq = HttpRequest.newBuilder()
                    .uri(URI.create(baseRaw + "index.json?t=" + now))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
                HttpResponse<String> idxRes = http.send(idxReq, HttpResponse.BodyHandlers.ofString());
                if (idxRes.statusCode() >= 400) {
                    System.err.println("KB index.json HTTP " + idxRes.statusCode());
                    return cachedKb;
                }

                JsonNode root = mapper.readTree(idxRes.body());
                JsonNode listNode = root.isArray() ? root : root.path("files");
                if (!listNode.isArray()) return cachedKb;

                StringBuilder combined = new StringBuilder();
                int count = 0;
                for (JsonNode item : listNode) {
                    String path = clean(item.asText(""));
                    if (path.isEmpty() || path.contains("..")) continue;

                    String[] segs = path.replaceAll("^/+", "").split("/");
                    StringBuilder encodedPath = new StringBuilder();
                    for (int i = 0; i < segs.length; i++) {
                        if (i > 0) encodedPath.append("/");
                        encodedPath.append(URLEncoder.encode(segs[i], StandardCharsets.UTF_8).replace("+", "%20"));
                    }

                    HttpRequest fReq = HttpRequest.newBuilder()
                        .uri(URI.create(baseRaw + encodedPath + "?t=" + now))
                        .timeout(Duration.ofSeconds(10))
                        .GET()
                        .build();
                    HttpResponse<String> fRes = http.send(fReq, HttpResponse.BodyHandlers.ofString());
                    if (fRes.statusCode() < 400 && fRes.body() != null && !fRes.body().isBlank()) {
                        combined.append("=== ").append(path).append(" ===\n")
                                .append(fRes.body().trim()).append("\n\n");
                        count++;
                        if (combined.length() >= 40000) break;
                    }
                }

                if (combined.length() > 0) {
                    cachedKb = combined.length() > 40000 ? combined.substring(0, 40000) : combined.toString();
                    cachedKbAt = System.currentTimeMillis();
                    cachedKbFiles = count;
                }
            } catch (Exception e) {
                System.err.println("KB Load Exception: " + e.getMessage());
            }
            return cachedKb;
        }
    }

	

}

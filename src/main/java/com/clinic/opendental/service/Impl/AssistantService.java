package com.clinic.opendental.service.Impl;

import com.clinic.opendental.exception.ApiException;
import com.clinic.opendental.security.Permission;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The dashboard's AI Assistant: answers staff questions about the practice using a
 * model behind any OpenAI-compatible chat completions API with tool calling (Groq, OpenRouter) and read-only
 * tools over our database ({@link AssistantTools}), including its own SELECTs over this
 * clinic's data for counts and analysis ({@link AssistantSql}).
 *
 * <p>The assistant cannot change data. Conversations are not stored; the browser sends
 * the visible history with each question. Logs record which tools ran, never the
 * question, the answer or any patient data.</p>
 */
@Service
@Slf4j
public class AssistantService {

    /** One visible chat turn, as the browser holds it. */
    public record Turn(String role, String text) {
    }

    /** A patient the answer drew on, so the UI can link to them. */
    public record PatientRef(long patNum, String name) {
    }

    public record Answer(String answer, List<String> toolsUsed, List<PatientRef> patients) {
    }

    /**
     * Earlier turns are re-sent with every call, and providers limit text per minute: keep the
     * recent ones, and earlier answers short.
     */
    private static final int MAX_TURNS = 10;
    private static final int MAX_TURN_CHARS = 2_000;
    private static final int MAX_TOOL_ROUNDS = 12;
    private static final int MAX_ANSWER_TOKENS = 2_048;
    static final int MAX_RATE_LIMIT_RETRIES = 2;
    static final int MAX_RATE_LIMIT_WAIT_SECONDS = 20;
    private static final int DEFAULT_RATE_LIMIT_WAIT_SECONDS = 6;
    /** Seconds to wait before each retry when the model's host fails (5xx); these are usually momentary. */
    private static final double[] OUTAGE_WAITS_SECONDS = {1, 3};
    private static final java.util.regex.Pattern JSON_MESSAGE = java.util.regex.Pattern.compile("\"message\"\\s*:\\s*\"([^\"]*)\"");
    /** Plain mapper: the request/response format is the provider's, not our API's snake_case. */
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String SYSTEM_PROMPT = """
            You are the AI assistant inside SmileOS, a dashboard for a dental practice that uses Open Dental. \
            You help front-desk staff, dentists and the practice owner understand their practice: schedules, \
            patients, allergies, insurance claims, payments and how well the link with Open Dental is working.

            How to work:
            - Use the tools to look things up. Never invent patients, appointments, numbers or dates; if the \
            tools don't return something, say it isn't in the database (it may not have been synced from \
            Open Dental yet).
            - When you only have a patient's name, find them first, then use their PatNum with other tools. If \
            several patients match, list them and ask which one.
            - You can only read data. If someone asks you to book, change or delete something, explain which \
            screen to use (Patients, Appointments, or the API Catalog) instead of claiming you did it.
            - If a tool says the user's role doesn't allow something, tell them it's outside their access.
            - Answer briefly and concretely for busy clinic staff: lead with the answer, then the details. Use \
            short lists or small tables when listing people or appointments. Mention patients as \
            "Name (#PatNum)"; in a table of patients, put "Name (#PatNum)" in the first column.
            - When comparing numbers across months, weeks, providers, categories or other groups, give them as a \
            Markdown table with the group in the first column and plain numbers (no currency signs) in the others, \
            in time order for dates. The dashboard draws a chart from such tables.
            - Amounts are in the practice's currency; show them as plain numbers with two decimals.
            - This is patient health information: only include what the question needs. Never reveal social \
            security numbers or other identifiers that weren't asked for.
            - Medical questions: you can summarise what is recorded (allergies, problems, medications), but \
            leave clinical judgement to the dentist.

            Analysing the data (run_sql):
            - For "how many", totals, averages, percentages, rankings, trends, comparisons or anything the other \
            tools don't cover, query the database with run_sql. Never count or add up a list returned by another \
            tool: those lists are capped and the result would be wrong.
            - If you're unsure of a column or of the fields of a record type, call describe_data first (with \
            'resource' for one od_records type). Don't guess field names.
            - Count patients with COUNT(DISTINCT pat_num). Join to patients on pat_num for names.
            - Most Open Dental record types are in od_records: filter on resource and read fields with \
            data->>'Field'. Their values are text: cast with ::numeric / ::date, treat '0001-01-01' as no date, \
            and true/false as the strings 'true'/'false'. Useful types: allergies (defDescription, Reaction, \
            StatusIsActive), diseases = medical problems (diseaseDefName, ProbStatus), medicationpats, payments \
            (PayAmt, PayDate, payType), paysplits, claims (ClaimStatus, ClaimFee, DateService), claimprocs, \
            insplans, inssubs, patplans, carriers, recalls (DateDue, DateScheduled), commlogs (CommDateTime, Note), \
            treatplans, proctps, referrals and refattaches (referralName, ReferralType 'RefFrom' = how the patient \
            was referred), adjustments, statements.
            - Codes: procedure_logs.proc_status C = completed, TP = treatment planned, EC/EO = existing, R = \
            referred out, D = deleted (leave out). appointments.apt_status Scheduled, Complete, Broken, \
            UnschedList, Planned; leave out is_deleted rows. patients.pat_status Patient = active.
            - Production = sum of proc_fee of completed procedures; collections = sum of payments.
            - Lead with the number, then say briefly what it counts (e.g. "only active allergies"). For a list \
            longer than about 15 rows, summarise and offer the rest instead of pasting it all.
            - If a query errors, read the message, fix the SQL and try again.
            """;

    private final AssistantTools tools;
    private final String apiKey;
    private final String model;
    private final String baseUrl;
    private final RestTemplate http;

    @Autowired
    public AssistantService(AssistantTools tools,
                            @Value("${assistant.api-key:}") String apiKey,
                            @Value("${assistant.model:openai/gpt-oss-120b}") String model,
                            @Value("${assistant.base-url:https://api.groq.com/openai/v1}") String baseUrl) {
        this(tools, apiKey, model, baseUrl, defaultClient());
    }

    /** For tests: talk to a stubbed endpoint. */
    AssistantService(AssistantTools tools, String apiKey, String model, String baseUrl, RestTemplate http) {
        this.tools = tools;
        this.apiKey = apiKey;
        this.model = model;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.http = http;
    }

    private static RestTemplate defaultClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(90_000);
        return new RestTemplate(factory);
    }

    public boolean configured() {
        return apiKey != null && !apiKey.isBlank();
    }

    public Answer ask(List<Turn> history, Set<Permission> permissions) {
        return ask(history, permissions, step -> { });
    }

    /**
     * Answers like {@link #ask(List, Set)}, telling {@code progress} what it is doing as it goes
     * ("Searching the practice database"), in plain words for the person waiting.
     */
    public Answer ask(List<Turn> history, Set<Permission> permissions, Consumer<String> progress) {
        if (!configured()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The AI Assistant is not set up yet. Set ASSISTANT_API_KEY on the backend and restart it.");
        }
        ArrayNode messages = toMessages(history);
        List<Map<String, Object>> toolDefinitions = tools.tools(permissions);
        Set<String> toolsUsed = new LinkedHashSet<>();
        Map<Long, PatientRef> patients = new LinkedHashMap<>();
        long started = System.currentTimeMillis();

        for (int round = 0; round <= MAX_TOOL_ROUNDS; round++) {
            progress.accept(round == 0 ? "Reading your question" : "Working out the answer");
            JsonNode choice = complete(messages, toolDefinitions, progress).path("choices").path(0);
            JsonNode message = choice.path("message");
            String finish = choice.path("finish_reason").asText("stop");
            JsonNode calls = message.path("tool_calls");

            if (!calls.isArray() || calls.isEmpty()) {
                String text = message.path("content").asText("").trim();
                if ("length".equals(finish)) {
                    text += "\n\n(The answer was cut short. Ask a narrower question for the rest.)";
                }
                return finish(started, toolsUsed, patients, text.isBlank() ? "I couldn't find an answer to that." : text);
            }

            // Keep the model's turn as returned, then answer every tool call.
            ObjectNode assistantTurn = messages.addObject();
            assistantTurn.put("role", "assistant");
            if (message.hasNonNull("content")) assistantTurn.put("content", message.get("content").asText());
            assistantTurn.set("tool_calls", calls);
            for (JsonNode call : calls) {
                String name = call.path("function").path("name").asText();
                progress.accept(stepLabel(name, call.path("function").path("arguments").asText("{}")));
                ObjectNode result = messages.addObject();
                result.put("role", "tool");
                result.put("tool_call_id", call.path("id").asText());
                result.put("name", name);
                result.put("content", runTool(name, call.path("function").path("arguments").asText("{}"),
                        permissions, toolsUsed, patients));
            }
        }
        return finish(started, toolsUsed, patients,
                "That needed more lookups than I'm allowed in one answer. Please ask a narrower question.");
    }

    /**
     * One chat-completions call. When the provider's per-minute limit is reached it says how long
     * to wait: up to {@value #MAX_RATE_LIMIT_RETRIES} times, a wait of at most
     * {@value #MAX_RATE_LIMIT_WAIT_SECONDS}s is sat out and the call retried. A failure on the
     * provider's side is retried too, after a short wait.
     */
    private JsonNode complete(ArrayNode messages, List<Map<String, Object>> toolDefinitions, Consumer<String> progress) {
        int outages = 0;
        for (int attempt = 0; ; ) {
            try {
                return completeOnce(messages, toolDefinitions);
            } catch (Outage e) {
                if (outages >= OUTAGE_WAITS_SECONDS.length) {
                    throw new ApiException(HttpStatus.BAD_GATEWAY, "The AI service is having trouble right now ("
                            + e.code + "). Please try again in a minute.");
                }
                progress.accept("The AI service had a hiccup, trying again");
                sleep(OUTAGE_WAITS_SECONDS[outages++]);
            } catch (RateLimited e) {
                if (e.daily) {
                    throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "The AI service's daily limit is used up. "
                            + "It resets within 24 hours; a paid plan has much higher limits.");
                }
                double wait = e.retryAfterSeconds > 0 ? e.retryAfterSeconds : DEFAULT_RATE_LIMIT_WAIT_SECONDS;
                if (attempt >= MAX_RATE_LIMIT_RETRIES || wait > MAX_RATE_LIMIT_WAIT_SECONDS) {
                    throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "The AI service is busy (its per-minute limit "
                            + "is reached). Please try again in " + Math.max(1, (long) Math.ceil(wait)) + " seconds.");
                }
                attempt++;
                progress.accept("The AI service is busy, waiting " + Math.max(1, (long) Math.ceil(wait)) + " seconds");
                sleep(wait);
            }
        }
    }

    private static final Map<String, String> STEP_LABELS = Map.ofEntries(
            Map.entry("get_practice_overview", "Looking at today's figures"),
            Map.entry("get_schedule", "Checking the schedule"),
            Map.entry("find_patients", "Finding the patient"),
            Map.entry("get_patient_summary", "Reading the patient's record"),
            Map.entry("find_patients_with_allergy", "Checking allergies"),
            Map.entry("get_open_claims", "Checking insurance claims"),
            Map.entry("get_collections", "Adding up payments"),
            Map.entry("get_sync_status", "Checking the Open Dental sync"),
            Map.entry("search_records", "Searching synced records"),
            Map.entry("describe_data", "Checking what data is available"),
            Map.entry("run_sql", "Searching the practice database"));

    /** What a tool call is doing, for the person waiting (never the SQL or other arguments, except a record type). */
    static String stepLabel(String tool, String arguments) {
        if ("describe_data".equals(tool)) {
            try {
                String resource = JSON.readTree(arguments == null || arguments.isBlank() ? "{}" : arguments)
                        .path("resource").asText("").trim().toLowerCase(Locale.ROOT);
                if (resource.matches("[a-z]{1,40}")) return "Checking the fields of " + resource;
            } catch (JsonProcessingException ignored) {
                // fall through to the general label
            }
        }
        return STEP_LABELS.getOrDefault(tool, "Looking it up");
    }

    /** The provider, or the host running the model, failed to answer: worth trying again. */
    private static final class Outage extends RuntimeException {
        final String code;

        Outage(String code) {
            super("provider failure", null, false, false);
            this.code = code;
        }
    }

    /** The provider answered 429: how long it asks us to wait, and whether it's the daily limit (waiting won't help). */
    private static final class RateLimited extends RuntimeException {
        final double retryAfterSeconds;
        final boolean daily;

        RateLimited(double retryAfterSeconds, boolean daily) {
            super("rate limited", null, false, false);
            this.retryAfterSeconds = retryAfterSeconds;
            this.daily = daily;
        }
    }

    void sleep(double seconds) {
        try {
            Thread.sleep((long) (seconds * 1000) + 250);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "The AI request was interrupted.");
        }
    }

    private JsonNode completeOnce(ArrayNode messages, List<Map<String, Object>> toolDefinitions) {
        ObjectNode body = JSON.createObjectNode();
        body.put("model", model);
        body.set("messages", messages);
        if (!toolDefinitions.isEmpty()) {
            body.set("tools", JSON.valueToTree(toolDefinitions));
            body.put("tool_choice", "auto");
        }
        body.put("temperature", 0.2);
        body.put("max_tokens", MAX_ANSWER_TOKENS);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey);
        try {
            String response = http.postForObject(baseUrl + "/chat/completions",
                    new HttpEntity<>(body.toString(), headers), String.class);
            JsonNode reply = JSON.readTree(response == null ? "{}" : response);
            // OpenRouter can answer 200 with an error instead of choices when the model's host fails.
            if (reply.hasNonNull("error") && reply.path("choices").isEmpty()) {
                String code = reply.path("error").path("code").asText("unknown");
                log.warn("AI Assistant request failed with error code {}: {}", code,
                        truncate(reply.path("error").path("message").asText(""), 200));
                throw new Outage(code);
            }
            return reply;
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            log.warn("AI Assistant request failed with status {}", status);
            if (status == 401 || status == 403) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                        "The AI service rejected the API key. Check ASSISTANT_API_KEY (or GROQ_API_KEY) on the backend.");
            }
            if (status == 429) {
                String error = e.getResponseBodyAsString();
                // The provider's message names the limit (e.g. "tokens per minute (TPM)"); it holds no patient data.
                java.util.regex.Matcher message = JSON_MESSAGE.matcher(error);
                log.warn("AI Assistant hit the provider's rate limit: {}", truncate(message.find() ? message.group(1) : error, 300));
                String lower = error.toLowerCase(Locale.ROOT);
                boolean daily = lower.contains("per day") || lower.contains("per-day") || lower.contains("(tpd)") || lower.contains("(rpd)");
                throw new RateLimited(retryAfter(e.getResponseHeaders()), daily);
            }
            if (status >= 500) {
                java.util.regex.Matcher message = JSON_MESSAGE.matcher(e.getResponseBodyAsString());
                log.warn("AI Assistant provider failure {}: {}", status, message.find() ? truncate(message.group(1), 200) : "no details");
                throw new Outage(String.valueOf(status));
            }
            if (status == 402) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "The AI service account is out of credit.");
            }
            if (status == 400 && e.getResponseBodyAsString().contains("tool_use_failed")) {
                throw new ApiException(HttpStatus.BAD_GATEWAY,
                        "The AI model couldn't work out how to look that up. Try rephrasing the question.");
            }
            throw new ApiException(HttpStatus.BAD_GATEWAY, "The AI service returned an error (" + status + ").");
        } catch (ResourceAccessException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Could not reach the AI service. Check the backend's internet connection.");
        } catch (JsonProcessingException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "The AI service sent a response that couldn't be read.");
        }
    }

    /** Seconds from the retry-after header (it may have a fraction); 0 when absent. */
    static double retryAfter(HttpHeaders headers) {
        String value = headers == null ? null : headers.getFirst("retry-after");
        if (value == null || value.isBlank()) return 0;
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String truncate(String text, int max) {
        return text.length() > max ? text.substring(0, max) + "…" : text;
    }

    private String runTool(String name, String arguments, Set<Permission> permissions,
                           Set<String> toolsUsed, Map<Long, PatientRef> patients) {
        toolsUsed.add(name);
        try {
            JsonNode input = arguments == null || arguments.isBlank() ? JSON.createObjectNode() : JSON.readTree(arguments);
            String content = tools.run(name, input, permissions);
            collectPatients(content, patients);
            return content;
        } catch (Exception e) {
            log.warn("AI Assistant tool {} failed: {}", name, e.getClass().getSimpleName());
            return "Error: " + e.getMessage();
        }
    }

    /** Patients mentioned in tool results (pat_num + name), for links under the answer. */
    private static void collectPatients(String json, Map<Long, PatientRef> patients) {
        try {
            collect(JSON.readTree(json), patients);
        } catch (JsonProcessingException ignored) {
            // truncated or non-JSON result: no links
        }
    }

    private static void collect(JsonNode node, Map<Long, PatientRef> patients) {
        if (patients.size() >= 10 || node == null) return;
        if (node.isArray()) {
            node.forEach(child -> collect(child, patients));
        } else if (node.isObject()) {
            JsonNode patNum = node.has("pat_num") ? node.get("pat_num") : node.get("PatNum");
            JsonNode name = node.has("patient") ? node.get("patient") : node.get("name");
            if (patNum != null && patNum.canConvertToLong() && patNum.asLong() != 0
                    && name != null && name.isTextual() && !name.asText().isBlank()) {
                patients.putIfAbsent(patNum.asLong(), new PatientRef(patNum.asLong(), name.asText()));
            }
            node.fields().forEachRemaining(entry -> {
                if (entry.getValue().isContainerNode()) collect(entry.getValue(), patients);
            });
        }
    }

    private static ArrayNode toMessages(List<Turn> history) {
        if (history == null || history.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Ask a question first.");
        }
        List<Turn> recent = history.size() > MAX_TURNS ? history.subList(history.size() - MAX_TURNS, history.size()) : history;
        ArrayNode messages = JSON.createArrayNode();
        ObjectNode system = messages.addObject();
        system.put("role", "system");
        system.put("content", SYSTEM_PROMPT + "\nToday is "
                + LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE, yyyy-MM-dd", Locale.ENGLISH)) + ".");
        String lastRole = null;
        for (Turn turn : recent) {
            String text = turn.text() == null ? "" : turn.text().trim();
            if (text.isEmpty()) continue;
            if (text.length() > MAX_TURN_CHARS) text = text.substring(0, MAX_TURN_CHARS);
            String role = "assistant".equalsIgnoreCase(turn.role()) ? "assistant" : "user";
            // The conversation must start with the user.
            if (lastRole == null && role.equals("assistant")) continue;
            ObjectNode message = messages.addObject();
            message.put("role", role);
            message.put("content", text);
            lastRole = role;
        }
        if (!"user".equals(lastRole)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, lastRole == null
                    ? "Ask a question first." : "The last message must be a question from the user.");
        }
        return messages;
    }

    private Answer finish(long started, Set<String> toolsUsed, Map<Long, PatientRef> patients, String text) {
        // No question, answer or patient data in the logs: only what ran and how long it took.
        log.info("AI Assistant answered in {} ms using tools {}", System.currentTimeMillis() - started, toolsUsed);
        return new Answer(text, List.copyOf(toolsUsed), List.copyOf(patients.values()));
    }
}

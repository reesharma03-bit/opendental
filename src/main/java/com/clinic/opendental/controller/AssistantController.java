package com.clinic.opendental.controller;

import com.clinic.opendental.exception.ApiException;
import com.clinic.opendental.security.CurrentUser;
import com.clinic.opendental.service.Impl.AssistantService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI Assistant for the dashboard.
 *
 * GET  /api/assistant/status   whether the assistant is set up (an API key is configured)
 * POST /api/assistant          {"messages": [{"role": "user"|"assistant", "text": "..."}]}
 *                              -> {"answer": "...", "toolsUsed": [...], "patients": [{"patNum", "name"}]}
 * POST /api/assistant/stream   same request; answers as newline-delimited JSON, one event per line, so the
 *                              dashboard can show what the assistant is doing while it works:
 *                              {"type":"step","text":"Searching the practice database"} ... then
 *                              {"type":"answer", ...the answer above...} or {"type":"error","message":"...","status":429}
 */
@RestController
@RequestMapping("/api/assistant")
@RequiredArgsConstructor
@Slf4j
public class AssistantController {

    private final AssistantService assistantService;
    private final ObjectMapper json;

    public record AskRequest(List<AssistantService.Turn> messages) {
    }

    /** The browser went away mid-answer: stop working on it. */
    private static final class ClientGone extends RuntimeException {
        ClientGone() {
            super("client disconnected", null, false, false);
        }
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(Map.of("configured", assistantService.configured()));
    }

    @PostMapping
    public ResponseEntity<AssistantService.Answer> ask(@RequestBody AskRequest request) {
        return ResponseEntity.ok(assistantService.ask(request.messages(), CurrentUser.permissions()));
    }

    /**
     * Written from the request's own thread (the clinic and the user's role are looked up from it),
     * flushing after every event.
     */
    @PostMapping("/stream")
    public void askStream(@RequestBody AskRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/x-ndjson");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        // nginx would otherwise hold the steps back until the answer is complete
        response.setHeader("X-Accel-Buffering", "no");
        PrintWriter out = response.getWriter();
        try {
            AssistantService.Answer answer = assistantService.ask(request.messages(), CurrentUser.permissions(),
                    step -> send(out, Map.of("type", "step", "text", step)));
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("type", "answer");
            event.put("answer", answer.answer());
            event.put("toolsUsed", answer.toolsUsed());
            event.put("patients", answer.patients());
            send(out, event);
        } catch (ClientGone e) {
            log.info("AI Assistant answer abandoned: the browser disconnected");
        } catch (ApiException e) {
            sendQuietly(out, Map.of("type", "error", "message", e.getMessage(), "status", e.getStatus().value()));
        } catch (RuntimeException e) {
            log.warn("AI Assistant failed: {}", e.getClass().getSimpleName(), e);
            sendQuietly(out, Map.of("type", "error", "message", "Something went wrong answering that. Please try again.",
                    "status", 500));
        }
    }

    private void send(PrintWriter out, Map<String, Object> event) {
        try {
            out.write(json.writeValueAsString(event));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        out.write('\n');
        out.flush();
        if (out.checkError()) throw new ClientGone();
    }

    private void sendQuietly(PrintWriter out, Map<String, Object> event) {
        try {
            send(out, event);
        } catch (ClientGone ignored) {
            // nobody left to tell
        }
    }
}

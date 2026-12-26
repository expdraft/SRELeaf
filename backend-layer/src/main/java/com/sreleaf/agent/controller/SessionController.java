package com.sreleaf.agent.controller;

import com.sreleaf.agent.common.Result;
import com.sreleaf.agent.dto.CreateSessionRequest;
import com.sreleaf.agent.dto.MessageResponse;
import com.sreleaf.agent.dto.RenameSessionRequest;
import com.sreleaf.agent.dto.SessionResponse;
import com.sreleaf.agent.entity.ChatSession;
import com.sreleaf.agent.security.UserContext;
import com.sreleaf.agent.services.SessionService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/sessions")
public class SessionController {

    private final SessionService sessionService;

    public SessionController(SessionService sessionService) {
        this.sessionService = sessionService;
    }

    @PostMapping
    public Result<SessionResponse> createSession(@RequestBody(required = false) CreateSessionRequest request) {
        Long userId = UserContext.requireUserId();
        String title = request != null ? request.title() : null;
        ChatSession session = sessionService.createSession(userId, title);
        return Result.ok(SessionResponse.from(session));
    }

    @GetMapping
    public Result<List<SessionResponse>> listSessions() {
        Long userId = UserContext.requireUserId();
        return Result.ok(sessionService.listSessions(userId));
    }

    @GetMapping("/{sessionId}/messages")
    public Result<List<MessageResponse>> listMessages(@PathVariable("sessionId") Long sessionId) {
        Long userId = UserContext.requireUserId();
        return Result.ok(sessionService.listMessages(userId, sessionId));
    }

    @PutMapping("/{sessionId}")
    public Result<SessionResponse> renameSession(@PathVariable("sessionId") Long sessionId,
                                                 @RequestBody RenameSessionRequest request) {
        Long userId = UserContext.requireUserId();
        String title = request != null ? request.title() : null;
        return Result.ok(sessionService.renameSession(userId, sessionId, title));
    }

    @DeleteMapping("/{sessionId}")
    public Result<Void> deleteSession(@PathVariable("sessionId") Long sessionId) {
        Long userId = UserContext.requireUserId();
        sessionService.deleteSession(userId, sessionId);
        return Result.ok();
    }
}

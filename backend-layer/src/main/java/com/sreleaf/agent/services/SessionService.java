package com.sreleaf.agent.services;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sreleaf.agent.common.BusinessException;
import com.sreleaf.agent.dto.MessageResponse;
import com.sreleaf.agent.dto.SessionResponse;
import com.sreleaf.agent.entity.ChatMessage;
import com.sreleaf.agent.entity.ChatSession;
import com.sreleaf.agent.mapper.ChatMessageMapper;
import com.sreleaf.agent.mapper.ChatSessionMapper;
import com.sreleaf.agent.security.MemoryIdUtil;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

@Service
public class SessionService {

    public static final String DEFAULT_SESSION_TITLE = "新对话";
    private static final int MAX_TITLE_LENGTH = 128;
    private static final int AUTO_TITLE_MAX_CHARS = 20;

    private final ChatSessionMapper chatSessionMapper;
    private final ChatMessageMapper chatMessageMapper;
    private final ChatMemoryStore chatMemoryStore;

    public SessionService(ChatSessionMapper chatSessionMapper,
                          ChatMessageMapper chatMessageMapper,
                          ChatMemoryStore chatMemoryStore) {
        this.chatSessionMapper = chatSessionMapper;
        this.chatMessageMapper = chatMessageMapper;
        this.chatMemoryStore = chatMemoryStore;
    }

    public ChatSession createSession(Long userId, String rawTitle) {
        String title = normalizeOptionalTitle(rawTitle);
        ChatSession session = new ChatSession();
        session.setUserId(userId);
        session.setTitle(title);
        session.setDeleted(0);
        chatSessionMapper.insert(session);
        return session;
    }

    public List<SessionResponse> listSessions(Long userId) {
        List<ChatSession> sessions = chatSessionMapper.selectList(
                new LambdaQueryWrapper<ChatSession>()
                        .eq(ChatSession::getUserId, userId)
                        .orderByDesc(ChatSession::getUpdatedAt)
                        .orderByDesc(ChatSession::getId)
        );
        return sessions.stream().map(SessionResponse::from).toList();
    }

    public ChatSession requireOwnedSession(Long userId, Long sessionId) {
        if (sessionId == null || sessionId <= 0) {
            throw new BusinessException(400, "无效的会话 ID");
        }
        ChatSession session = chatSessionMapper.selectOne(
                new LambdaQueryWrapper<ChatSession>()
                        .eq(ChatSession::getId, sessionId)
                        .eq(ChatSession::getUserId, userId)
        );
        if (session == null) {
            throw new BusinessException(404, "会话不存在或无权访问");
        }
        return session;
    }

    public List<MessageResponse> listMessages(Long userId, Long sessionId) {
        requireOwnedSession(userId, sessionId);
        List<ChatMessage> messages = chatMessageMapper.selectList(
                new LambdaQueryWrapper<ChatMessage>()
                        .eq(ChatMessage::getSessionId, sessionId)
                        .eq(ChatMessage::getUserId, userId)
                        .orderByAsc(ChatMessage::getCreatedAt)
                        .orderByAsc(ChatMessage::getId)
        );
        return messages.stream().map(MessageResponse::from).toList();
    }

    public SessionResponse renameSession(Long userId, Long sessionId, String rawTitle) {
        String title = normalizeRequiredTitle(rawTitle);
        ChatSession session = requireOwnedSession(userId, sessionId);
        session.setTitle(title);
        session.setUpdatedAt(LocalDateTime.now());
        chatSessionMapper.updateById(session);
        return SessionResponse.from(session);
    }

    public void deleteSession(Long userId, Long sessionId) {
        ChatSession session = requireOwnedSession(userId, sessionId);
        chatSessionMapper.deleteById(session.getId());
        chatMemoryStore.deleteMessages(MemoryIdUtil.format(userId, session.getId()));
    }

    public ChatMessage recordUserMessageAndAutoTitle(ChatSession session, String query) {
        Long existingCount = chatMessageMapper.selectCount(
                new LambdaQueryWrapper<ChatMessage>()
                        .eq(ChatMessage::getSessionId, session.getId())
                        .eq(ChatMessage::getUserId, session.getUserId())
        );

        ChatMessage userMessage = new ChatMessage();
        userMessage.setSessionId(session.getId());
        userMessage.setUserId(session.getUserId());
        userMessage.setRole(ChatMessage.ROLE_USER);
        userMessage.setContent(query);
        chatMessageMapper.insert(userMessage);

        boolean isFirstTurn = existingCount == null || existingCount == 0L;
        if (isFirstTurn && isDefaultTitle(session.getTitle())) {
            String autoTitle = buildAutoTitle(query);
            if (!autoTitle.isEmpty()) {
                session.setTitle(autoTitle);
            }
        }
        session.setUpdatedAt(LocalDateTime.now());
        chatSessionMapper.updateById(session);
        return userMessage;
    }

    public ChatMessage recordAssistantMessage(ChatSession session, String reply, long latencyMs) {
        return recordAssistantMessage(session, reply, null, latencyMs);
    }

    public ChatMessage recordAssistantMessage(ChatSession session, String reply, Integer tokenCount, long latencyMs) {
        ChatMessage assistantMessage = new ChatMessage();
        assistantMessage.setSessionId(session.getId());
        assistantMessage.setUserId(session.getUserId());
        assistantMessage.setRole(ChatMessage.ROLE_ASSISTANT);
        assistantMessage.setContent(reply);
        assistantMessage.setTokenCount(tokenCount);
        assistantMessage.setLatencyMs(latencyMs);
        chatMessageMapper.insert(assistantMessage);

        session.setUpdatedAt(LocalDateTime.now());
        chatSessionMapper.updateById(session);
        return assistantMessage;
    }

    private String normalizeOptionalTitle(String rawTitle) {
        if (rawTitle == null || rawTitle.trim().isEmpty()) {
            return DEFAULT_SESSION_TITLE;
        }
        String trimmed = rawTitle.trim();
        if (trimmed.length() > MAX_TITLE_LENGTH) {
            throw new BusinessException(400, "会话标题不能超过 128 个字符");
        }
        return trimmed;
    }

    private String normalizeRequiredTitle(String rawTitle) {
        if (rawTitle == null || rawTitle.trim().isEmpty()) {
            throw new BusinessException(400, "会话标题不能为空");
        }
        String trimmed = rawTitle.trim();
        if (trimmed.length() > MAX_TITLE_LENGTH) {
            throw new BusinessException(400, "会话标题不能超过 128 个字符");
        }
        return trimmed;
    }

    private boolean isDefaultTitle(String title) {
        return title == null || title.trim().isEmpty() || DEFAULT_SESSION_TITLE.equals(title.trim());
    }

    private String buildAutoTitle(String query) {
        String normalized = query == null ? "" : query.trim().replaceAll("\\s+", " ");
        if (normalized.isEmpty()) {
            return DEFAULT_SESSION_TITLE;
        }
        int codePointCount = normalized.codePointCount(0, normalized.length());
        if (codePointCount <= AUTO_TITLE_MAX_CHARS) {
            return normalized;
        }
        int endIndex = normalized.offsetByCodePoints(0, AUTO_TITLE_MAX_CHARS);
        return normalized.substring(0, endIndex);
    }
}

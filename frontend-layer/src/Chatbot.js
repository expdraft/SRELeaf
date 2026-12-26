import React, { useState, useRef, useEffect, useCallback } from 'react';
import { FaPaperPlane, FaPlus, FaTrash, FaSignOutAlt, FaComments, FaBook } from 'react-icons/fa';
import AuthModal from './AuthModal';
import KnowledgeBaseDrawer from './KnowledgeBaseDrawer';
import {
    authApi,
    sessionApi,
    chatApi,
    getToken,
    clearToken,
    setUnauthorizedHandler,
    getErrorMessage
} from './api';
import './Chatbot.css';

const NODE_LABELS = {
    intentRouter: '意图路由',
    ragRetrieve: '检索重排',
    ragGenerate: '草稿生成',
    confidenceCheck: '置信度自检',
    rewriteQuery: '检索改写',
    rejectFallback: '安全拒答',
    toolExecute: '工具执行',
    directChat: '直接回答'
};

const formatStepChip = (step) => {
    const label = NODE_LABELS[step.node] || step.node;
    if (step.node === 'intentRouter' && step.summary) {
        const tag = step.summary.replace(/^识别为\s*/, '');
        return `${label}(${tag})`;
    }
    if (step.node === 'confidenceCheck' && step.summary) {
        const match = step.summary.match(/(PASS|RETRY|REJECT)/);
        return match ? `${label}(${match[1]})` : label;
    }
    return label;
};

const mapServerMessage = (msg) => ({
    id: msg.id,
    text: msg.content,
    sender: msg.role === 'USER' ? 'user' : 'ai',
    elapsed: msg.latencyMs || null
});

const Chatbot = () => {
    const [user, setUser] = useState(null);
    const [authChecking, setAuthChecking] = useState(Boolean(getToken()));
    const [authNotice, setAuthNotice] = useState('');

    const [sessions, setSessions] = useState([]);
    const [activeSessionId, setActiveSessionId] = useState(null);
    const [messages, setMessages] = useState([]);
    const [messagesLoading, setMessagesLoading] = useState(false);

    const [input, setInput] = useState('');
    const [chatMode, setChatMode] = useState('fast');
    const [sending, setSending] = useState(false);
    const [errorBanner, setErrorBanner] = useState('');
    const [kbOpen, setKbOpen] = useState(false);

    const chatboxRef = useRef(null);
    const loadSeqRef = useRef(0);
    const streamAbortRef = useRef(null);

    const abortActiveStream = useCallback(() => {
        if (streamAbortRef.current) {
            streamAbortRef.current.abort();
            streamAbortRef.current = null;
        }
    }, []);

    const resetWorkspace = useCallback(() => {
        abortActiveStream();
        setUser(null);
        setSessions([]);
        setActiveSessionId(null);
        setMessages([]);
        setInput('');
        setSending(false);
        setErrorBanner('');
        setKbOpen(false);
    }, [abortActiveStream]);

    const loadSessionMessages = useCallback(async (sessionId) => {
        if (!sessionId) {
            setMessages([]);
            return;
        }
        const seq = ++loadSeqRef.current;
        setMessagesLoading(true);
        setErrorBanner('');
        try {
            const list = await sessionApi.messages(sessionId);
            if (seq === loadSeqRef.current) {
                setMessages(list.map(mapServerMessage));
            }
        } catch (err) {
            if (seq === loadSeqRef.current && err?.response?.status !== 401) {
                setErrorBanner(getErrorMessage(err, '加载会话历史消息失败'));
            }
        } finally {
            if (seq === loadSeqRef.current) {
                setMessagesLoading(false);
            }
        }
    }, []);

    const bootstrapSessions = useCallback(async () => {
        try {
            const list = await sessionApi.list();
            setSessions(list);
            if (list.length > 0) {
                setActiveSessionId(list[0].id);
                await loadSessionMessages(list[0].id);
            } else {
                setActiveSessionId(null);
                setMessages([]);
            }
        } catch (err) {
            if (err?.response?.status !== 401) {
                setErrorBanner(getErrorMessage(err, '获取会话列表失败'));
            }
        }
    }, [loadSessionMessages]);

    useEffect(() => {
        setUnauthorizedHandler((msg) => {
            resetWorkspace();
            setAuthChecking(false);
            setAuthNotice(msg || '登录状态已失效，请重新登录');
        });
        return () => setUnauthorizedHandler(null);
    }, [resetWorkspace]);

    useEffect(() => {
        if (!getToken()) {
            setAuthChecking(false);
            return;
        }
        let cancelled = false;
        (async () => {
            try {
                const profile = await authApi.me();
                if (!cancelled) {
                    setUser(profile);
                    setAuthNotice('');
                    await bootstrapSessions();
                }
            } catch (err) {
                if (!cancelled && err?.response?.status !== 401) {
                    clearToken();
                    setAuthNotice('无法验证登录状态，请重新登录');
                }
            } finally {
                if (!cancelled) {
                    setAuthChecking(false);
                }
            }
        })();
        return () => {
            cancelled = true;
        };
    }, [bootstrapSessions]);

    useEffect(() => {
        return () => abortActiveStream();
    }, [abortActiveStream]);

    useEffect(() => {
        if (chatboxRef.current) {
            chatboxRef.current.scrollTop = chatboxRef.current.scrollHeight;
        }
    }, [messages, sending]);

    const handleAuthSuccess = async (profile) => {
        setAuthNotice('');
        setErrorBanner('');
        setUser(profile);
        await bootstrapSessions();
    };

    const handleLogout = () => {
        clearToken();
        resetWorkspace();
        setAuthNotice('');
    };

    const handleNewSession = async () => {
        if (sending) return;
        setErrorBanner('');
        try {
            const created = await sessionApi.create();
            setSessions((prev) => [created, ...prev]);
            setActiveSessionId(created.id);
            setMessages([]);
        } catch (err) {
            if (err?.response?.status !== 401) {
                setErrorBanner(getErrorMessage(err, '新建会话失败'));
            }
        }
    };

    const handleSelectSession = async (sessionId) => {
        if (sending || sessionId === activeSessionId) return;
        setActiveSessionId(sessionId);
        await loadSessionMessages(sessionId);
    };

    const handleDeleteSession = async (e, sessionId) => {
        e.stopPropagation();
        if (sending) return;
        setErrorBanner('');
        try {
            await sessionApi.remove(sessionId);
            const remaining = sessions.filter((s) => s.id !== sessionId);
            setSessions(remaining);
            if (activeSessionId === sessionId) {
                if (remaining.length > 0) {
                    setActiveSessionId(remaining[0].id);
                    await loadSessionMessages(remaining[0].id);
                } else {
                    setActiveSessionId(null);
                    setMessages([]);
                }
            }
        } catch (err) {
            if (err?.response?.status !== 401) {
                setErrorBanner(getErrorMessage(err, '删除会话失败'));
            }
        }
    };

    const upsertSession = useCallback((sessionId, title) => {
        if (!sessionId) return;
        setSessions((prev) => {
            const existing = prev.find((s) => s.id === sessionId);
            const updatedItem = existing
                ? { ...existing, title: title || existing.title }
                : { id: sessionId, title: title || '新对话' };
            return [updatedItem, ...prev.filter((s) => s.id !== sessionId)];
        });
    }, []);

    const handleSend = async () => {
        const trimmed = input.trim();
        if (!trimmed || sending) return;

        setErrorBanner('');
        setSending(true);

        const now = Date.now();
        const tempUserId = `temp-user-${now}`;
        const tempAiId = `temp-ai-${now}`;
        let receivedError = false;

        setMessages((prev) => [
            ...prev,
            { id: tempUserId, text: trimmed, sender: 'user' },
            { id: tempAiId, text: '', sender: 'ai', streaming: true, mode: chatMode, steps: [], elapsed: null }
        ]);
        setInput('');

        const controller = new AbortController();
        streamAbortRef.current = controller;

        try {
            await chatApi.stream({
                sessionId: activeSessionId,
                query: trimmed,
                mode: chatMode,
                signal: controller.signal,
                onEvent: (event) => {
                    if (!event || !event.type) return;

                    if (event.type === 'session') {
                        if (event.sessionId) {
                            setActiveSessionId(event.sessionId);
                            upsertSession(event.sessionId, event.sessionTitle);
                        }
                    } else if (event.type === 'step') {
                        const nextStep = {
                            node: event.node,
                            summary: event.summary || '',
                            elapsedMs: event.elapsedMs ?? 0
                        };
                        setMessages((prev) =>
                            prev.map((m) =>
                                m.id === tempAiId
                                    ? { ...m, steps: [...(m.steps || []), nextStep] }
                                    : m
                            )
                        );
                    } else if (event.type === 'token') {
                        const chunk = event.content || '';
                        if (!chunk) return;
                        setMessages((prev) =>
                            prev.map((m) =>
                                m.id === tempAiId ? { ...m, text: m.text + chunk } : m
                            )
                        );
                    } else if (event.type === 'done') {
                        setMessages((prev) =>
                            prev.map((m) =>
                                m.id === tempAiId
                                    ? {
                                        ...m,
                                        serverId: event.messageId,
                                        streaming: false,
                                        elapsed: event.latencyMs ?? null,
                                        steps: Array.isArray(event.traceSteps) && event.traceSteps.length > 0
                                            ? event.traceSteps
                                            : m.steps
                                    }
                                    : m
                            )
                        );
                        if (event.sessionId) {
                            setActiveSessionId(event.sessionId);
                            upsertSession(event.sessionId, event.sessionTitle);
                        }
                    } else if (event.type === 'error') {
                        receivedError = true;
                        setErrorBanner(event.message || '流式生成失败，请稍后重试');
                        setMessages((prev) =>
                            prev
                                .map((m) => (m.id === tempAiId ? { ...m, streaming: false } : m))
                                .filter((m) => !(m.id === tempAiId && !m.text))
                        );
                    }
                }
            });
        } catch (err) {
            if (err?.name !== 'AbortError' && !err?.isUnauthorized) {
                receivedError = true;
                setErrorBanner(getErrorMessage(err, '流式请求失败，请稍后重试'));
            }
        } finally {
            if (streamAbortRef.current === controller) {
                streamAbortRef.current = null;
            }
            setMessages((prev) =>
                prev
                    .map((m) => (m.id === tempAiId && m.streaming ? { ...m, streaming: false } : m))
                    .filter((m) => !(receivedError && m.id === tempAiId && !m.text))
            );
            setSending(false);
        }
    };

    const handleKeyDown = (e) => {
        if (e.key === 'Enter' && !e.shiftKey) {
            e.preventDefault();
            handleSend();
        }
    };

    const formatElapsed = (ms) => {
        if (ms == null) return null;
        return ms < 1000 ? `${ms} ms` : `${(ms / 1000).toFixed(1)}s`;
    };

    const activeSession = sessions.find((s) => s.id === activeSessionId);

    if (authChecking) {
        return (
            <div className="auth-overlay">
                <div className="auth-card auth-loading">正在验证登录状态...</div>
            </div>
        );
    }

    if (!user) {
        return <AuthModal notice={authNotice} onAuthSuccess={handleAuthSuccess} />;
    }

    return (
        <div className="workspace-layout">
            <aside className="sidebar">
                <div className="sidebar-brand">
                    <h1 className="chat-title">SRELeaf</h1>
                    <p className="chat-subtitle">企业智能研发与运维助手</p>
                </div>

                <button
                    type="button"
                    className="new-session-btn"
                    onClick={handleNewSession}
                    disabled={sending}
                >
                    <FaPlus />
                    <span>新建对话</span>
                </button>

                <div className="session-list">
                    {sessions.length === 0 ? (
                        <div className="session-empty">暂无历史会话，点击上方新建</div>
                    ) : (
                        sessions.map((session) => (
                            <div
                                key={session.id}
                                className={`session-item ${session.id === activeSessionId ? 'active' : ''}`}
                                onClick={() => handleSelectSession(session.id)}
                                title={session.title}
                            >
                                <FaComments className="session-icon" />
                                <span className="session-title">{session.title}</span>
                                <button
                                    type="button"
                                    className="session-delete-btn"
                                    aria-label="删除会话"
                                    title="删除会话"
                                    onClick={(e) => handleDeleteSession(e, session.id)}
                                >
                                    <FaTrash />
                                </button>
                            </div>
                        ))
                    )}
                </div>

                <div className="sidebar-footer">
                    <div className="user-badge" title={user.username}>
                        <span className="user-name">{user.nickname || user.username}</span>
                        <span className="user-username">@{user.username}</span>
                    </div>
                    <button
                        type="button"
                        className="logout-btn"
                        onClick={handleLogout}
                        title="退出登录"
                        aria-label="退出登录"
                    >
                        <FaSignOutAlt />
                    </button>
                </div>
            </aside>

            <main className="chatbot-container">
                <div className="chat-header">
                    <div className="chat-brand">
                        <h2 className="active-session-title">
                            {activeSession ? activeSession.title : 'SRELeaf 智能研发与运维对话'}
                        </h2>
                    </div>
                    <button
                        type="button"
                        className={`kb-toggle-btn ${kbOpen ? 'active' : ''}`}
                        onClick={() => setKbOpen((prev) => !prev)}
                    >
                        <FaBook />
                        <span>知识库管理</span>
                    </button>
                </div>

                {errorBanner && <div className="chat-error-banner">{errorBanner}</div>}

                <div className="chatbox" ref={chatboxRef}>
                    {messagesLoading ? (
                        <div className="chat-empty-hint">正在加载历史消息...</div>
                    ) : messages.length === 0 ? (
                        <div className="chat-empty-hint">
                            欢迎使用 SRELeaf，请输入研发文档查询、故障排查或运维问题开始对话。
                        </div>
                    ) : (
                        messages.map((message, index) => (
                            <div key={message.id || index} className={`message-container ${message.sender}`}>
                                <img
                                    src={message.sender === 'user' ? 'user-icon.png' : 'ai-assistant.png'}
                                    alt={message.sender === 'user' ? '用户头像' : 'SRELeaf 头像'}
                                    className="avatar"
                                />
                                <div className={`message-content-col ${message.sender}`}>
                                    {message.sender === 'ai' && Array.isArray(message.steps) && message.steps.length > 0 && (
                                        <details className="agent-trace-box" open={Boolean(message.streaming)}>
                                            <summary className="agent-trace-summary">
                                                <span className="agent-trace-tag">Agent 轨迹</span>
                                                <span className="agent-trace-chain">
                                                    {message.steps.map(formatStepChip).join(' → ')}
                                                </span>
                                            </summary>
                                            <ul className="agent-trace-list">
                                                {message.steps.map((st, idx) => (
                                                    <li key={`${st.node}-${idx}`} className="agent-trace-item">
                                                        <span className="agent-trace-node">{NODE_LABELS[st.node] || st.node}</span>
                                                        <span className="agent-trace-desc">{st.summary}</span>
                                                        <span className="agent-trace-ms">{st.elapsedMs} ms</span>
                                                    </li>
                                                ))}
                                            </ul>
                                        </details>
                                    )}
                                    <div className={`message ${message.sender}`}>
                                        {message.streaming && !message.text ? (
                                            <span className="streaming-placeholder">
                                                {message.mode === 'agent'
                                                    ? 'Agent 正在编排执行工作流...'
                                                    : '正在检索上下文并生成回答...'}
                                            </span>
                                        ) : (
                                            message.text
                                        )}
                                        {message.streaming && <span className="streaming-cursor" />}
                                        {message.sender === 'ai' && !message.streaming && message.elapsed != null && (
                                            <span className="elapsed-time">
                                                ({formatElapsed(message.elapsed)})
                                            </span>
                                        )}
                                    </div>
                                </div>
                            </div>
                        ))
                    )}
                </div>

                <div className="composer-bar">
                    <div className="mode-switch" role="group" aria-label="对话模式切换">
                        <button
                            type="button"
                            className={`mode-btn ${chatMode === 'fast' ? 'active' : ''}`}
                            onClick={() => setChatMode('fast')}
                            disabled={sending}
                        >
                            极速模式
                        </button>
                        <button
                            type="button"
                            className={`mode-btn ${chatMode === 'agent' ? 'active' : ''}`}
                            onClick={() => setChatMode('agent')}
                            disabled={sending}
                        >
                            Agent 编排
                        </button>
                        <span className="mode-hint">
                            {chatMode === 'agent'
                                ? '意图路由 · 知识库重排自检 · 工具编排'
                                : '低延迟流式直出 · 两级语义缓存'}
                        </span>
                    </div>
                    <div className="input-container">
                        <input
                            type="text"
                            value={input}
                            onChange={(e) => setInput(e.target.value)}
                            onKeyDown={handleKeyDown}
                            placeholder={
                                chatMode === 'agent'
                                    ? 'Agent 编排模式：可查工单、查个人调用统计或基于知识库自检作答...'
                                    : '请输入研发文档查询、故障排查或运维问题...'
                            }
                            disabled={sending}
                        />
                        <button onClick={handleSend} aria-label="发送消息" disabled={sending}>
                            <FaPaperPlane />
                        </button>
                    </div>
                </div>
            </main>

            <KnowledgeBaseDrawer open={kbOpen} onClose={() => setKbOpen(false)} />
        </div>
    );
};

export default Chatbot;

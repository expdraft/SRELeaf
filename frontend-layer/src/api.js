import axios from 'axios';

const TOKEN_STORAGE_KEY = 'sreleaf_jwt_token';

let unauthorizedHandler = null;

export const getToken = () => localStorage.getItem(TOKEN_STORAGE_KEY);

export const setToken = (token) => {
    if (token) {
        localStorage.setItem(TOKEN_STORAGE_KEY, token);
    }
};

export const clearToken = () => {
    localStorage.removeItem(TOKEN_STORAGE_KEY);
};

export const setUnauthorizedHandler = (handler) => {
    unauthorizedHandler = handler;
};

export const triggerUnauthorized = (message = '登录状态已失效，请重新登录') => {
    clearToken();
    if (typeof unauthorizedHandler === 'function') {
        unauthorizedHandler(message);
    }
};

export const getErrorMessage = (error, fallback = '请求失败，请稍后重试') => {
    return error?.response?.data?.message || error?.message || fallback;
};

const apiClient = axios.create({
    timeout: 120000,
    headers: {
        'Content-Type': 'application/json'
    }
});

apiClient.interceptors.request.use((config) => {
    const token = getToken();
    if (token) {
        config.headers = config.headers || {};
        config.headers.Authorization = `Bearer ${token}`;
    }
    if (typeof FormData !== 'undefined' && config.data instanceof FormData && config.headers) {
        if (typeof config.headers.delete === 'function') {
            config.headers.delete('Content-Type');
        } else {
            delete config.headers['Content-Type'];
        }
    }
    return config;
});

apiClient.interceptors.response.use(
    (response) => response,
    (error) => {
        const status = error?.response?.status;
        const requestUrl = error?.config?.url || '';
        const isAuthEndpoint =
            requestUrl.includes('/api/v1/auth/login') ||
            requestUrl.includes('/api/v1/auth/register');

        if (status === 401 && !isAuthEndpoint) {
            const msg = error?.response?.data?.message || '登录状态已失效，请重新登录';
            triggerUnauthorized(msg);
        }
        return Promise.reject(error);
    }
);

const unwrapResult = (response) => response?.data?.data;

export const authApi = {
    register: async (payload) => unwrapResult(await apiClient.post('/api/v1/auth/register', payload)),
    login: async (payload) => unwrapResult(await apiClient.post('/api/v1/auth/login', payload)),
    me: async () => unwrapResult(await apiClient.get('/api/v1/auth/me'))
};

export const sessionApi = {
    list: async () => unwrapResult(await apiClient.get('/api/v1/sessions')) || [],
    create: async (title) => unwrapResult(await apiClient.post('/api/v1/sessions', title ? { title } : {})),
    messages: async (sessionId) => unwrapResult(await apiClient.get(`/api/v1/sessions/${sessionId}/messages`)) || [],
    rename: async (sessionId, title) => unwrapResult(await apiClient.put(`/api/v1/sessions/${sessionId}`, { title })),
    remove: async (sessionId) => unwrapResult(await apiClient.delete(`/api/v1/sessions/${sessionId}`))
};

export const kbApi = {
    upload: async (file) => {
        const formData = new FormData();
        formData.append('file', file);
        return unwrapResult(await apiClient.post('/api/v1/kb/documents', formData));
    },
    list: async (page = 1, size = 20) =>
        unwrapResult(await apiClient.get('/api/v1/kb/documents', { params: { page, size } })),
    get: async (id) => unwrapResult(await apiClient.get(`/api/v1/kb/documents/${id}`)),
    retry: async (id) => unwrapResult(await apiClient.post(`/api/v1/kb/documents/${id}/retry`)),
    remove: async (id) => unwrapResult(await apiClient.delete(`/api/v1/kb/documents/${id}`))
};

export const chatApi = {
    send: async (sessionId, query) =>
        unwrapResult(await apiClient.post(`/api/v1/sessions/${sessionId}/chat`, { query })),

    stream: async ({ sessionId, query, mode = 'fast', signal, onEvent }) => {
        const token = getToken();
        const headers = {
            'Content-Type': 'application/json',
            Accept: 'text/event-stream, application/json'
        };
        if (token) {
            headers.Authorization = `Bearer ${token}`;
        }

        const response = await fetch('/api/v1/chat/stream', {
            method: 'POST',
            headers,
            body: JSON.stringify({
                sessionId: sessionId ?? null,
                query,
                mode: mode || 'fast'
            }),
            signal
        });

        if (response.status === 401) {
            let msg = '登录状态已失效，请重新登录';
            try {
                const body = await response.json();
                if (body?.message) msg = body.message;
            } catch (_) {
                // ignore parse failure on non-JSON 401 body
            }
            triggerUnauthorized(msg);
            const err = new Error(msg);
            err.isUnauthorized = true;
            throw err;
        }

        if (!response.ok) {
            let msg = `请求失败（HTTP ${response.status}）`;
            try {
                const body = await response.json();
                if (body?.message) msg = body.message;
            } catch (_) {
                // ignore parse failure
            }
            throw new Error(msg);
        }

        if (!response.body) {
            throw new Error('当前浏览器不支持流式响应读取');
        }

        const reader = response.body.getReader();
        const decoder = new TextDecoder('utf-8');
        let buffer = '';

        const dispatchLines = (lines) => {
            for (const rawLine of lines) {
                const line = rawLine.replace(/\r$/, '');
                if (!line || line.startsWith(':') || !line.startsWith('data:')) {
                    continue;
                }
                const payload = line.slice(5).trim();
                if (!payload) {
                    continue;
                }
                try {
                    const parsed = JSON.parse(payload);
                    if (typeof onEvent === 'function') {
                        onEvent(parsed);
                    }
                } catch (parseErr) {
                    // skip malformed SSE frame without breaking the stream
                }
            }
        };

        try {
            while (true) {
                const { value, done } = await reader.read();
                if (value) {
                    buffer += decoder.decode(value, { stream: true });
                    const parts = buffer.split('\n');
                    buffer = parts.pop() || '';
                    dispatchLines(parts);
                }
                if (done) {
                    buffer += decoder.decode();
                    if (buffer.trim()) {
                        dispatchLines(buffer.split('\n'));
                    }
                    break;
                }
            }
        } finally {
            reader.releaseLock();
        }
    }
};

export default apiClient;

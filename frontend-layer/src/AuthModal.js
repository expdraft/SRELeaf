import React, { useState } from 'react';
import { authApi, getErrorMessage, setToken } from './api';

const AuthModal = ({ notice, onAuthSuccess }) => {
    const [mode, setMode] = useState('login');
    const [username, setUsername] = useState('');
    const [nickname, setNickname] = useState('');
    const [password, setPassword] = useState('');
    const [submitting, setSubmitting] = useState(false);
    const [error, setError] = useState('');

    const switchMode = (nextMode) => {
        setMode(nextMode);
        setError('');
    };

    const handleSubmit = async (e) => {
        e.preventDefault();
        if (!username.trim() || !password) {
            setError('请输入用户名和密码');
            return;
        }
        setSubmitting(true);
        setError('');

        try {
            const data = mode === 'login'
                ? await authApi.login({ username: username.trim(), password })
                : await authApi.register({
                    username: username.trim(),
                    password,
                    nickname: nickname.trim() || undefined
                });
            if (data?.token) {
                setToken(data.token);
            }
            onAuthSuccess(data?.user || null);
        } catch (err) {
            setError(getErrorMessage(err, mode === 'login' ? '登录失败，请检查账号密码' : '注册失败，请检查输入'));
        } finally {
            setSubmitting(false);
        }
    };

    return (
        <div className="auth-overlay">
            <div className="auth-card">
                <div className="auth-header">
                    <h1>SRELeaf</h1>
                    <p>企业智能研发与运维助手</p>
                </div>

                <div className="auth-tabs">
                    <button
                        type="button"
                        className={`auth-tab ${mode === 'login' ? 'active' : ''}`}
                        onClick={() => switchMode('login')}
                    >
                        账号登录
                    </button>
                    <button
                        type="button"
                        className={`auth-tab ${mode === 'register' ? 'active' : ''}`}
                        onClick={() => switchMode('register')}
                    >
                        注册账号
                    </button>
                </div>

                {notice && <div className="auth-notice">{notice}</div>}
                {error && <div className="auth-error">{error}</div>}

                <form className="auth-form" onSubmit={handleSubmit}>
                    <label className="auth-label">
                        用户名
                        <input
                            type="text"
                            value={username}
                            onChange={(e) => setUsername(e.target.value)}
                            placeholder="3-64 位字母、数字、._-"
                            autoComplete="username"
                            disabled={submitting}
                        />
                    </label>

                    {mode === 'register' && (
                        <label className="auth-label">
                            昵称（选填）
                            <input
                                type="text"
                                value={nickname}
                                onChange={(e) => setNickname(e.target.value)}
                                placeholder="例如：运维工程师"
                                disabled={submitting}
                            />
                        </label>
                    )}

                    <label className="auth-label">
                        密码
                        <input
                            type="password"
                            value={password}
                            onChange={(e) => setPassword(e.target.value)}
                            placeholder="至少 6 位字符"
                            autoComplete={mode === 'login' ? 'current-password' : 'new-password'}
                            disabled={submitting}
                        />
                    </label>

                    <button type="submit" className="auth-submit" disabled={submitting}>
                        {submitting ? '提交中...' : (mode === 'login' ? '登录' : '注册并登录')}
                    </button>
                </form>
            </div>
        </div>
    );
};

export default AuthModal;

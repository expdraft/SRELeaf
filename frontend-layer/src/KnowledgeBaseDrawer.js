import React, { useState, useEffect, useRef, useCallback } from 'react';
import { FaTimes, FaUpload, FaSyncAlt, FaRedo, FaTrash, FaFileAlt } from 'react-icons/fa';
import { kbApi, getErrorMessage } from './api';

const ALLOWED_EXTS = ['pdf', 'md', 'txt'];

const STATUS_META = {
    PENDING: { label: '等待解析', className: 'kb-status-pending' },
    PARSING: { label: '解析中', className: 'kb-status-parsing' },
    READY: { label: '已就绪', className: 'kb-status-ready' },
    FAILED: { label: '解析失败', className: 'kb-status-failed' }
};

const formatFileSize = (bytes) => {
    if (bytes == null) return '-';
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
};

const formatTime = (value) => {
    if (!value) return '';
    return String(value).replace('T', ' ').slice(0, 19);
};

const KnowledgeBaseDrawer = ({ open, onClose }) => {
    const [documents, setDocuments] = useState([]);
    const [total, setTotal] = useState(0);
    const [loading, setLoading] = useState(false);
    const [uploading, setUploading] = useState(false);
    const [busyId, setBusyId] = useState(null);
    const [notice, setNotice] = useState(null);
    const fileInputRef = useRef(null);

    const fetchDocuments = useCallback(async (silent = false) => {
        if (!silent) {
            setLoading(true);
        }
        try {
            const pageData = await kbApi.list(1, 50);
            setDocuments(pageData?.records || []);
            setTotal(pageData?.total ?? 0);
        } catch (err) {
            if (!silent && err?.response?.status !== 401) {
                setNotice({ type: 'error', text: getErrorMessage(err, '获取知识库文档列表失败') });
            }
        } finally {
            if (!silent) {
                setLoading(false);
            }
        }
    }, []);

    useEffect(() => {
        if (open) {
            setNotice(null);
            fetchDocuments(false);
        }
    }, [open, fetchDocuments]);

    const hasInProgress = documents.some(
        (doc) => doc.status === 'PENDING' || doc.status === 'PARSING'
    );

    useEffect(() => {
        if (!open || !hasInProgress) {
            return undefined;
        }
        const timer = setInterval(() => {
            fetchDocuments(true);
        }, 2500);
        return () => clearInterval(timer);
    }, [open, hasInProgress, fetchDocuments]);

    const handleFileChange = async (e) => {
        const file = e.target.files?.[0];
        e.target.value = '';
        if (!file) return;

        const ext = file.name.includes('.')
            ? file.name.split('.').pop().toLowerCase()
            : '';
        if (!ALLOWED_EXTS.includes(ext)) {
            setNotice({ type: 'error', text: '仅支持上传 .pdf、.md、.txt 格式文档' });
            return;
        }

        setUploading(true);
        setNotice(null);
        try {
            const result = await kbApi.upload(file);
            setNotice({
                type: result?.duplicated ? 'info' : 'success',
                text: result?.message || '文档上传成功，已进入解析队列'
            });
            await fetchDocuments(true);
        } catch (err) {
            if (err?.response?.status !== 401) {
                setNotice({ type: 'error', text: getErrorMessage(err, '文档上传失败') });
            }
        } finally {
            setUploading(false);
        }
    };

    const handleRetry = async (docId) => {
        setBusyId(docId);
        setNotice(null);
        try {
            await kbApi.retry(docId);
            setNotice({ type: 'info', text: '已重新提交解析任务' });
            await fetchDocuments(true);
        } catch (err) {
            if (err?.response?.status !== 401) {
                setNotice({ type: 'error', text: getErrorMessage(err, '重新解析失败') });
            }
        } finally {
            setBusyId(null);
        }
    };

    const handleDelete = async (doc) => {
        setBusyId(doc.id);
        setNotice(null);
        try {
            await kbApi.remove(doc.id);
            setDocuments((prev) => prev.filter((item) => item.id !== doc.id));
            setTotal((prev) => Math.max(0, prev - 1));
            setNotice({ type: 'info', text: `已删除文档「${doc.fileName}」` });
        } catch (err) {
            if (err?.response?.status !== 401) {
                setNotice({ type: 'error', text: getErrorMessage(err, '删除文档失败') });
            }
        } finally {
            setBusyId(null);
        }
    };

    if (!open) {
        return null;
    }

    return (
        <aside className="kb-drawer" aria-label="知识库管理">
            <div className="kb-drawer-header">
                <div>
                    <h3 className="kb-drawer-title">知识库管理</h3>
                    <span className="kb-drawer-count">
                        共 {total} 篇文档{hasInProgress ? ' · 自动刷新中' : ''}
                    </span>
                </div>
                <div className="kb-header-actions">
                    <button
                        type="button"
                        className="kb-icon-btn"
                        onClick={() => fetchDocuments(false)}
                        disabled={loading}
                        title="刷新列表"
                        aria-label="刷新列表"
                    >
                        <FaSyncAlt />
                    </button>
                    <button
                        type="button"
                        className="kb-icon-btn"
                        onClick={onClose}
                        title="收起"
                        aria-label="收起知识库管理"
                    >
                        <FaTimes />
                    </button>
                </div>
            </div>

            <div className="kb-upload-area">
                <input
                    ref={fileInputRef}
                    type="file"
                    accept=".pdf,.md,.txt"
                    className="kb-file-input"
                    onChange={handleFileChange}
                />
                <button
                    type="button"
                    className="kb-upload-btn"
                    onClick={() => fileInputRef.current?.click()}
                    disabled={uploading}
                >
                    <FaUpload />
                    <span>{uploading ? '正在上传...' : '上传知识库文档 (.pdf / .md / .txt)'}</span>
                </button>
                <div className="kb-upload-hint">单文件最大 20MB，支持 SHA-256 去重与异步切片入库</div>
            </div>

            {notice && (
                <div className={`kb-notice kb-notice-${notice.type}`}>{notice.text}</div>
            )}

            <div className="kb-doc-list">
                {loading && documents.length === 0 ? (
                    <div className="kb-empty">正在加载文档列表...</div>
                ) : documents.length === 0 ? (
                    <div className="kb-empty">暂无已上传文档，点击上方按钮上传技术手册或运维资料</div>
                ) : (
                    documents.map((doc) => {
                        const statusMeta = STATUS_META[doc.status] || {
                            label: doc.status || '未知',
                            className: 'kb-status-pending'
                        };
                        const isBusy = busyId === doc.id;
                        return (
                            <div key={doc.id} className="kb-doc-card">
                                <div className="kb-doc-top">
                                    <div className="kb-doc-name" title={doc.fileName}>
                                        <FaFileAlt className="kb-doc-icon" />
                                        <span>{doc.fileName}</span>
                                    </div>
                                    <span className={`kb-status-badge ${statusMeta.className}`}>
                                        {statusMeta.label}
                                    </span>
                                </div>
                                <div className="kb-doc-meta">
                                    <span>{formatFileSize(doc.fileSize)}</span>
                                    <span>切片 {doc.chunkCount ?? 0}</span>
                                    <span>{formatTime(doc.createdAt)}</span>
                                </div>
                                {doc.status === 'FAILED' && doc.errorMsg && (
                                    <div className="kb-doc-error" title={doc.errorMsg}>
                                        失败原因：{doc.errorMsg}
                                    </div>
                                )}
                                <div className="kb-doc-actions">
                                    {doc.status === 'FAILED' && (
                                        <button
                                            type="button"
                                            className="kb-action-btn kb-retry-btn"
                                            onClick={() => handleRetry(doc.id)}
                                            disabled={isBusy}
                                        >
                                            <FaRedo />
                                            <span>重试</span>
                                        </button>
                                    )}
                                    <button
                                        type="button"
                                        className="kb-action-btn kb-delete-btn"
                                        onClick={() => handleDelete(doc)}
                                        disabled={isBusy}
                                    >
                                        <FaTrash />
                                        <span>删除</span>
                                    </button>
                                </div>
                            </div>
                        );
                    })
                )}
            </div>
        </aside>
    );
};

export default KnowledgeBaseDrawer;

'use client';

import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import ResourceBrowser from './ResourceBrowser';
import { Tag, Typography, Button, Space, Modal, Form, Input, Select, App, Divider, Tooltip, MenuProps, Popconfirm } from 'antd';
import type { InputRef } from 'antd';
import { DownloadOutlined, CloudUploadOutlined, CopyOutlined, CheckOutlined, WarningOutlined, EditOutlined, SearchOutlined } from '@ant-design/icons';
import { MovieDetailDTO, MovieMetadata, ResourceLink } from '@/types';
import { useAuthStore } from '@/store/authStore';
import { api, apiJson, readApiError } from '@/lib/api';
import { resourceCreatedDate } from '@/lib/resourceCategories';
import { useRouter } from 'next/navigation';
import Link from 'next/link';
import MovieShortcuts from '@/components/admin/MovieShortcuts';
import { useAccountHydrated } from '@/components/AccountPage';
import { MovieInfo, MovieOverview } from './MovieOverview';
import styles from './MovieDetail.module.css';
import RelatedMovies from '@/components/RelatedMovies';
import { useTranslation } from 'react-i18next';
import { inferResourceProvider, insertQuickParam, materializeQuickParam, normalizeResourceUrlWithCode, parseResourceQuickParams, readResourceClipboard, RESOURCE_QUICK_PARAMS } from '@/lib/resourceForm';

type Season = Pick<MovieMetadata, 'id' | 'season' | 'titleCn' | 'titleEn'>;

const { Text } = Typography;
const { Option } = Select;

interface ResourceFormValues {
    name: string;
    type: string;
    url: string;
    code?: string;
    provider?: string;
    quality?: string;
    subtitle?: string;
    fileSize?: string;
    versionNote?: string;
    bindMovieIds?: string[];
}

export default function MovieDetailClient({ data }: { data: MovieDetailDTO }) {
    const userId = useAuthStore(state => state.user?.id);
    return <MovieDetails key={userId} data={data} />;
}

function MovieDetails({ data }: { data: MovieDetailDTO }) {
    const { movie, resources } = data;
    const { user, token } = useAuthStore();
    const hydrated = useAccountHydrated();
    const router = useRouter();
    const { message } = App.useApp();
    const { t, i18n } = useTranslation();

    useEffect(() => {
        if (!token || !movie.id) return;
        void api('/api/ai/views', { method: 'POST', body: JSON.stringify({ movieId: movie.id }) }).catch(() => undefined);
    }, [movie.id, token]);

    // Modal State
    const [isModalOpen, setIsModalOpen] = useState(false);
    const [submitting, setSubmitting] = useState(false);
    const [form] = Form.useForm();
    const nameInputRef = useRef<InputRef>(null);
    const resourceType = Form.useWatch('type', form) || 'DISK';
    const resourceUrl = Form.useWatch('url', form);
    const [resourceItems, setResourceItems] = useState(resources);
    const [editingResource, setEditingResource] = useState<ResourceLink | null>(null);
    const [quickParams, setQuickParams] = useState(RESOURCE_QUICK_PARAMS);
    const formConfigLoadedRef = useRef(false);
    const [bindCandidates, setBindCandidates] = useState<{ value: string; label: string }[]>([]);
    const [bindLoading, setBindLoading] = useState(false);
    const [bindFailed, setBindFailed] = useState(false);
    const bindRequest = useRef<AbortController | null>(null);
    useEffect(() => () => bindRequest.current?.abort(), [isModalOpen]);
    const isP2PType = resourceType === 'MAGNET' || resourceType === 'TORRENT';

    useEffect(() => {
        if (resourceType === 'DISK') {
            const provider = inferResourceProvider(resourceUrl);
            if (provider) form.setFieldValue('provider', provider);
        }
    }, [form, resourceType, resourceUrl]);

    const pasteClipboard = async () => {
        try {
            const parsed = await readResourceClipboard();
            form.setFieldsValue({
                ...(parsed.url ? { url: parsed.url } : {}),
                ...(parsed.code ? { code: parsed.code } : {}),
                ...(parsed.name ? { name: parsed.name } : {}),
                ...(parsed.provider ? { provider: parsed.provider } : {}),
            });
            message.success(t('resourceClipboardPasted'));
        } catch (error) {
            message.error(error instanceof Error ? error.message : t('resourceClipboardFailed'));
        }
    };

    const loadBindCandidates = useCallback(async (keyword = '') => {
        if (!movie.seriesName && !movie.tmdbId) return;
        bindRequest.current?.abort();
        const controller = new AbortController();
        bindRequest.current = controller;
        setBindLoading(true);
        setBindFailed(false);
        try {
            const query = new URLSearchParams({ movieId: movie.id, limit: '50' });
            if (keyword.trim()) query.set('keyword', keyword.trim());
            const items = await apiJson<MovieMetadata[]>('/api/resources/bind-candidates?' + query, { signal: controller.signal });
            if (controller.signal.aborted) return;
            setBindCandidates((items || []).map((item: { id: string; titleCn?: string; titleEn?: string; season?: number; year?: number }) => ({
                value: item.id,
                label: `${item.titleCn || item.titleEn || item.id}${item.season ? ` S${item.season}` : ''}${item.year ? ` (${item.year})` : ''} - ${item.id}`,
            })));
        } catch {
            if (!controller.signal.aborted) {
                setBindFailed(true);
                setBindCandidates([]);
            }
        } finally {
            if (!controller.signal.aborted) setBindLoading(false);
        }
    }, [movie.id, movie.seriesName, movie.tmdbId]);

    const insertParameter = (parameter: string) => {
        const input = nameInputRef.current?.input;
        const current = form.getFieldValue('name') || '';
        const resolvedParameter = materializeQuickParam(parameter, movie.titleCn);
        if (!resolvedParameter) return;
        const result = insertQuickParam(current, resolvedParameter, input?.selectionStart, input?.selectionEnd);
        form.setFieldValue('name', result.value);
        requestAnimationFrame(() => {
            input?.focus();
            input?.setSelectionRange(result.cursor, result.cursor);
        });
    };

    useEffect(() => {
        if (!isModalOpen || formConfigLoadedRef.current) return;
        formConfigLoadedRef.current = true;
        api('/api/resources/form-config').then(async response => {
            if (!response.ok) return;
            const data = await response.json();
            if (Array.isArray(data.quickParams) && data.quickParams.length) {
                setQuickParams(parseResourceQuickParams(data.quickParams.join(',')));
            }
        }).catch(() => undefined);
    }, [isModalOpen]);

    React.useEffect(() => {
        setResourceItems(resources);
        if (!token || !movie.id) return;
        const controller = new AbortController();
        let active = true;
        api(`/api/resources/mine?movieId=${encodeURIComponent(movie.id)}&page=1&size=100`, {
            headers: { Authorization: `Bearer ${token}` },
            signal: controller.signal,
        })
            .then(res => res.ok ? res.json() : null)
            .then(data => {
                if (!active || !Array.isArray(data?.records)) return;
                setResourceItems(prev => {
                    const merged = new Map<number, ResourceLink>();
                    prev.forEach(item => merged.set(item.id, item));
                    data.records.forEach((item: ResourceLink) => {
                        if (String(item.movieId) === String(movie.id)) merged.set(item.id, item);
                    });
                    return Array.from(merged.values());
                });
            })
            .catch(() => {});
        return () => { active = false; controller.abort(); };
    }, [movie.id, token, resources]);

    const [relatedSeasons, setRelatedSeasons] = useState<Season[]>([]);
    const [seasonFailed, setSeasonFailed] = useState(false);
    const [seasonRetry, setSeasonRetry] = useState(0);

    useEffect(() => {
        if (!movie.seriesName) return;
        const controller = new AbortController();
        const query = new URLSearchParams({ name: movie.seriesName, view: 'seasons' });
        apiJson<Season[]>('/api/movies/series?' + query, { signal: controller.signal })
            .then(items => {
                if (!controller.signal.aborted) setRelatedSeasons(items.sort((a, b) => (a.season || 0) - (b.season || 0)));
            })
            .catch(() => { if (!controller.signal.aborted) setSeasonFailed(true); });
        return () => controller.abort();
    }, [movie.seriesName, seasonRetry]);

    const seasonItems: MenuProps['items'] = relatedSeasons.map(s => ({
        key: s.id,
        label: (
            <Link href={`/movie/${encodeURIComponent(s.id)}`} prefetch={false} aria-current={s.id === movie.id ? 'page' : undefined} className={`flex justify-between items-center gap-4 ${s.id === movie.id ? 'text-blue-500 font-bold' : ''}`}>
                <span>{s.season ? (i18n.language === 'zh' ? `第 ${s.season} ${t('season')}` : `${t('season')} ${s.season}`) : s.titleCn || s.titleEn || s.id}</span>
                {s.id === movie.id && <CheckOutlined />}
            </Link>
        )
    }));

    const providers: Record<string, string> = {
        BAIDU: t('baiduNetdisk'), XUNLEI: t('xunleiCloud'), QUARK: t('quarkCloud'),
        ALIYUN: t('aliyunDrive'), OTHER: t('other'),
    };

    const sortedResourceItems = useMemo(() => {
        return [...resourceItems].sort((a, b) => {
            const aOwn = user?.id != null && a.uploaderId === user.id;
            const bOwn = user?.id != null && b.uploaderId === user.id;
            if (aOwn !== bOwn) return aOwn ? -1 : 1;
            return (b.createdAt || '').localeCompare(a.createdAt || '');
        });
    }, [resourceItems, user?.id]);

    const logResourceOperation = (item: ResourceLink, operationType: 'COPY' | 'SHARE') => {
        fetch('/api/monitoring/resource-operation', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ movieId: movie.id, resourceLinkId: item.id, provider: item.provider, operationType }),
            keepalive: true,
        }).catch(() => undefined);
    };

    const handleCopy = async (text: string, item?: ResourceLink) => {
        try {
            await navigator.clipboard.writeText(text);
            if (item) logResourceOperation(item, 'COPY');
            message.success(t('copySuccess'));
        } catch {
            message.error(t('copyFailed'));
        }
    };

    const openCreateResource = () => {
        setEditingResource(null);
        form.resetFields();
        form.setFieldsValue({ type: 'DISK', provider: 'BAIDU' });
        setIsModalOpen(true);
    };

    const openEditResource = (resource: ResourceLink) => {
        setEditingResource(resource);
        form.resetFields();
        form.setFieldsValue({
            name: resource.name,
            type: resource.type || 'DISK',
            url: resource.url,
            code: resource.code,
            provider: resource.provider || 'BAIDU',
            quality: resource.quality,
            subtitle: resource.subtitle,
            fileSize: resource.fileSize,
            versionNote: resource.versionNote,
        });
        setIsModalOpen(true);
    };

    const handleSubmit = async (values: ResourceFormValues) => {
        if (!token) {
            message.error(t('loginRequired'));
            return;
        }
        setSubmitting(true);
        try {
            const payload = {
                movieId: movie.id,
                ...values,
                url: normalizeResourceUrlWithCode(values.url, values.code) || values.url,
                type: values.type || 'DISK',
                provider: values.type === 'DISK' ? (values.provider || 'OTHER') : 'OTHER',
                code: values.type === 'DISK' ? (values.code || '') : '',
            };
            const res = await api(editingResource ? `/api/resources/${editingResource.id}` : '/api/resources', {
                method: editingResource ? 'PUT' : 'POST',
                headers: {
                    'Authorization': `Bearer ${token}`
                },
                body: JSON.stringify(payload)
            });

            if (res.ok) {
                message.success(editingResource ? t('resourceUpdated') : t('resourceSubmittedSuccessfully'));
                if (editingResource) {
                    setResourceItems(prev => prev.map(item => (
                        item.id === editingResource.id
                            ? {
                                ...item,
                                ...payload,
                                auditStatus: user?.role === 'ADMIN' ? item.auditStatus : 0,
                                linkStatus: 'NORMAL',
                                reportCount: 0,
                            }
                            : item
                    )));
                }
                setIsModalOpen(false);
                setEditingResource(null);
                form.resetFields();
                router.refresh();
            } else {
                const msg = await readApiError(res, t('submissionFailed'));
                message.error(`${t('submissionFailed')}: ${msg}`);
            }
        } catch {
            message.error(t('networkError'));
        } finally {
            setSubmitting(false);
        }
    };

    const getLinkPlaceholder = () => {
        switch (resourceType) {
            case 'MAGNET':
                return 'magnet:?xt=urn:btih:…';
            case 'TORRENT':
                return 'https://example.com/movie.torrent';
            case 'ONLINE':
                return 'https://example.com/watch';
            default:
                return 'https://pan.example.com/s/…';
        }
    };

    const getUrlRules = () => {
        if (resourceType === 'MAGNET') {
            return [
                { required: true },
                {
                    validator: (_: unknown, value?: string) => {
                        if (!value || value.toLowerCase().startsWith('magnet:?xt=urn:btih:')) {
                            return Promise.resolve();
                        }
                        return Promise.reject(new Error(t('magnetLinkRequired')));
                    },
                },
            ];
        }
        if (resourceType === 'TORRENT') {
            return [
                { required: true },
                {
                    validator: (_: unknown, value?: string) => {
                        const lowerValue = value?.toLowerCase() || '';
                        if (!value || ((lowerValue.startsWith('http://') || lowerValue.startsWith('https://')) && lowerValue.includes('.torrent'))) {
                            return Promise.resolve();
                        }
                        return Promise.reject(new Error(t('torrentLinkRequired')));
                    },
                },
            ];
        }
        return [{ required: true, type: 'url' as const }];
    };

    const handleReportInvalid = async (item: ResourceLink) => {
        if (!token) {
            message.error(t('loginRequired'));
            return;
        }
        try {
            const res = await api(`/api/resources/${item.id}/report`, {
                method: 'POST',
                headers: { Authorization: `Bearer ${token}` },
                body: JSON.stringify({ reason: t('defaultReportReason') }),
            });
            if (!res.ok) {
                const errText = await readApiError(res, t('operationFailed'));
                message.error(`${t('operationFailed')}: ${errText}`);
                return;
            }
            const data: { linkStatus: string; reportCount: number } = await res.json();
            setResourceItems(prev => prev.map(resource => (
                resource.id === item.id
                    ? { ...resource, linkStatus: data.linkStatus, reportCount: data.reportCount }
                    : resource
            )));
            message.success(t('resourceReported'));
        } catch {
            message.error(t('networkError'));
        }
    };

    const renderLinkStatusTag = (item: ResourceLink) => {
        if (!item.linkStatus || item.linkStatus === 'NORMAL') return null;
        const color = item.linkStatus === 'INVALID' ? 'red' : 'orange';
        const label = item.linkStatus === 'INVALID' ? t('invalid') : t('suspectedInvalid');
        return <Tag color={color} className="m-0">{label}{item.reportCount ? ` ${item.reportCount}` : ''}</Tag>;
    };

    const resourceDisplayName = (item: ResourceLink) => {
        const name = item.name?.trim();
        const generic = !name || ['Magnet Link', 'Torrent File'].includes(name);
        if (!generic) return name;
        const label = item.type === 'MAGNET' ? t('magnet') : item.type === 'TORRENT' ? t('torrent') : t('resource');
        return [movie.titleCn || movie.titleEn || movie.id, label, item.quality].filter(Boolean).join(' ');
    };

    const renderResourceCard = (item: ResourceLink) => (
        <article key={item.id} className={styles.resource}>
            <div className={styles.description}>
                <header>
                    <span className={styles.provider}>
                        {item.type === 'DISK' ? (providers[item.provider?.toUpperCase()] || item.provider || providers.OTHER) : item.type}
                    </span>
                    {renderLinkStatusTag(item)}
                    <h3>{resourceDisplayName(item)}</h3>
                </header>
                <div className={styles.attributes}>
                    <span className={styles.url} title={item.url}>{item.url}</span>
                    {item.code && (
                        <button type="button" onClick={() => handleCopy(item.code)} aria-label={`${t('copy')} ${t('accessCode')}`}>
                            {t('accessCode')} <strong>{item.code}</strong>
                            <CopyOutlined aria-hidden />
                        </button>
                    )}
                    {[item.quality, item.subtitle, item.fileSize].filter(Boolean).map((meta, index) => (
                        <span key={index}>{meta}</span>
                    ))}
                    {item.createdAt && <span>{resourceCreatedDate(item.createdAt)}</span>}
                </div>
                {item.versionNote && <p>{item.versionNote}</p>}
            </div>
            <div className={styles.actions}>
                {(user?.role === 'ADMIN' || user?.role === 'PUBLISHER') && user?.id === item.uploaderId && (
                    <Tooltip title={t('editResource')}>
                        <Button type="text" aria-label={t('editResource')} icon={<EditOutlined />} onClick={() => openEditResource(item)} />
                    </Tooltip>
                )}
                <Popconfirm
                    title={t('reportInvalidResource')}
                    description={t('confirmReportInvalid')}
                    onConfirm={() => handleReportInvalid(item)}
                    okText={t('submit')}
                    cancelText={t('cancel')}
                >
                    <Tooltip title={t('reportInvalidResource')}>
                        <Button type="text" aria-label={t('reportInvalidResource')} icon={<WarningOutlined />} />
                    </Tooltip>
                </Popconfirm>
                <Tooltip title={t('copy')}>
                    <Button type="text" aria-label={t('copy')} icon={<CopyOutlined />} onClick={() => handleCopy(item.url, item)} />
                </Tooltip>
                <Button type="primary" icon={<DownloadOutlined />} href={item.url} target="_blank" rel="noopener noreferrer"
                    onClick={() => logResourceOperation(item, 'SHARE')}>
                    {t('downloadResources')}
                </Button>
            </div>
        </article>
    );

    const searchHref = `/resource-search?q=${encodeURIComponent(movie.titleCn?.trim() || movie.titleEn?.trim() || movie.id)}&auto=1`;
    return (
        <main className={`page-frame ${styles.page}`}>
            <MovieOverview movie={movie} seasonItems={seasonItems}
                retrySeasons={seasonFailed ? () => { setSeasonFailed(false); setSeasonRetry(n => n + 1); } : undefined}
                searchHref={sortedResourceItems.length ? undefined : searchHref} />
            {hydrated && user?.role === 'ADMIN' && (
                <nav aria-label={t('adminNav.title')} className="mt-3 flex flex-wrap items-center gap-x-5 px-1">
                    <strong className="text-sm">{t('adminNav.title')}</strong>
                    <MovieShortcuts movieId={movie.id} from="detail" />
                </nav>
            )}
            <div className={styles.content}>
                <MovieInfo movie={movie} />
                <section id="movie-resources" tabIndex={-1} className={styles.resources} aria-labelledby="resource-heading">
                    <header>
                        <h2 id="resource-heading">{t('downloadResources')}</h2>
                        <span>{sortedResourceItems.length} {t('itemsCount')}</span>
                        {(user?.role === 'ADMIN' || user?.role === 'PUBLISHER') && (
                            <Button type="default" icon={<CloudUploadOutlined />} onClick={openCreateResource}>
                                {t('shareResource')}
                            </Button>
                        )}
                    </header>
                    <ResourceBrowser movieId={movie.id} items={sortedResourceItems} providers={providers} renderCard={renderResourceCard} />
                    {sortedResourceItems.length === 0 && (
                        <div data-testid="search-movie-resource-cta" className={styles.search}>
                            <Text type="secondary">{t('noResourceForMovie')}</Text>
                            <Button
                                type="primary"
                                icon={<SearchOutlined />}
                                href={searchHref}
                            >
                                {t('searchThisMovieResource')}
                            </Button>
                        </div>
                    )}
                </section>
            </div>

            <RelatedMovies movieId={movie.id} />

            {/* Upload Modal */}
            <Modal
                title={<span className="text-lg font-bold">{editingResource ? t('editResource') : t('shareResource')}</span>}
                open={isModalOpen}
                onCancel={() => {
                    if (submitting) return;
                    setIsModalOpen(false);
                    setEditingResource(null);
                }}
                footer={null}
                className={styles.upload}
            >
                <Form
                    form={form}
                    layout="vertical"
                    onFinish={handleSubmit}
                    scrollToFirstError={{ behavior: 'instant', block: 'center', focus: true }}
                    requiredMark={false}
                    initialValues={{ type: 'DISK', provider: 'BAIDU' }}
                >
                    <Form.Item name="name" label={t('resourceName')} rules={[{ required: true }]}>
                        <Input ref={nameInputRef} placeholder="4K Remastered…" className="rounded-md" />
                    </Form.Item>
                    <Space wrap className="mb-3">
                        <span className="text-gray-500">{t('resourceQuickParams')}</span>
                        <Button icon={<CopyOutlined />} onClick={pasteClipboard}>{t('resourcePasteAll')}</Button>
                        {quickParams.map((parameter) => (
                            <Button key={parameter} size="small" onClick={() => insertParameter(parameter)}>
                                {parameter === '\u005b\u5f71\u7247\u540d\u005d' ? movie.titleCn : parameter}
                            </Button>
                        ))}
                    </Space>
                    <Form.Item name="type" label={t('resourceType')} rules={[{ required: true }]}>
                        <Select className="rounded-md">
                            <Option value="DISK">{t('cloudDisk')}</Option>
                            <Option value="MAGNET">{t('magnet')}</Option>
                            <Option value="TORRENT">{t('torrent')}</Option>
                            <Option value="ONLINE">{t('onlinePlay')}</Option>
                        </Select>
                    </Form.Item>
                    {isP2PType && (
                        <Text type="secondary" className="block -mt-2 mb-3">
                            {t('p2pUploadHint')}
                        </Text>
                    )}
                    <Form.Item
                        name="url"
                        label={t('linkUrl')}
                        rules={getUrlRules()}
                    >
                        <Input placeholder={getLinkPlaceholder()} className="rounded-md" />
                    </Form.Item>
                    <Form.Item name="bindMovieIds" label={t('resourceBindSeries')}>
                        <Select
                            mode="multiple"
                            showSearch
                            filterOption={false}
                            loading={bindLoading}
                            options={bindCandidates}
                            notFoundContent={bindFailed ? t('library.bindFailed') : undefined}
                            onSearch={loadBindCandidates}
                            onFocus={() => loadBindCandidates()}
                            placeholder={t('resourceBindSeriesPlaceholder')}
                        />
                    </Form.Item>
                    {resourceType === 'DISK' && (
                        <Form.Item name="code" label={t('accessCode')}>
                            <Input placeholder={t('optional')} className="rounded-md" />
                        </Form.Item>
                    )}
                    {resourceType === 'DISK' && (
                        <Form.Item name="provider" label={t('provider')} rules={[{ required: true }]}>
                            <Select className="rounded-md" disabled={!inferResourceProvider(resourceUrl)}>
                                <Option value="BAIDU">{providers.BAIDU}</Option>
                                <Option value="QUARK">{providers.QUARK}</Option>
                                <Option value="XUNLEI">{providers.XUNLEI}</Option>
                                <Option value="ALIYUN">{providers.ALIYUN}</Option>
                                <Option value="OTHER">{providers.OTHER}</Option>
                            </Select>
                        </Form.Item>
                    )}
                    <div className={styles.fields}>
                        <Form.Item name="quality" label={t('quality')} className="flex-1">
                            <Input placeholder="4K / 1080P" className="rounded-md" />
                        </Form.Item>
                        <Form.Item name="subtitle" label={t('subtitle')} className="flex-1">
                            <Input placeholder={t('optional')} className="rounded-md" />
                        </Form.Item>
                        <Form.Item name="fileSize" label={t('fileSize')} className="flex-1">
                            <Input placeholder="8.5GB" className="rounded-md" />
                        </Form.Item>
                    </div>
                    <Form.Item name="versionNote" label={t('versionNote')}>
                        <Input placeholder={t('versionNotePlaceholder')} className="rounded-md" />
                    </Form.Item>
                    <Divider />
                    <div className="flex justify-end gap-3">
                        <Button onClick={() => {
                            setIsModalOpen(false);
                            setEditingResource(null);
                        }} className="rounded-md">{t('cancel')}</Button>
                        <Button type="primary" htmlType="submit" loading={submitting} className="rounded-md">{t('submit')}</Button>
                    </div>
                </Form>
            </Modal>
        </main>
    );
}

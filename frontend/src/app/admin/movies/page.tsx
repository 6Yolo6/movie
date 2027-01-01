'use client';

import { useRef, useState } from 'react';
import Link from 'next/link';
import { useRouter, useSearchParams } from 'next/navigation';
import LibraryTable from '@/components/admin/LibraryTable';
import MovieShortcuts, { readMovieId } from '@/components/admin/MovieShortcuts';
import useAdminPage from '@/components/admin/useAdminPage';
import {
    App,
    Button,
    Card,
    Empty,
    Image,
    Input,
    Popconfirm,
    Space,
    Switch,
    Alert,
    Tag,
    Tooltip,
    Typography,
} from 'antd';
import {
    DatabaseOutlined,
    DeleteOutlined,
    EditOutlined,
    EyeOutlined,
    PictureOutlined,
    PlusOutlined,
    ReloadOutlined,
} from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { api, readApiError } from '@/lib/api';
import { useAuthStore } from '@/store/authStore';
import type { MovieMetadata } from '@/types';
import AdminMovieModal from '@/components/admin/AdminMovieModal';

const { Title, Text } = Typography;

const compactText = (value?: string) => value || '-';
const delay = (milliseconds: number) => new Promise((resolve) => setTimeout(resolve, milliseconds));

type WorkflowJob = {
    jobId: string;
    status: string;
    errors?: string[];
    result?: {
        status?: string;
        reason?: string;
        mode?: string;
        gyingUnavailable?: boolean;
        metadataCreated?: number;
        bound?: number;
        warnings?: string[];
    } | null;
};

export default function AdminMoviesPage() {
    const params = useSearchParams();
    const { t } = useTranslation();
    const movieId = readMovieId(params);
    if (movieId === null) return <Alert type="error" showIcon title={t('filmTools.invalid')}
        action={<Link href="/admin/movies">{t('clearFilters')}</Link>} />;
    return <LibraryPage key={movieId} movieId={movieId} />;
}

function LibraryPage({ movieId }: { movieId?: string }) {
    const { token } = useAuthStore();
    const router = useRouter();
    const { message } = App.useApp();
    const { t } = useTranslation();
    const params = useSearchParams();
    const keyword = params.get('q') || '';
    const includeDeleted = params.get('deleted') === '1';
    const page = Math.max(1, Number.parseInt(params.get('page') || '', 10) || 1);
    const updateList = (q: string, deleted: boolean, nextPage = 1) => {
        if (q !== keyword || deleted !== includeDeleted) setSelectedMovieIds([]);
        const query = new URLSearchParams();
        if (q) query.set('q', q);
        if (deleted) query.set('deleted', '1');
        if (nextPage > 1) query.set('page', String(nextPage));
        window.history.replaceState(null, '', '/admin/movies' + (query.size ? '?' + query : ''));
    };
    const [modalOpen, setModalOpen] = useState(false);
    const [editingMovie, setEditingMovie] = useState<MovieMetadata | null>(null);
    const [running, setRunning] = useState('');
    const [selectedMovieIds, setSelectedMovieIds] = useState<React.Key[]>([]);

    const query = new URLSearchParams({ page: String(page), size: '20', includeDeleted: String(includeDeleted) });
    if (keyword) query.set('keyword', keyword);
    const url = movieId ? '/api/admin/movies/' + encodeURIComponent(movieId) : '/api/admin/movies?' + query;
    const { records: movies, total, loading, failed, refresh: fetchMovies } = useAdminPage<MovieMetadata>(url, token, !!movieId);
    const jobLock = useRef(false);

    const runGyingJob = async (key: string, path: string, body?: unknown) => {
        if (!token || jobLock.current) return;
        jobLock.current = true;
        setRunning(key);
        try {
            const response = await api(path, {
                method: 'POST',
                headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
                body: body === undefined ? undefined : JSON.stringify(body),
            });
            if (!response.ok) {
                message.error(await readApiError(response, t('operationFailed')));
                return;
            }
            const started = await response.json() as WorkflowJob;
            for (let attempt = 0; attempt < 180; attempt += 1) {
                const jobResponse = await api(`/api/admin/gying-source/jobs/${started.jobId}`, {
                    headers: { Authorization: `Bearer ${token}` },
                });
                if (!jobResponse.ok) {
                    message.error(await readApiError(jobResponse, t('operationFailed')));
                    return;
                }
                const job = await jobResponse.json() as WorkflowJob;
                if (job.status === 'SUCCEEDED') {
                    if (job.result?.mode === 'METADATA_AND_EXISTING_COLLECTION' || job.result?.mode === 'METADATA_ONLY_COLLECTION') {
                        const summary = t('movieSeasonCompletionSummary', {
                            created: job.result.metadataCreated ?? 0,
                            bound: job.result.bound ?? 0,
                        });
                        if (job.result.status === 'PARTIAL' || job.result.status === 'SKIPPED') {
                            message.warning(summary);
                        } else {
                            message.success(summary);
                        }
                        if (job.result.warnings?.length) message.warning(job.result.warnings.join('；'), 8);
                        fetchMovies();
                        return;
                    }
                    if (job.result?.status === 'FAILED') {
                        message.error(job.result.reason || t('gyingSourceActionFailed'));
                        fetchMovies();
                        return;
                    }
                    if (job.result?.status === 'SKIPPED') {
                        message.warning(job.result.reason || t('gyingSourceActionSkipped'));
                        fetchMovies();
                        return;
                    }
                    if (job.result?.reason) {
                        message.warning(job.result.reason);
                    }
                    message.success(t('gyingSourceActionSucceeded'));
                    fetchMovies();
                    return;
                }
                if (job.status === 'FAILED') {
                    message.error(job.errors?.join('; ') || t('operationFailed'));
                    return;
                }
                await delay(1500);
            }
            message.error(t('gyingSourceJobTimeout'));
        } catch {
            message.error(t('networkError'));
        } finally {
            jobLock.current = false;
            setRunning('');
        }
    };

    const deleteMovie = async (movie: MovieMetadata) => {
        if (!token) return;
        const res = await api(`/api/admin/movies/${movie.id}`, {
            method: 'DELETE',
            headers: { Authorization: `Bearer ${token}` },
        });
        if (!res.ok) {
            message.error(await readApiError(res, t('movieDeleteFailed')));
            return;
        }
        setSelectedMovieIds(keys => keys.filter(id => id !== movie.id));
        message.success(t('movieDeleted'));
        fetchMovies();
    };

    const showText = (value?: string) => (
        <Tooltip title={value || undefined}>
            <span className="block truncate">{compactText(value)}</span>
        </Tooltip>
    );

    const columns: ColumnsType<MovieMetadata> = [
        {
            title: t('movieTitle'),
            dataIndex: 'titleCn',
            width: 258,
            fixed: 'left',
            render: (_: string, record) => (
                <div className="min-w-0">
                    <Link href={`/movie/${encodeURIComponent(record.id)}`} className="block truncate font-medium text-blue-600 hover:underline">
                        {record.titleCn || record.id}
                    </Link>
                    <MovieShortcuts movieId={record.id} from="movies" />
                    {record.titleEn && (
                        <Tooltip title={record.titleEn}>
                            <Text type="secondary" className="block truncate text-xs">{record.titleEn}</Text>
                        </Tooltip>
                    )}
                </div>
            ),
        },
        {
            title: t('poster'),
            dataIndex: 'posterUrl',
            width: 78,
            fixed: 'left',
            render: (value?: string) => value ? (
                <Image src={value} alt="" width={44} height={66} className="rounded object-cover" preview />
            ) : <div className="h-[66px] w-11 rounded bg-gray-100 dark:bg-white/10" />,
        },
        { title: t('movieId'), dataIndex: 'id', width: 180, render: showText },
        {
            title: t('category'),
            dataIndex: 'category',
            width: 90,
            render: (value?: string) => <Tag>{value || '-'}</Tag>,
        },
        { title: t('year'), dataIndex: 'year', width: 84, render: (value?: number) => value || '-' },
        {
            title: 'TMDB',
            key: 'tmdb',
            width: 150,
            render: (_: unknown, record) => record.tmdbId ? `${record.tmdbType || '-'} / ${record.tmdbId}` : '-',
        },
        {
            title: t('seriesName'),
            dataIndex: 'seriesName',
            width: 170,
            render: showText,
        },
        {
            title: t('genre'),
            dataIndex: 'genres',
            width: 180,
            render: (value?: string[]) => showText(value?.join(' / ')),
        },
        {
            title: t('summary'),
            dataIndex: 'summary',
            width: 260,
            render: showText,
        },
        {
            title: t('doubanScore'),
            dataIndex: 'doubanScore',
            width: 100,
            render: (value?: number) => value ?? '-',
        },
        {
            title: t('resourceStatus'),
            dataIndex: 'resourceStatus',
            width: 130,
            render: (value?: string) => <Tag color={value === 'AVAILABLE' ? 'green' : value === 'TRAILER' ? 'orange' : 'default'}>{value || '-'}</Tag>,
        },
        {
            title: t('status'),
            dataIndex: 'status',
            width: 100,
            render: (value?: string) => <Tag color={value === 'DELETED' ? 'red' : 'green'}>{value || 'ACTIVE'}</Tag>,
        },
        {
            title: t('updatedAt'),
            dataIndex: 'updatedAt',
            width: 180,
            render: (value?: string) => value ? new Date(value).toLocaleString() : '-',
        },
        {
            title: t('actions'),
            key: 'actions',
            width: 280,
            fixed: 'right',
            render: (_: unknown, record) => (
                <Space size={4} wrap>
                    <Tooltip title={t('viewDetails')}>
                        <Button
                            type="text" size="small"
                            icon={<EyeOutlined />}
                            aria-label={t('viewDetails')}
                            onClick={() => router.push(`/movie/${encodeURIComponent(record.id)}`)}
                        />
                    </Tooltip>
                    <Button size="small" icon={<EditOutlined />} onClick={() => {
                        setEditingMovie(record);
                        setModalOpen(true);
                    }}>{t('edit')}</Button>
                    <Tooltip title={t('movieSyncGyingMetadata')}>
                        <Button size="small" icon={<ReloadOutlined />}
                            aria-label={t('movieSyncGyingMetadata')}
                            loading={running === `metadata-${record.id}`}
                            disabled={Boolean(running) || record.status === 'DELETED'}
                            onClick={() => runGyingJob(`metadata-${record.id}`,
                                `/api/admin/gying-source/movies/${record.id}/metadata/sync`)}>
                            {t('adminTools.metadata')}
                        </Button>
                    </Tooltip>
                    <Tooltip title={t('movieRepairPoster')}>
                        <Button
                            type="text" size="small"
                            icon={<PictureOutlined />}
                            loading={running === `poster-${record.id}`}
                            disabled={Boolean(running && running !== `poster-${record.id}`)}
                            aria-label={t('movieRepairPoster')}
                            onClick={() => runGyingJob(
                                `poster-${record.id}`,
                                `/api/admin/gying-source/movies/${record.id}/poster/repair`,
                            )}
                        />
                    </Tooltip>
                    {record.status !== 'DELETED' && (
                        <Tooltip title={t('movieSeasonCompletionHint')}>
                            <Button
                                type="text" size="small"
                                icon={<DatabaseOutlined />}
                                loading={running === `seasons-${record.id}`}
                                disabled={Boolean(running && running !== `seasons-${record.id}`)}
                                aria-label={t('gyingSourceEnsureSeasons')}
                                onClick={() => runGyingJob(
                                    `seasons-${record.id}`,
                                    `/api/admin/gying-source/movies/${record.id}/seasons/ensure?maxPages=20`,
                                )}
                            />
                        </Tooltip>
                    )}
                    {record.status !== 'DELETED' && (
                        <Popconfirm
                            title={t('deleteMovieTitle')}
                            description={t('deleteMovieDescription')}
                            okText={t('delete')}
                            cancelText={t('cancel')}
                            okType="danger"
                            onConfirm={() => deleteMovie(record).catch(() => { message.error(t('networkError')); })}
                        >
                            <Tooltip title={t('delete')}>
                                <Button type="text" size="small" danger icon={<DeleteOutlined />} aria-label={t('delete')} />
                            </Tooltip>
                        </Popconfirm>
                    )}
                </Space>
            ),
        },
    ];

    return (
        <div className="min-h-screen bg-[#f5f7fa] dark:bg-black">
            <div className="container mx-auto px-4 py-8 lg:px-8">
                <Card>
                    <div className="mb-5 flex flex-col gap-4 md:flex-row md:items-center md:justify-between">
                        <div>
                            <Title level={1} className="!mb-1">{t('movieMetadataManagement')}</Title>
                            <Text type="secondary">{t('movieMetadataManagementHint')}</Text>
                        </div>
                        <Space wrap>
                            <Button icon={<ReloadOutlined />} onClick={fetchMovies} loading={loading}>
                                {t('refresh')}
                            </Button>
                            {!movieId && <Button
                                icon={<PictureOutlined />}
                                loading={running === 'repair-posters'}
                                disabled={Boolean(running && running !== 'repair-posters')}
                                onClick={() => runGyingJob(
                                    'repair-posters',
                                    '/api/admin/gying-source/posters/repair?limit=50',
                                    selectedMovieIds.length ? { movieIds: selectedMovieIds } : undefined,
                                )}
                            >
                                {selectedMovieIds.length ? t('movieRepairSelectedMissingPosters', { count: selectedMovieIds.length }) : t('movieRepairMissingPosters')}
                            </Button>}
                            <Button
                                type="primary"
                                icon={<PlusOutlined />}
                                onClick={() => {
                                    setEditingMovie(null);
                                    setModalOpen(true);
                                }}
                            >
                                {t('createMovieMetadata')}
                            </Button>
                        </Space>
                    </div>

                    <div data-admin-filters role="group" aria-label={t('filters')}>
                        {movieId ? <><Tag>{t('movieId')} {movieId}</Tag>
                            <Link href="/admin/movies">{t('filmTools.allFilms')}</Link></> : <>
                        <Input.Search
                            key={keyword}
                            defaultValue={keyword}
                            aria-label={t('searchMovieMetadata')}
                            allowClear
                            enterButton
                            placeholder={t('searchMovieMetadata')}
                            onSearch={value => updateList(value.trim(), includeDeleted)}
                        />
                        <label className="flex min-h-11 cursor-pointer items-center gap-2">
                            <Switch
                                checked={includeDeleted}
                                aria-label={t('includeDeleted')}
                                onChange={checked => updateList(keyword, checked)}
                            />
                            <Text>{t('includeDeleted')}</Text>
                        </label>
                        {(keyword || includeDeleted) && <Button onClick={() => updateList('', false)}>{t('clearFilters')}</Button>}
                        </>}
                    </div>

                    {selectedMovieIds.length > 0 && <div data-batch-actions>
                        <Text>{t('movieSelectedCount', { count: selectedMovieIds.length })}</Text>
                        <Button type="link" onClick={() => setSelectedMovieIds([])} disabled={Boolean(running)}>{t('clearSelection')}</Button>
                        <Popconfirm title={t('movieRefreshSelectedPostersConfirm')}
                            onConfirm={() => runGyingJob('refresh-posters', '/api/admin/gying-source/posters/repair',
                                { movieIds: selectedMovieIds, refreshExisting: true })}
                            disabled={Boolean(running)}>
                            <Button icon={<PictureOutlined />} loading={running === 'refresh-posters'} disabled={Boolean(running)}>
                                {t('movieRefreshSelectedPosters', { count: selectedMovieIds.length })}
                            </Button>
                        </Popconfirm>
                    </div>}
                    <LibraryTable<MovieMetadata>
                        highlights={['titleCn', 'category', 'year', 'resourceStatus', 'status']}
                        primaryFields={{ posterUrl: '9%', titleCn: '28%', category: '10%', year: '9%', resourceStatus: '12%', status: '11%', actions: '21%' }}
                        error={failed ? t('moviesLoadFailed') : undefined} retry={fetchMovies}
                        columns={columns}
                        dataSource={movies}
                        rowKey="id"
                        rowSelection={{
                            selectedRowKeys: selectedMovieIds,
                            preserveSelectedRowKeys: true,
                            onChange: (keys) => setSelectedMovieIds(keys.slice(0, 100)),
                            getCheckboxProps: (record) => ({ disabled: record.status === 'DELETED' || Boolean(running) }),
                        }}
                        loading={loading}
                        scroll={{ x: 2100 }}
                        locale={{ emptyText: <Empty description={t('noMoviesFound')} /> }}
                        onRow={(record) => ({
                            onDoubleClick: event => { if (!(event.target as Element).closest("a, button, label, input")) router.push(`/movie/${encodeURIComponent(record.id)}`); },
                        })}
                        pagination={movieId ? false : {
                            current: page,
                            pageSize: 20,
                            total,
                            showSizeChanger: false,
                            onChange: next => updateList(keyword, includeDeleted, next),
                            showTotal: (count) => t('totalMovies', { count }),
                        }}
                    />
                </Card>
            </div>

            <AdminMovieModal
                open={modalOpen}
                movie={editingMovie}
                token={token || ''}
                onCancel={() => setModalOpen(false)}
                onSaved={() => {
                    setModalOpen(false);
                    fetchMovies();
                }}
            />
        </div>
    );
}

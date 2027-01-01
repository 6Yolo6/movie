import { useState } from 'react';
import { Alert, App, Button, Card, Col, Form, Input, InputNumber, Row, Select, Space, Tag, Typography } from 'antd';
import { SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '@/store/authStore';
import useAdminPage from '@/components/admin/useAdminPage';
import type { MovieMetadata } from '@/types';

export interface DiscoveryFormValues {
    movieTitle: string;
    keyword?: string;
    maxResults: number;
    source?: 'AUTO' | 'GYING' | 'PANSOU' | 'ADMIN_MANUAL';
    refresh?: boolean;
    runNow?: boolean;
}

export interface DiscoverySummary {
    taskId: number;
    discovered: number;
    duplicate: number;
}

export interface DiscoveryCandidate {
    id: number;
    provider: string;
    source?: string;
    quality?: string;
    fileSize?: string;
    title: string;
    status: string;
    movieId: string;
    taskId: number;
    shareUrl?: string;
    resourceLinkId?: number;
}

export type SaveOutcome = 'saved' | 'review' | 'pending' | 'failed';

interface Props {
    movie: MovieMetadata;
    manual: boolean;
    onChange: () => void;
    found?: DiscoverySummary;
    runningAction: string | null;
    onSearch: (values: DiscoveryFormValues) => Promise<void>;
    onSave: (record: DiscoveryCandidate) => Promise<SaveOutcome>;
}

export default function MovieDiscoveryPanel({ movie, manual, found, runningAction, onSearch, onChange, onSave }: Props) {
    const { t } = useTranslation();
    const { modal } = App.useApp();
    const token = useAuthStore(state => state.token);
    const [form] = Form.useForm<DiscoveryFormValues>();
    const initialSource = manual ? 'ADMIN_MANUAL' : 'AUTO';
    const source = Form.useWatch('source', form) ?? initialSource;
    const useExisting = source === 'ADMIN_MANUAL';
    const [saved, setSaved] = useState<{ taskId: number; outcome: SaveOutcome }>();
    const outcome = saved?.taskId === found?.taskId ? saved?.outcome : undefined;
    const savedHere = outcome === 'saved' || outcome === 'review';
    const id = encodeURIComponent(movie.id);
    const title = movie.titleCn || movie.titleEn || movie.id;
    const flow = '/admin/automation?movieId=' + id;
    const query = found ? new URLSearchParams({ movieId: movie.id, taskId: String(found.taskId),
        page: '1', size: '100', sortOrder: 'desc', status: 'DISCOVERED' }) : null;
    const results = useAdminPage<DiscoveryCandidate>(query ? '/api/admin/resource-hub/discoveries?' + query : '',
        query ? token : null);
    const versions = results.records.filter(row => row.movieId === movie.id && row.taskId === found?.taskId
        && row.status === 'DISCOVERED' && !row.shareUrl && !row.resourceLinkId);
    const save = async (row: DiscoveryCandidate) => {
        setSaved(undefined);
        const outcome = await onSave(row);
        setSaved({ taskId: row.taskId, outcome });
        results.refresh();
    };
    const confirm = (row: DiscoveryCandidate) => {
        modal.confirm({
            title: t('resourceHubScopedConfirm', { title }),
            content: <div className="break-words">
                <p>{row.provider} · #{row.id} · {row.title}</p>
                <p className="mt-2">{t('resourceHubScopedDetails')}</p>
            </div>,
            okText: t('resourceHubScopedSave'), cancelText: t('cancel'),
            onOk: () => { void save(row); },
        });
    };

    return <Card data-film-search={movie.id}>
        <Space direction="vertical" className="w-full" size="middle">
            <div className="flex flex-wrap justify-between items-start gap-3">
                <div className="min-w-0 break-words">
                    <Typography.Text type="secondary">{t('resourceHubDiscoveryManualTitle')}</Typography.Text>
                    <Typography.Title level={3} className="!mb-0 !mt-1">{title}{movie.year ? ' (' + movie.year + ')' : ''}</Typography.Title>
                </div>
                <Space wrap>
                    <Button href={flow}>{t('resourceHubScopedFlow')}</Button>
                    <Button href={'/admin/resource-hub?tab=discoveries&movieId=' + id}>{t('resourceHubReviewMovie')}</Button>
                </Space>
            </div>
            <Form form={form} layout="vertical" onFinish={onSearch} disabled={!!runningAction}
                initialValues={{ movieTitle: movie.id, maxResults: 10, source: initialSource }} onValuesChange={onChange}>
                <Row gutter={[12, 0]}>
                    <Col xs={24} sm={12} lg={6}>
                        <Form.Item name="movieTitle" label={t('movieId')}><Input readOnly /></Form.Item>
                    </Col>
                    <Col xs={24} sm={12} lg={6}>
                        <Form.Item name="source" label={t('resourceHubSourceLabel')}>
                            <Select options={[{ value: 'AUTO', label: t('resourceHubScopedAuto') },
                                { value: 'ADMIN_MANUAL', label: t('resourceHubScopedManual') },
                                { value: 'PANSOU', label: 'PanSou' }, { value: 'GYING', label: 'GYING' }]} />
                        </Form.Item>
                    </Col>
                    {source !== 'GYING' && !useExisting && <Col xs={24} sm={16} lg={8}>
                        <Form.Item name="keyword" label={t('resourceHubKeyword')} preserve={false}>
                            <Input allowClear placeholder={t('resourceHubKeywordPlaceholder')} />
                        </Form.Item>
                    </Col>}
                    <Col xs={24} sm={8} lg={4}>
                        <Form.Item name="maxResults" label={t('resourceHubDiscoveryLimit')} rules={[{ required: true }]}>
                            <InputNumber min={1} max={50} precision={0} className="w-full" />
                        </Form.Item>
                    </Col>
                </Row>
                <div className="flex flex-wrap items-center gap-3">
                    <Button type="primary" htmlType="submit" icon={<SearchOutlined />} loading={runningAction === 'discover'}>
                        {t(useExisting ? 'resourceHubScopedList' : 'resourceHubScopedSearch')}
                    </Button>
                    <Typography.Text type="secondary">
                        {t(useExisting ? 'resourceHubScopedManualHint' : 'resourceHubScopedHint')}
                    </Typography.Text>
                </div>
            </Form>
            {found && <div aria-live="polite" aria-busy={results.loading}>
                {runningAction?.startsWith('save-') && <Alert type="info" showIcon className="mb-3"
                    title={t('resourceHubScopedSaving')} />}
                {savedHere && <Alert type="success" showIcon className="mb-3"
                    title={t(outcome === 'review' ? 'resourceHubScopedReview' : 'resourceHubScopedSaved')}
                    action={outcome === 'review'
                        ? <Button href={'/admin/audit?movieId=' + id}>{t('filmTools.resources')}</Button>
                        : <Button href={flow}>{t('resourceHubScopedFlow')}</Button>} />}
                {(outcome === 'pending' || outcome === 'failed') && <Alert type="warning" showIcon className="mb-3"
                    title={t(outcome === 'pending' ? 'resourceHubScopedCheck' : 'resourceHubScopedSaveFailed')}
                    action={<Button href={'/admin/resource-hub?tab=discoveries&movieId=' + id}>{t('resourceHubReviewMovie')}</Button>} />}
                {results.loading ? t('loading') : results.failed
                    ? <Alert type="error" showIcon title={t('resourceHubDiscoveriesLoadFailed')}
                        action={<Button onClick={results.refresh}>{t('retry')}</Button>} />
                    : <>
                        <Typography.Text type="secondary">{versions.length || outcome
                            ? t('resourceHubScopedFound', { ...found }) : t('resourceHubScopedEmpty')}</Typography.Text>
                        <ul className="divide-y divide-slate-200 dark:divide-slate-700">
                            {versions.map(row => <li key={row.id} className="flex flex-wrap items-center gap-3 py-4">
                                <div className="min-w-0 flex-1 basis-52 [overflow-wrap:anywhere]">
                                    <Tag>{row.provider}</Tag> {row.title}
                                    <div className="mt-1"><Typography.Text type="secondary">
                                        {['#' + row.id, row.source === 'ADMIN_MANUAL' ? t('resourceHubScopedManual') : row.source,
                                            row.quality, row.fileSize].filter(Boolean).join(' · ')}
                                    </Typography.Text></div>
                                </div>
                                <Button disabled={!!runningAction || outcome === 'pending'} onClick={() => confirm(row)} loading={runningAction === 'save-' + row.id}>
                                    {t('resourceHubScopedSave')}
                                </Button>
                            </li>)}
                        </ul>
                    </>}
            </div>}
        </Space>
    </Card>;
}

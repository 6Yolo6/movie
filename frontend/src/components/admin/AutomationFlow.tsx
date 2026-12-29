'use client';

import { type ReactNode, useState } from 'react';
import { Alert, Empty, Select, Skeleton } from 'antd';
import {
    CloudUploadOutlined, CommentOutlined, DownOutlined, PlaySquareOutlined, QqOutlined,
    RightOutlined, SearchOutlined, WeiboOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { formatDateTime } from '@/lib/formatters';
import type { EventRow } from './AutomationOverviewPanel';
import styles from './AutomationFlow.module.css';

const platforms = [
    { key: 'GYING', Icon: CloudUploadOutlined },
    { key: 'WEIBO', Icon: WeiboOutlined },
    { key: 'TIEBA', Icon: CommentOutlined },
    { key: 'QQ_CHANNEL', Icon: QqOutlined },
];

function destination(event: EventRow) {
    if (event.domain === 'SOCIAL_POST') return event.platform;
    if (event.domain === 'QQ_CHANNEL_POST') return 'QQ_CHANNEL';
    // A sourced link, a completed discovery or a healthy account alone does not prove publication.
    if (event.domain === 'RESOURCE_LINK' && event.source === 'GYING_PUBLISHED') return 'GYING';
}

interface FlowProps {
    recent: Map<string, string>;
    movieId?: string;
    data?: { movieId: string; title?: string; events: EventRow[]; truncated: boolean };
    failed?: boolean;
    choose: (id: string) => void;
    onOpen: (event: EventRow) => void;
    badge: (status: string) => ReactNode;
}

export default function AutomationFlow({ recent, movieId, data, failed, choose, onOpen, badge }: FlowProps) {
    const { t } = useTranslation();
    const [search, setSearch] = useState('');
    const [expanded, setExpanded] = useState('');
    const label = (key: string) => t('automation.' + key, { defaultValue: key });
    const query = search.trim();
    const options = Array.from(recent, ([value, title]) => ({
        value, label: title ? title + ' · ' + value : value,
    })).filter(item => item.label.toLowerCase().includes(query.toLowerCase()));
    if (query && query.length <= 128 && !recent.has(query)) {
        options.push({ value: query, label: label('findId') + ' · ' + query });
    }
    const rows = data?.events || [];
    const title = data?.title || (movieId && recent.get(movieId));
    const open = (key: string) => setExpanded(expanded === key ? '' : key);
    const groups = platforms.map(platform => ({
        ...platform, events: rows.filter(row => destination(row) === platform.key),
    }));
    const records = expanded === 'all' ? rows : groups.find(group => group.key === expanded)?.events;
    const toggle = (key: string) => expanded === key ? <DownOutlined /> : <RightOutlined />;

    return (
        <section className={styles.flow} aria-label={label('flow')}>
            <header className={styles.header}>
                <div>
                    <h3>{label('flow')}</h3>
                    <p>{label('flowScope')}</p>
                </div>
                <Select className={styles.select} prefix={<SearchOutlined />} aria-label={label('flowSelect')}
                    placeholder={label('flowSelect')} value={movieId} options={options}
                    showSearch={{ filterOption: false, onSearch: setSearch }} onOpenChange={active => { if (!active) setSearch(''); }}
                    onChange={choose} />
            </header>
            {failed || (data && data.movieId !== movieId) ? <Alert showIcon type="error" title={label('loadError')} />
                : !movieId ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={label('noMovies')} />
                : !data ? <Skeleton active paragraph={{ rows: 5 }} />
                : <>
                    <div className={styles.canvas}>
                        <div className={styles.film}>
                            <div className={styles.filmLabel}><PlaySquareOutlined /> {label('movie')}</div>
                            <h4>{title || movieId}</h4>
                            {title && <div className={styles.id}>{movieId}</div>}
                            <button type="button" disabled={!rows.length} aria-expanded={expanded === 'all'}
                                onClick={() => open('all')}>
                                {label('flowRecords')} <b>{rows.length}</b> {rows.length > 0 && toggle('all')}
                            </button>
                        </div>
                        <div className={styles.destinations}>
                            {groups.map(({ key, Icon, events }) => {
                                const last = events[0];
                                const review = events.filter(row => row.failureCode || /FAIL|INVALID|UNKNOWN/.test(row.status)).length;
                                return (
                                    <div className={styles.branch} key={key}>
                                        <button type="button" disabled={!last} className={styles.destination}
                                            data-platform={key} aria-expanded={expanded === key} onClick={() => open(key)}>
                                            <Icon className={styles.icon} aria-hidden />
                                            <b>{key === 'GYING' ? 'GYING' : label(key)}</b>
                                            <span className={styles.state}>
                                                {last ? <>
                                                    {key === 'GYING' && <span>{t('qqAutomationStatus.POSTED')} · {label('linkState')}</span>}
                                                    {badge(last.status)}
                                                    {review > 0 && events.length > 1 &&
                                                        <span className={styles.review}>{label('needsReview')} {review}</span>}
                                                </> : label('noEvidence')}
                                            </span>
                                            {last && <span className={styles.count}>{events.length} {toggle(key)}</span>}
                                        </button>
                                    </div>
                                );
                            })}
                        </div>
                    </div>
                    {data.truncated && <p role="note">{label('flowLimit')}</p>}
                    {records && <div className={styles.records}>
                        {records.map(row => (
                            <button type="button" key={row.domain + row.recordId} onClick={() => onOpen(row)}
                                data-flow-record={row.domain + '/' + row.recordId}>
                                <span>{label(row.domain)} #{row.recordId}</span>
                                {badge(row.status)}
                                <span>{[row.platform, row.provider, row.taskType, row.resourceLinkId && label('link') +
                                    ' #' + row.resourceLinkId, row.targetId && label('target') + ' #' + row.targetId]
                                    .filter(Boolean).join(' · ')}</span>
                                <time>{formatDateTime(row.eventAt)}</time>
                                <RightOutlined />
                            </button>
                        ))}
                    </div>}
                </>}
        </section>
    );
}

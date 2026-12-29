'use client';

import { useState, type ReactNode } from 'react';
import { Alert, Button, Card, Flex, Typography } from 'antd';
import { ArrowRightOutlined, SafetyCertificateOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { formatDateTime } from '@/lib/formatters';
import type { HealthRow, Overview, Read } from './AutomationOverviewPanel';
import styles from './AutomationOverviewPanel.module.css';

const groups = [
    { title: 'drives', platforms: ['QUARK', 'BAIDU', 'XUNLEI', 'GUANGYA'] },
    { title: 'platforms', platforms: ['GYING', 'WEIBO', 'TIEBA', 'QQ_CHANNEL', 'QQ_BOT', 'SOCIAL_PUBLISHER'] },
];

export default function AccountHealth({ health, request, badge, openTab }: {
    health: Overview['health']; request: Read; badge: (value: string) => ReactNode; openTab: (key: string) => void;
}) {
    const { t } = useTranslation();
    const label = (key: string) => t('automation.' + key, { defaultValue: key });
    const [probe, setProbe] = useState<Overview['health']>();
    const [busy, setBusy] = useState(false);
    const [failed, setFailed] = useState(false);
    const report = probe ?? health;
    const scan = report.lastPublishedCheck;
    const rows = [...(report.accounts ?? []), ...(report.gying ? [report.gying] : [])];
    const check = async () => {
        setBusy(true);
        setFailed(false);
        try {
            setProbe(await request<Overview['health']>('/api/admin/automation/health/check', { method: 'POST' }));
        } catch { setFailed(true); } finally { setBusy(false); }
    };
    const accounts = (key: string): HealthRow[] => {
        const found = rows.filter(row => row.key === key);
        if (found.length || key === 'SOCIAL_PUBLISHER') return found;
        return [key === 'GUANGYA' ? { key, status: 'DISABLED', reason: 'PROVIDER_PAUSED' }
            : { key, status: 'NOT_CHECKED' }];
    };
    return <Card size="small">
        <Flex gap={10} align="center" wrap justify="space-between">
            <Typography.Title level={5} style={{ margin: 0 }}>{label('health')}</Typography.Title>
            <Button data-testid="account-check" loading={busy} onClick={check} icon={<SafetyCertificateOutlined />}>
                {label('checkAccounts')}
            </Button>
        </Flex>
        <div className={styles.healthNote}>
            {!report.enabled && <span>{label('disabled')}</span>}
            {report.checkedAt ? <span>{label(report.manual ? 'lastManual' : 'lastPoll')} {formatDateTime(report.checkedAt)}</span>
                : report.enabled && <span>{label('waiting')}</span>}
        </div>
        {failed && <Alert showIcon type="warning" title={label('probeFailed')} />}
        {groups.map(group => <section className={styles.healthGroup} key={group.title}>
            <Flex wrap align="center" gap={12} justify="space-between">
                <h4>{label(group.title)}</h4>
                {group.title === 'drives' ? <a href="/admin/resource-hub">{label('hub')} <ArrowRightOutlined /></a>
                    : <button type="button" className={styles.related} onClick={() => openTab('social')}>
                        {t('socialPublishingTab')} <ArrowRightOutlined />
                    </button>}
            </Flex>
            <div className={styles.accounts}>
                {group.platforms.flatMap(accounts).map(row =>
                    <div key={row.key + '-' + (row.accountIndex || 0)} className={styles.account} data-account={row.key}>
                        <Flex wrap align="center" gap={5} justify="space-between">
                            <b>{label(row.key)}{row.accountIndex ? ' #' + row.accountIndex : ''}</b>{badge(row.status)}
                        </Flex>
                        {row.reason && <Typography.Text type="secondary">{label(row.reason)}
                            {row.consecutiveFailures ? ' × ' + row.consecutiveFailures : ''}</Typography.Text>}
                    </div>)}
            </div>
        </section>)}
        <Flex gap={12} wrap className={styles.healthLinks}>
            <a href="/admin/gying-source#health">{label('gyingLink')} <ArrowRightOutlined /></a>
            {report.lastPublishedCheckAt && scan && <>
                <b>{formatDateTime(report.lastPublishedCheckAt)}</b>
                {scan.status === 'CHECKED' ? (['checked', 'valid', 'invalid', 'unclear'] as const).map(key =>
                    <span key={key}>{label(key)} {scan[key]}</span>) : badge(scan.status)}
            </>}
        </Flex>
    </Card>;
}

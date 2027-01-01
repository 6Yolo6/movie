import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Alert, App, Button, QRCode, Tag } from 'antd';
import { ArrowLeftOutlined, ArrowRightOutlined, CopyOutlined, LinkOutlined, QrcodeOutlined } from '@ant-design/icons';
import { parseSearchReply, stripSearchUrls, type SearchLink, type SearchTurn } from '@/lib/resourceSearch';
import styles from '@/components/Conversation.module.css';

const types = ['DISK', 'MAGNET', 'TORRENT', 'ONLINE'] as const;
const apps: Record<string, string> = {
    'pan.quark.cn': 'quarkApp',
    'pan.xunlei.com': 'xunleiApp',
    'pan.baidu.com': 'baiduApp',
};

function LinkQr({ url, label }: { url: string; label: string }) {
    const { t } = useTranslation();
    if (new TextEncoder().encode(url).length > 1000) {
        return <Alert type="info" showIcon title={t('discovery.long')} />;
    }
    return <div className="rounded-xl bg-white p-2" role="img" aria-label={t('discovery.qr', { title: label })}>
        <QRCode value={url} size={176} errorLevel="M" color="#111827" bgColor="#ffffff" />
    </div>;
}

function ResourceLinks({ links, magnets }: { links: SearchLink[]; magnets: boolean }) {
    const { t } = useTranslation();
    const { message } = App.useApp();
    const [expanded, setExpanded] = useState<string | null>(null);
    if (!links.length) return null;
    const copy = async (url: string) => {
        try {
            await navigator.clipboard.writeText(url);
            message.success(t('copySuccess'));
        } catch {
            message.error(t('copyFailed'));
        }
    };
    if (magnets) {
        return <section data-testid="resource-links-magnet" aria-label={t('discovery.MAGNET')} className={styles.magnets}>
            {links.map(link => {
                const label = stripSearchUrls(link.name).trim() || t('discovery.openMAGNET');
                const open = expanded === link.url;
                return <div key={link.url} data-testid="resource-qr-card" className={styles.version}>
                    <a className={styles.versionLink} href={link.url} title={t('discovery.openMAGNET')}>
                        <LinkOutlined aria-hidden />{label}
                    </a>
                    <Button type="text" icon={<QrcodeOutlined aria-hidden />} aria-expanded={open}
                        aria-label={t('discovery.qr', { title: label })} title={t('discovery.showLink')}
                        onClick={() => setExpanded(open ? null : link.url)} />
                    <Button icon={<CopyOutlined aria-hidden />} onClick={() => void copy(link.url)}>{t('copy')}</Button>
                    {open && <div className={styles.magnetDetails}>
                        <LinkQr url={link.url} label={label} />
                        <a className="max-w-full break-all text-xs underline" href={link.url}>{link.url}</a>
                    </div>}
                </div>;
            })}
        </section>;
    }
    return <div className="mt-4 space-y-4">
        {types.map(type => {
            const items = links.filter(link => (link.type || 'DISK') === type);
            if (!items.length) return null;
            const title = t('discovery.' + type);
            return <section key={type} data-testid={'resource-links-' + type.toLowerCase()}>
                <h3 className="mb-2 font-semibold">{title}</h3>
                {type === 'TORRENT' && <p className={styles.hint}>{t('discovery.torrent')}</p>}
                <div className="mt-2 grid gap-3 sm:grid-cols-2">
                    {items.map(link => {
                        const url = new URL(link.url);
                        const app = t('discovery.' + (apps[url.hostname] || 'otherApp'));
                        const label = stripSearchUrls(link.name) || title;
                        return <div key={link.url} data-testid="resource-qr-card" className={styles.share}>
                            <strong>{label}</strong>
                            <LinkQr url={link.url} label={label} />
                            <p>{url.protocol === 'magnet:' ? t('discovery.magnet') : t('discovery.useQr', { app })}</p>
                            <div className="flex flex-wrap items-center justify-center gap-3">
                                <a href={link.url} target="_blank" rel="noopener noreferrer" className="inline-flex min-h-11 items-center font-semibold text-[var(--accent)] hover:underline">
                                    {t('discovery.open' + type)}
                                </a>
                                <Button icon={<CopyOutlined aria-hidden />} onClick={() => void copy(link.url)}>{t('copy')}</Button>
                            </div>
                            <a href={link.url} target="_blank" rel="noopener noreferrer" className="max-w-full break-all text-xs text-[var(--muted)] underline">{link.url}</a>
                        </div>;
                    })}
                </div>
            </section>;
        })}
        {links.some(link => link.type === 'DISK') && <p className={styles.hint}>{t('discovery.save')}</p>}
    </div>;
}

export default function SearchReply({ turn, active, busy, onAction }: {
    turn: SearchTurn;
    active: boolean;
    busy: boolean;
    onAction: (command: string, label: string) => void;
}) {
    const { t } = useTranslation();
    const magnets = turn.mode === 'MAGNET';
    const reply = parseSearchReply(turn.reply, turn.mode);
    const page = magnets && turn.current && turn.pages ? { current: turn.current, total: turn.pages } : reply.page;
    const more = t(reply.libraryFirst ? 'discovery.findOthers' : 'discovery.other');
    const disabled = !active || busy;
    const drives = [
        ['夸克', t('quarkCloud')], ['迅雷', t('xunleiCloud')], ['百度', t('baiduNetdisk')],
    ];
    return <div className="min-w-0">
        <div className="space-y-2">
            {reply.parts.map((part, index) => {
                if (part.type === 'text') return <p key={index} className="whitespace-pre-wrap text-[15px] leading-7">{part.text.trim()}</p>;
                const action = t(part.kind === 'movie' ? 'discovery.pickFilm' : 'discovery.pickResource', { number: part.command });
                return (
                    <button key={index} type="button" data-command={part.command} disabled={disabled}
                        onClick={() => onAction(part.command, action + '  ' + part.title)} className={styles.choice}>
                        <span>{part.command}</span>
                        <strong>{part.title}</strong>
                        {part.badge && <Tag className="!m-0 shrink-0">{part.badge}</Tag>}
                        <ArrowRightOutlined aria-hidden />
                    </button>
                );
            })}
        </div>
        <ResourceLinks links={turn.links} magnets={magnets} />
        {(reply.hasMoreResources || (page && page.total > 1)) && <div className="mt-4 flex flex-wrap items-center gap-2">
            {reply.hasMoreResources && <Button data-command="资源" disabled={disabled}
                onClick={() => onAction('资源', more)}>{more}</Button>}
            {page && page.total > 1 && <>
                <Button data-command="上一页" icon={<ArrowLeftOutlined aria-hidden />} disabled={disabled || page.current <= 1}
                    onClick={() => onAction('上一页', t('discovery.prev'))}>{t('discovery.prev')}</Button>
                <span className="text-sm tabular-nums">{t('discovery.page', { page: page.current, total: page.total })}</span>
                <Button data-command="下一页" icon={<ArrowRightOutlined aria-hidden />} disabled={disabled || page.current >= page.total}
                    onClick={() => onAction('下一页', t('discovery.next'))}>{t('discovery.next')}</Button>
            </>}
        </div>}
        {(reply.hasMoreResources || reply.parts.some(part => part.type === 'choice' && part.kind === 'resource')) && (
            <div className="mt-3 flex flex-wrap items-center gap-2" role="group" aria-label={t('discovery.providers')}>
                <span className="text-xs text-[var(--muted)]">{t('discovery.providers')}</span>
                {drives.map(([command, provider]) => <Button key={command} data-command={command} disabled={disabled}
                    onClick={() => onAction(command, t('discovery.filter', { provider }))}>{provider}</Button>)}
            </div>
        )}
        {(reply.hasChoices || reply.hasMoreResources || (magnets && !active && page && page.total > 1)) && <p className={styles.hint}>{t(active ? 'discovery.choice' : 'discovery.previous')}</p>}
    </div>;
}

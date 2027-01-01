'use client';

import { Select, Tag } from 'antd';
import { useTranslation } from 'react-i18next';

export const DISK_PROVIDERS = ['BAIDU', 'QUARK', 'ALIYUN', 'XUNLEI', 'UC', '115', '123PAN', 'TIANYI', 'MOBILE', 'PIKPAK'];
const providerKeys: Record<string, string> = {
    BAIDU: 'baiduNetdisk', XUNLEI: 'xunleiCloud', QUARK: 'quarkCloud', ALIYUN: 'aliyunDrive', OTHER: 'other',
};
const statuses: Record<string, { label: string; color: string }> = {
    NORMAL: { label: 'normal', color: 'green' },
    SUSPECTED_INVALID: { label: 'suspectedInvalid', color: 'orange' },
    INVALID: { label: 'invalid', color: 'red' },
};

export function LinkStatusTag({ value }: { value?: string }) {
    const { t } = useTranslation();
    const status = value && statuses[value];
    return status ? <Tag color={status.color}>{t(status.label)}</Tag> : <Tag>{value || t('unknown')}</Tag>;
}

export type ResourceFilters = { provider?: string; linkStatus?: string };

export function ResourceFilters({ value, onChange }: {
    value: ResourceFilters;
    onChange: (next: ResourceFilters) => void;
}) {
    const { t } = useTranslation();
    return (
        <>
            <Select allowClear value={value.linkStatus} aria-label={t('linkStatus')} placeholder={t('linkStatus')}
                onChange={linkStatus => onChange({ ...value, linkStatus })}
                options={Object.entries(statuses).map(([value, status]) => ({ value, label: t(status.label) }))} />
            <Select allowClear value={value.provider} aria-label={t('provider')} placeholder={t('provider')}
                onChange={provider => onChange({ ...value, provider })}
                options={[...DISK_PROVIDERS, 'GUANGYA', 'OTHER'].map(value => ({
                    value, label: providerKeys[value] ? t(providerKeys[value]) : value,
                }))} />
        </>
    );
}

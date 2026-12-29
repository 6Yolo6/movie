'use client';

import { useRef, useState } from 'react';
import { App, Button, Space } from 'antd';
import { CopyOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';

export default function CopyableError({ text, expanded = false }: { text: string; expanded?: boolean }) {
    const { t } = useTranslation();
    const { message } = App.useApp();
    const [open, setOpen] = useState(expanded);
    const content = useRef<HTMLDivElement>(null);
    const long = text.length > 96 || /[\r\n]/.test(text);
    const copy = async () => {
        try {
            await navigator.clipboard.writeText(text);
            message.success(t('resourceHubErrorCopied'));
        } catch {
            // Insecure origins and restricted clipboards can still use the browser's native Copy action.
            setOpen(true);
            requestAnimationFrame(() => {
                if (!content.current) return;
                const range = document.createRange();
                range.selectNodeContents(content.current);
                const selection = window.getSelection();
                selection?.removeAllRanges();
                selection?.addRange(range);
                message.info(t('resourceHubErrorSelect'));
            });
        }
    };
    return <div style={{ minWidth: 0, whiteSpace: 'normal' }}>
        <div ref={content} style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', userSelect: 'text' }}>
            {long && !open ? text.slice(0, 96).split(/[\r\n]/, 1)[0] + '…' : text}
        </div>
        <Space size={4}>
            <Button type="link" size="small" data-copy-error="" icon={<CopyOutlined />} onClick={copy}>
                {t('copy')}
            </Button>
            {long && <Button size="small" type="text" aria-expanded={open} onClick={() => setOpen(!open)}>
                {t(open ? 'collapse' : 'expand')}
            </Button>}
        </Space>
    </div>;
}

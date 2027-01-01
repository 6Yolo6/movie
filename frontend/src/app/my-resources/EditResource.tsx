import { Form, Input, Modal, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { inferResourceProvider } from '@/lib/resourceForm';
import type { ResourceLink } from '@/types';

export type ResourceEdit = Pick<ResourceLink, 'name' | 'type' | 'url' | 'code' | 'provider' | 'quality' |
    'subtitle' | 'fileSize' | 'versionNote'>;

interface Props {
    item: ResourceLink;
    saving: boolean;
    onCancel: () => void;
    onSave: (values: ResourceEdit) => Promise<void>;
}

export default function EditResource({ item, saving, onCancel, onSave }: Props) {
    const { t } = useTranslation();
    const [form] = Form.useForm<ResourceEdit>();
    const type = Form.useWatch('type', form) || item.type || 'DISK';
    const providers = new Map([
        ['BAIDU', t('baiduNetdisk')], ['QUARK', t('quarkCloud')], ['XUNLEI', t('xunleiCloud')],
        ['ALIYUN', t('aliyunDrive')], ['OTHER', t('other')],
    ]);
    const currentProvider = Form.useWatch('provider', form) || item.provider;
    if (currentProvider && !providers.has(currentProvider)) providers.set(currentProvider, currentProvider);
    const urlRule = () => {
        if (type === 'MAGNET') return { pattern: /^magnet:\?xt=urn:btih:/i, message: t('magnetLinkRequired') };
        if (type === 'TORRENT') return { pattern: /^https?:\/\/.*\.torrent/i, message: t('torrentLinkRequired') };
        return { type: 'url' as const, pattern: /^https?:\/\//i };
    };
    const save = (values: ResourceEdit) => onSave({
        ...values,
        provider: values.type === 'DISK' ? values.provider : 'OTHER',
        code: values.type === 'DISK' ? (values.code || '') : '',
    });

    return (
        <Modal open title={t('editResource')} onCancel={onCancel} closable={!saving} keyboard={!saving}
            maskClosable={!saving} centered width={620} confirmLoading={saving} onOk={() => form.submit()}
            okText={t('save')} cancelText={t('cancel')} cancelButtonProps={{ disabled: saving }}
            styles={{ body: { maxHeight: 'calc(100dvh - 190px)', overflowY: 'auto', padding: '4px' } }}>
            <Form form={form} layout="vertical" onFinish={save} requiredMark={false} disabled={saving}
                initialValues={{ ...item, type: item.type || 'DISK', provider: item.provider || 'BAIDU' }}
                scrollToFirstError={{ block: 'center', focus: true }}>
                <Form.Item name="name" label={t('resourceName')} rules={[{ required: true, whitespace: true }]}>
                    <Input maxLength={255} />
                </Form.Item>
                <div className="grid gap-x-3 sm:grid-cols-2">
                    <Form.Item name="type" label={t('resourceType')} rules={[{ required: true }]}>
                        <Select options={[
                            { value: 'DISK', label: t('cloudDisk') }, { value: 'MAGNET', label: t('magnet') },
                            { value: 'TORRENT', label: t('torrent') }, { value: 'ONLINE', label: t('onlinePlay') },
                        ]} />
                    </Form.Item>
                    {type === 'DISK' && <Form.Item name="provider" label={t('provider')} rules={[{ required: true }]}>
                        <Select options={Array.from(providers, ([value, label]) => ({ value, label }))} />
                    </Form.Item>}
                </div>
                <Form.Item name="url" label={t('linkUrl')} dependencies={['type']} rules={[{ required: true }, urlRule()]}>
                    <Input.TextArea autoSize={{ minRows: 2, maxRows: 4 }} maxLength={2048} autoCapitalize="off"
                        onChange={event => {
                            const provider = inferResourceProvider(event.target.value);
                            if (provider && type === 'DISK') form.setFieldValue('provider', provider);
                        }} placeholder={type === 'MAGNET' ? 'magnet:?xt=urn:btih:…' : 'https://…'} />
                </Form.Item>
                {type === 'DISK' && <Form.Item name="code" label={t('accessCode')}>
                    <Input maxLength={32} placeholder={t('optional')} />
                </Form.Item>}
                <div className="grid gap-x-3 sm:grid-cols-3">
                    <Form.Item name="quality" label={t('quality')}><Input maxLength={50} placeholder="4K / 1080P" /></Form.Item>
                    <Form.Item name="subtitle" label={t('subtitle')}><Input maxLength={50} placeholder={t('optional')} /></Form.Item>
                    <Form.Item name="fileSize" label={t('fileSize')}><Input maxLength={50} placeholder="8.5GB" /></Form.Item>
                </div>
                <Form.Item name="versionNote" label={t('versionNote')}>
                    <Input maxLength={255} placeholder={t('versionNotePlaceholder')} />
                </Form.Item>
            </Form>
        </Modal>
    );
}

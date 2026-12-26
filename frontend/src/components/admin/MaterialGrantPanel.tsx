'use client';

import { Alert, Button, Card, Col, Form, Input, Row } from 'antd';
import { SaveOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';

export interface MaterialGrantValues {
    sourceUrl: string;
    sha1: string;
    holder: string;
    licenseURL: string;
    expiresAt: string;
}

interface MaterialGrantPanelProps {
    saving: boolean;
    onSave: (values: MaterialGrantValues) => Promise<boolean>;
}

export default function MaterialGrantPanel({ saving, onSave }: MaterialGrantPanelProps) {
    const { t } = useTranslation();
    const [form] = Form.useForm<MaterialGrantValues>();

    const submit = async (values: MaterialGrantValues) => {
        if (await onSave(values)) form.resetFields();
    };

    return (
        <Card title={t('materialGrants')}>
            <Alert className="mb-4" type="info" showIcon message={t('materialGrantScopeHelp')} />
            <Form form={form} layout="vertical" onFinish={submit}>
                <Row gutter={16}>
                    <Col xs={24} lg={12}>
                        <Form.Item name="sourceUrl" label={t('materialGrantSourceUrl')} rules={[{ required: true, type: 'url' }]}><Input /></Form.Item>
                    </Col>
                    <Col xs={24} lg={12}>
                        <Form.Item name="sha1" label="SHA1" rules={[{ required: true, pattern: /^[a-fA-F0-9]{40}$/ }]}><Input maxLength={40} /></Form.Item>
                    </Col>
                    <Col xs={24} lg={12}>
                        <Form.Item name="holder" label={t('materialGrantHolder')} rules={[{ required: true }]}><Input maxLength={200} /></Form.Item>
                    </Col>
                    <Col xs={24} lg={12}>
                        <Form.Item name="licenseURL" label={t('materialGrantLicenseUrl')} rules={[{ required: true, type: 'url' }]}><Input /></Form.Item>
                    </Col>
                    <Col xs={24} lg={12}>
                        <Form.Item name="expiresAt" label={t('materialGrantExpiresAt')} rules={[{ required: true, pattern: /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:Z|[+-]\d{2}:\d{2})$/ }]}><Input placeholder="2027-01-31T23:59:59+08:00" /></Form.Item>
                    </Col>
                </Row>
                <Button type="primary" htmlType="submit" icon={<SaveOutlined />} loading={saving}>{t('materialGrantSave')}</Button>
            </Form>
        </Card>
    );
}

'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import Link from 'next/link';
import { Alert, App, Button, Card, Checkbox, Form, Input, Select, Space, Spin, Switch, Tabs, Tag, Typography } from 'antd';
import { api } from '@/lib/api';
import { useAuthStore } from '@/store/authStore';

type Role = 'directory' | 'chat' | 'research' | 'embedding';
type ApiFormat = 'AUTO' | 'CHAT_COMPLETIONS' | 'RESPONSES';
type Fallback = { id: string; label: string; baseUrl: string; model?: string; enabled: boolean; apiFormat?: ApiFormat; apiKeyConfigured?: boolean; apiKey?: string; clearApiKey?: boolean };
type Profile = {
    enabled: boolean; provider: 'OLLAMA' | 'OPENAI'; baseUrl: string; model: string;
    structuredMode: 'JSON_SCHEMA' | 'JSON_OBJECT'; revision?: string;
    apiKeyConfigured: boolean; overridden: boolean; apiKey?: string; clearApiKey?: boolean;
    fallbacks?: Fallback[];
    apiFormat?: ApiFormat;
};
type Settings = { version: number; persistent: boolean; profiles: Record<Role, Profile>; agentAppliedVersion: number; agentAppliedAt?: string; agentSynchronized: boolean };
const roles: { key: Role; label: string; description: string }[] = [
    { key: 'directory', label: '网盘目录识别', description: '夸克、迅雷和百度共享。先用确定性规则核对影片，AI 仅对有实际文件证据的候选提供建议；转存前再次只读核验，不扩大到整个合集。' },
    { key: 'chat', label: '助手对话', description: '本地助手聊天和只读工具使用的模型。启用外部 API 后，聊天上下文及允许读取的文件/工具结果可能发送到该站点。' },
    { key: 'research', label: '影视研究', description: '影片查询规划和影视研究模型。外部 API 接收查询内容及公开影片元数据，不获得转存或发布权限。' },
    { key: 'embedding', label: '语义向量', description: '用于影视语义查询。更换模型或固定版本后，必须离线重建匹配的索引；系统拒绝复用不匹配索引，保存不会自动重建。' },
];
const apiFormats = [{ value: 'AUTO', label: '自动（站点明确要求时切换 Responses）' },
    { value: 'CHAT_COMPLETIONS', label: 'Chat Completions' }, { value: 'RESPONSES', label: 'Responses API' }];

export default function AiModelsPage() {
    const { user, token } = useAuthStore();
    const { message } = App.useApp();
    const [settings, setSettings] = useState<Settings | null>(null);
    const [role, setRole] = useState<Role>('directory');
    const [saving, setSaving] = useState(false);
    const [stale, setStale] = useState(false);
    const busy = useRef(false);
    const [form] = Form.useForm();
    const version = settings?.version;
    const agentSynchronized = settings?.agentSynchronized ?? false;
    const request = useCallback(async (options?: RequestInit): Promise<Settings> => {
        const response = await api('/api/admin/ai-models', { ...options, cache: 'no-store', headers: { Authorization: `Bearer ${token}` } });
        if (!response.ok) throw new Error(response.status === 409 ? '配置已被更新，请刷新后重新编辑。' : '模型配置请求失败，请检查管理员权限和配置格式。');
        const body = await response.json();
        return body.data ?? body;
    }, [token]);
    const refresh = useCallback(async () => {
        try { setSettings(await request()); setStale(false); }
        catch { message.error('读取模型配置失败。'); }
    }, [message, request]);
    useEffect(() => { if (user?.role === 'ADMIN' && token) void refresh(); }, [user?.role, token, refresh]);
    useEffect(() => {
        if (version !== undefined) form.resetFields();
    }, [role, version, form]);
    useEffect(() => {
        if (version === undefined || version === 0 || stale || agentSynchronized) return;
        const controller = new AbortController();
        const poll = () => {
            if (typeof document !== 'undefined' && document.visibilityState !== 'visible') return;
            void request({ signal: controller.signal }).then(current => {
                if (current.version !== version) { setStale(true); return; }
                setSettings(previous => previous ? { ...previous, agentAppliedVersion: current.agentAppliedVersion, agentAppliedAt: current.agentAppliedAt, agentSynchronized: current.agentSynchronized } : previous);
            }).catch(() => {});
        };
        const timer = setInterval(poll, 5000);
        const onVisibilityChange = () => {
            if (document.visibilityState === 'visible') poll();
        };
        document.addEventListener('visibilitychange', onVisibilityChange);
        return () => {
            clearInterval(timer);
            document.removeEventListener('visibilitychange', onVisibilityChange);
            controller.abort();
        };
    }, [version, stale, agentSynchronized, request]);

    const save = async (values: Profile & { externalConsent?: boolean }) => {
        if (!settings || busy.current || stale) return;
        busy.current = true; setSaving(true);
        try {
            const updated = await request({ method: 'PUT', body: JSON.stringify({ role, version: settings.version,
                profile: values, externalConsent: values.externalConsent === true }) });
            setSettings(updated);
            message.success(role === 'directory' ? '已加密保存，三盘后续目录识别立即使用新配置。' : '已加密保存，等待本地助手同步；请以已应用状态为准。');
        } catch (error) { message.error(error instanceof Error ? error.message : '保存失败。'); }
        finally {
            form.setFieldsValue({ apiKey: '', clearApiKey: false, externalConsent: false,
                fallbacks: (values.fallbacks ?? []).map(site => ({ ...site, apiKey: '', clearApiKey: false })) });
            busy.current = false; setSaving(false);
        }
    };
    if (user?.role !== 'ADMIN') return <Alert type="warning" title="仅管理员可配置模型" />;
    if (!settings) return <Spin />;
    const selected = roles.find(item => item.key === role)!;
    return <Space orientation="vertical" size="large" style={{ width: '100%', maxWidth: 900, margin: '24px auto', display: 'flex', padding: 16 }}>
        <Typography.Title level={2}>AI 模型配置</Typography.Title>
        <Alert type="info" showIcon title="支持本地 Ollama、本机 OpenAI 兼容服务及外部兼容 API"
            description="配置仅管理员可写，密钥加密保存且不回显。同一地址留空保留密钥；更改地址需重新填写，避免将旧密钥带到其他站点。保存不触发真实转存、发布或远程模型测试。未在网页覆盖的助手用途继续沿用启动配置。" />
        {!settings.persistent && <Alert type="error" title="服务器尚未启用私有加密配置存储，无法保存" />}
        {stale && <Alert type="warning" title="其他管理员已更新配置，请刷新后重新编辑" />}
        <Space wrap>
            <Tag color={settings.version > 0 && settings.agentSynchronized ? 'green' : 'orange'}>
                本地助手：{settings.version === 0 ? '沿用启动配置' : settings.agentSynchronized ? '已应用' : '待同步 / 助手未连接'}（配置版本 {settings.version}）
            </Tag>
            <Button onClick={() => void refresh()} disabled={saving}>刷新配置及状态</Button>
            <Link href="/admin/resource-hub">返回资源中心</Link>
        </Space>
        <Tabs activeKey={role} onChange={key => setRole(key as Role)} items={roles.map(item => ({ key: item.key, label: item.label }))} />
        <Card title={selected.label}>
            <Typography.Paragraph>{selected.description}</Typography.Paragraph>
            <Tag>{settings.profiles[role].overridden ? '网页覆盖配置' : '默认 / 启动配置'}</Tag>
            <Form form={form} key={`${role}-${settings.version}`} layout="vertical" initialValues={{ ...settings.profiles[role], apiKey: '', clearApiKey: false, externalConsent: false,
                apiFormat: settings.profiles[role].apiFormat ?? 'AUTO',
                fallbacks: (settings.profiles[role].fallbacks ?? []).map(site => ({ ...site, apiFormat: site.apiFormat ?? 'AUTO', apiKey: '', clearApiKey: false })) }} onFinish={save} disabled={saving}>
                {role === 'directory' && <Form.Item name="enabled" label="启用 AI 辅助目录识别" valuePropName="checked"><Switch /></Form.Item>}
                <Form.Item name="provider" label="模型协议" rules={[{ required: true }]}><Select options={[{ value: 'OLLAMA', label: '本地 Ollama' }, { value: 'OPENAI', label: 'OpenAI 兼容 API（外部 / 本机）' }]} /></Form.Item>
                {role !== 'embedding' && <Form.Item name="apiFormat" label="API 请求格式" extra="仅 OpenAI 协议生效；Responses 支持工具调用和结构化输出，默认禁止存储。"><Select options={apiFormats} /></Form.Item>}
                <Form.Item name="baseUrl" label="API 基础地址" extra={role === 'directory' ? '容器访问本机服务使用 host.docker.internal；外部站点须 HTTPS，兼容 API 通常包含 /v1。' : '本地助手访问本机使用 127.0.0.1；外部站点须 HTTPS，兼容 API 通常包含 /v1。'} rules={[{ required: true }, { max: 200 }]}><Input autoComplete="off" /></Form.Item>
                <Form.Item name="model" label="模型名称" rules={[{ required: true }, { pattern: /^[A-Za-z0-9][A-Za-z0-9_.:/-]{0,99}$/, message: '请输入 API 支持的模型标识' }]}><Input autoComplete="off" /></Form.Item>
                {role !== 'embedding' && <Form.Item name="structuredMode" label="结构化输出模式"><Select options={[{ value: 'JSON_SCHEMA', label: '严格 JSON Schema（推荐）' }, { value: 'JSON_OBJECT', label: 'JSON Object（兼容站点）' }]} /></Form.Item>}
                {role === 'embedding' && <Form.Item name="revision" label="固定向量模型版本" extra="外部向量 API 必填；模型或版本变化需要重建索引。"><Input maxLength={160} /></Form.Item>}
                <Form.Item name="apiKey" label={`API 密钥（${settings.profiles[role].apiKeyConfigured ? '已配置' : '未配置'}）`}><Input.Password autoComplete="new-password" maxLength={4096} placeholder="留空保留，不回显已有密钥" /></Form.Item>
                <Form.Item name="clearApiKey" valuePropName="checked"><Checkbox>明确清除已保存的密钥</Checkbox></Form.Item>
                {role !== 'embedding' ? <>
                    <Alert type="info" showIcon title="多站点故障切换（仅 OpenAI 兼容协议生效）"
                        description="上方为主站点，下方最多三个备用站点，按顺序尝试。备用站点可指定不同模型，模型名留空沿用主站；结构化输出模式相同，密钥各自独立。备用模型须支持本用途的工具调用或结构化输出，回答质量可能不同，原权限和结果校验不放宽。网络故障、超时、HTTP 408/429/5xx 时切换，失败站点冷却30秒；认证错误、重定向及无效回答不切换。请求仍受总时限限制，超时重试可能重复计费。更改备用地址后需重新填写密钥，不会将旧站点密钥带到新地址。" />
                    <Form.List name="fallbacks">{(fields, { add, remove, move }) => <Space orientation="vertical" style={{ width: '100%', margin: '16px 0' }}>
                        {fields.map((field, index) => <Card key={field.key} size="small" title={`备用站点 ${index + 1}`} extra={<Space>
                            <Button disabled={index === 0 || saving} onClick={() => move(index, index - 1)}>上移</Button>
                            <Button disabled={index === fields.length - 1 || saving} onClick={() => move(index, index + 1)}>下移</Button>
                            <Button danger disabled={saving} onClick={() => remove(field.name)}>删除</Button>
                        </Space>}>
                            <Form.Item name={[field.name, 'id']} hidden><Input /></Form.Item>
                            <Form.Item name={[field.name, 'label']} label="站点名称" rules={[{ required: true }, { max: 60 }]}><Input autoComplete="off" /></Form.Item>
                            <Form.Item name={[field.name, 'enabled']} label="启用此备用站点" valuePropName="checked"><Switch /></Form.Item>
                            <Form.Item name={[field.name, 'baseUrl']} label="备用 API 基础地址" rules={[{ required: true }, { max: 200 }]}><Input autoComplete="off" /></Form.Item>
                            <Form.Item name={[field.name, 'model']} label="备用模型名称" extra="留空沿用主站模型，也可填写此站点支持的其他模型标识。" rules={[{ pattern: /^[A-Za-z0-9][A-Za-z0-9_.:/-]{0,99}$/, message: '请输入 API 支持的模型标识' }]}><Input autoComplete="off" maxLength={100} placeholder="留空沿用主站模型" /></Form.Item>
                            <Form.Item name={[field.name, 'apiFormat']} label="备用站点请求格式"><Select options={apiFormats} /></Form.Item>
                            <Form.Item name={[field.name, 'apiKey']} label={`独立密钥（${settings.profiles[role].fallbacks?.find(site => site.id === form.getFieldValue(['fallbacks', field.name, 'id']))?.apiKeyConfigured ? '已配置' : '未配置'}）`}><Input.Password autoComplete="new-password" maxLength={4096} placeholder="留空保留同一站点的密钥" /></Form.Item>
                            <Form.Item name={[field.name, 'clearApiKey']} valuePropName="checked"><Checkbox>明确清除此备用站点密钥</Checkbox></Form.Item>
                        </Card>)}
                        <Button disabled={fields.length >= 3 || saving} onClick={() => add({ id: `site-${crypto.randomUUID()}`, label: '', baseUrl: '', model: '', enabled: true, apiFormat: 'AUTO', apiKey: '', clearApiKey: false })}>添加备用站点</Button>
                    </Space>}</Form.List>
                </> : <Alert type="warning" title="建议保留本地 BGE-M3 向量模型"
                    description="向量模型与已建索引绑定，生成模型换成 GPT 不要求同时更换向量模型。暂不提供向量跨站点故障切换，避免同名模型实际向量空间不同导致检索错误。" />}
                <Form.Item name="externalConsent" valuePropName="checked"><Checkbox>我确认所选外部站点可信，并同意将本用途的输入及允许的只读证据发送给它</Checkbox></Form.Item>
                <Button htmlType="submit" type="primary" loading={saving} disabled={!settings.persistent || stale}>保存此用途</Button>
            </Form>
        </Card>
    </Space>;
}

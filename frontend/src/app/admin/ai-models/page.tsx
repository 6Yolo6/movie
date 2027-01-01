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
type TestResult = { ok: boolean; testedAt: string; version: number; role: Role; siteId: string; label: string;
    model: string; host: string; httpStatus: number | null; apiFormat: string; elapsedMs: number;
    message: string; errorCode?: string; answer?: string; dimensions?: number };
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
    const [role, setRole] = useState<Role>(() => {
        const key = new URLSearchParams(window.location.search).get('role');
        return roles.find(item => item.key === key)?.key ?? 'directory';
    });
    const [saving, setSaving] = useState(false);
    const [testing, setTesting] = useState<string | null>(null);
    const [testConsent, setTestConsent] = useState(false);
    const [testResults, setTestResults] = useState<Record<string, TestResult>>({});
    const [testError, setTestError] = useState<string | null>(null);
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
        if (busy.current) return;
        try { setSettings(await request()); setStale(false); }
        catch { message.error('读取模型配置失败。'); }
    }, [message, request]);
    useEffect(() => { if (user?.role === 'ADMIN' && token) void refresh(); }, [user?.role, token, refresh]);
    useEffect(() => {
        if (version !== undefined) form.resetFields();
        setTestResults({}); setTestConsent(false); setTestError(null);
    }, [role, version, form]);
    useEffect(() => { if (stale) { setTestResults({}); setTestConsent(false); } }, [stale]);
    useEffect(() => {
        if (version === undefined || version === 0 || stale || agentSynchronized) return;
        const controller = new AbortController();
        let delay = 5000;
        let inFlight = false;
        let timer: ReturnType<typeof setTimeout> | undefined;
        const poll = async () => {
            if (controller.signal.aborted || inFlight || document.visibilityState !== 'visible') return;
            if (timer !== undefined) clearTimeout(timer);
            inFlight = true;
            let keepPolling = true;
            try {
                const current = await request({ signal: controller.signal });
                if (controller.signal.aborted) return;
                if (current.version !== version) { keepPolling = false; setStale(true); return; }
                setSettings(previous => previous ? { ...previous, agentAppliedVersion: current.agentAppliedVersion, agentAppliedAt: current.agentAppliedAt, agentSynchronized: current.agentSynchronized } : previous);
                keepPolling = !current.agentSynchronized;
            } catch {
                keepPolling = true;
            } finally {
                inFlight = false;
                if (!controller.signal.aborted && keepPolling && document.visibilityState === 'visible') {
                    delay = Math.min(delay * 2, 30000);
                    timer = setTimeout(() => { void poll(); }, delay);
                }
            }
        };
        timer = setTimeout(() => { void poll(); }, delay);
        const onVisibilityChange = () => {
            if (timer !== undefined) clearTimeout(timer);
            if (document.visibilityState === 'visible') { delay = 5000; void poll(); }
        };
        document.addEventListener('visibilitychange', onVisibilityChange);
        return () => {
            if (timer !== undefined) clearTimeout(timer);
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
    const test = async (siteId: string) => {
        if (!settings || busy.current || stale || !testConsent) return;
        busy.current = true; setTesting(siteId); setTestError(null);
        setTestResults(previous => {
            const updated = { ...previous }; delete updated[siteId]; return updated;
        });
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), 40000);
        try {
            const response = await api('/api/admin/ai-models/test', { method: 'POST', cache: 'no-store',
                signal: controller.signal, headers: { Authorization: `Bearer ${token}` },
                body: JSON.stringify({ role, version: settings.version, siteId, externalConsent: testConsent }) });
            if (!response.ok) {
                if (response.status === 409) setStale(true);
                throw new Error(response.status === 409 ? '配置已更新，请刷新后测试。'
                    : response.status === 429 ? '已有测试正在运行或请求过于频繁，请稍后重试。'
                    : `测试管理接口返回 HTTP ${response.status}，请检查登录权限、配置和服务状态。`);
            }
            const body = await response.json();
            const result: TestResult = body.data ?? body;
            if (result.version !== settings.version || result.role !== role || result.siteId !== siteId)
                throw new Error('测试结果与当前配置不匹配，请刷新后重新测试。');
            setTestResults(previous => ({ ...previous, [siteId]: result }));
        } catch (error) {
            setTestError(controller.signal.aborted ? '测试请求等待超过40秒，请检查服务状态后重试。'
                : error instanceof Error ? error.message : '测试请求失败。');
        } finally { clearTimeout(timer); busy.current = false; setTesting(null); }
    };
    if (user?.role !== 'ADMIN') return <Alert type="warning" title="仅管理员可配置模型" />;
    if (!settings) return <Spin />;
    const selected = roles.find(item => item.key === role)!;
    const savedProfile = settings.profiles[role];
    const testSites = [{ id: '', label: '主站', model: savedProfile.model, baseUrl: savedProfile.baseUrl, enabled: true },
        ...(role !== 'embedding' && savedProfile.provider === 'OPENAI' ? savedProfile.fallbacks ?? [] : [])];
    const working = saving || testing !== null;
    return <Space orientation="vertical" size="large" style={{ width: '100%', maxWidth: 900, margin: '24px auto', display: 'flex', padding: 16 }}>
        <Typography.Title level={1}>AI 模型配置</Typography.Title>
        <Alert type="info" showIcon title="支持本地 Ollama、本机 OpenAI 兼容服务及外部兼容 API"
            description="配置仅管理员可写，密钥加密保存且不回显。同一地址留空保留密钥；更改地址需重新填写，避免将旧密钥带到其他站点。保存不触发真实转存、发布或远程模型测试。未在网页覆盖的助手用途继续沿用启动配置。" />
        {!settings.persistent && <Alert type="error" title="服务器尚未启用私有加密配置存储，无法保存" />}
        {stale && <Alert type="warning" title="其他管理员已更新配置，请刷新后重新编辑" />}
        <Space wrap>
            <Tag color={settings.version > 0 && settings.agentSynchronized ? 'green' : 'orange'}>
                本地助手：{settings.version === 0 ? '沿用启动配置' : settings.agentSynchronized ? '已应用' : '待同步 / 助手未连接'}（配置版本 {settings.version}）
            </Tag>
            <Button onClick={() => void refresh()} disabled={working}>刷新配置及状态</Button>
            <Link href="/admin/resource-hub">返回资源中心</Link>
        </Space>
        <Typography.Paragraph type="secondary">“已应用”仅表示配置同步，不代表模型请求正常；请使用下方逐站测试，或到影视助手验证实际查询。</Typography.Paragraph>
        <Tabs className="adminSections" activeKey={role} onChange={key => {
            const url = new URL(window.location.href);
            url.searchParams.set('role', key);
            window.history.replaceState(null, '', url);
            setRole(key as Role);
        }} items={roles.map(item => ({ key: item.key, label: item.label, disabled: working }))} />
        <Card title={selected.label} extra={<a href="#model-tests">测试已保存配置</a>}>
            <Typography.Paragraph>{selected.description}</Typography.Paragraph>
            <Tag>{settings.profiles[role].overridden ? '网页覆盖配置' : '默认 / 启动配置'}</Tag>
            <Form form={form} key={`${role}-${settings.version}`} layout="vertical" initialValues={{ ...settings.profiles[role], apiKey: '', clearApiKey: false, externalConsent: false,
                apiFormat: settings.profiles[role].apiFormat ?? 'AUTO',
                fallbacks: (settings.profiles[role].fallbacks ?? []).map(site => ({ ...site, apiFormat: site.apiFormat ?? 'AUTO', apiKey: '', clearApiKey: false })) }} onFinish={save} disabled={working}>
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
                            <Button disabled={index === 0 || working} onClick={() => move(index, index - 1)}>上移</Button>
                            <Button disabled={index === fields.length - 1 || working} onClick={() => move(index, index + 1)}>下移</Button>
                            <Button danger disabled={working} onClick={() => remove(field.name)}>删除</Button>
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
                        <Button disabled={fields.length >= 3 || working} onClick={() => add({ id: `site-${crypto.randomUUID()}`, label: '', baseUrl: '', model: '', enabled: true, apiFormat: 'AUTO', apiKey: '', clearApiKey: false })}>添加备用站点</Button>
                    </Space>}</Form.List>
                </> : <Alert type="warning" title="建议保留本地 BGE-M3 向量模型"
                    description="向量模型与已建索引绑定，生成模型换成 GPT 不要求同时更换向量模型。暂不提供向量跨站点故障切换，避免同名模型实际向量空间不同导致检索错误。" />}
                <Form.Item name="externalConsent" valuePropName="checked"><Checkbox>我确认所选外部站点可信，并同意将本用途的输入及允许的只读证据发送给它</Checkbox></Form.Item>
                <Button htmlType="submit" type="primary" loading={saving} disabled={!settings.persistent || stale || testing !== null}>保存此用途</Button>
            </Form>
        </Card>
        <Card title="测试已保存配置">
            <Space id="model-tests" orientation="vertical" size="middle" style={{ width: '100%' }}>
                <Alert type="info" showIcon title="逐站直连测试，不自动切换备用站点"
                    description="只使用当前已保存的地址、模型、请求格式和独立密钥；未保存的编辑不参与测试。发送固定合成内容，可能产生调用费用，不读取聊天记录，不转存、发布或重建向量索引。单站最多等待30秒。基础测试不替代影视助手的复杂查询和工具链路验证。" />
                {!savedProfile.overridden && <Alert type="warning" title="本用途未被网页覆盖：测试后端显示的默认配置，不保证与助手私有启动配置相同" />}
                <Checkbox checked={testConsent} disabled={working} onChange={event => setTestConsent(event.target.checked)}>
                    我同意发送固定测试内容到所选站点，并知悉可能产生调用费用
                </Checkbox>
                {testError && <Alert type="error" showIcon title={testError} />}
                {testSites.map(site => {
                    const result = testResults[site.id];
                    return <Card key={site.id || 'primary'} size="small" title={`${site.label}${site.enabled ? '' : '（已禁用，可手动测试）'}`}>
                        <Space orientation="vertical" style={{ width: '100%' }}>
                            <Typography.Text style={{ overflowWrap: 'anywhere' }}>{site.baseUrl} · {site.model || savedProfile.model}</Typography.Text>
                            <Button loading={testing === site.id} disabled={working || stale || !testConsent} onClick={() => void test(site.id)}>
                                测试{site.label}
                            </Button>
                            {result && result.version === settings.version && <Alert type={result.ok ? 'success' : 'error'} showIcon
                                title={`${result.ok ? '测试通过' : '测试失败'}${result.errorCode ? ` · ${result.errorCode}` : ''}`}
                                description={<Space orientation="vertical" style={{ width: '100%' }}>
                                    <Typography.Text>{result.message}</Typography.Text>
                                    <Typography.Text style={{ overflowWrap: 'anywhere' }}>实际站点：{result.host} · 模型：{result.model} · 格式：{result.apiFormat || '未发出请求'}</Typography.Text>
                                    <Typography.Text>上游 HTTP：{result.httpStatus ?? '未收到响应'} · 耗时：{(result.elapsedMs / 1000).toFixed(2)} 秒 · 配置版本：{result.version}</Typography.Text>
                                    <Typography.Text>测试时间：{new Date(result.testedAt).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' })}</Typography.Text>
                                    {result.answer && <Typography.Text>校验结果：{result.answer}</Typography.Text>}
                                    {result.dimensions && <Typography.Text>向量维度：{result.dimensions}（未写入索引）</Typography.Text>}
                                </Space>} />}
                        </Space>
                    </Card>;
                })}
                <Link href="/ai-assistant">前往影视助手测试实际查询</Link>
            </Space>
        </Card>
    </Space>;
}

import React, { useState } from 'react';
import { Button } from "./ui";
import { Cpu, Eye, EyeOff, Plus, RefreshCw } from 'lucide-react';
import { request } from './api';
import { Modal } from './main';

const providerLabel = { deepseek: 'DeepSeek', openai: 'OpenAI', 'openai-compatible': 'OpenAI 兼容接口', local: '本地模拟' };
const blank = () => ({
  id: 'model-' + crypto.randomUUID(),
  name: '', provider: 'openai-compatible', model: '', baseUrl: '', apiKey: '',
  maxOutputTokens: '', temperature: '', streamTimeoutSeconds: '', contextWindow: '',
  protocol: 'chat-completions', description: '', supportsThinking: false, supportsReasoningEffort: false,
});

export default function ModelSettings({ models, selected, chooseDefault, refresh }) {
  const [draft, setDraft] = useState(null);
  const [removing, setRemoving] = useState(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [error, setError] = useState('');
  async function perform(action, message) {
    setBusy(true);
    setError('');
    setNotice('');
    try { const detail = await action(); setNotice(detail || message); }
    catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }

  return <div className="settings-stack">
    <section className="settings-card">
      <div className="section-head"><div><h2>任务模型</h2><p>新任务从默认模型开始，可在对话中临时切换。</p></div>
        <Button className="button primary" onClick={() => setDraft(blank())}><Plus size={17} aria-hidden="true"/>新增模型</Button>
      </div>
      <label>默认模型<select value={selected} disabled={busy} onChange={event => perform(async () => {
        await chooseDefault(event.target.value);
      }, '默认模型已保存。')}>
        {models.map(item => <option key={item.id} disabled={item.available === false} value={item.id}>
          {item.name || item.label}{item.available === false ? '（待配置）' : ''}
        </option>)}
      </select></label>
      {notice && <p className="inline-note" role="status">{notice}</p>}
      {error && <p className="form-error" role="alert">{error}</p>}
    </section>
    <section className="settings-card model-list"><h2>模型列表</h2>
      {models.map(item => <div className="model-row" key={item.id}>
        <span className="setting-icon"><Cpu size={19} aria-hidden="true"/></span>
        <div className="model-row-main">
          <strong>{item.name || item.label}{item.id === selected && <span className="model-default">默认</span>}</strong>
          <small>{providerLabel[item.provider] || '本地'} · {item.model || item.id}
            {item.provider !== 'local' && item.provider && (item.apiKeyConfigured ? ' · 凭据已保存' : ' · 需要凭据')}</small>
          {item.description && <small>{item.description}</small>}
        </div>
        <div className="settings-actions">
          <Button className="button small" disabled={busy || item.available === false}
            onClick={() => perform(async () => {
              await request('/models/' + item.id + '/test', { method: 'POST' });
              return (item.name || item.label) + ' 已通过连接测试。';
            })}>连接测试</Button>
          {item.editable && <><Button className="button small" onClick={() => setDraft({ ...item, apiKey: '' })}>编辑</Button>
            <Button className="button small plain" onClick={() => setRemoving(item)}>删除</Button></>}
        </div>
      </div>)}
    </section>
    {draft && <ModelEditor initial={draft} close={() => setDraft(null)} afterSave={async () => {
      await refresh(); setDraft(null); setError(''); setNotice('模型配置已保存。');
    }}/>}
    {removing && <Modal title="删除模型配置" close={() => setRemoving(null)}>
      <p>删除「{removing.name}」的模型配置与凭据。引用此配置的运行需要重新选择模型。</p>
      <div className="dialog-actions"><Button className="button" onClick={() => setRemoving(null)}>取消</Button>
        <Button className="button primary" disabled={busy} onClick={() => perform(async () => {
          await request('/models/' + removing.id, { method: 'DELETE' });
          setRemoving(null); await refresh();
        }, '模型配置已删除。')}>删除配置</Button>
      </div>
      {error && <p className="form-error" role="alert">{error}</p>}
    </Modal>}
  </div>;
}

function ModelEditor({ initial, close, afterSave }) {
  const [draft, setDraft] = useState(initial);
  const [showKey, setShowKey] = useState(false);
  const [remote, setRemote] = useState(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  function set(name, value) {
    setDraft(old => ({ ...old, [name]: value }));
    if (['provider', 'baseUrl', 'apiKey'].includes(name)) setRemote(null);
  }
  function body() {
    const { name, provider, model, baseUrl, apiKey, supportsThinking, supportsReasoningEffort,
      protocol, description } = draft;
    const number = field => draft[field] === '' || draft[field] == null ? null : Number(draft[field]);
    return { name, provider, model, baseUrl, apiKey: apiKey.trim() || null, supportsThinking,
      supportsReasoningEffort, protocol, description, maxOutputTokens: number('maxOutputTokens'),
      contextWindow: number('contextWindow'), temperature: number('temperature'),
      streamTimeoutSeconds: number('streamTimeoutSeconds') };
  }
  async function perform(operation, action) {
    setBusy(operation); setError('');
    try { await action(); }
    catch (failure) { setError(failure.message); }
    finally { setBusy(''); }
  }
  function numberInput(field, title, min, max, placeholder, step = 1) {
    return <label>{title}<input type="number" min={min} max={max} step={step}
      placeholder={placeholder} value={draft[field] ?? ''} onChange={event => set(field, event.target.value)}/></label>;
  }
  return <Modal title={initial.editable ? '编辑模型' : '新增模型'} close={close} className="model-editor">
    <form className="model-form" onSubmit={event => {
      event.preventDefault();
      perform('save', async () => {
        await request('/models/' + draft.id, { method: 'PUT', body: body() });
        await afterSave();
      });
    }}>
      <label>供应商<select value={draft.provider} onChange={event => {
        const provider = event.target.value;
        setDraft(old => ({ ...old, provider, supportsThinking: provider === 'deepseek',
          supportsReasoningEffort: provider === 'deepseek' }));
        setRemote(null);
      }}><option value="openai-compatible">OpenAI 兼容接口</option><option value="deepseek">DeepSeek</option>
        <option value="openai">OpenAI</option></select></label>
      <label>显示名称<input value={draft.name} required maxLength={100} placeholder="项目模型" onChange={event => set('name', event.target.value)}/></label>
      <label>API Key<span className="model-key">
        <input type={showKey ? 'text' : 'password'} aria-label="API Key" autoComplete="new-password" spellCheck={false}
          maxLength={4096} value={draft.apiKey} placeholder={initial.apiKeyConfigured ? '已保存，留空沿用' : '输入供应商密钥'}
          onChange={event => set('apiKey', event.target.value)}/>
        <button type="button" className="icon-button" aria-label={showKey ? '隐藏密钥' : '显示密钥'}
          onClick={() => setShowKey(value => !value)}>{showKey ? <EyeOff size={18}/> : <Eye size={18}/>}</button>
      </span></label>
      <label>Base URL<input value={draft.baseUrl} type="url" maxLength={1000} required={draft.provider === 'openai-compatible'}
        placeholder={draft.provider === 'deepseek' ? 'https://api.deepseek.com' : 'https://api.openai.com/v1'}
        onChange={event => set('baseUrl', event.target.value)}/></label>
      <div className="model-full model-id-row">
        <label>模型 ID<input value={draft.model} required maxLength={200} placeholder="填写模型 ID 或从供应商获取"
          onChange={event => set('model', event.target.value)}/></label>
        <Button type="button" className="button" disabled={Boolean(busy)
          || !(draft.apiKey.trim() || (initial.apiKeyConfigured && initial.baseUrl === draft.baseUrl && initial.provider === draft.provider))
          || (!draft.baseUrl.trim() && draft.provider === 'openai-compatible')} onClick={() => perform('discover', async () => {
          setRemote(await request('/models/' + draft.id + '/discover', { method: 'POST', body: body() }));
        })}><RefreshCw size={16} aria-hidden="true"/>{busy === 'discover' ? '正在获取…' : '获取模型'}</Button>
      </div>
      {remote?.length > 0 && <label className="model-full">供应商返回的模型<select value={remote.some(item => item.id === draft.model) ? draft.model : ''}
        onChange={event => {
          const item = remote.find(value => value.id === event.target.value);
          if (item) setDraft(old => ({ ...old, model: item.id, name: old.name || item.name || item.id }));
        }}><option value="">选择模型</option>{remote.map(item => <option key={item.id} value={item.id}>{item.id}</option>)}</select></label>}
      {remote?.length === 0 && <p className="model-full resource-note" role="status">供应商返回了空列表，可手动填写模型 ID。</p>}
      {numberInput('maxOutputTokens', '最大输出 Token', 1, 1000000, '供应商默认')}
      {numberInput('temperature', '模型温度', 0, 2, '供应商默认', 'any')}
      {numberInput('streamTimeoutSeconds', '流式超时（秒）', 5, 600, '默认 60')}
      <div>{numberInput('contextWindow', '上下文窗口（最大输入 Token）', 1, 10000000, '未设置')}
        <small>设置后，工作台在发送前检查保守输入预算。</small></div>
      <label className="model-full">输出接口<select value={draft.protocol} onChange={event => set('protocol', event.target.value)}>
        <option value="chat-completions">Chat Completions</option><option value="responses/v1">Responses · responses/v1</option>
      </select></label>
      <label className="model-full">描述<textarea rows={3} maxLength={1500} value={draft.description}
        onChange={event => set('description', event.target.value)}/></label>
      <details className="model-full model-advanced"><summary>供应商能力</summary>
        <label className="checkbox-row"><input type="checkbox" checked={draft.supportsThinking}
          onChange={event => set('supportsThinking', event.target.checked)}/>支持思考档位</label>
        <label className="checkbox-row"><input type="checkbox" checked={draft.supportsReasoningEffort} disabled={!draft.supportsThinking}
          onChange={event => set('supportsReasoningEffort', event.target.checked)}/>支持推理强度</label>
      </details>
      {error && <p className="model-full form-error" role="alert">{error}</p>}
      <div className="model-full dialog-actions"><Button type="button" className="button" onClick={close}>取消</Button>
        <Button className="button primary" disabled={Boolean(busy)}>{busy === 'save' ? '正在保存…' : '保存模型'}</Button></div>
    </form>
  </Modal>;
}

import React, { useEffect, useState } from 'react';
import { Button } from "./ui";
import { Bot, Plug } from 'lucide-react';
import { entries, request } from './api';
import KnowledgeWorkspace from './knowledgeWorkspace';
import SkillsWorkspace from './skillsWorkspace';

export const reasoningModes = { low: '低', medium: '中', high: '高', super: '超级' };
export const pathFor = (project, section) => '/projects/' + encodeURIComponent(project) + '/' + section;
const save = (path, body, method = 'PUT') => request(path, { method, body });
const list = text => text.split(/[,，\n]/).map(item => item.trim()).filter(Boolean);

function useCall() {
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState(false);
  async function call(action, success = '') {
    setBusy(true);
    setNote('');
    try {
      await action();
      setNote(success);
    } catch (error) {
      setNote(error.message);
    } finally {
      setBusy(false);
    }
  }
  return { note, busy, call };
}

function Note({ text }) {
  return text && <p className="inline-note" role="status">{text}</p>;
}

export function Memory({ project, thread }) {
  const base = pathFor(project, 'context');
  const [settings, setSettings] = useState(null);
  const [facts, setFacts] = useState([]);
  const [snapshot, setSnapshot] = useState(null);
  const [history, setHistory] = useState(null);
  const [scope, setScope] = useState('project');
  const [text, setText] = useState('');
  const [editing, setEditing] = useState(null);
  const { busy, note, call } = useCall();
  async function refresh() {
    const [config, values] = await Promise.all([request('/context/settings'), request(base + '/facts')]);
    setSettings(config); setFacts(entries(values)); setSnapshot(null); setHistory(null);
  }
  useEffect(() => { call(refresh); }, [base]);
  function property(name, value) { setSettings(old => ({ ...old, [name]: value })); }
  function clearDraft() { setText(''); setEditing(null); }
  async function keep(event) {
    event.preventDefault();
    await call(async () => {
      if (editing) await save(base + '/facts/' + editing.id, { text, version: editing.version });
      else await save(base + '/facts', { scope, text }, 'POST');
      clearDraft();
      await refresh();
    }, '事实已保存。');
  }
  return <div className="page-stack">
    <section className="panel settings-panel"><h2>记忆记录、注入与压缩</h2>
      {settings && <form className="form-stack" onSubmit={event => { event.preventDefault(); call(() => save('/context/settings', settings), '设置已保存。'); }}>
        <div className="settings-row">{[['recordEnabled', '记录明确偏好'], ['injectEnabled', '注入长期记忆'], ['compactionEnabled', '允许压缩'], ['autoCompact', '自动压缩']].map(([name, label]) => <label key={name} className="checkbox-row"><input type="checkbox" checked={settings[name]} onChange={event => property(name, event.target.checked)}/>{label}</label>)}</div>
        <div className="settings-row"><label>上下文字符预算<input type="number" min="2000" max="120000" value={settings.maxContextChars} onChange={event => property('maxContextChars', Number(event.target.value))}/></label><label>保留完整轮次<input type="number" min="1" max="30" value={settings.retainTurns} onChange={event => property('retainTurns', Number(event.target.value))}/></label></div>
        <Button className="button primary align-start" disabled={busy}>保存记忆设置</Button>
      </form>}
      {thread && <div className="settings-actions"><Button type="button" className="button small" disabled={busy} onClick={() => call(async () => setSnapshot(await request(base + '?threadId=' + encodeURIComponent(thread))))}>查看当前上下文</Button><Button type="button" className="button small" disabled={busy} onClick={() => call(async () => setHistory(entries(await request(base + '/history?threadId=' + encodeURIComponent(thread)))))}>查看对话历史</Button></div>}
      {snapshot && <details open><summary>活跃上下文 · 修订 {snapshot.revision}</summary><pre className="m3-preview">{snapshot.modelContext}</pre></details>}
      {history && <details open><summary>历史 · {history.length} 轮</summary><ul className="m3-hits">{history.map(turn => <li key={turn.seq}><strong>{turn.user}</strong><p>{turn.assistant}</p></li>)}</ul></details>}
      <Note text={note}/>
    </section>
    <section className="panel settings-panel"><h2>长期记忆</h2><p>可在对话中以「记住我的偏好：」或「记住项目偏好：」明确保存。</p>
      <form className="settings-row" onSubmit={keep}><label>作用域<select value={scope} disabled={Boolean(editing)} onChange={event => setScope(event.target.value)}><option value="project">当前项目</option><option value="user">我的偏好</option></select></label><label>事实<input value={text} onChange={event => setText(event.target.value)} required maxLength={1000} placeholder="默认金额保留两位小数"/></label><Button className="button primary" disabled={busy}>{editing ? '保存修改' : '添加事实'}</Button>{editing && <Button type="button" className="button" onClick={clearDraft}>取消修改</Button>}</form>
      <div className="tool-grid">{facts.map(fact => <div key={fact.id} className="tool-row"><div><strong>{fact.text}</strong><small>{fact.scope === 'user' ? '用户' : '项目'} · v{fact.version}</small></div><div className="settings-actions"><Button className="button small" onClick={() => { setEditing(fact); setScope(fact.scope); setText(fact.text); }}>编辑</Button><Button className="button small" disabled={busy} onClick={() => call(async () => { await request(base + '/facts/' + fact.id + '?version=' + fact.version, { method: 'DELETE' }); clearDraft(); await refresh(); }, '事实已删除。')}>删除</Button></div></div>)}</div>
    </section>
  </div>;
}

function Capabilities({ project, section, onAssetsChanged, models }) {
  const tab = section === 'skills' ? 'skills' : 'agents';
  const base = pathFor(project, 'capabilities/' + tab);
  const initialSkill = { source: '---\nname: review-materials\ndescription: 核对审计材料完整性\n---\n\n说明核验步骤并列出待补材料。' };
  const initialAgent = { name: '', description: '', instructions: '', modelId: '', skillIds: '', toolIds: 'reconcile,cost,anomaly,knowledge_search,load_skill' };
  const [items, setItems] = useState([]);
  const [draft, setDraft] = useState(tab === 'skills' ? initialSkill : initialAgent);
  const { busy, note, call } = useCall();
  async function refresh() { setItems(entries(await request(base))); onAssetsChanged(); }
  function open(value) {
    setDraft(tab === 'skills' ? value || initialSkill : value ? { ...value, modelId: value.modelId || '',
      skillIds: (value.skillIds || []).join(','), toolIds: (value.toolIds || []).join(',') } : initialAgent);
  }
  useEffect(() => { open(null); call(refresh); }, [base]);
  function field(name, value) { setDraft(old => ({ ...old, [name]: value })); }
  async function persist(event) {
    event.preventDefault();
    await call(async () => {
      const payload = tab === 'skills' ? { source: draft.source, revision: draft.revision }
        : { name: draft.name, description: draft.description, instructions: draft.instructions, modelId: draft.modelId || null,
          skillIds: list(draft.skillIds), toolIds: list(draft.toolIds), revision: draft.revision };
      const stored = await save(base + (draft.id ? '/' + draft.id : ''), payload, draft.id ? 'PUT' : 'POST');
      open(stored); await refresh();
    }, '草稿已保存。');
  }
  async function importFile(file) {
    if (!file) return;
    await call(async () => {
      if (tab === 'skills') {
        const form = new FormData();
        form.append('file', file);
        open(await save(base + '/import', form, 'POST'));
        await refresh();
        return;
      }
      if (file.size > 250_000) throw new Error('智能体定义文件不能超过 250 KB。');
      const parsed = JSON.parse(await file.text());
      if (typeof parsed.name !== 'string' || typeof parsed.instructions !== 'string') throw new Error('缺少智能体名称或指令。');
      const { name, description, instructions, modelId, skillIds, toolIds } = parsed;
      open({ name, description, instructions, modelId, skillIds: Array.isArray(skillIds) ? skillIds : [],
        toolIds: Array.isArray(toolIds) ? toolIds : [] });
    }, tab === 'skills' ? '技能已导入草稿。' : '定义已载入，请检查本机的模型、技能和工具标识后保存。');
  }
  return <section className="panel settings-panel">
    <div className="section-head"><h2>{tab === 'skills' ? '项目 Skills' : '项目智能体'}</h2><Button type="button" className="button small" onClick={() => open(null)}>新建草稿</Button></div>
    <label>导入{tab === 'skills' ? ' SKILL.md / ZIP' : '智能体 JSON'}<input type="file" accept={tab === 'skills' ? '.md,.zip,.skill' : '.json'} onChange={event => { importFile(event.target.files?.[0]); event.target.value = ''; }}/></label>
    <div className="tool-grid">{items.map(item => <div key={item.id} className="tool-row"><div><strong>{item.name}</strong><small>{item.id} · {item.publishedVersion ? '已发布 v' + item.publishedVersion : '草稿'} · {item.enabled ? '已启用' : '未启用'}</small></div><Button className="button small" onClick={() => open(item)}>打开</Button></div>)}</div>
    <form className="form-stack" onSubmit={persist}>
      {tab === 'skills' ? <label>SKILL.md<textarea rows={9} value={draft.source || ''} onChange={event => field('source', event.target.value)} required/></label> : <>
        <label>名称<input value={draft.name || ''} onChange={event => field('name', event.target.value)} required/></label>
        <label>说明<input value={draft.description || ''} onChange={event => field('description', event.target.value)}/></label>
        <label>指令<textarea rows={5} value={draft.instructions || ''} onChange={event => field('instructions', event.target.value)} required/></label>
        <div className="settings-row"><label>默认模型<select value={draft.modelId || ''} onChange={event => field('modelId', event.target.value)}><option value="">跟随任务设置</option>{models.map(model => <option key={model.id} value={model.id}>{model.name || model.id}</option>)}</select></label><label>关联 Skill ID（逗号分隔）<input value={draft.skillIds || ''} onChange={event => field('skillIds', event.target.value)}/></label><label>允许的工具 ID<input value={draft.toolIds || ''} onChange={event => field('toolIds', event.target.value)}/></label></div>
      </>}
      <div className="settings-actions"><Button className="button primary" disabled={busy}>保存草稿</Button>{draft.id && <Button type="button" className="button" disabled={busy} onClick={() => call(async () => {
        open(await save(base + '/' + draft.id + '/publish', { revision: draft.revision }, 'POST'));
        await refresh();
      }, '已发布当前已保存草稿。')}>发布已保存版本</Button>}{draft.publishedVersion && <Button type="button" className="button" disabled={busy} onClick={() => call(async () => {
        open(await save(base + '/' + draft.id + '/enabled', { enabled: !draft.enabled })); await refresh();
      })}>{draft.enabled ? '停用' : '启用'}</Button>}</div>
    </form><Note text={note}/>
  </section>;
}

export function Connectors({ project, onAssetsChanged }) {
  const base = pathFor(project, 'capabilities/connectors');
  const blank = { name: '', protocol: 'mcp', endpoint: '', profile: '', credentialEnv: '', approved: false, toolMask: '' };
  const [items, setItems] = useState([]);
  const [draft, setDraft] = useState(blank);
  const [result, setResult] = useState(null);
  const [profiles, setProfiles] = useState([]);
  const [stdioProfiles, setStdioProfiles] = useState([]);
  const [details, setDetails] = useState(null);
  const stdio = draft.protocol === 'mcp' && draft.profile?.startsWith('stdio:');
  const { busy, note, call } = useCall();
  async function refresh() {
    const [connections, recognized, registeredStdio] = await Promise.all([
      request(base), request(base + '/acp-profiles'), request(base + '/mcp-stdio-profiles'),
    ]);
    setItems(entries(connections));
    setProfiles(entries(recognized));
    setStdioProfiles(entries(registeredStdio));
    onAssetsChanged();
  }
  useEffect(() => { setDraft(blank); setResult(null); call(refresh); }, [base]);
  function field(name, value) { setDraft(old => ({ ...old, [name]: value })); }
  async function importMcp(file) {
    if(file.size>131072)throw Error('配置超过 128 KB');
    const list=Object.entries(JSON.parse(await file.text()).mcpServers||{});
    if(!list.length||list.length>20)throw Error('请提供 1 至 20 个 mcpServers 条目');
    const drafts=list.map(([name,v])=>{
      if(!v||v.command||v.args||v.headers||v.env||v.type==='sse')throw Error(name+' 请使用 HTTP URL 或已注册的 stdio:配置名，凭据仅支持 credentialEnv');
      const profile=v.profile||'', endpoint=v.url||v.endpoint;
      if(profile?(!profile.startsWith('stdio:')||!stdioProfiles.includes(profile.slice(6))||endpoint):!endpoint)throw Error(name+' 地址缺失或本机配置未注册');
      return {...blank,name,profile,endpoint:endpoint||null,credentialEnv:v.credentialEnv||null,toolMask:v.toolMask||''};
    });
    try{for(const d of drafts)if(!items.some(x=>x.name===d.name))await save(base,d,'POST');}finally{await refresh();}
  }
  return <section className="panel settings-panel"><div className="section-head"><h2>连接器</h2><Button className="button small" onClick={() => { setDraft(blank); setResult(null); }}>新建连接</Button></div>
    <div className="settings-actions"><label>导入 MCP JSON<input type="file" accept=".json" disabled={busy} onChange={e=>{
      const file=e.target.files[0]; e.target.value=''; if(file)call(()=>importMcp(file),'已导入新连接，同名项跳过。请编辑批准后测试。');
    }}/></label>
    {['audit-total','audit-days'].map((id,i)=>stdioProfiles.includes(id)&&<Button key={id} className="button small" onClick={()=>setDraft({...blank,name:i?'日期间隔核查':'金额精确合计',profile:'stdio:'+id})}>{i?'添加日期核查':'添加金额合计'}</Button>)}</div>
    <div className="tool-grid">{items.map(item => <div className="tool-row" key={item.id}><Plug size={17}/><div><strong>{item.name} · {item.protocol.toUpperCase()}</strong><small>{item.approved ? '已批准' : '等待批准'}</small></div><div className="settings-actions"><Button className="button small" onClick={() => { setDraft(item); setDetails(null); }}>编辑</Button><Button className="button small" disabled={busy || !item.approved} onClick={() => call(async () => setResult(await save(base + '/' + item.id + '/probe', {}, 'POST')))}>连接测试</Button>
      {item.protocol === 'mcp' && <><Button className="button small" disabled={busy || !item.approved} onClick={() => call(async () => {
        setDetails({ kind: 'resources', id: item.id, items: entries(await request(base + '/' + item.id + '/resources')) });
      })}>资源</Button><Button className="button small" disabled={busy} onClick={() => call(async () => {
        setDetails({ kind: 'events', items: entries(await request(base + '/' + item.id + '/events')) });
      })}>调用记录</Button></>}
    </div></div>)}</div>
    <form className="form-stack" onSubmit={event => { event.preventDefault(); call(async () => {
      const { id, name, protocol, endpoint, profile, credentialEnv, revision, approved, toolMask } = draft;
      const local = protocol === 'acp' || stdio;
      const saved = await save(base + (id ? '/' + id : ''), { name, protocol, endpoint: local ? null : endpoint,
        profile: protocol === 'a2a' ? null : profile, credentialEnv: local ? null : credentialEnv,
        approved, revision, toolMask }, id ? 'PUT' : 'POST');
      setDraft(saved); await refresh();
    }, '连接已保存。'); }}>
      <div className="settings-row"><label>名称<input value={draft.name || ''} onChange={event => field('name', event.target.value)} required/></label><label>协议<select value={draft.protocol} onChange={event => setDraft(previous => ({ ...previous, protocol: event.target.value, profile: '' }))}><option value="mcp">MCP</option><option value="a2a">A2A Agent Card</option><option value="acp">ACP 本机文本委派</option></select></label></div>
      {draft.protocol === 'mcp' && <label>MCP 传输<select value={stdio ? 'stdio' : 'http'} onChange={event => field('profile', event.target.value === 'stdio' ? 'stdio:' : '')}>
        <option value="http">Streamable HTTP</option><option value="stdio">本机 STDIO</option>
      </select></label>}
      {draft.protocol === 'acp' ? <label>本机适配器<select value={draft.profile || ''} onChange={event => field('profile', event.target.value)} required><option value="">{profiles.length ? '选择已注册适配器' : '请先在服务端注册适配器'}</option>{draft.profile && !profiles.some(profile => profile.id === draft.profile) && <option disabled value={draft.profile}>{draft.profile}（未注册）</option>}{profiles.map(profile => <option key={profile.id} value={profile.id}>{profile.id}</option>)}</select></label>
        : stdio ? <label>本机 MCP 配置<select value={draft.profile} onChange={event => field('profile', event.target.value)}>
          <option value="stdio:">{stdioProfiles.length ? '选择配置' : '请在服务端注册 STDIO 配置'}</option>
          {stdioProfiles.map(name => <option key={name} value={'stdio:' + name}>{name}</option>)}
        </select></label> : <label>端点 URL<input type="url" required value={draft.endpoint || ''} onChange={event => field('endpoint', event.target.value)}/></label>}
      {draft.protocol !== 'acp' && !stdio && <label>凭据环境变量名<input value={draft.credentialEnv || ''} onChange={event => field('credentialEnv', event.target.value)}/></label>}
      {draft.protocol === 'mcp' && <label>允许的工具名称<input value={draft.toolMask || ''} maxLength={4096}
        onChange={event => field('toolMask', event.target.value)} placeholder="逗号分隔，支持 * 和 ?，留空时使用服务发现结果"/></label>}
      {draft.id && <label className="checkbox-row"><input type="checkbox" checked={draft.approved} onChange={event => field('approved', event.target.checked)}/>批准当前项目使用</label>}
      <Button className="button primary align-start" disabled={busy}>保存连接</Button>
    </form>
    {result && <div className="inline-note"><strong>{result.protocol.toUpperCase()} · {result.live ? '已读取能力' : '已登记配置'}</strong>{result.agentCard && <p>{result.agentCard.name} · {result.agentCard.description}</p>}{result.tools?.map(tool => <p key={tool.name}><strong>{tool.name}</strong> {tool.description}</p>)}</div>}
    {details?.kind === 'resources' && <div className="inline-note"><strong>MCP 资源</strong>
      {details.items.length ? details.items.map(item => <div className="settings-actions" key={item.uri}><span>{item.name || item.uri}</span>
        <Button className="button small" onClick={() => call(async () => {
          const value = await save(base + '/' + details.id + '/resources/read', { uri: item.uri }, 'POST');
          setDetails(current => ({ ...current, value }));
        })}>读取</Button></div>) : <p>该连接未公开资源。</p>}
      {details.value && <pre className="m3-preview">{JSON.stringify(details.value, null, 2)}</pre>}</div>}
    {details?.kind === 'events' && <div className="inline-note"><strong>连接调用记录</strong>
      {details.items.length ? details.items.map((item, index) => <p key={index}>{new Date(item.createdAt).toLocaleString()} · {item.operation} · {item.ok ? '成功' : '失败'}</p>) : <p>暂无调用记录。</p>}</div>}
    <Note text={note}/>
  </section>;
}

export function Catalog({ project }) {
  const [catalog, setCatalog] = useState(null);
  const [query, setQuery] = useState('');
  const { note, call } = useCall();
  useEffect(() => { call(async () => setCatalog(await request(pathFor(project, 'capabilities/catalog')))); }, [project]);
  const states = { LOCAL_CALLABLE: 'Java 可调用', PUBLISHED_METADATA: '可参照原版契约', BUNDLED_OPTIONAL: '随包 MCP，需接入' };
  return <section className="panel settings-panel"><h2>工具复用清单</h2>
    {catalog && <><p>原版公开注册 {catalog.verifiedRegistryCount} 项 · GIS MCP {catalog.bundledGisCount} 项 · SuperDoc MCP {catalog.bundledSuperDocCount} 项</p>
      <p>{catalog.note}</p><label>按工具名查找<input value={query} onChange={event => setQuery(event.target.value)}/></label>
      <div className="m3-catalog">{catalog.tools.filter(item => (item.name + item.id).toLowerCase().includes(query.toLowerCase())).map(item => <div className="tool-row" key={item.id}><div><strong>{item.name}</strong><small>{item.id} · {states[item.state] || item.state}</small></div></div>)}</div></>}
    <Note text={note}/>
  </section>;
}

export function AgentWorkspace({ project, models, onAssetsChanged }) {
  return <div className="page-stack">
    <div className="page-heading"><span className="heading-icon"><Bot size={23}/></span><div><h1>智能体</h1><p>管理项目智能体及发布版本。</p></div></div>
    <Capabilities key={project} project={project} section="agents" onAssetsChanged={onAssetsChanged} models={models}/>
  </div>;
}

export function ProjectAuditAssets({ project, section, onAssetsChanged, settingsRevision }) {
  return section === 'knowledge' ? <KnowledgeWorkspace project={project} onAssetsChanged={onAssetsChanged} settingsRevision={settingsRevision}/>
    : <SkillsWorkspace project={project} onAssetsChanged={onAssetsChanged}/>;
}

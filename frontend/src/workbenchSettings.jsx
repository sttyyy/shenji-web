import React, { useEffect, useRef, useState } from 'react';
import { Button, DialogPanel, DialogTitle } from './ui';
import { Bell, BookOpen, Box, Brain, Cpu, Database, Globe2, Monitor, Moon, Palette,
  ShieldCheck, Sun, Workflow, Wrench, X, Zap } from 'lucide-react';
import { entries, request } from './api';
import { Catalog, Connectors, Memory } from './agentSettings';
import ModelSettings from './modelSettings';
import { DatabaseConnections } from './remoteDatabases';
import './workbenchSettings.css';

const categories = [
  ['appearance', '外观', Palette], ['notifications', '通知', Bell], ['runtime', '运行时', Zap],
  ['model', '模型', Cpu], ['memory', '记忆', Brain], ['knowledge', '知识库', BookOpen],
  ['tools', '工具', Wrench], ['workflows', '工作流', Workflow], ['sandbox', '沙箱', Box],
  ['database', '数据库', Database], ['gis', 'GIS 地图', Globe2], ['identity', '身份与认证', ShieldCheck],
];
const defaultPrefs = { theme: 'system', notify: false, approval: false, crs: 'EPSG:4326' };

export function readPreferences() {
  try { return { ...defaultPrefs, ...JSON.parse(localStorage.getItem('shenji.workbench.preferences') || '{}') }; }
  catch { return defaultPrefs; }
}

export function applyTheme(theme) {
  const query = matchMedia('(prefers-color-scheme: dark)');
  const update = () => { document.documentElement.dataset.theme = theme === 'dark' || theme === 'system' && query.matches ? 'dark' : 'light'; };
  update(); query.addEventListener('change', update);
  return () => query.removeEventListener('change', update);
}

export default function WorkbenchSettings({ project, thread, models, selected, chooseDefault, reloadModels,
  prefs, onPreference, onAssetsChanged, knowledgeChanged, workflowsChanged, databaseChanged, close }) {
  const content = useRef(null);
  const [tab, setTab] = useState('appearance');
  function open(id) { setTab(id); content.current.scrollTop = 0; }

  return <DialogPanel close={close} className="settings-dialog" descriptionId="system-settings-description">
    <header className="settings-header"><div><DialogTitle asChild><h1>设置</h1></DialogTitle><p id="system-settings-description">管理工作台偏好、模型与项目连接。</p></div>
      <button type="button" className="icon-button" onClick={close} aria-label="关闭设置"><X size={22}/></button>
    </header>
    <div className="settings-layout">
      <nav className="settings-nav" aria-label="设置分类">{categories.map(([id, label, Icon]) =>
        <button type="button" key={id} aria-current={tab === id ? 'page' : undefined} onClick={() => open(id)}>
          <Icon size={19} aria-hidden="true"/><span>{label}</span></button>)}</nav>
      <section className="settings-content" ref={content} aria-label={categories.find(item => item[0] === tab)[1]}>
        {tab === 'appearance' && <Appearance theme={prefs.theme} change={value => onPreference('theme', value)}/>}
        {tab === 'notifications' && <Notifications enabled={prefs.notify} change={value => onPreference('notify', value)}/>}
        {tab === 'runtime' && <Runtime/>}
        {tab === 'model' && <ModelSettings models={models} selected={selected} chooseDefault={chooseDefault} refresh={reloadModels}/>}
        {tab === 'memory' && (project ? <Memory project={project} thread={thread}/> : <ProjectRequired/>)}
        {tab === 'knowledge' && <KnowledgeSettings changed={knowledgeChanged}/>}
        {tab === 'tools' && (project ? <ToolSettings project={project} changed={onAssetsChanged}/> : <ProjectRequired/>)}
        {tab === 'workflows' && (project ? <WorkflowSettings project={project} changed={workflowsChanged}/> : <ProjectRequired/>)}
        {tab === 'sandbox' && <section className="settings-card"><h2>运行审批与隔离</h2>
          <Toggle label="默认在执行前进行人工确认" help="适用于本工作台新提交的审计任务和专项试跑。"
            checked={prefs.approval} change={value => onPreference('approval', value)}/>
          <p>脚本和专项 Worker 在已缓存的本地镜像中运行。执行时使用只读容器、临时写入区和无网络模式。</p>
          <Button className="button" onClick={() => open('runtime')}>查看运行时状态</Button>
        </section>}
        {tab === 'database' && (project ? <DatabaseConnections project={project} changed={databaseChanged}/> : <ProjectRequired/>)}
        {tab === 'gis' && <section className="settings-card"><h2>空间分析默认值</h2>
          <label>默认坐标系<select value={prefs.crs} onChange={event => onPreference('crs', event.target.value)}>
            <option value="EPSG:4326">EPSG:4326 · WGS 84</option><option value="EPSG:4490">EPSG:4490 · CGCS2000</option>
            <option value="EPSG:3857">EPSG:3857 · Web Mercator</option>
          </select></label>
          <p>GIS 核查表单可按图层填写实际 EPSG 编码。输出 GeoJSON 使用 WGS 84，经纬度轴序为经度、纬度。</p>
        </section>}
        {tab === 'identity' && <section className="settings-card"><h2>本地工作区</h2>
          <div className="setting-status"><ShieldCheck size={20}/><div><strong>本机模式</strong><p>工作台使用当前系统账户保存项目和加密凭据。</p></div></div>
          <p className="resource-note">金审身份服务待提供授权测试环境。</p>
        </section>}
      </section>
    </div>
  </DialogPanel>;
}

function ProjectRequired() { return <p className="resource-note">选择项目后可管理此处设置。</p>; }

function Toggle({ label, help, checked, change, disabled }) {
  return <label className="setting-toggle"><span><strong>{label}</strong>{help && <small>{help}</small>}</span>
    <input type="checkbox" role="switch" checked={checked} onChange={event => change(event.target.checked)} disabled={disabled}/></label>;
}

function Appearance({ theme, change }) {
  const choices = [
    ['system', '跟随系统', '使用操作系统的当前主题。', Monitor],
    ['light', '浅色', '适合一般工作环境。', Sun],
    ['dark', '深色', '适合较暗的工作环境。', Moon],
  ];
  return <section className="settings-card appearance-pane"><h2>主题</h2><p>选择工作台的显示方式。</p>
    <fieldset className="theme-options" aria-label="工作台主题">{choices.map(([id, title, hint, Icon]) =>
      <label className="theme-tile" key={id}><input type="radio" name="theme" value={id} checked={theme === id}
        onChange={() => change(id)}/>
        <span className="theme-tile-label"><span className="setting-icon"><Icon size={21} aria-hidden="true"/></span>
          <span><strong>{title}</strong><small>{hint}</small></span></span>
        <span className={'theme-sample ' + id} aria-hidden="true"><span className="theme-sample-bar"><i/><i/><i/></span>
          <span className="theme-sample-body"><span/><span><i/><i/><i/></span></span>
        </span>
      </label>)}</fieldset>
  </section>;
}

function Notifications({ enabled, change }) {
  const [error, setError] = useState('');
  return <section className="settings-card"><h2>桌面通知</h2>
    <Toggle label="后台任务提醒" help="工作台在后台时显示任务完成、待复核或运行失败通知。"
      checked={enabled} change={async checked => {
        setError('');
        if (!checked) { change(false); return; }
        if (!('Notification' in window)) { setError('当前浏览器不支持桌面通知。'); return; }
        try {
          if (await Notification.requestPermission() === 'granted') change(true);
          else setError('通知权限未开启，可在浏览器的站点设置中调整。');
        } catch { setError('无法取得通知权限。'); }
      }}/>
    {error && <p className="form-error" role="alert">{error}</p>}
  </section>;
}

function useRemoteSettings(path) {
  const [value, setValue] = useState(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  async function perform(action, success = '') {
    setBusy(true); setError(''); setNotice('');
    try { await action(); setNotice(success); }
    catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }
  useEffect(() => { perform(async () => setValue(await request(path))); }, [path]);
  return { value, setValue, busy, error, notice, perform };
}

function Feedback({ state }) {
  return <>{state.busy && <p className="resource-note" role="status">正在处理…</p>}
    {state.error && <p className="form-error" role="alert">{state.error}</p>}
    {state.notice && <p className="inline-note" role="status">{state.notice}</p>}</>;
}

function Runtime() {
  const state = useRemoteSettings('/settings/runtime');
  const labels = { python: 'Python 脚本', node: 'Node.js 脚本', shell: 'Shell 脚本', specialist: '专项审计 Worker' };
  const configured = state.value?.workers.find(item => item.id === 'specialist')?.image;
  return <section className="settings-card"><div className="section-head"><div><h2>本机运行时</h2>
    <p>{state.value ? 'Java ' + state.value.java + ' · 隔离容器' : '检查当前服务的运行环境。'}</p></div>
    <Button className="button" disabled={!configured || state.busy} onClick={() => state.perform(async () => {
      const reply = await request('/settings/runtime/test', { method: 'POST' });
      if (!reply.summary?.Worker) throw new Error('专项 Worker 未返回可验证结果。');
    }, '专项 Worker 已通过离线试跑。')}>测试专项 Worker</Button></div>
    {state.value?.workers.map(item => <div className="setting-status" key={item.id}><Box size={18} aria-hidden="true"/>
      <div><strong>{labels[item.id]}</strong><p title={item.image}>{item.image ? '已登记镜像 ' + item.image.slice(0, 19) : '待配置镜像'}</p></div></div>)}
    <Feedback state={state}/>
  </section>;
}

function KnowledgeSettings({ changed }) {
  const path = '/knowledge/settings';
  const state = useRemoteSettings(path);
  const data = state.value;
  function field(key, value) { state.setValue(old => ({ ...old, [key]: value })); }
  return <section className="settings-card"><h2>检索与嵌入</h2>
    {data && <form className="form-stack" onSubmit={event => {
      event.preventDefault();
      state.perform(async () => { state.setValue(await request(path, { method: 'PUT', body: data })); changed?.(); }, '检索设置已保存。');
    }}>
      <div className="model-form">
        <label>检索方式<select value={data.provider} onChange={event => field('provider', event.target.value)}>
          <option value="none">本地关键词</option><option value="mock">本地合成向量（测试）</option>
          <option value="http">兼容 Embeddings</option></select></label>
        <label>召回条数<input type="number" min={1} max={20} value={data.topK} onChange={event => field('topK', Number(event.target.value))}/></label>
        {data.provider === 'http' && [['model', '向量模型'], ['endpointEnv', '端点环境变量名'], ['apiKeyEnv', '凭据环境变量名（可选）']]
          .map(([key, label]) => <label key={key}>{label}<input required={key !== 'apiKeyEnv'} value={data[key] || ''}
            onChange={event => field(key, event.target.value)}/></label>)}
      </div>
      <p>本地 Wiki 可从项目库管理文档、检索和编译。远端 Wiki 等待授权端点和测试资料。</p>
      <div className="dialog-actions"><Button className="button primary" disabled={state.busy}>保存检索设置</Button></div>
    </form>}
    <Feedback state={state}/>
  </section>;
}

function WorkflowSettings({ project, changed }) {
  const path = '/projects/' + project + '/workflows/settings';
  const state = useRemoteSettings(path);
  const [token, setToken] = useState('');
  const data = state.value;
  return <section className="settings-card"><h2>项目工作流与 MCP</h2>
    {data && <form className="form-stack" onSubmit={event => {
      event.preventDefault();
      state.perform(async () => {
        const { enabled, chatEnabled, mcpEnabled } = data;
        state.setValue(await request(path, { method: 'PUT', body: { enabled, chatEnabled, mcpEnabled } })); changed?.();
      }, '工作流设置已保存。');
    }}>
      {[['enabled', '允许发起工作流', '当前项目的新运行。'], ['chatEnabled', '允许对话调用', '按发布版本授权工具。'],
        ['mcpEnabled', '开启 MCP 服务', '仅持项目令牌的客户端可调用获准版本。']].map(([key, label, help]) =>
        <Toggle key={key} label={label} help={help} checked={data[key]} change={value => state.setValue(old => ({ ...old, [key]: value }))}/>)}
      <label>MCP 接入地址<input readOnly value={location.origin + data.endpoint}/></label>
      {token && <label>项目令牌（仅本次显示）<input readOnly value={token} onFocus={event => event.target.select()}/></label>}
      <div className="dialog-actions"><Button type="button" className="button" disabled={state.busy} onClick={() =>
        state.perform(async () => { setToken((await request(path + '/token', { method: 'POST' })).token); }, '项目令牌已生成。')
      }>{data.tokenConfigured || token ? '轮换项目令牌' : '生成项目令牌'}</Button>
        <Button className="button primary" disabled={state.busy}>保存工作流设置</Button></div>
    </form>}
    <Feedback state={state}/>
  </section>;
}

function ToolSettings({ project, changed }) {
  const path = '/projects/' + project + '/toolbox';
  const state = useRemoteSettings(path);
  const [web, setWeb] = useState(null);
  const [tab, setTab] = useState('catalog');
  useEffect(() => { request('/settings/runtime').then(setWeb).catch(() => {}); }, []);
  return <div className="settings-stack"><div className="resource-segmented" aria-label="工具设置">
    {[['catalog', '启用与停用'], ['connectors', '外部连接'], ['reference', '能力对照']].map(([id, label]) =>
      <button key={id} aria-pressed={tab === id} onClick={() => setTab(id)}>{label}</button>)}
  </div>
    {tab === 'catalog' && <section className="settings-card"><h2>项目工具</h2>
      {entries(state.value).map(entry => <Toggle key={entry.tool.id} label={entry.tool.name}
        help={entry.status} checked={entry.enabled} disabled={state.busy} change={enabled => state.perform(async () => {
          const update = await request(path + '/' + entry.tool.id + '/enabled', { method: 'PUT', body: { enabled } });
          state.setValue(values => values.map(item => item.tool.id === entry.tool.id ? update : item));
          changed?.();
        }, '工具状态已保存。')}/>)}
      {web?.webHosts?.length > 0 && <p>公开网页取证站点 {web.webHosts.join('、')}</p>}
      <Feedback state={state}/>
    </section>}
    {tab === 'connectors' && <Connectors project={project} onAssetsChanged={changed}/>}
    {tab === 'reference' && <Catalog project={project}/>}
  </div>;
}

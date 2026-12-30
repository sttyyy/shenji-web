import Creation,{modes as creationModes} from './Creation';
import {deliverables} from './routing.mjs';
import React, { lazy, Suspense, useEffect, useRef, useState } from 'react';
import { Button, DialogPanel, DialogTitle } from './ui';
import { createRoot } from 'react-dom/client';
import {
  ArrowLeftRight, ArrowUp, BookOpen, Bot, Braces, Building2, Code2, Database, FileBarChart2, Globe2, NotebookPen, SlidersHorizontal, Table2,
  ChevronDown, ChevronRight, CircleAlert, CircleHelp, ClipboardCheck, Clock3,
  FileText, FolderOpen, History, LayoutGrid, ListFilter, LoaderCircle, Menu, Paperclip,
  Plug, Plus, Settings, Sparkles, UserRound, Workflow, Wrench, X,
} from 'lucide-react';
import { entries, request, uploadFile } from './api';
import { Connectors, AgentWorkspace, ProjectAuditAssets, pathFor, reasoningModes } from './agentSettings';
import WorkbenchSettings, { applyTheme, readPreferences } from './workbenchSettings';
import { WorkflowRunForm } from './workflowRunForm';
import { Workspace } from './workspace';
import './styles.css';
import './design-system.css';

const Workflows = lazy(() => import('./workflows'));
const RunView = lazy(() => import('./runs').then(module => ({ default: module.RunView })));
const ProjectDatabases = lazy(() => import('./projectDatabases'));
const Toolbox = lazy(() => import('./toolbox'));
const scenarios = {
  financial: { title: '财务报表分析', icon: FileBarChart2, placeholder: '说明会计期间、报表范围和希望核查的指标…', prompt: '请协助制定财务报表分析程序。先确认报表期间、单位和合并范围，再列出勾稽关系、同比指标和需要取得的资料。' },
  reconcile: { title: '银行流水核对', description: '匹配流水与凭证，生成三分类对账底稿。', icon: ArrowLeftRight, color: 'blue', placeholder: '例如：用 2 天日期窗口核对流水与凭证，列出待复核项和原始行。', prompt: '核对银行流水与记账凭证，按匹配、待复核和未匹配输出结果，保留源表行号。' },
  cost: { title: '工程造价审计', description: '核算量价差与结算金额偏差。', icon: Building2, color: 'amber', placeholder: '例如：清单工程量 100、清单单价 50 元，结算工程量 120、结算单价 55 元，请核算量价差。', prompt: '请核算量价差。清单工程量 100，清单单价 50 元，结算工程量 120，结算单价 55 元。' },
  anomaly: { title: '数据疑点核查', description: '定位重复凭证与疑点来源。', icon: ListFilter, color: 'teal', placeholder: '例如：核查凭证明细中的重复凭证号，标记源表行。', prompt: '核查凭证数据中的重复编号，输出疑点明细及来源行。' },
  minutes: { title: '会议纪要分析', icon: NotebookPen, placeholder: '说明纪要期间、需要追踪的议题和资料范围…', prompt: '请协助制定会议纪要核查程序。按议题、决议、金额和责任单位列出记录字段，注明需要核验的原文页码与补充材料。' },
};
const autoScenario = { title: '自动识别', icon: Sparkles, color: 'blue', placeholder: '输入问题、搜索公开资料，或描述要核查的事项…' };
const intentTitles = { chat: '通用问答', web: '联网搜索', knowledge: '知识库问答', command: '上下文管理', delegate: '外部委派', workflow: '工作流运行' };
const projectResources = [['databases', '数据库', Database], ['knowledge', '知识库', BookOpen], ['skills', '技能', ListFilter], ['connectors', '连接器', Plug]];
const scenarioOrder = ['financial', 'cost', 'anomaly', 'minutes', 'reconcile'];
const skillsByKind = { reconcile: 'bank-flow-reconciliation', cost: 'construction-cost-review', anomaly: 'duplicate-voucher-review' };
export const statuses = {
  queued: ['排队中', 'muted'], running: ['运行中', 'blue'], waiting_approval: ['待复核', 'amber'],
  completed: ['已完成', 'green'], blocked: ['业务拦截', 'amber'], failed: ['运行失败', 'red'], cancelled: ['已取消', 'muted'],
};
export const allFormats = ['xlsx', 'docx', 'pptx', 'pdf', 'html', 'md', 'json'];

export function Status({ value, needsInput }) {
  const [label, tone] = needsInput ? ['待补资料', 'amber'] : statuses[String(value).toLowerCase()] || [value || '未开始', 'muted'];
  return <span className={`status-chip ${tone}`}><span />{label}</span>;
}

export function dateLabel(value) {
  return value && !Number.isNaN(new Date(value).valueOf()) ? new Date(value).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' }) : '—';
}

function latestTurns(runs) {
  const byId = new Map(runs.map(run => [run.id, run]));
  const grouped = new Map();
  for (const run of runs) {
    let root = run;
    const seen = new Set([run.id]);
    while (root.parentRunId && byId.has(root.parentRunId) && !seen.has(root.parentRunId)) {
      seen.add(root.parentRunId);
      root = byId.get(root.parentRunId);
    }
    if (!grouped.has(root.id)) grouped.set(root.id, run);
  }
  return [...grouped.values()];
}

function ProjectDialog({ close, onCreated }) {
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  async function submit(event) {
    event.preventDefault();
    setBusy(true);
    try { onCreated(await request('/projects', { method: 'POST', body: { name: name.trim(), description } })); }
    catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }
  return <Modal title="新建项目" close={close}><form onSubmit={submit} className="form-stack">
    <label>项目名称<input required maxLength={65} autoFocus value={name} onChange={event => setName(event.target.value)} placeholder="例如：年度财务审计" /></label>
    <label>项目说明<textarea rows={3} value={description} onChange={event => setDescription(event.target.value)} placeholder="可选" /></label>
    {error && <p className="form-error" role="alert">{error}</p>}
    <div className="dialog-actions"><Button type="button" className="button" onClick={close}>取消</Button><button disabled={busy || !name.trim()} className="button primary">创建项目</button></div>
  </form></Modal>;
}

export function Modal({ title, close, children, className = '' }) {
  return <DialogPanel close={close} className={'dialog ' + className}>
    <header><DialogTitle>{title}</DialogTitle><button type="button" className="icon-button" title="关闭" aria-label="关闭" onClick={close}><X size={19} /></button></header>
    {children}
  </DialogPanel>;
}

function RunList({ rows, onOpen, records = false }) {
  return <div className="panel recent-panel">
    {rows.length ? rows.map(run => <button key={run.id} className="run-row" onClick={() => onOpen(run.id)}>
      <span className="run-file-icon"><FileText size={18} /></span><span className="run-name"><strong>{scenarios[run.kind]?.title || intentTitles[run.intent] || run.title || '审计任务'}</strong><small>{run.prompt || '审计任务'}</small></span>
      <Status value={run.status} needsInput={run.result?.needsInput} /><time>{dateLabel(run.updatedAt || run.createdAt)}</time><ChevronRight size={16} className="subtle" />
    </button>) : <div className="empty-state compact"><Clock3 size={25}/><div><strong>{records ? '没有符合条件的任务' : '还没有任务记录'}</strong><p>{records ? '试试调整搜索词或状态。' : '发起任务后，可在这里回到执行记录和底稿。'}</p></div></div>}
  </div>;
}

function App() {
  const [projects, setProjects] = useState([]);
  const [project, setProject] = useState('');
  const [model, setModel] = useState('local-mock');
  const [defaultModel, setDefaultModel] = useState('local-mock');
  const [models, setModels] = useState([{ id: 'local-mock', label: '本地模拟模型' }]);
  const [assets, setAssets] = useState({ libraries: [], skills: [], builtinSkills: [], agents: [], connectors: [] });
  const [assetsRevision, setAssetsRevision] = useState(0);
  const [reasoningMode, setReasoningMode] = useState('medium');
  const [webMode, setWebMode] = useState('auto');
  const [webStatus, setWebStatus] = useState({ available: false, provider: 'none' });
  const [followUps, setFollowUps] = useState([]);
  const [suggestionsHidden, setSuggestionsHidden] = useState(false);
  const [knowledgeIds, setKnowledgeIds] = useState([]);
  const [selectedAgent, setSelectedAgent] = useState('');
  const [selectedSkill, setSelectedSkill] = useState('');
  const [connectorId, setConnectorId] = useState('');
  const [activeThread, setActiveThread] = useState('');
  const [runs, setRuns] = useState([]);
  const [nav, setNav] = useState(['knowledge','workflows'].includes(location.hash.slice(1)) ? location.hash.slice(1) : 'home');
  const [workflowFocus, setWorkflowFocus] = useState(null);
  const [mode, setMode] = useState('task');
  const [kind, setKind] = useState('auto');
  const [prompt, setPrompt] = useState('');
  const [files, setFiles] = useState([]);
  const [formats, setFormats] = useState([]);
  const [prefs, setPrefs] = useState(readPreferences);
  const [approval, setApproval] = useState(() => readPreferences().approval);
  const [showSettings, setShowSettings] = useState(false);
  const [knowledgeRevision, setKnowledgeRevision] = useState(0);
  const [databaseRevision, setDatabaseRevision] = useState(0);
  const [windowDays, setWindowDays] = useState(2);
  const [dialog, setDialog] = useState('');
  const [workflowTools, setWorkflowTools] = useState([]);
  const [selectedWorkflow, setSelectedWorkflow] = useState(null);
  const [createWorkflow, setCreateWorkflow] = useState(false);
  const [activeRun, setActiveRun] = useState('');
  const [turnStatus, setTurnStatus] = useState('');
  const [quoted, setQuoted] = useState(null);
  const [evidence, setEvidence] = useState(null);
  const [search, setSearch] = useState('');
  const [searchStatus, setSearchStatus] = useState('');
  const [loading, setLoading] = useState(true);
  const [serverError, setServerError] = useState('');
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const [openMobile, setOpenMobile] = useState(false);
  const [workspaceRevision, setWorkspaceRevision] = useState(0);
  const fileInput = useRef(null);
  const [creation,setCreation] = useState('');
  const [source,setSource] = useState(null);
  const [consent,setConsent] = useState(false);
  const needsSource = creation === 'asr' || creation === 'ocr';
  const creationEpoch = useRef(0);
  const [creationOpen,setCreationOpen] = useState(false);
  function resetCreation(){
    setCreationOpen(false);
    creationEpoch.current++;
    setCreation(''); setSource(null); setConsent(false);
  }
  function chooseCreation(next){
    if(next && (files.length || quoted)){setNotice('请先移除普通对话附件或引用，再切换创作模式。');return;}
    resetCreation(); setCreation(next); setNotice(''); invalidateRequest();
    textarea.current?.focus();
  }
  async function submitCreation(){
    if(prompt.length>1000){setNotice('创作输入请限制在 1000 字以内。');return;}
    if(!consent || (needsSource ? !source : !prompt.trim())){setNotice('请补充输入并确认本次云端授权。');return;}
    if(source && source.size>8*1024*1024){setNotice('文件不能超过 8 MB。');return;}
    const epoch=creationEpoch.current;
    const body=new FormData();
    body.set('text',prompt.trim());body.set('consent','true');
    if(source)body.set('file',source);
    if(nav==='run')body.set('parentRunId',activeRun);
    setBusy(true);setNotice('');
    try{
      const run=await request('/projects/'+project+'/creations/'+creation,{method:'POST',body});
      if(epoch!==creationEpoch.current)return;
      resetCreation();setPrompt('');setKind('auto');setWorkspaceRevision(v=>v+1);
      showRun(run.id);reloadRuns();
    }catch(e){if(epoch===creationEpoch.current)setNotice(e.message);}
    finally{setBusy(false);}
  }
  const textarea = useRef(null);
  const actionKey = useRef('');
  const notified = useRef('');

  function invalidateRequest() { actionKey.current = ''; }
  function preference(name, value) {
    const updated = { ...prefs, [name]: value };
    setPrefs(updated);
    localStorage.setItem('shenji.workbench.preferences', JSON.stringify(updated));
    if (name === 'approval') { setApproval(value); invalidateRequest(); }
  }
  useEffect(() => applyTheme(prefs.theme), [prefs.theme]);
  useEffect(() => {
    if (!activeRun || !['completed', 'blocked', 'failed', 'waiting_approval'].includes(turnStatus)) return;
    const key = activeRun + ':' + turnStatus;
    if (notified.current === key) return;
    notified.current = key;
    if (prefs.notify && document.hidden && 'Notification' in window && Notification.permission === 'granted') {
      try { new Notification('审计工作台 · ' + statuses[turnStatus][0], { tag: key }); }
      catch { /* Task status remains visible in the workbench. */ }
    }
  }, [activeRun, turnStatus, prefs.notify]);

  async function refresh() {
    setLoading(true);
    try {
      let current = entries(await request('/projects'));
      if (!current.length) current = [await request('/projects', { method: 'POST', body: { name: '默认项目', description: '审计任务与底稿' } })];
      setProjects(current);
      setProject(previous => current.some(item => item.id === previous) ? previous : current[0].id);
      setServerError('');
      await reloadModels();
    } catch (failure) { setServerError(failure.message); }
    finally { setLoading(false); }
  }

  async function reloadModels() {
    const [configured, settings] = await Promise.all([request('/models'), request('/settings/model')]);
    if (entries(configured).length) setModels(entries(configured));
    const defaultModel = settings.interactiveModelId || settings.modelId;
    if (defaultModel) { setDefaultModel(defaultModel); setModel(defaultModel); }
  }

  function assetsChanged() { setAssetsRevision(value => value + 1); }

  function reloadRuns() {
    if (project) request(`/projects/${project}/runs`).then(value => setRuns(entries(value))).catch(failure => setNotice(failure.message));
  }

  useEffect(() => {
    refresh();
    request('/web-search/status').then(setWebStatus).catch(() => {});
  }, []);
  useEffect(() => { setRuns([]); reloadRuns(); }, [project]);
  useEffect(() => { if (nav === 'records') reloadRuns(); }, [nav]);
  useEffect(() => {
    let live = true;
    if (!project) return undefined;
    const requests = { libraries: 'knowledge/libraries', skills: 'capabilities/skills', builtinSkills: 'builtin-skills',
      agents: 'capabilities/agents', connectors: 'capabilities/connectors' };
    Promise.allSettled(Object.values(requests).map(section => request(pathFor(project, section)))).then(results => {
      if (!live) return;
      setAssets(Object.fromEntries(Object.keys(requests).map((name, i) =>
        [name, results[i].status === 'fulfilled' ? entries(results[i].value) : []])));
    });
    return () => { live = false; };
  }, [project, assetsRevision]);

  function navigate(next) { resetCreation();
    setNav(next); setOpenMobile(false); setNotice('');
    if (next !== 'workflows') setWorkflowFocus(null);
    if (next !== 'workflows') setCreateWorkflow(false);
    if (['knowledge','workflows'].includes(next) || ['#knowledge','#workflows'].includes(location.hash)) history.replaceState(null, '', ['knowledge','workflows'].includes(next) ? '#' + next : location.pathname + location.search);
  }
  function showRun(id) {
    setActiveRun(id);
    setActiveThread('');
    setTurnStatus('');
    setFollowUps([]);
    setSuggestionsHidden(false);
    navigate('run');
  }
  function openRun(id) { setPrompt(''); setFiles([]); setQuoted(null); setEvidence(null); setKind('auto'); invalidateRequest(); showRun(id); }
  function selectScenario(key) { resetCreation();
    setKind(key); setNotice(''); invalidateRequest();
    if (key !== 'auto' && !prompt.trim()) setPrompt(scenarios[key].prompt);
    if (nav !== 'run' && nav !== 'home') navigate('home');
    textarea.current?.focus();
  }
  function startNew() { resetCreation(); setActiveRun(''); setActiveThread(''); setTurnStatus(''); setKind('auto'); setFiles([]); setPrompt(''); setQuoted(null); setEvidence(null); setApproval(prefs.approval); setFormats([]); invalidateRequest(); navigate('home'); }
  function switchProject(id) { resetCreation(); setProject(id); setKnowledgeIds([]); setSelectedSkill(''); setSelectedAgent(''); setConnectorId(''); setActiveThread(''); setFiles([]); setQuoted(null); setEvidence(null); setActiveRun(''); setNotice(''); invalidateRequest(); if (nav === 'run') navigate('home'); }

  async function loadExample(missing = false) {
    setBusy(true); setNotice(''); invalidateRequest();
    try {
      const exampleKind = kind === 'auto' ? 'reconcile' : kind;
      if (['cost', 'financial', 'minutes'].includes(exampleKind)) setFiles([]);
      else {
        const names = exampleKind === 'reconcile' ? [['bank.xlsx','01-银行流水.xlsx'], [missing ? 'vouchers-missing-amount.xlsx' : 'vouchers.xlsx', missing ? '03-记账凭证-缺金额列.xlsx' : '02-记账凭证.xlsx']] : [['duplicate-vouchers.csv','疑点核查样例.csv']];
        setFiles(await Promise.all(names.map(async ([path, name]) => {
          const response = await fetch(`/samples/${path}`);
          if (!response.ok) throw new Error('样例读取失败。');
          return new File([await response.blob()], name);
        })));
      }
      setPrompt(scenarios[exampleKind].prompt); setNotice(missing ? '已载入缺金额列样例。' : '已载入虚构样例，可以发送给智能体。');
    } catch (failure) { setNotice(failure.message); }
    finally { setBusy(false); }
  }

  async function chooseWorkflow() {
    setBusy(true); setNotice('');
    try {
      setWorkflowTools(entries(await request(pathFor(project, 'workflows/chat-tools'))));
      setDialog('workflow-tools');
    } catch (failure) { setNotice(failure.message); }
    finally { setBusy(false); }
  }

  async function callWorkflow(inputs, key, requireApproval, goal) {
    const run = await request(pathFor(project, 'runs'), { method: 'POST', headers: { 'Idempotency-Key': key }, body: {
      kind: 'workflow', prompt: goal, requireApproval, parentRunId: nav === 'run' ? activeRun : undefined,
      inputs: { workflowId: selectedWorkflow.workflowId, workflowVersion: selectedWorkflow.version, arguments: inputs },
    } });
    setDialog(''); setPrompt(''); setFiles([]); setQuoted(null); invalidateRequest(); showRun(run.id); reloadRuns();
  }

  function addFiles(uploaded) {
    const incoming = Array.from(uploaded || []);
    if (!incoming.length) return;
    if (incoming.some(file=>/\.(png|jpe?g|wav|mp3)$/i.test(file.name))) {setNotice('图片和音频请使用输入框中的 AI 创作。');return;}
    invalidateRequest(); setNotice('');
    setFiles(existing => [...existing, ...incoming].slice(0, kind === 'anomaly' ? 1 : kind === 'reconcile' ? 2 : 30));
  }

  async function launch(event) {
    event?.preventDefault();
    if (busy || !project || waiting) return;
    if (creation) return submitCreation();
    setCreationOpen(false);
    if (!prompt.trim()) { setNotice('请输入问题或任务。'); textarea.current?.focus(); return; }
    setBusy(true); setNotice('');
    const key = actionKey.current || crypto.randomUUID();
    actionKey.current = key;
    try {
      const uploaded = [];
      for (const [index, file] of files.entries()) {
        const path = `任务附件/${key}/${index + 1}/${file.name}`;
        try { uploaded.push(await uploadFile(project, file, path)); }
        catch (failure) {
          if (failure.status !== 409) throw failure;
          const existing = entries(await request(`/projects/${project}/workspace/tree`)).find(item => item.path === path);
          if (!existing) throw failure;
          uploaded.push(existing);
        }
      }
      const fileIds = uploaded.map(item => item.id);
      const inputs = {};
      if (kind === 'reconcile' && nav === 'home') inputs.dateWindow = Number(windowDays);
      const userPrompt = quoted ? `${prompt.trim()}\n\n工作区引用｜${quoted.path} · ${quoted.location}\n${quoted.text}` : prompt.trim();
      const builtin = assets.builtinSkills.find(item => item.id === skillsByKind[kind] && item.enabled);
      const guidance = ['financial', 'minutes'].includes(kind) && !selectedSkill && !knowledgeIds.length && !connectorId;
      if(model==='audit-auto' && !window.confirm('复杂问题及关联记忆可能发送到 DeepSeek。含敏感信息请取消并选 Ollama。继续？')) return;
      const run = await request(`/projects/${project}/runs`, { method: 'POST', headers: { 'Idempotency-Key': key }, body: { prompt: userPrompt, kind: guidance ? 'chat' : 'auto', skillId: selectedSkill || builtin?.id, modelId: model, mode, reasoningMode, knowledgeIds, agentId: selectedAgent, connectorId, fileIds, inputs, formats:formats.length?formats:deliverables(userPrompt,kind), webSearch: webMode === 'auto' ? null : webMode === 'on', requireApproval: approval, parentRunId: nav === 'run' ? activeRun : undefined } });
      setPrompt(''); setFiles([]); setQuoted(null); setWorkspaceRevision(value => value + 1); invalidateRequest(); showRun(run.id || run.runId); reloadRuns();
    } catch (failure) { setNotice(failure.message); }
    finally { setBusy(false); }
  }

  const chosen = scenarios[kind] || autoScenario;
  const recentTurns = latestTurns(runs);
  const filteredRuns = recentTurns.filter(run => (!searchStatus || run.status === searchStatus) && `${scenarios[run.kind]?.title || ''} ${run.prompt || ''}`.toLowerCase().includes(search.toLowerCase()));
  const navigation = [['home', '审计工作台', LayoutGrid], ['records', '任务记录', History], ['agents', '智能体', Bot],
    ...projectResources, ['workflows', '工作流', Workflow], ['toolbox', '常用工具箱', Wrench], ['files', '项目与文件', FolderOpen]];
  const currentTitle = nav === 'run' ? '对话' : navigation.find(item => item[0] === nav)?.[1];
  const chatSurface = nav === 'home' || nav === 'run';
  const showAside = mode === 'work' && chatSurface;
  const waiting = nav === 'run' && (!turnStatus || ['queued', 'running', 'waiting_approval'].includes(turnStatus));

  const searchProvider = webStatus.provider === 'brave' ? 'Brave Search' : webStatus.provider === 'searxng' ? 'SearXNG' : '';
  const searchHint = searchProvider ? '搜索服务：' + searchProvider : '未配置搜索服务';
  const composer = <section className="panel composer assistant-composer" aria-label="对话输入">
    <form onSubmit={launch} onKeyDown={e=>{
      if(e.key==='Escape' && creationOpen){
        setCreationOpen(false);
        e.currentTarget.querySelector('.creation-trigger')?.focus();
      }
    }}>
    {creation && <Creation mode={creation} disabled={busy||waiting} change={chooseCreation}/>}
    {creation ? <div className="creation-input">
      {needsSource && <label key={creation}>{creation==='ocr'?'上传或粘贴 PNG、JPEG':'上传 WAV、MP3'} · 最大 8 MB
        <input type="file" disabled={busy} accept={creation==='ocr'?'image/png,image/jpeg':'audio/wav,audio/mpeg'} onChange={e=>{setSource(e.target.files[0]||null);setConsent(false);e.target.value='';}}/>
        {source && <strong>{source.name}</strong>}</label>}
    </div> : <div className="composer-top"><div className="composer-context">
      <span><chosen.icon size={15} aria-hidden/>{chosen.title}</span>
      {kind !== 'auto' && <button type="button" className="reset-intent" onClick={() => selectScenario('auto')}>恢复自动</button>}
    </div>{nav === 'home' && <button type="button" className="example-button" disabled={busy} onClick={() => loadExample()}><Sparkles size={15}/>载入审计样例</button>}</div>}
    <textarea id="prompt" disabled={busy && !!creation} maxLength={creation?1000:undefined} onPaste={e=>{
      if(creation!=='ocr')return;
      const img=Array.from(e.clipboardData.files).find(f=>['image/png','image/jpeg'].includes(f.type));
      if(img){e.preventDefault();setSource(img);setConsent(false);}
    }} aria-label="输入问题或任务" ref={textarea} placeholder={creation ? creationModes[creation][2] : nav === 'run' ? '继续提问，或补充需要核查的材料…' : chosen.placeholder} value={prompt} onChange={event => { setPrompt(event.target.value); invalidateRequest(); }} onKeyDown={event => { if ((event.ctrlKey || event.metaKey) && event.key === 'Enter' && !waiting) launch(event); }} rows={2} />
    {(files.length > 0 || quoted) && <div className="attachment-list">{files.map((file, index) => <div className="attachment" key={`${file.name}-${index}`}><FileText size={14}/><span title={file.name}>{file.name}</span><button type="button" title="移除文件" aria-label={`移除 ${file.name}`} onClick={() => { setFiles(items => items.filter((_, i) => i !== index)); invalidateRequest(); }}><X size={13}/></button></div>)}{quoted && <div className="attachment"><FileText size={14}/><span title={quoted.text}>{quoted.location} · {quoted.path.split('/').at(-1)}</span><button type="button" aria-label="移除引用" onClick={() => { setQuoted(null); invalidateRequest(); }}><X size={13}/></button></div>}</div>}
    {!creation && creationOpen && <Creation mode="" disabled={busy||waiting} change={chooseCreation}/>}
    {creation ? <div className="composer-footer">
      <label className="checkbox-row"><input type="checkbox" checked={consent} disabled={busy} onChange={e=>setConsent(e.target.checked)}/>同意将本次输入发送至通义千问，可能产生费用。请先脱敏。结果将保存到当前会话。</label>
      <Button type="submit" className="button primary" disabled={busy||waiting||!project||!consent||(needsSource?!source:!prompt.trim())}>{busy?'创作中…':'开始'+creationModes[creation][0]}</Button>
    </div> : <div className="composer-footer"><div className="composer-options">
      <button type="button" className={'composer-control team-control ' + (reasoningMode === 'super' ? 'control-on' : '')}
        aria-pressed={reasoningMode === 'super'} onClick={() => { setReasoningMode(reasoningMode === 'super' ? 'high' : 'super'); invalidateRequest(); }}>
        <Sparkles size={15} aria-hidden="true"/>超级
      </button>
      <input ref={fileInput} type="file" hidden accept=".xlsx,.xls,.csv,.txt,.md,.docx,.pdf,.json"  multiple={kind !== 'anomaly'} onChange={event => { addFiles(event.target.files); event.target.value = ''; }} /><label className={'composer-control search-control ' + (webMode === 'on' ? 'control-on' : '')} title={searchHint}>
        <Globe2 size={16} aria-hidden/><select aria-label="联网搜索" value={webMode} onChange={event => { setWebMode(event.target.value); invalidateRequest(); }}>
          <option value="auto">自动联网</option><option value="on">开启联网</option><option value="off">关闭联网</option>
        </select>
      </label>
      <label className="composer-control reasoning-control"><Sparkles size={16} aria-hidden/><select aria-label="推理模式" value={reasoningMode} onChange={event => { setReasoningMode(event.target.value); invalidateRequest(); }}>{Object.entries(reasoningModes).map(([id, label]) => <option key={id} value={id}>{label}</option>)}</select></label>
      <button type="button" className="composer-icon" title="选择知识库" aria-label="选择知识库" aria-pressed={knowledgeIds.length > 0} onClick={() => setDialog('knowledge-picker')}><BookOpen size={18} aria-hidden="true"/></button>
      <button type="button" className="composer-icon" title="选择技能" aria-label="选择技能" aria-pressed={!!selectedSkill} onClick={() => setDialog('skill-picker')}><ListFilter size={17} aria-hidden="true"/></button>
      <button type="button" className="composer-icon" title="添加附件" aria-label="添加附件" onClick={() => fileInput.current.click()}><Paperclip size={18}/></button>
      <button type="button" className="composer-icon" title="调用工作流" aria-label="调用工作流" disabled={!project || busy || waiting} onClick={chooseWorkflow}><Workflow size={17} aria-hidden="true"/></button>
      <button type="button" className="composer-icon" title="运行设置" aria-label="运行设置" onClick={() => setDialog('options')}><SlidersHorizontal size={18}/></button>
      <button type="button" className={'composer-control creation-trigger'+(creationOpen?' control-on':'')}
        aria-expanded={creationOpen} aria-controls={creationOpen?'creation-choices':undefined}
        disabled={busy||waiting} onClick={()=>setCreationOpen(open=>!open)}>
        <Sparkles size={16} aria-hidden="true"/>AI 创作
      </button>
    </div><div className="composer-submit">
      {models.some(m=>m.id==='ollama')&&<label className="composer-control" title="使用本机 Ollama 处理文字"><input type="checkbox" checked={model==='ollama'} onChange={e=>{setModel(e.target.checked?'ollama':defaultModel==='ollama'?'local-mock':defaultModel);invalidateRequest()}}/>本地模型</label>}
      <select className="composer-model-select" aria-label="对话模型" value={model} onChange={event => { setModel(event.target.value); if (event.target.value === 'local-mock') setConnectorId(''); invalidateRequest(); }}>{models.some(m=>m.id==="ollama") && <option value="audit-auto">自动 · 复杂问题可发 DeepSeek</option>}{models.map(item => <option key={item.id} value={item.id} disabled={item.available === false && item.id !== model}>{item.model && item.id !== 'local-mock' ? item.model : item.name || item.label}</option>)}</select>
      <Button className="button primary run-button" aria-label={nav === 'run' ? '发送追问' : '发送消息'} title="发送（Ctrl/⌘ + Enter）" disabled={busy || loading || !project || waiting || !prompt.trim()} type="submit">{busy ? <LoaderCircle className="spinner" size={20}/> : <ArrowUp size={21}/>}</Button>
    </div></div>}
    {!creation && webMode === 'on' && !webStatus.available && <p className="search-setup-note">搜索服务未配置。请在服务启动前设置 Brave Search 密钥或 SearXNG 地址。</p>}
    {notice && <div className="inline-note composer-notice" role="status">{notice}</div>}
  </form></section>;

  function quoteFile(value) { setQuoted(value); invalidateRequest(); textarea.current?.focus(); }
  function revealEvidence(source) { setEvidence({ ...source }); setMode('work'); }
  useEffect(() => {
    if (['completed', 'blocked', 'cancelled', 'failed'].includes(turnStatus)) setWorkspaceRevision(value => value + 1);
  }, [turnStatus]);

  return <div className="app-shell">
    {openMobile && <button className="mobile-backdrop" aria-label="收起导航" onClick={() => setOpenMobile(false)} />}
    <aside className={`sidebar ${openMobile ? 'sidebar-open' : ''}`}>
      <button className="brand" onClick={() => navigate('home')}><span className="brand-icon"><ClipboardCheck size={22} /></span><span><strong>审计数字人</strong><small>审计工作台</small></span></button>
      <Button className="button new-task" onClick={startNew}><Plus size={18} aria-hidden="true"/> 新任务</Button>
      <div className="sidebar-section"><span className="sidebar-caption">工作空间</span><nav aria-label="主导航">{navigation.map(([key, label, Icon]) => <button key={key} className={`nav-button ${nav === key || (nav === 'run' && key === 'records') ? 'active' : ''}`} onClick={() => navigate(key)}><Icon size={18}/>{label}</button>)}</nav></div>
      <div className="sidebar-section recent-links"><span className="sidebar-caption">历史对话（{recentTurns.length}）</span>{recentTurns.map(run => <button key={run.id} className={`history-link ${activeRun === run.id && nav === 'run' ? 'active' : ''}`} onClick={() => openRun(run.id)} title={run.prompt}><Clock3 size={15}/><span>{scenarios[run.kind]?.title || run.prompt || '审计任务'}</span></button>)}{!recentTurns.length && <p className="sidebar-empty">暂无记录</p>}</div>
      <div className="sidebar-footer"><div className="profile-avatar"><span className="local-icon"><UserRound size={19}/></span>
        <button className="icon-button profile-gear" title="设置" aria-label="设置" aria-haspopup="dialog"
          onClick={() => setShowSettings(true)}><Settings size={15} aria-hidden="true"/></button></div>
        <div><strong>本地工作区</strong><small>{serverError ? '连接待恢复' : '资料保存在本机'}</small></div></div>
    </aside>
    <div className="shell-body">
      <header className="topbar"><div className="breadcrumbs"><button className="icon-button mobile-menu" aria-label="打开导航" onClick={() => setOpenMobile(true)}><Menu size={21}/></button><span>审计数字人</span><ChevronRight size={15}/><strong>{currentTitle}</strong></div>
        <div className="topbar-actions"><div className="mode-switch" aria-label="操作模式"><button aria-pressed={mode === 'task'} className={mode === 'task' ? 'selected' : ''} onClick={() => { setMode('task'); invalidateRequest(); }}>任务模式</button><button aria-pressed={mode === 'work'} className={mode === 'work' ? 'selected' : ''} onClick={() => { setMode('work'); invalidateRequest(); }}>工作模式</button></div>
          <Button className="button plain small top-workspace" onClick={() => chatSurface ? setMode(mode === 'work' ? 'task' : 'work') : navigate('files')}><FolderOpen size={16} aria-hidden="true"/>工作区域</Button></div>
      </header>
      <main className={`page ${showAside ? 'with-workspace' : ''} ${nav === 'workflows' ? 'workflow-page' : ''}`}>
        <div className="page-content">
          {serverError && <div className="banner error-banner" role="alert"><CircleAlert size={19}/><span>Java 后端暂不可用。{serverError}</span><Button className="button small" onClick={refresh}>重新连接</Button></div>}
          <div className="project-strip"><div className="project-choice"><FolderOpen size={17}/><label htmlFor="project">当前项目</label><select id="project" value={project} onChange={event => switchProject(event.target.value)}>{!project && <option value="">{loading ? '正在连接…' : '没有项目'}</option>}{projects.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select><ChevronDown aria-hidden size={14}/></div><Button className="button small" onClick={() => setDialog('project')}><Plus size={15}/> 新建项目</Button></div>
          {nav === 'workflows' && project && <Suspense fallback={<p role="status">正在载入工作流…</p>}><Workflows key={project} project={project} models={models} assets={assets} openRun={openRun} createOnMount={createWorkflow} focus={workflowFocus}/></Suspense>}
          {project && nav === 'connectors' && <Connectors key={project} project={project} onAssetsChanged={assetsChanged}/>}
          {project && ['knowledge', 'skills'].includes(nav) && <ProjectAuditAssets key={project + nav} project={project} section={nav}
            onAssetsChanged={assetsChanged} settingsRevision={knowledgeRevision}/>}
          {project && nav === 'databases' && <Suspense fallback={<p role="status">正在载入数据库…</p>}><ProjectDatabases key={project} project={project} revision={databaseRevision}/></Suspense>}
          {nav === 'home' && <div className="home-stack dialogue-home">
            <div className="audit-welcome"><span className="welcome-mark"><Sparkles size={21} aria-hidden="true"/></span><h1>审计工作台</h1>
              <p>从一个核查问题或一份审计资料开始。</p></div>
            {composer}
            <div className="audit-shortcuts" aria-label="审计场景">{scenarioOrder.map(key => {
              const item = scenarios[key];
              return <button className={'button audit-shortcut ' + (key === kind ? 'chosen' : '')} key={key} aria-pressed={key === kind}
                onClick={() => selectScenario(key)}><item.icon size={16} aria-hidden="true"/>{item.title}</button>;
            })}<Button className="button audit-shortcut" onClick={() => { setCreateWorkflow(true); navigate('workflows'); }}><Plus size={16} aria-hidden="true"/>新建工作流</Button></div>

            <nav className="home-resources" aria-label="项目资源">{projectResources.map(([id, label, Icon]) =>
              <Button className="button plain" key={id} onClick={() => navigate(id)}><Icon size={16} aria-hidden="true"/>{label}</Button>)}</nav>
          </div>}
          {nav === 'records' && <div className="page-stack"><div className="page-heading"><span className="heading-icon"><History size={23}/></span><div><h1>任务记录</h1><p>查看当前项目的任务进度、证据与交付物。</p></div></div><div className="filter-row"><input type="search" aria-label="搜索任务" placeholder="搜索任务" value={search} onChange={event => setSearch(event.target.value)} /><select aria-label="筛选任务状态" value={searchStatus} onChange={event => setSearchStatus(event.target.value)}><option value="">全部状态</option>{Object.entries(statuses).map(([key, [label]]) => <option key={key} value={key}>{label}</option>)}</select></div><RunList rows={filteredRuns} onOpen={openRun} records/></div>}
          {project && nav === 'agents' && <AgentWorkspace project={project} models={models} onAssetsChanged={assetsChanged}/>}
          {nav === 'files' && <div className="page-stack"><div className="page-heading"><span className="heading-icon"><FolderOpen size={23}/></span><div><h1>项目与文件</h1><p>导入目录、预览文件，并查看修改历史。</p></div></div><Workspace project={project} revision={workspaceRevision} evidence={evidence}/></div>}
          {project && nav === 'toolbox' && <Suspense fallback={<p role="status">正在载入工具箱…</p>}>
            <Toolbox key={project} project={project} prefs={prefs} models={models} openRun={openRun} revision={assetsRevision}/>
          </Suspense>}
          {nav === 'run' && activeRun && <div className="page-stack conversation-page"><Suspense fallback={<p role="status">正在载入运行…</p>}>
            <RunView id={activeRun} project={project} onOpenRun={openRun} onBack={() => navigate('records')}
              onOpenWorkflow={(workflowId, runId) => { setWorkflowFocus({ workflowId, runId }); navigate('workflows'); }}
              onStateChange={reloadRuns} onTurnStatus={setTurnStatus} onThread={setActiveThread} onEvidence={revealEvidence} onFollowUps={setFollowUps} onUseReply={(next,text)=>{
                if(busy||waiting||files.length||quoted){setNotice('请等待任务完成并移除附件或引用。');return;}
                if(prompt.trim()&&!window.confirm('用这条回复替换当前草稿？'))return;
                chooseCreation(next);setPrompt(text.slice(0,1000));
                if(text.length>1000)setNotice('已引用前 1000 字，请检查后再发送。');
                requestAnimationFrame(()=>{textarea.current?.scrollIntoView({block:'center'});textarea.current?.focus();});
              }}/>
          </Suspense>
            <div className="conversation-composer">
              {!waiting && !suggestionsHidden && followUps.length > 0 && <div className="follow-up-bar" aria-label="建议追问">
                {followUps.map(question => <button className="follow-up-chip" type="button" key={question}
                  onClick={() => { setPrompt(question); invalidateRequest(); textarea.current?.focus(); }}>{question}</button>)}
                <button className="follow-up-close" type="button" aria-label="收起建议追问" onClick={() => setSuggestionsHidden(true)}><X size={16}/></button>
              </div>}
              {composer}
            </div>
          </div>}
        </div>
        {chatSurface && <aside className="workspace-aside" hidden={!showAside}><Workspace project={project} revision={workspaceRevision} compact onExpand={() => navigate('files')} onQuote={quoteFile} evidence={evidence}/></aside>}
      </main>
    </div>
    {showSettings && <WorkbenchSettings project={project} thread={activeThread} prefs={prefs} onPreference={preference}
      models={models} selected={defaultModel} reloadModels={reloadModels}
      chooseDefault={async value => { await request('/settings/model', { method: 'PUT', body: { modelId: value } });
        setDefaultModel(value); setModel(value); invalidateRequest(); }}
      onAssetsChanged={assetsChanged} knowledgeChanged={() => setKnowledgeRevision(value => value + 1)}
      databaseChanged={() => setDatabaseRevision(value => value + 1)}
      workflowsChanged={assetsChanged} close={() => setShowSettings(false)}/>}
    {dialog === 'project' && <ProjectDialog close={() => setDialog('')} onCreated={created => { setProjects(previous => [...previous, created]); switchProject(created.id); setDialog(''); }}/ >}
    {dialog === 'workflow-tools' && <Modal title="选择工作流" close={() => setDialog('')}><div className="form-stack">
      {workflowTools.map(item => <button key={item.workflowId} className="button" onClick={() => { setSelectedWorkflow(item); setDialog('workflow-inputs'); }}>
        <Workflow size={16} aria-hidden="true"/>{item.compiled.definition.name} · v{item.version}</button>)}
      {!workflowTools.length && <><p>当前项目没有启用为聊天工具的发布版本。</p><Button className="button" onClick={() => { setDialog(''); navigate('workflows'); }}>打开工作流</Button></>}
    </div></Modal>}
    {dialog === 'workflow-inputs' && selectedWorkflow && <WorkflowRunForm project={project} version={selectedWorkflow}
      chat initialPrompt={prompt} close={() => setDialog('')} onSubmit={callWorkflow}/>}
    {['knowledge-picker', 'skill-picker'].includes(dialog) && <Modal title={dialog === 'knowledge-picker' ? '选择本轮知识库' : '选择本轮技能'} close={() => setDialog('')}>
      <div className="form-stack">
        {dialog === 'knowledge-picker' ? <>
          {assets.libraries.map(item => <label className="checkbox-row" key={item.id}><input type="checkbox" checked={knowledgeIds.includes(item.id)}
            onChange={event => { setKnowledgeIds(old => event.target.checked ? [...old, item.id] : old.filter(id => id !== item.id)); invalidateRequest(); }}/>{item.name}</label>)}
          {<Button className="button" onClick={() => { setDialog(''); navigate('knowledge'); }}>浏览与管理知识库</Button>}
        </> : <label>审计技能<select value={selectedSkill} onChange={event => { setSelectedSkill(event.target.value); invalidateRequest(); }}>
          <option value="">自动选择</option>{[...assets.builtinSkills.filter(item => item.enabled), ...assets.skills.filter(item => item.enabled && item.publishedVersion)].map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
        </select></label>}
        <div className="dialog-actions"><Button className="button primary" onClick={() => setDialog('')}>完成</Button></div>
      </div>
    </Modal>}
    {dialog === 'options' && <Modal title="运行设置" close={() => setDialog('')}><div className="form-stack">
      <label>本轮任务<select value={kind} onChange={event => selectScenario(event.target.value)}><option value="auto">自动识别</option>{Object.entries(scenarios).map(([id, item]) => <option key={id} value={id}>{item.title}</option>)}</select></label>
      <p className="subtle">{searchProvider ? '联网搜索使用 ' + searchProvider + '。' : '联网搜索尚未配置。'}联网页面检索只发送输入框里的查询，不附带项目文件或历史。</p>
      {kind === 'reconcile' && <label>日期窗口（天）<input type="number" min="0" max="30" value={windowDays} onChange={event => { setWindowDays(event.target.value); invalidateRequest(); }}/></label>}
      <div><strong className="fieldset-label">交付格式（留空自动选择）</strong><div className="format-select">{allFormats.map(format => <label key={format}><input type="checkbox" checked={formats.includes(format)} onChange={event => { setFormats(old => event.target.checked ? [...old, format] : old.filter(item => item !== format)); invalidateRequest(); }}/>{format.toUpperCase()}</label>)}</div></div>
      <label>模型<select value={model} onChange={event => { setModel(event.target.value); if (event.target.value === 'local-mock') setConnectorId(''); invalidateRequest(); }}>{models.some(m=>m.id==="ollama") && <option value="audit-auto">自动 · 复杂问题可发 DeepSeek</option>}{models.map(item => <option key={item.id} value={item.id} disabled={item.available === false && item.id !== model}>{item.name || item.label}</option>)}</select></label>
      <label>项目智能体<select value={selectedAgent} onChange={event => {
        const id = event.target.value;
        setSelectedAgent(id);
        const preferred = assets.agents.find(item => item.id === id)?.modelId;
        if (models.some(item => item.id === preferred && item.available)) {
          setModel(preferred);
          if (preferred === 'local-mock' && assets.connectors.some(item => item.id === connectorId && item.protocol === 'mcp')) {
            setConnectorId('');
          }
        }
        invalidateRequest();
      }}><option value="">默认审计智能体</option>{assets.agents.filter(item => item.enabled && item.publishedVersion).map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>
      <label>项目 Skill<select value={selectedSkill} onChange={event => { setSelectedSkill(event.target.value); invalidateRequest(); }}><option value="">自动或使用场景技能</option>{assets.skills.filter(item => item.enabled && item.publishedVersion).map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>
      {assets.libraries.length > 0 && <fieldset className="m3-knowledge-select"><legend>本轮知识库</legend>{assets.libraries.map(item => <label key={item.id} className="checkbox-row"><input type="checkbox" checked={knowledgeIds.includes(item.id)} onChange={event => { setKnowledgeIds(old => event.target.checked ? [...old, item.id] : old.filter(id => id !== item.id)); invalidateRequest(); }}/>{item.name}</label>)}</fieldset>}
      <label>外部能力<select value={connectorId} onChange={event => { setConnectorId(event.target.value); invalidateRequest(); }}><option value="">本轮不调用</option>{assets.connectors.filter(item => item.approved && (item.protocol !== 'mcp' || model !== 'local-mock')).map(item => <option key={item.id} value={item.id}>{item.name} · {item.protocol.toUpperCase()}</option>)}</select></label>
      <label className="checkbox-row"><input type="checkbox" checked={approval} onChange={event => { setApproval(event.target.checked); invalidateRequest(); }}/>执行审计前需要人工确认</label>
      {(kind === 'reconcile' || kind === 'auto') && <Button className="button small align-start" onClick={() => { setDialog(''); loadExample(true); }}><CircleHelp size={15}/>载入缺金额列样例</Button>}
      <div className="dialog-actions"><Button className="button primary" onClick={() => setDialog('')}>完成</Button></div>
    </div></Modal>}
  </div>;
}

createRoot(document.getElementById('root')).render(<App/>);

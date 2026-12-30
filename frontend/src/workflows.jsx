import React, { useEffect, useRef, useState } from 'react';
import { Button } from "./ui";
import {
  ArrowDownToLine, ArrowLeft, ArrowUpRight, Check, CircleAlert, CircleCheck, ClipboardCheck, Copy,
  FileJson, GitBranch, History, Layers3, ListChecks, LoaderCircle, Play, Plus, Search,
  Sparkles, Upload, Workflow,
} from 'lucide-react';
import { entries, request } from './api';
import { dateLabel, Modal, Status } from './main';
import { WorkflowEditor } from './workflowEditor';
import { WorkflowRunForm } from './workflowRunForm';
import './workflows.css';

export const flowPath = project => '/projects/' + project + '/workflows';
export const versionPath = (base, id, version) => base + '/' + id + '/versions/' + version;

const templates = [
  ['blank', '空白画布', '从输入和输出节点开始。'],
  ['bank', '银行流水对账', '七节点模板，生成三张核对底稿。'],
  ['question', '审计问答', '定义审计问题、提示词和模型。'],
  ['topic', '主题分析', '按核查主题编排审计程序。'],
  ['drawing', 'DXF 图纸量核查', '复核图层与块缩放，生成算量底稿。'],
  ['gis', 'GIS 地块核查', '复算面积、叠加范围和边界关系。'],
];

function downloadJson(value, filename) {
  const url = URL.createObjectURL(new Blob([JSON.stringify(value, null, 2)], { type: 'application/json' }));
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1_000);
}

export default function Workflows({ project, assets, models, openRun, createOnMount, focus }) {
  const base = flowPath(project);
  const [items, setItems] = useState([]);
  const [active, setActive] = useState(null);
  const [focusedRun, setFocusedRun] = useState(null);
  const [catalog, setCatalog] = useState({ nodes: [], tools: [] });
  const [dialog, setDialog] = useState(createOnMount ? 'create' : '');
  const [filter, setFilter] = useState('');
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [runVersion, setRunVersion] = useState(null);
  const importInput = useRef(null);
  const [imported, setImported] = useState(null);
  const query = filter.trim().toLocaleLowerCase();
  const shown = items.filter(({ definition }) =>
    (definition.name + ' ' + (definition.description || '')).toLocaleLowerCase().includes(query));

  async function refresh() {
    setLoading(true);
    try {
      const [list, available] = await Promise.all([request(base), request(base + '/catalog')]);
      const rows = entries(list);
      setItems(rows);
      setCatalog(available);
      setError('');
      if (focus?.workflowId && !active) {
        const selected = rows.find(item => item.id === focus.workflowId);
        if (selected) {
          const latest = await request('/projects/' + project + '/workflow-runs/' + focus.runId);
          setFocusedRun(latest);
          setActive(selected);
        }
      }
    } catch (failure) { setError(failure.message); }
    finally { setLoading(false); }
  }
  useEffect(() => { refresh(); }, [base]);

  function update(value) {
    setItems(previous => [value, ...previous.filter(item => item.id !== value.id)]);
    setActive(previous => previous?.id === value.id ? value : previous);
  }

  async function work(operation) {
    setBusy(true);
    setError('');
    try { return await operation(); }
    catch (failure) { setError(failure.message); return null; }
    finally { setBusy(false); }
  }

  function open(value) {
    update(value);
    setFocusedRun(null);
    setActive(value);
    setDialog('');
  }

  async function run(item, version, onStarted) {
    const value = await work(() => request(versionPath(base, item.id, version)));
    if (value) {
      setRunVersion({ value, onStarted });
      setDialog('run');
    }
  }

  async function inspectImport(file) {
    if (!file) return;
    const data = new FormData();
    data.append('file', file);
    const preview = await work(() => request(base + '/imports/preview', { method: 'POST', body: data }));
    if (preview) { setImported({ file, ...preview }); setDialog('import'); }
  }

  async function acceptImport() {
    const data = new FormData();
    data.append('file', imported.file);
    data.append('sha256', imported.sha256);
    const draft = await work(() => request(base + '/imports', { method: 'POST', body: data }));
    if (draft) { setImported(null); open(draft); }
  }

  return <div className="workflow-workbench">
    {error && <div className="wf-banner wf-error" role="alert"><CircleAlert size={17} aria-hidden="true"/>{error}{!active && <Button className="button small" onClick={refresh}>刷新</Button>}</div>}
    {active ? <WorkflowEditor key={active.id} draft={active} base={base} project={project} catalog={catalog} items={items} models={models}
      assets={assets} onChange={update} onBack={() => { setActive(null); setFocusedRun(null); }} onRun={run} openRun={openRun} initialRun={focusedRun}
      onExport={async id => downloadJson(await request(base + '/' + id + '/export'), active.definition.name + '.flow.json')} />
      : <>
        <div className="wf-heading">
          <div className="wf-heading-title"><span className="wf-icon"><Workflow size={23} aria-hidden="true"/></span><div><h1>工作流</h1><p>编排审计步骤，复用已发布的流程和底稿口径。</p></div></div>
          <div className="wf-actions">
            <Button className="button" onClick={() => importInput.current.click()} disabled={busy}><Upload size={16} aria-hidden="true"/>导入</Button>
            <Button className="button primary" onClick={() => setDialog('create')}><Plus size={18} aria-hidden="true"/>新建工作流</Button>
            <input ref={importInput} type="file" accept=".flow.json,.json" hidden onChange={event => { inspectImport(event.target.files[0]); event.target.value = ''; }}/>
          </div>
        </div>
        <section className="panel wf-library">
          <div className="wf-library-head"><div><h2>项目工作流</h2><span>{items.length} 个流程</span></div>
            <label className="wf-search"><Search size={16} aria-hidden="true"/><input aria-label="搜索工作流" placeholder="搜索流程名称或说明" value={filter} onChange={event => setFilter(event.target.value)}/></label>
          </div>
          {loading ? <p className="wf-placeholder" role="status">正在读取项目工作流…</p> : shown.length ? <div className="wf-flow-list">
            {shown.map(item => <article className="wf-flow-row" key={item.id}>
              <button className="wf-flow-name" onClick={() => open(item)} aria-label={'打开 ' + item.definition.name}>
                <span className="wf-icon small"><Workflow size={19} aria-hidden="true"/></span>
                <span><strong>{item.definition.name}</strong><small>{item.definition.description || '暂无流程说明'}</small></span>
              </button>
              <div className="wf-flow-meta">
                <span className={'wf-tag ' + (item.latestVersion ? 'published' : '')}>{item.latestVersion ? '已发布 v' + item.latestVersion : '草稿'}</span>
                <span>{item.definition.nodes.length} 个节点</span><time>{dateLabel(item.updatedAt)}</time>
              </div>
              <div className="wf-actions">
                {item.latestVersion && <Button className="button small" onClick={() => run(item, item.latestVersion, value => openRun(value.id))} title="试运行"><Play size={14} aria-hidden="true"/>运行</Button>}
                <Button className="button small icon-only" title="复制工作流" aria-label={'复制 ' + item.definition.name} onClick={async () => {
                  const draft = await work(() => request(base + '/' + item.id + '/copy', { method: 'POST' }));
                  if (draft) open(draft);
                }}><Copy size={15} aria-hidden="true"/></Button>
                <Button className="button small icon-only" title="打开画布" aria-label={'编辑 ' + item.definition.name} onClick={() => open(item)}><ArrowUpRight size={15} aria-hidden="true"/></Button>
              </div>
            </article>)}
          </div> : <div className="wf-placeholder"><Layers3 size={29} aria-hidden="true"/><strong>{filter ? '没有匹配的工作流' : '项目还没有工作流'}</strong>
            {!filter && <Button className="button small" disabled={busy} onClick={async () => {
              const value = await work(() => request(base, { method: 'POST', body: { template: 'bank' } }));
              if (value) open(value);
            }}><GitBranch size={15} aria-hidden="true"/>使用流水对账模板</Button>}
          </div>}
        </section>
      </>}
    {dialog === 'create' && <CreateDialog close={() => setDialog('')} create={async (description, name, template, suggest) => {
      const draft = await request(base + (suggest ? '/suggest' : ''), { method: 'POST', body: { name, description, template } });
      open(draft);
    }}/>}
    {dialog === 'import' && imported && <Modal title="导入预检" close={() => setDialog('')}>
      <div className="wf-import">
        <div className="wf-info"><FileJson size={20} aria-hidden="true"/><div><strong>{imported.definition.name}</strong><p>{imported.definition.nodes.length} 个节点 · {imported.definition.edges.length} 条连线</p></div></div>
        {imported.mappings.map(item => <p key={item.nodeId} className="wf-detail"><code>{item.nodeId}</code> {item.message}</p>)}
        {imported.diagnostics.map((item, index) => <p className="wf-detail wf-warn" key={index}><code>{item.nodeId || item.edgeId}</code> {item.message}</p>)}
        {error && <p className="form-error" role="alert">{error}</p>}
        <div className="dialog-actions"><Button className="button" onClick={() => setDialog('')}>取消</Button><Button className="button primary" disabled={busy} onClick={acceptImport}>导入为草稿</Button></div>
      </div>
    </Modal>}
    {dialog === 'run' && runVersion && <WorkflowRunForm project={project} version={runVersion.value} close={() => setDialog('')}
      onSubmit={async (inputs, key, requireApproval) => {
        const target = versionPath(base, runVersion.value.workflowId, runVersion.value.version);
        const value = await request(target + '/runs', { method: 'POST', headers: { 'Idempotency-Key': key }, body: { inputs, requireApproval } });
        setDialog('');
        runVersion.onStarted(value);
      }}/>}
  </div>;
}

function CreateDialog({ close, create }) {
  const [template, setTemplate] = useState('blank');
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [suggest, setSuggest] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  return <Modal title="新建工作流" close={close}>
    <form className="form-stack" onSubmit={async event => {
      event.preventDefault(); setBusy(true); setError('');
      try { await create(description.trim(), name.trim(), template, suggest); }
      catch (failure) { setError(failure.message); }
      finally { setBusy(false); }
    }}>
      <div className="wf-tabs"><button className={!suggest ? 'active' : ''} type="button" onClick={() => setSuggest(false)}><Layers3 size={16} aria-hidden="true"/>从模板创建</button>
        <button className={suggest ? 'active' : ''} type="button" onClick={() => setSuggest(true)}><Sparkles size={16} aria-hidden="true"/>描述流程目标</button></div>
      {!suggest && <label>工作流名称<input autoFocus value={name} maxLength={100} onChange={event => setName(event.target.value)} placeholder="使用模板名称或自定义"/></label>}
      <label>{suggest ? '流程目标' : '说明'}<textarea required={suggest} value={description} rows={3} maxLength={3000} onChange={event => setDescription(event.target.value)} placeholder={suggest ? '例如：从银行流水和凭证开始，校验金额列，按两天窗口对账并生成底稿。' : '填写适用范围或交付要求'}/></label>
      {!suggest && <fieldset className="wf-template-choices"><legend>初始内容</legend>{templates.map(([id, title, detail]) =>
        <label key={id}><input type="radio" name="template" value={id} checked={template === id} onChange={() => setTemplate(id)}/><span><strong>{title}</strong><small>{detail}</small></span></label>)}</fieldset>}
      {error && <p className="form-error" role="alert">{error}</p>}
      <div className="dialog-actions"><Button type="button" className="button" onClick={close}>取消</Button><Button className="button primary" disabled={busy || suggest && !description.trim()}>{suggest ? '生成草稿' : '创建'}</Button></div>
    </form>
  </Modal>;
}

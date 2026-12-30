import React, { useEffect, useRef, useState } from 'react';
import { Button } from "./ui";
import { ArrowLeft, ArrowRight, ClipboardCheck, FileChartColumn, FileUp, Image, Map, Search, Wrench } from 'lucide-react';
import { entries, request, uploadFile, workspacePath } from './api';
import { dateLabel, Status } from './main';
import './toolbox.css';

const icons = { 表格与财务: FileChartColumn, 文档与音频: ClipboardCheck, 图像核查: Image, 图纸与空间: Map };

export default function Toolbox({ project, prefs, models, openRun, revision }) {
  const base = '/projects/' + project + '/toolbox';
  const [catalog, setCatalog] = useState([]);
  const [history, setHistory] = useState([]);
  const [active, setActive] = useState('');
  const [search, setSearch] = useState('');
  const [group, setGroup] = useState('');
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  useEffect(() => {
    let current = true;
    Promise.all([request(base), request('/projects/' + project + '/runs')]).then(([tools, runs]) => {
      if (current) { setCatalog(entries(tools)); setHistory(entries(runs)); setError(''); }
    }).catch(failure => { if (current) setError(failure.message); })
      .finally(() => { if (current) setLoading(false); });
    return () => { current = false; };
  }, [base, revision]);

  const entry = catalog.find(item => item.tool.id === active);
  if (entry) return <ToolForm key={entry.tool.id} base={base} project={project} prefs={prefs} models={models} entry={entry}
    openRun={openRun} close={() => setActive('')} history={history.filter(run => run.kind === active)}/>;

  const groups = [...new Set(catalog.map(item => item.tool.group))];
  const filtered = catalog.filter(({ tool }) => (!group || tool.group === group)
    && (tool.name + tool.description).includes(search.trim()));
  return <div className="page-stack toolbox">
    <div className="page-heading"><span className="heading-icon"><Wrench size={23} aria-hidden="true"/></span>
      <div><h1>常用工具箱</h1><p>选择专项工具，导入资料并生成可复核的底稿。</p></div></div>
    <div className="toolbox-filters"><nav className="resource-segmented" aria-label="工具分类">
      {['', ...groups].map(value => <button key={value} aria-pressed={group === value} onClick={() => setGroup(value)}>
        {value || '全部工具'}</button>)}</nav>
      <label className="toolbox-search"><Search size={16} aria-hidden="true"/>
        <input type="search" aria-label="搜索工具" placeholder="搜索工具" value={search} onChange={event => setSearch(event.target.value)}/></label>
    </div>
    {loading && <p className="resource-note" role="status">正在读取工具…</p>}
    {error && <p className="form-error" role="alert">{error}</p>}
    {!loading && !error && filtered.length === 0 && <p className="resource-note">没有符合条件的工具。</p>}
    <div className="toolbox-grid">{filtered.map(({ tool, ready, enabled }) => {
      const Icon = icons[tool.group] || Wrench;
      return <button type="button" className="panel toolbox-tile" onClick={() => setActive(tool.id)} key={tool.id}>
        <span className="heading-icon"><Icon size={20} aria-hidden="true"/></span>
        <span className="toolbox-tile-text"><strong>{tool.name}</strong><small>{tool.description}</small>
          {(!ready || !enabled) && <span className="resource-note">{!enabled ? '项目已停用' : '待配置 Worker'}</span>}</span>
        <ArrowRight size={17} aria-hidden="true"/>
      </button>;
    })}</div>
  </div>;
}

function ToolForm({ base, project, prefs, models, entry, close, openRun, history }) {
  const { tool } = entry;
  const route = base + '/' + tool.id;
  const [workspace, setWorkspace] = useState([]);
  const [picked, setPicked] = useState([]);
  const [options, setOptions] = useState(() => Object.fromEntries(tool.parameters.map(field =>
    [field.id, tool.id === 'gis' && field.id === 'crs' ? prefs.crs : field.defaultValue])));
  const [preview, setPreview] = useState(null);
  const [policy, setPolicy] = useState(prefs.approval);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [drag, setDrag] = useState(false);
  const [mappingModel, setMappingModel] = useState('');
  const [suggested, setSuggested] = useState(null);
  const input = useRef(null);
  const runKey = useRef('');
  const enabled = entry.ready && entry.enabled;

  const supported = item => tool.extensions.some(suffix => item.name.toLowerCase().endsWith(suffix));
  async function refresh() { setWorkspace(entries(await request(workspacePath(project) + '/tree')).filter(item => !item.directory)); }
  useEffect(() => { refresh().catch(failure => setError(failure.message)); }, [project]);
  function resetCheck() { setPreview(null); setSuggested(null); runKey.current = ''; }
  function pick(item) {
    if (!item || picked.some(file => file.id === item.id) || picked.length >= tool.maxFiles) return;
    setPicked(old => [...old, item]); resetCheck();
  }
  function fields() {
    return { sources: picked.map(file => ({ fileId: file.id, versionId: file.versionId })), parameters: options, requireApproval: policy };
  }
  async function perform(operation, action) {
    setBusy(operation); setError('');
    try { await action(); } catch (failure) { setError(failure.message); }
    finally { setBusy(''); }
  }
  async function importFiles(files, replace) {
    let fresh = replace ? [] : [...picked];
    if (!files.length) return;
    if (!files.every(supported)) throw new Error('至少有一份资料的格式不在此工具支持范围内。');
    if (fresh.length + files.length > tool.maxFiles) throw new Error('本次最多选择 ' + tool.maxFiles + ' 份资料。');
    if ([...fresh, ...files].some(file => file.size > 8 * 1024 * 1024)) throw new Error('单份资料最多 8 MiB。');
    const key = crypto.randomUUID();
    for (const [i, file] of files.entries()) {
      const stored = await uploadFile(project, file, '专项工具资料/' + tool.id + '/' + key + '/' + (i + 1) + '/' + file.name);
      fresh = [...fresh, stored];
      setPicked(fresh); resetCheck();
    }
    await refresh();
  }
  function sample() {
    perform('sample', async () => {
      const files = [];
      for (const name of tool.samples) {
        const response = await fetch('/samples/m5c/' + encodeURIComponent(name));
        if (!response.ok || response.headers.get('Content-Type')?.includes('text/html')) throw new Error('样例资料不可用。');
        files.push(new File([await response.blob()], name));
      }
      const preset = Object.fromEntries(tool.parameters.map(field => [field.id, field.defaultValue]));
      if (tool.id === 'gis') preset.crs = 'EPSG:32650';
      setOptions(preset);
      await importFiles(files, true);
    });
  }
  function execute(event) {
    event.preventDefault();
    perform('run', async () => {
      const payload = fields();
      if (!preview) setPreview(await request(route + '/preflight', { method: 'POST', body: payload }));
      if (!runKey.current) runKey.current = crypto.randomUUID();
      const run = await request(route + '/runs', { method: 'POST', headers: { 'Idempotency-Key': runKey.current }, body: payload });
      openRun(run.id);
    });
  }
  const canRun = enabled && !busy && picked.length >= tool.minFiles;
  return <div className="page-stack toolbox toolbox-detail">
    <Button className="button plain toolbox-back" onClick={close}><ArrowLeft size={16} aria-hidden="true"/>常用工具箱</Button>
    <div className="page-heading"><span className="heading-icon"><Wrench size={22} aria-hidden="true"/></span>
      <div><h1>{tool.name}</h1><p>{tool.description}</p></div></div>
    {!enabled && <p className="inline-note" role="status">
      {entry.enabled ? '在头像右下角的「设置 → 运行时」检查专项 Worker。' : '在头像右下角的「设置 → 工具」启用此工具。'}
    </p>}
    <form onSubmit={execute} className="toolbox-form">
      {tool.maxFiles > 0 && <section className="panel settings-panel">
        <div className="section-head"><div><h2>核查资料</h2><p>{tool.extensions.join('、')} · 每份最多 8 MiB</p></div>
          {tool.samples.length > 0 && <Button type="button" className="button" disabled={Boolean(busy)}
            onClick={sample}>{busy === 'sample' ? '正在载入…' : '载入虚构样例'}</Button>}</div>
        <div className={'toolbox-drop ' + (drag ? 'dragging' : '')} onDragOver={event => { event.preventDefault(); setDrag(true); }}
          onDragLeave={() => setDrag(false)} onDrop={event => {
            event.preventDefault(); setDrag(false);
            if (!busy) perform('files', () => importFiles(Array.from(event.dataTransfer.files), false));
          }}>
          <Button type="button" className="button primary" onClick={() => input.current.click()} disabled={Boolean(busy)}>
            <FileUp size={16}/>导入资料</Button><span>拖放文件到此处</span>
          <input ref={input} type="file" aria-label="上传核查资料" accept={tool.extensions.join(',')} hidden
            multiple={tool.maxFiles > 1} onChange={event => {
              const files = Array.from(event.target.files); event.target.value = '';
              perform('files', () => importFiles(files, false));
            }}/>
        </div>
        <label>项目已有资料<select value="" disabled={Boolean(busy) || picked.length >= tool.maxFiles} onChange={event => {
          pick(workspace.find(item => item.id === event.target.value));
        }}><option value="">选择项目文件</option>{workspace.filter(item => supported(item) && !picked.some(file => file.id === item.id))
          .map(item => <option value={item.id} key={item.id}>{item.path} · v{item.version}</option>)}</select></label>
        {picked.length > 0 && <ol className="toolbox-files">{picked.map((file, index) => <li key={file.id}>
          <span>{tool.id === 'fuzzy-match' ? (index === 0 ? '左表 · ' : '右表 · ') : ''}{file.name} · v{file.version}</span>
          <Button type="button" className="button small plain" disabled={Boolean(busy)} onClick={() => {
            setPicked(old => old.filter(item => item.id !== file.id)); resetCheck();
          }} aria-label={'移除 ' + file.name}>移除</Button>
        </li>)}</ol>}
      </section>}
      <section className="panel settings-panel">
        <h2>试跑设置</h2>
        {tool.parameters.length > 0 && <div className="model-form">{tool.parameters.map(field => {
          const update = event => {
            const value = field.type === 'number' ? event.target.valueAsNumber : event.target.value;
            setOptions(old => ({ ...old, [field.id]: value })); resetCheck();
          };
          const value = options[field.id];
          return <label key={field.id} className={field.type === 'textarea' ? 'model-full' : undefined}>{field.label}
            {field.id === 'modelId' ? <select value={value} onChange={update}><option value="">标签抽取（本地）</option>
              {models.filter(model => model.id !== 'local-mock' && model.available)
                .map(model => <option key={model.id} value={model.id}>{model.name}</option>)}</select>
              : field.type === 'choice' ? <select value={value} onChange={update}>{Object.entries(field.choices)
              .map(([key, name]) => <option key={key} value={key}>{name}</option>)}</select>
              : field.type === 'textarea' ? <textarea rows={3} maxLength={field.max} value={value} onChange={update}/>
              : <input type={field.type} min={field.min ?? undefined} max={field.type === 'number' ? field.max : undefined}
                maxLength={field.type === 'text' ? field.max : undefined} required={field.type === 'number'}
                value={Number.isNaN(value) ? '' : value} onChange={update}/>}
          </label>;
        })}</div>}
        {tool.id === 'redact' && options.action === 'restore' && <p className="resource-note">依次选择脱敏 TXT 和对应的项目加密映射 JSON。</p>}
        {tool.id === 'text-extract' && options.modelId && <p className="resource-note">审批通过后，选中文档的文本将发送到该模型供应商。</p>}
        {tool.id === 'table-merge' && <details className="toolbox-mapping"><summary>模型建议列映射</summary>
          <div className="model-id-row"><label>映射建议模型<select value={mappingModel} onChange={event => { setMappingModel(event.target.value); setSuggested(null); }}>
            <option value="">选择已配置模型</option>{models.filter(model => model.id !== 'local-mock' && model.available)
              .map(model => <option key={model.id} value={model.id}>{model.name}</option>)}</select></label>
            <Button type="button" className="button" disabled={!enabled || Boolean(busy) || !mappingModel || picked.length < 2}
              onClick={() => { setSuggested(null); perform('mapping', async () => {
                setSuggested(await request(route + '/suggest-mapping', { method: 'POST', body: { ...fields(), modelId: mappingModel } }));
              }); }}>{busy === 'mapping' ? '正在生成…' : '发送表头并获取建议'}</Button></div>
          {suggested && (suggested.count ? <><pre>{suggested.mapping}</pre><Button type="button" className="button"
            onClick={() => { setOptions(old => ({ ...old, mapping: suggested.mapping })); setSuggested(null); resetCheck(); }}>采用并编辑映射</Button></>
            : <p className="resource-note" role="status">模型暂无可复用的映射建议。</p>)}
        </details>}
        <label className="checkbox-row"><input type="checkbox" checked={Boolean(policy || preview?.needsApproval)}
          disabled={Boolean(preview?.needsApproval)} onChange={event => { setPolicy(event.target.checked); resetCheck(); }}/>执行前人工复核</label>
        {preview && <div className="inline-note" role="status">预检通过 · {preview.files.length} 份冻结资料 · {preview.version}
          {preview.needsApproval ? ' · 执行需审批' : ''}</div>}
        {error && <p className="form-error" role="alert">{error}</p>}
        <div className="dialog-actions">
          <Button type="button" className="button" disabled={!canRun} onClick={() =>
            perform('preflight', async () => setPreview(await request(route + '/preflight', { method: 'POST', body: fields() })))
          }>{busy === 'preflight' ? '正在预检…' : '预检'}</Button>
          <Button className="button primary" disabled={!canRun}>{busy === 'run' ? '正在提交…' : '运行并生成底稿'}</Button>
        </div>
      </section>
    </form>
    <section className="panel settings-panel"><h2>工具运行记录</h2>
      {history.length === 0 && <p className="resource-note">暂无此工具的运行记录。</p>}
      {history.slice(0, 12).map(run => <button className="toolbox-run" key={run.id} onClick={() => openRun(run.id)}>
        <span>{dateLabel(run.createdAt)}</span><Status value={run.status}/><span>查看运行 <ArrowRight size={14} aria-hidden="true"/></span>
      </button>)}
    </section>
  </div>;
}

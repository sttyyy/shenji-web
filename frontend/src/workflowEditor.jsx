import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Button } from "./ui";
import { Background, Controls, Handle, MiniMap, Position, ReactFlow, applyNodeChanges, useNodesInitialized, useReactFlow } from '@xyflow/react';
import {
  ArrowLeft, ArrowRight, Bolt, Check, CircleAlert, ClipboardCheck, Code2, Download, FileCheck2, FileInput, FileOutput,
  GitBranch, History, ListChecks, MoreHorizontal, Play, Plus, Redo2, Save, ShieldCheck, Undo2, Workflow,
} from 'lucide-react';
import { entries, request } from './api';
import { dateLabel, Modal, Status } from './main';
import '@xyflow/react/dist/style.css';

const icons = {
  workflow_input: FileInput, workflow_output: FileOutput, variable_aggregator: ListChecks,
  bank_validate: ShieldCheck, bank_candidates: GitBranch, bank_classify: ListChecks,
  audit_export: FileCheck2, tool: Bolt, python_script: Code2, condition: GitBranch, loop: Redo2,
};
const groupTones = { '流程': 'blue', '审计规则': 'teal', '资料': 'amber', '智能体': 'violet', '扩展': 'slate' };
const states = { running: '执行中', completed: '已完成', skipped: '已跳过', blocked: '业务拦截', failed: '运行失败', waiting_approval: '待复核', cancelled: '已取消' };
const entrypoints = { canvas: '画布', chat: '对话', mcp: 'MCP' };
const fieldTypes = ['text', 'number', 'boolean', 'file', 'object', 'array', 'any'];
const portLabels = { file: '文件', text: '文本', number: '数字', boolean: '布尔', array: '数组', object: '对象', any: '任意', verdict: '规则结果', bank_data: '源表记录', bank_candidates: '候选集' };
const fieldNodes = ['workflow_input', 'workflow_output', 'variable_aggregator', 'prompt_template'];
const portType = type => portLabels[type] || type;

function nodePorts(node, catalog, check) {
  const spec = catalog.nodes.find(item => item.id === node.type);
  const fields = node.params.fields || [];
  if (node.type === 'workflow_input') return { inputs: [], outputs: fields };
  if (node.type === 'workflow_output') return { inputs: fields, outputs: [] };
  if (['variable_aggregator', 'prompt_template'].includes(node.type)) return { inputs: fields, outputs: spec.outputs };
  if (node.type === 'tool') {
    const tool = catalog.tools.find(item => item.id === node.params.toolId);
    return { inputs: tool?.inputs || [], outputs: tool?.outputs || [] };
  }
  return check?.ports?.[node.id] || { inputs: spec?.inputs || [], outputs: spec?.outputs || [] };
}

function CanvasNode({ data, selected }) {
  const { node, spec, ports, state, invalid } = data;
  const Icon = icons[node.type] || Workflow;
  return <article className={'wf-node ' + (selected ? 'selected ' : '') + (invalid ? 'invalid ' : '') + (state || '')}
    aria-label={node.label || spec?.name || node.type}>
    <header><span className={'wf-node-icon ' + (groupTones[spec?.group] || 'slate')}><Icon size={16} aria-hidden="true"/></span>
      <span><strong>{node.label || spec?.name || node.type}</strong><small>{state ? states[state] : spec?.group || '未识别'}</small></span>
      {node.approval && <ShieldCheck className="wf-node-indicator" size={14} aria-label="需人工复核"/>}
      {state === 'completed' && <Check className="wf-node-indicator" size={14} aria-hidden="true"/>}
    </header>
    {node.type === 'note' ? <p className="wf-node-note">{node.params.text || '填写注释'}</p> : <div className="wf-node-ports">
      <div>{ports.inputs.map(port => <div className="wf-port in" key={port.name}><Handle type="target" position={Position.Left} id={port.name} className={'port-' + port.type} title={portType(port.type)}/><span>{port.name}</span></div>)}</div>
      <div>{ports.outputs.map(port => <div className="wf-port out" key={port.name}><span>{port.name}</span><Handle type="source" position={Position.Right} id={port.name} className={'port-' + port.type} title={portType(port.type)}/></div>)}</div>
    </div>}
  </article>;
}
const nodeTypes = { auditNode: CanvasNode };

function FitPublishedView({ version, openPanel, openLibrary }) {
  const ready = useNodesInitialized();
  const { fitView } = useReactFlow();
  useEffect(() => {
    if (!ready) return;
    const frame = requestAnimationFrame(() => fitView({ padding: 0.16, maxZoom: 1 }));
    return () => cancelAnimationFrame(frame);
  }, [ready, fitView, version, openPanel, openLibrary]);
  return null;
}

export function WorkflowEditor({ draft, base, project, catalog, items, models, assets, onBack, onChange, onRun, onExport, openRun, initialRun }) {
  const path = base + '/' + draft.id;
  const [definition, setDefinition] = useState(draft.definition);
  const [selected, setSelected] = useState('');
  const [flow, setFlow] = useState(null);
  const [nodes, setNodes] = useState([]);
  const [check, setCheck] = useState(null);
  const [tab, setTab] = useState('properties');
  const [error, setError] = useState('');
  const [info, setInfo] = useState('');
  const [busy, setBusy] = useState(false);
  const [saveState, setSaveState] = useState('已保存');
  const [history, setHistory] = useState({ versions: [], revisions: [], runs: [] });
  const [published, setPublished] = useState(null);
  const [dialog, setDialog] = useState('');
  const [openLibrary, setOpenLibrary] = useState(true);
  const [openPanel, setOpenPanel] = useState(true);
  const [run, setRun] = useState(null);
  const [events, setEvents] = useState([]);
  const [snapshot, setSnapshot] = useState(null);
  const current = useRef(definition);
  const saved = useRef(definition);
  const revision = useRef(draft.revision);
  const inFlight = useRef(null);
  const timeline = useRef({ past: [], future: [] });
  const [historyState, setHistoryState] = useState([0, 0]);

  function statusHistory() { setHistoryState([timeline.current.past.length, timeline.current.future.length]); }
  function replace(value) {
    current.current = value;
    setDefinition(value);
    setSaveState(value === saved.current ? '已保存' : '待保存');
    setCheck(null);
    setInfo('');
  }
  function change(transform, record = true) {
    const before = current.current;
    if (record) {
      timeline.current.past = [...timeline.current.past.slice(-39), before];
      timeline.current.future = [];
      statusHistory();
    }
    replace(transform(before));
  }
  function undo(redo = false) {
    const stack = timeline.current;
    const from = redo ? stack.future : stack.past;
    const to = redo ? stack.past : stack.future;
    if (!from.length) return;
    to.push(current.current);
    replace(from.pop());
    statusHistory();
  }

  async function save() {
    while (inFlight.current) await inFlight.current;
    const value = current.current;
    if (value === saved.current) return revision.current;
    const pending = request(path, { method: 'PUT', headers: { 'If-Match': String(revision.current) }, body: value });
    inFlight.current = pending;
    setSaveState('保存中');
    try {
      const response = await pending;
      revision.current = response.revision;
      saved.current = value;
      onChange(response);
      setSaveState(current.current === value ? '已保存' : '待保存');
      return response.revision;
    } catch (failure) {
      setSaveState('保存失败');
      throw failure;
    } finally { inFlight.current = null; }
  }

  useEffect(() => {
    if (definition === saved.current) return undefined;
    const timer = setTimeout(() => save().catch(failure => setError(failure.message)), 900);
    return () => clearTimeout(timer);
  }, [definition]);

  useEffect(() => () => {
    if (current.current !== saved.current) save().catch(() => {});
  }, [path]);

  async function action(operation) {
    setBusy(true); setError(''); setInfo('');
    try { await operation(); }
    catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }

  async function validate() {
    const response = await request(base + '/validate', { method: 'POST', body: current.current });
    setCheck(response);
    setTab('validation');
    setOpenPanel(true);
    return response;
  }

  async function publish() {
    const checked = await validate();
    if (checked.diagnostics.length) return;
    const savedRevision = await save();
    const value = await request(path + '/versions', { method: 'POST', headers: { 'If-Match': String(savedRevision) } });
    const updated = await request(path);
    onChange(updated);
    setPublished(value);
    setInfo('已发布 v' + value.version);
  }

  async function loadHistory() {
    setTab('history'); setOpenPanel(true);
    const [versions, revisions, runs] = await Promise.all([request(path + '/versions'), request(path + '/revisions'), request(path + '/runs')]);
    setHistory({ versions, revisions, runs });
  }

  async function focusRun(value) {
    setRun(value);
    setEvents([]);
    setTab('execution');
    setOpenPanel(true);
    const wanted = value.inputs?.workflowVersion;
    if (wanted) {
      const selectedVersion = await request(path + '/versions/' + wanted);
      setSnapshot(selectedVersion);
    }
  }

  useEffect(() => {
    if (initialRun) action(() => focusRun(initialRun));
  }, [initialRun?.id]);

  useEffect(() => {
    if (!run?.id) return undefined;
    let stopped = false;
    let timer;
    let after = 0;
    const progress = '/projects/' + project + '/workflow-runs/' + run.id;
    async function poll() {
      try {
        const [latest, journal] = await Promise.all([request(progress), request(progress + '/journal?after=' + after)]);
        if (stopped) return;
        setRun(latest);
        if (journal.length) {
          after = journal.at(-1).seq;
          setEvents(previous => [...previous, ...journal]);
        }
        if (journal.length === 200 || !['completed', 'blocked', 'failed', 'cancelled'].includes(latest.status)) timer = setTimeout(poll, 900);
      } catch (failure) { if (!stopped) setError(failure.message); }
    }
    poll();
    return () => { stopped = true; clearTimeout(timer); };
  }, [project, run?.id]);

  const viewed = snapshot?.compiled.definition || definition;
  const activeNode = viewed.nodes.find(node => node.id === selected);
  const nodeStates = useMemo(() => Object.fromEntries(events.filter(event => event.data?.nodeId && event.data?.status && !event.data.address?.includes('/'))
    .map(event => [event.data.nodeId, event.data.status])), [events]);
  const diagnostics = check?.diagnostics || [];
  useEffect(() => {
    setNodes(viewed.nodes.map(node => ({
      id: node.id, type: 'auditNode', position: { x: node.x, y: node.y }, selected: node.id === selected,
      data: { node, spec: catalog.nodes.find(item => item.id === node.type), ports: nodePorts(node, catalog, snapshot?.compiled || check),
        state: snapshot ? nodeStates[node.id] : null, invalid: diagnostics.some(item => item.nodeId === node.id) },
    })));
  }, [viewed, selected, catalog, check, snapshot, nodeStates]);
  const edges = viewed.edges.map(edge => ({ id: edge.id, source: edge.source, target: edge.target, sourceHandle: edge.sourcePort,
    targetHandle: edge.targetPort, type: 'smoothstep', className: diagnostics.some(item => item.edgeId === edge.id) ? 'wf-edge-error' : '' }));

  function canConnect(connection) {
    const { source, target, sourceHandle, targetHandle } = connection;
    if (!source || !target || source === target || !sourceHandle || !targetHandle || snapshot) return false;
    const from = viewed.nodes.find(node => node.id === source);
    const to = viewed.nodes.find(node => node.id === target);
    const left = from && nodePorts(from, catalog, check).outputs.find(port => port.name === sourceHandle);
    const right = to && nodePorts(to, catalog, check).inputs.find(port => port.name === targetHandle);
    if (!left || !right || left.type !== right.type && left.type !== 'any' && right.type !== 'any') return false;
    if (viewed.edges.some(edge => edge.target === target && edge.targetPort === targetHandle)) return false;
    const seen = new Set();
    const queue = [target];
    while (queue.length) {
      const id = queue.shift();
      if (id === source) return false;
      if (seen.has(id)) continue;
      seen.add(id);
      viewed.edges.filter(edge => edge.source === id).forEach(edge => queue.push(edge.target));
    }
    return true;
  }

  function connect(connection) {
    if (!canConnect(connection)) { setError('请检查端口类型、重复输入及环路。'); return; }
    change(value => ({ ...value, edges: [...value.edges, { id: 'e-' + crypto.randomUUID(), source: connection.source,
      target: connection.target, sourcePort: connection.sourceHandle, targetPort: connection.targetHandle }] }));
  }

  function selectNode(id) { setSelected(id); setTab('properties'); setOpenPanel(true); }

  function addNode(spec, position) {
    if (snapshot || !spec.available) return;
    const id = 'n-' + crypto.randomUUID();
    const area = document.querySelector('.wf-canvas')?.getBoundingClientRect();
    const at = position || (area && flow?.screenToFlowPosition({ x: area.left + area.width / 2, y: area.top + area.height / 2 })) || { x: 200, y: 120 };
    const params = spec.id === 'workflow_output' ? { fields: [{ name: 'value', type: 'any', required: true }] }
      : fieldNodes.includes(spec.id) ? { fields: [] } : {};
    change(value => ({ ...value, nodes: [...value.nodes, { id, type: spec.id, label: spec.name, x: at.x - 90, y: at.y - 40, params, approval: false }] }));
    selectNode(id);
  }

  function updateNode(id, patch, config) {
    change(value => ({ ...value, nodes: value.nodes.map(node => node.id !== id ? node
      : { ...node, ...patch, params: config ? { ...node.params, ...config } : node.params }) }));
  }

  function removeNodes(ids) {
    change(value => ({ ...value, nodes: value.nodes.filter(node => !ids.has(node.id)),
      edges: value.edges.filter(edge => !ids.has(edge.source) && !ids.has(edge.target)) }));
    if (ids.has(selected)) setSelected('');
  }

  return <section className="wf-editor" aria-label="工作流编辑器">
    <header className="wf-editor-head">
      <div className="wf-editor-title"><Button type="button" className="button icon-only" aria-label="返回工作流列表" title="返回列表" onClick={() => action(async () => { await save(); onBack(); })}><ArrowLeft size={18} aria-hidden="true"/></Button>
        <div><h1>{viewed.name}</h1><p>{snapshot ? '发布版本 v' + snapshot.version : '草稿 R' + draft.revision}<span>·</span>{viewed.nodes.length} 个节点<span>·</span>{viewed.edges.length} 条连线</p></div>
      </div>
      <div className="wf-actions">
        {snapshot ? <Button className="button" onClick={() => { setSnapshot(null); setTab('properties'); }}>返回草稿</Button> : <>
          <span className="wf-save-state" role="status"><Check size={14} aria-hidden="true"/>{saveState}</span>
          <Button className="button" onClick={() => action(save)} disabled={busy}><Save size={15} aria-hidden="true"/>保存</Button>
          <Button className="button" onClick={() => action(validate)} disabled={busy}><ClipboardCheck size={15} aria-hidden="true"/>预检</Button>
          <Button className="button" onClick={() => action(publish)} disabled={busy}><Check size={15} aria-hidden="true"/>发布</Button>
          <Button className="button primary" onClick={() => onRun(draft, draft.latestVersion, value => action(() => focusRun(value)))} disabled={busy || !draft.latestVersion} title={!draft.latestVersion ? '请先发布工作流' : '运行已发布版本'}><Play size={16} aria-hidden="true"/>运行</Button>
        </>}
        <Button className="button icon-only" title="历史与版本" aria-label="历史与版本" onClick={() => action(loadHistory)}><History size={17} aria-hidden="true"/></Button>
        <details className="wf-more"><summary className="button icon-only" title="更多操作" aria-label="更多操作"><MoreHorizontal size={19} aria-hidden="true"/></summary>
          <div className="wf-menu">
            <button onClick={() => action(async () => { await save(); await onExport(draft.id); })}><Download size={15} aria-hidden="true"/>导出 JSON</button>
            <button disabled={!draft.latestVersion} onClick={() => action(async () => {
              setPublished(await request(path + '/versions/' + draft.latestVersion)); setDialog('expose');
            })}><SettingsIcon/>工具与 MCP 发布</button>
          </div>
        </details>
      </div>
    </header>
    {(error || info) && <div className={'wf-banner ' + (error ? 'wf-error' : 'wf-success')} role={error ? 'alert' : 'status'}>
      {error ? <CircleAlert size={16} aria-hidden="true"/> : <Check size={16} aria-hidden="true"/>}{error || info}
      <Button className="button plain small" onClick={() => { setError(''); setInfo(''); }}>关闭提示</Button>
    </div>}
    <div className={'wf-editor-grid ' + (openLibrary ? 'with-library ' : '') + (openPanel ? 'with-panel' : '')}>
      {openLibrary && <aside className="wf-palette">
        <div className="wf-pane-heading"><h2>节点库</h2><span>{catalog.nodes.length} 类</span></div>
        <div className="wf-palette-scroll">{[...new Set(catalog.nodes.map(item => item.group))].map(group => <section key={group}>
          <h3>{group}</h3>
          {catalog.nodes.filter(item => item.group === group).map(item => {
            const Icon = icons[item.id] || Workflow;
            return <button className="wf-palette-node" key={item.id} title={item.description} disabled={!item.available || !!snapshot}
              draggable={item.available && !snapshot} onDragStart={event => event.dataTransfer.setData('application/shenji-node', item.id)} onClick={() => addNode(item)}>
              <span className={'wf-node-icon ' + groupTones[group]}><Icon size={14} aria-hidden="true"/></span><span>{item.name}</span>
              {item.available && <Plus size={13} className="wf-palette-add" aria-hidden="true"/>}
            </button>;
          })}
        </section>)}</div>
      </aside>}
      <div className="wf-canvas" aria-label="绘制流程节点与连线">
        <div className="wf-canvas-toolbar">
          <Button className="button small" aria-pressed={openLibrary} onClick={() => setOpenLibrary(value => !value)}><Plus size={14} aria-hidden="true"/>节点库</Button>
          <Button className="button small icon-only" aria-label="撤销" title="撤销" disabled={!!snapshot || !historyState[0]} onClick={() => undo()}><Undo2 size={17} aria-hidden="true"/></Button>
          <Button className="button small icon-only" aria-label="重做" title="重做" disabled={!!snapshot || !historyState[1]} onClick={() => undo(true)}><Redo2 size={17} aria-hidden="true"/></Button>
          <Button className="button small" aria-pressed={openPanel} onClick={() => setOpenPanel(value => !value)}>详情</Button>
        </div>
        <ReactFlow nodes={nodes} edges={edges} nodeTypes={nodeTypes} onInit={setFlow} minZoom={0.12} maxZoom={2.5}
          defaultViewport={viewed.viewport} nodesDraggable={!snapshot} nodesConnectable={!snapshot}
          onNodeClick={(_, node) => selectNode(node.id)} onPaneClick={() => setSelected('')}
          onNodesChange={changes => {
            setNodes(value => applyNodeChanges(changes, value));
            const removed = changes.filter(item => item.type === 'remove').map(item => item.id);
            if (removed.length && !snapshot) removeNodes(new Set(removed));
            const keyboard = changes.find(item => item.type === 'position' && item.dragging === undefined && item.position);
            if (keyboard && !snapshot) {
              const original = current.current.nodes.find(node => node.id === keyboard.id);
              if (original && (original.x !== keyboard.position.x || original.y !== keyboard.position.y)) updateNode(keyboard.id, keyboard.position);
            }
          }}
          onNodeDragStop={(_, node) => updateNode(node.id, node.position)}
          onEdgesDelete={removed => { if (!snapshot) change(value => ({ ...value, edges: value.edges.filter(edge => !removed.some(item => item.id === edge.id)) })); }}
          onConnect={connect} isValidConnection={canConnect} deleteKeyCode={snapshot ? null : ['Backspace', 'Delete']}
          onMoveEnd={(event, viewport) => {
            if (event && !snapshot && Object.keys(viewport).some(key => Math.abs(viewport[key] - current.current.viewport[key]) > 0.005)) {
              change(value => ({ ...value, viewport }), false);
            }
          }}
          onDragOver={event => { event.preventDefault(); event.dataTransfer.dropEffect = 'copy'; }}
          onDrop={event => {
            event.preventDefault(); const type = event.dataTransfer.getData('application/shenji-node');
            const spec = catalog.nodes.find(item => item.id === type);
            if (spec && flow) addNode(spec, flow.screenToFlowPosition({ x: event.clientX, y: event.clientY }));
          }}
          fitViewOptions={{ padding: 0.16 }} proOptions={{ hideAttribution: true }}>
          <Background gap={20} size={1.3} color="#cdd9e8"/>
          <MiniMap nodeColor={node => node.data.state === 'completed' ? '#328673' : '#9eb4d4'} pannable zoomable ariaLabel="画布缩略图"/>
          <Controls showInteractive={false} aria-label="画布缩放控制"/>
          {snapshot && <FitPublishedView version={snapshot.version} openPanel={openPanel} openLibrary={openLibrary}/>}
        </ReactFlow>
      </div>
      {openPanel && <aside className="wf-inspector">
        <div className="wf-tabs wf-panel-tabs" aria-label="工作流详细面板">
          <button className={tab === 'properties' ? 'active' : ''} onClick={() => setTab('properties')}>属性</button>
          <button className={tab === 'validation' ? 'active' : ''} onClick={() => setTab('validation')}>预检{diagnostics.length ? ' ' + diagnostics.length : ''}</button>
          <button className={tab === 'history' ? 'active' : ''} onClick={() => action(loadHistory)}>历史</button>
          {run && <button className={tab === 'execution' ? 'active' : ''} onClick={() => setTab('execution')}>运行</button>}
        </div>
        <div className="wf-inspector-scroll">
          {tab === 'properties' && (activeNode ? <NodeProperties key={activeNode.id} project={project} node={activeNode} nodes={viewed.nodes}
            catalog={catalog} check={snapshot?.compiled || check} models={models} assets={assets} items={items} unavailable={!!snapshot}
            update={(patch, config) => updateNode(activeNode.id, patch, config)} connect={connect} canConnect={canConnect}
            remove={() => removeNodes(new Set([activeNode.id]))}/> : <div className="wf-props">
            <h2>工作流信息</h2>
            <label>名称<input value={viewed.name} readOnly={!!snapshot} maxLength={100} onChange={event => change(value => ({ ...value, name: event.target.value }))}/></label>
            <label>说明<textarea rows={5} value={viewed.description} readOnly={!!snapshot} maxLength={4000} onChange={event => change(value => ({ ...value, description: event.target.value }))}/></label>
            <dl className="wf-meta"><div><dt>草稿修订</dt><dd>R{draft.revision}</dd></div><div><dt>发布版本</dt><dd>{draft.latestVersion ? 'v' + draft.latestVersion : '未发布'}</dd></div>
              <div><dt>聊天工具</dt><dd>{draft.chatVersion ? 'v' + draft.chatVersion : '未启用'}</dd></div>
              <div><dt>MCP 服务</dt><dd>{draft.mcpVersion ? 'v' + draft.mcpVersion : '未启用'}</dd></div></dl>
            {draft.latestVersion && <Button className="button small" onClick={() => action(async () => {
              setPublished(await request(path + '/versions/' + draft.latestVersion)); setDialog('expose');
            })}><SettingsIcon/>发布设置</Button>}
          </div>)}
          {tab === 'validation' && <div className="wf-props"><h2>流程预检</h2>
            {!check ? <p className="wf-muted">检查端口、连线和外部依赖。</p> : !diagnostics.length ? <p className="wf-ok"><Check size={16} aria-hidden="true"/>预检通过</p>
              : diagnostics.map((issue, index) => <button className="wf-issue" key={index} onClick={() => issue.nodeId && selectNode(issue.nodeId)}><CircleAlert size={15} aria-hidden="true"/><span>{issue.message}<small>{issue.nodeId || issue.edgeId}</small></span></button>)}
            {check && <details><summary>输入 Schema</summary><pre>{JSON.stringify(check.inputSchema, null, 2)}</pre></details>}
          </div>}
          {tab === 'history' && <div className="wf-props"><h2>运行历史</h2>
            {history.runs.length ? history.runs.map(item => <button className="wf-history-row" key={item.id} onClick={() => action(() => focusRun(item))}><span>{dateLabel(item.createdAt)} · {entrypoints[item.inputs.entrypoint]}</span><Status value={item.status}/></button>) : <p className="wf-muted">暂无运行记录</p>}
            <h2>发布版本</h2>
            {history.versions.map(item => <button className="wf-history-row" key={item.version} onClick={() => action(async () => {
              setSnapshot(await request(path + '/versions/' + item.version)); setRun(null); setTab('properties');
            })}><span>v{item.version} · R{item.revision}</span><time>{dateLabel(item.createdAt)}</time></button>)}
            <h2>草稿版本</h2>
            {history.revisions.map(item => <div className="wf-history-row" key={item.revision}><span>R{item.revision} · {dateLabel(item.createdAt)}</span>
              {item.revision !== draft.revision && <Button className="button plain small" onClick={() => action(async () => {
                const currentRevision = await save();
                const value = await request(path + '/revisions/' + item.revision + '/restore', { method: 'POST', headers: { 'If-Match': String(currentRevision) } });
                saved.current = value.definition; revision.current = value.revision; replace(value.definition); onChange(value);
                setSnapshot(null); await loadHistory();
              })}>恢复</Button>}</div>)}
          </div>}
          {tab === 'execution' && run && <div className="wf-props"><h2>运行状态</h2><Status value={run.status}/>
            {run.error && <p className="form-error" role="alert">{run.error}</p>}
            <Button className="button small" onClick={() => openRun(run.id)}>查看日志和底稿<ArrowRight size={15} aria-hidden="true"/></Button>
            {events.filter(event => event.type.startsWith('workflow.node') || event.type === 'approval.requested').map(event =>
              <div className="wf-trace" key={event.seq}><span>{event.data.label || event.data.nodeId}</span><small>{states[event.data.status] || event.data.message}</small></div>)}
          </div>}
        </div>
      </aside>}
    </div>
    <div className="wf-editor-footer"><span><Workflow size={14} aria-hidden="true"/> {viewed.nodes.length} 节点 · {viewed.edges.length} 连线</span><span>{snapshot ? '固定发布版本' : '修改自动保存到项目草稿'}</span></div>
    {dialog === 'expose' && published && <ExposureDialog draft={draft} path={path} version={published} close={() => setDialog('')} onChange={onChange}/>}
  </section>;
}

function SettingsIcon() { return <Bolt size={15} aria-hidden="true"/>; }

function NodeProperties({ project, node, nodes, catalog, check, assets, models, items, unavailable, update, connect, canConnect, remove }) {
  const spec = catalog.nodes.find(item => item.id === node.type);
  const fields = node.params.fields || [];
  const ports = nodePorts(node, catalog, check);
  const [target, setTarget] = useState('');
  const [from, setFrom] = useState('');
  const [jdbc, setJdbc] = useState([]);
  const [jdbcError, setJdbcError] = useState('');
  useEffect(() => {
    if (node.type !== 'postgres_query') return;
    request('/projects/' + project + '/database-connections').then(value => setJdbc(entries(value)))
      .catch(failure => setJdbcError(failure.message));
  }, [project, node.type, assets]);
  const set = (key, value) => update({}, { [key]: value });
  function changeField(index, patch) {
    set('fields', fields.map((field, current) => current === index ? { ...field, ...patch } : field));
  }
  const destination = nodes.find(item => item.id === target);
  return <fieldset className="wf-props wf-node-config" disabled={unavailable}>
    <legend>{spec?.name || node.type}</legend>
    <p className="wf-muted">{spec?.description}</p>
    <label>节点名称<input value={node.label} maxLength={120} onChange={event => update({ label: event.target.value })}/></label>
    <label className="checkbox-row"><input type="checkbox" checked={node.approval} onChange={event => update({ approval: event.target.checked })}/>执行前人工复核</label>
    {fieldNodes.includes(node.type) && <section className="wf-fields"><h3>变量端口</h3>{fields.map((field, index) => <div className="wf-field" key={index}>
      <div><input aria-label={'端口 ' + (index + 1) + ' 名称'} value={field.name} onChange={event => changeField(index, { name: event.target.value })}/>
      <select aria-label={'端口 ' + (index + 1) + ' 类型'} value={field.type} onChange={event => changeField(index, { type: event.target.value, defaultValue: null })}>{fieldTypes.map(type => <option value={type} key={type}>{portType(type)}</option>)}</select></div>
      <label>说明<input value={field.description || ''} onChange={event => changeField(index, { description: event.target.value })}/></label>
      {node.type === 'workflow_input' && ['text', 'number', 'boolean'].includes(field.type) && <label>默认值
        {field.type === 'boolean' ? <select value={String(field.defaultValue ?? '')} onChange={event => changeField(index, { defaultValue: event.target.value === '' ? null : event.target.value === 'true' })}><option value="">无</option><option value="true">是</option><option value="false">否</option></select>
          : <input type={field.type === 'number' ? 'number' : 'text'} value={field.defaultValue ?? ''} onChange={event => changeField(index, { defaultValue: event.target.value === '' ? null : field.type === 'number' ? Number(event.target.value) : event.target.value })}/>}</label>}
      <div><label className="checkbox-row"><input type="checkbox" checked={field.required} onChange={event => changeField(index, { required: event.target.checked })}/>必填</label>
        <Button className="button plain small" onClick={() => set('fields', fields.filter((_, current) => current !== index))}>移除</Button></div>
    </div>)}<Button className="button small" onClick={() => set('fields', [...fields, { name: 'value' + (fields.length + 1), type: 'text', required: true }])}><Plus size={15} aria-hidden="true"/>添加端口</Button></section>}
    {node.type === 'note' && <label>注释<textarea rows={5} value={node.params.text || ''} onChange={event => set('text', event.target.value)}/></label>}
    {node.type === 'prompt_template' && <label>提示词模板<textarea rows={6} value={node.params.template || ''} onChange={event => set('template', event.target.value)} placeholder="使用 {{变量名}} 引用输入端口"/></label>}
    {node.type === 'file_write' && <label>交付物名称<input value={node.params.fileName || ''} onChange={event => set('fileName', event.target.value)} placeholder="复核记录.md"/></label>}
    {node.type === 'database_query' && <label>SQLite 查询<textarea rows={5} value={node.params.sql || ''} onChange={event => set('sql', event.target.value)} placeholder="SELECT …"/></label>}
    {node.type === 'postgres_query' && <>
      <label>PostgreSQL 连接<select value={node.params.connectionId || ''} onChange={event =>
        update({}, { connectionId: event.target.value, table: '' })}>
        <option value="">选择已登记连接</option>{jdbc.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
      </select></label>
      <label>授权视图<select value={node.params.table || ''} onChange={event => set('table', event.target.value)}>
        <option value="">选择视图</option>{(jdbc.find(item => item.id === node.params.connectionId)?.views || [])
          .map(view => <option key={view}>{view}</option>)}
      </select></label>
      <label>筛选字段（选填）<input value={node.params.filterColumn || ''} onChange={event => set('filterColumn', event.target.value)}/></label>
      <label>等值筛选默认值<input value={node.params.filterValue || ''} onChange={event => set('filterValue', event.target.value)}/></label>
      <label>排序字段（选填）<input value={node.params.orderColumn || ''} onChange={event => set('orderColumn', event.target.value)}/></label>
      <label>最大行数<input type="number" min={1} max={500} value={node.params.limit || 100}
        onChange={event => set('limit', Number(event.target.value))}/></label>
      {jdbcError && <p className="form-error" role="alert">{jdbcError}</p>}
    </>}
    {['python_script', 'shell_script', 'node_script'].includes(node.type) && <label>已审阅脚本<textarea rows={8} value={node.params.code || ''}
      onChange={event => set('code', event.target.value)} maxLength={64000} placeholder="输入脚本，执行前需要人工复核"/></label>}
    {node.type === 'condition' && <><label>条件<select value={node.params.operator || 'truthy'} onChange={event => set('operator', event.target.value)}>
      <option value="truthy">值为真</option><option value="exists">存在值</option><option value="equals">等于文字</option>
    </select></label>{node.params.operator === 'equals' && <label>比较值<input value={node.params.compareTo ?? ''} onChange={event => set('compareTo', event.target.value)}/></label>}</>}
    {node.type === 'llm' && <label>模型<select value={node.params.modelId || ''} onChange={event => set('modelId', event.target.value)}><option value="">选择模型</option>{models.map(item => <option key={item.id} value={item.id}>{item.name || item.label}</option>)}</select></label>}
    {node.type === 'knowledge_search' && <label>项目知识库<select value={node.params.libraryId || ''} onChange={event => set('libraryId', event.target.value)}><option value="">选择知识库</option>{assets.libraries.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>}
    {node.type === 'subagent' && <label>发布智能体<select value={node.params.agentId || ''} onChange={event => set('agentId', event.target.value)}>
      <option value="">选择发布智能体</option>{assets.agents.filter(item => item.enabled && item.publishedVersion).map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>}
    {node.type === 'tool' && <><label>工具<select value={node.params.toolId || ''} onChange={event => set('toolId', event.target.value)}><option value="">选择工具</option>{catalog.tools.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>
        {node.params.toolId === 'text-extract' && <label>语义抽取模型<select value={node.params.specialistModelId || ''}
          onChange={event => set('specialistModelId', event.target.value)}><option value="">本地标签抽取</option>
          {models.filter(model => model.id !== 'local-mock' && model.available).map(model => <option key={model.id} value={model.id}>{model.name}</option>)}</select></label>}
      </>}
    {(node.type === 'http_request' || node.type === 'tool' && node.params.toolId === 'mcp') && <>
      <label>已批准的 MCP 连接<select value={node.params.connectorId || ''} onChange={event => set('connectorId', event.target.value)}>
        <option value="">选择连接</option>{assets.connectors.filter(item => item.protocol === 'mcp' && item.approved).map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>
      <label>工具名称<input value={node.params.toolName || ''} onChange={event => set('toolName', event.target.value)}/></label>
    </>}
    {['workflow_call', 'loop'].includes(node.type) && <><label>子流程<select value={node.params.workflowId || ''} onChange={event => {
      const item = items.find(value => value.id === event.target.value);
      update({}, { workflowId: item?.id || '', version: item?.latestVersion || 1 });
    }}><option value="">选择已发布工作流</option>{items.filter(item => item.latestVersion).map(item => <option key={item.id} value={item.id}>{item.definition.name}</option>)}</select></label>
      <label>固定版本<input type="number" min={1} value={node.params.version || 1} onChange={event => set('version', Number(event.target.value))}/></label>
      {node.type === 'loop' && <label>循环上限<input type="number" min={1} max={30} value={node.params.limit || 10} onChange={event => set('limit', Number(event.target.value))}/></label>}</>}
    {ports.outputs.length > 0 && nodes.length > 1 && <details><summary>添加连线</summary><div className="wf-fields">
      <label>输出端口<select value={from} onChange={event => setFrom(event.target.value)}><option value="">选择端口</option>{ports.outputs.map(port => <option key={port.name}>{port.name}</option>)}</select></label>
      <label>目标节点<select value={target} onChange={event => setTarget(event.target.value)}><option value="">选择节点</option>{nodes.filter(item => item.id !== node.id).map(item => <option key={item.id} value={item.id}>{item.label || item.id}</option>)}</select></label>
      {destination && nodePorts(destination, catalog, check).inputs.map(port => {
        const binding = { source: node.id, sourceHandle: from, target, targetHandle: port.name };
        return <Button className="button small" key={port.name} disabled={!canConnect(binding)} onClick={() => connect(binding)}>连接到 {port.name}</Button>;
      })}
    </div></details>}
    <div className="wf-coordinate"><label>横坐标<input aria-label="横坐标" type="number" value={Math.round(node.x)} onChange={event => update({ x: Number(event.target.value) })}/></label>
      <label>纵坐标<input aria-label="纵坐标" type="number" value={Math.round(node.y)} onChange={event => update({ y: Number(event.target.value) })}/></label></div>
    <Button className="button small wf-remove" onClick={remove}>删除节点</Button>
  </fieldset>;
}

function ExposureDialog({ draft, path, version, close, onChange }) {
  const [versions, setVersions] = useState([]);
  const [chatVersion, setChat] = useState(draft.chatVersion || '');
  const [mcpVersion, setMcp] = useState(draft.mcpVersion || '');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => { request(path + '/versions').then(result => setVersions(entries(result))).catch(failure => setError(failure.message)); }, [path]);
  return <Modal title="发布设置" close={close}><form className="form-stack" onSubmit={async event => {
    event.preventDefault(); setBusy(true); setError('');
    try {
      onChange(await request(path + '/exposure', { method: 'PUT', body: { chatVersion: chatVersion ? Number(chatVersion) : null, mcpVersion: mcpVersion ? Number(mcpVersion) : null } }));
      close();
    } catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }}>
    {[['在聊天中作为工具', chatVersion, setChat], ['对 MCP 客户端公开', mcpVersion, setMcp]].map(([label, value, change]) =>
      <label key={label}>{label}<select value={value} onChange={event => change(event.target.value)}><option value="">不启用</option>{versions.map(item => <option value={item.version} key={item.version}>v{item.version}</option>)}</select></label>)}
    <details open><summary>v{version.version} 输入 Schema</summary><pre className="wf-schema-preview">{JSON.stringify(version.inputSchema, null, 2)}</pre></details>
    {error && <p className="form-error" role="alert">{error}</p>}
    <div className="dialog-actions"><Button type="button" className="button" onClick={close}>取消</Button><Button className="button primary" disabled={busy}>保存发布设置</Button></div>
  </form></Modal>;
}

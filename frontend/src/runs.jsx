import React, { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Button, Collapsible } from "./ui";
import { AuditReply, CodeBlock } from "./auditReply";
import "./audit-response.css";
import { ArrowDownToLine, ArrowLeft, Bot, Check, ChevronDown, CircleAlert, Clock3, Coins, ExternalLink, FileText, Globe2, Lightbulb, ListChecks, LoaderCircle, MessageCircleQuestion, ShieldCheck, Square, UserRound, Workflow } from 'lucide-react';
import { downloadPath, entries, request } from './api';
import { dateLabel, Status } from './main';
import { reasoningModes } from './agentSettings';
import './run-details.css';

const eventNames = {
  'run.queued': '任务已受理', 'run.started': '开始执行', 'run.message': '模型消息',
  'run.recovered': '已恢复运行', 'tool.failed': '工具执行失败', 'agent.planned': '智能体选择工具',
  'agent.clarification': '智能体请求补充资料', 'skill.loaded': '已加载 Skill',
  'tool.started': '执行审计工具', 'tool.completed': '工具结果已登记', 'approval.requested': '等待人工复核',
  'approval.decided': '复核决定已登记', 'artifact.ready': '交付文件已生成', 'run.completed': '任务已完成',
  'graph.node': '图节点执行', 'agent.mode': '推理模式已应用',
  'model.turn': '调用模型', 'model.delta': '模型输出', 'model.usage': '模型用量已记录',
  'intent.recognized': '已确认任务类型', 'web.retrieved': '已检索联网来源',
  'subagent.started': '子智能体开始', 'subagent.completed': '子智能体已完成', 'subagent.failed': '子智能体失败',
  'subagent.timed_out': '子智能体超时', 'context.injected': '应用上下文', 'context.command': '上下文命令',
  'knowledge.retrieved': '检索项目知识库', 'tool.external_dispatched': '已派发外部能力',
  'external.agent_result': '外部智能体状态',
  'workflow.bound': '已冻结工作流版本', 'workflow.node_started': '节点开始', 'workflow.node_completed': '节点完成',
  'workflow.node_skipped': '节点跳过', 'workflow.node_blocked': '节点业务拦截', 'workflow.node_error': '节点失败',
  'specialist.linked': '专项核查已提交', 'workflow.model_delta': '节点输出', 'workflow.node_cancelled': '节点已取消', 'workflow.loop_iteration': '循环迭代', 'workflow.linked': '工作流已提交',
  'sandbox.code_started': '已提交沙箱执行', 'sandbox.code_completed': '沙箱执行完成', 'sandbox.code_failed': '沙箱执行失败',
  'run.blocked': '业务校验未通过', 'run.failed': '执行失败', 'run.cancelled': '任务已取消',
};
const terminal = ['completed', 'blocked', 'failed', 'cancelled'];
const titleByKind = { reconcile: '银行流水核对', cost: '工程造价审计', anomaly: '数据疑点核查' };
const summaryNames = {
  bank_matched: '流水已匹配', bank_review: '流水待复核', bank_unmatched: '流水未匹配',
  vch_matched: '凭证已匹配', vch_review: '凭证待复核', vch_unmatched: '凭证未匹配',
  date_window: '日期窗口（天）', matched_rows: '已匹配明细', review_rows: '待复核明细', unmatched_rows: '未匹配明细',
  bid_total: '清单合价', settlement_total: '结算合价', quantity_delta: '量差影响', price_delta: '价差影响',
  total_delta: '总差额', duplicate_groups: '重复编号组', flagged_rows: '疑点行数', file: '资料文件', sheet: '工作表',
};
const evidenceColumns = ['流水编号', '凭证编号', '业务编号', '流水原始行号', '凭证原始行号', '原始行号', '流水金额', '凭证金额', '判断原因'];

function FieldValue({ value }) {
  if (value === null || value === undefined) return '—';
  if (Array.isArray(value)) return value.map(item => typeof item === 'object' ? JSON.stringify(item) : String(item)).join('、');
  return typeof value === 'object' ? JSON.stringify(value) : String(value);
}

function EvidenceTable({ section, run, onEvidence }) {
  const rows = section.rows || section.records || [];
  if (!rows.length) return <p className="subtle">该类别没有明细记录。</p>;
  const fields = [...new Set(rows.flatMap(row => Object.keys(row)))].filter(key => !/(?:文件|版本)\s*ID$/i.test(key));
  const columns = section.columns?.length ? section.columns : [...evidenceColumns.filter(key => fields.includes(key)), ...fields.filter(key => !evidenceColumns.includes(key))];
  const sourcePosition = (row, key) => {
    const specialist = ['源文件', '页码', '正文块序号', '段落', '实体定位', '要素 ID', '起始秒'].includes(key)
      && row.源文件ID && row[key] !== undefined;
    if (!specialist && (!key.endsWith('原始行号') || !Number(row[key]))) return null;
    const prefix = specialist ? '' : key.slice(0, -'原始行号'.length);
    const name = row[`${prefix}源文件`];
    const file = Object.values(run.inputVersions || {}).find(item => row.源文件ID && !prefix
      ? item.fileId === row.源文件ID && item.versionId === row.源版本ID : item.name === name || item.path?.endsWith(`/${name}`));
    if (!file) return null;
    return { file, row: Number(row[`${prefix}原始行号`]) || undefined, sheet: row[`${prefix}源工作表`] || row.工作表,
      page: row.页码, paragraph: row.段落, location: key === '源文件' ? '' : key + ' ' + row[key] };
  };
  return <div className="table-scroll"><table><thead><tr>{columns.map((column, index) => <th key={index}>{typeof column === 'string' ? column : column.label || column.name || column.key}</th>)}</tr></thead><tbody>{rows.map((row, index) => <tr key={index}>{columns.map((column, i) => {
    const key = typeof column === 'string' ? column : column.key || column.name;
    const source = sourcePosition(row, key);
    return <td key={i}>{source && onEvidence ? <button className="text-link" onClick={() => onEvidence(source)}
      aria-label={`查看 ${source.file.name} ${source.location || ''}`}><FieldValue value={row[key]}/></button>
      : <FieldValue value={Array.isArray(row) ? row[i] : row[key]} />}</td>;
  })}</tr>)}</tbody></table></div>;
}

function Results({ run, onEvidence }) {
  const payload = run.result;
  if (!payload) return null;
  const verdict = payload.verdict || payload.report || payload;
  const summary = verdict.summary || {};
  const sections = Array.isArray(verdict.sections) ? verdict.sections : Object.entries(verdict.sections || {}).map(([title, rows]) => ({ title, rows }));
  const artifacts = entries(payload.artifacts || run.artifacts);
  const sources = entries(payload.evidence);
  const toolMessages = entries(payload.toolMessages);
  if (!sections.length && !artifacts.length && !Object.keys(summary).length && !sources.length && !toolMessages.length) return null;
  return <>
    {(sections.length > 0 || Object.keys(summary).length > 0 || toolMessages.length > 0) && <section className="panel report-panel"><div className="section-head"><h2>核查结果</h2></div>
      <div className="result-metrics">{Object.entries(summary).filter(([, value]) => value !== null && typeof value !== 'object').map(([label, value]) => <div key={label}><span>{summaryNames[label] || label}</span><strong><FieldValue value={value}/></strong></div>)}</div>
      {sections.map((section, index) => <details key={index} className="evidence-section" open={index === 0 || undefined}><summary>{section.title || section.name || `明细 ${index + 1}`}<span>{(section.rows || section.records || []).length} 条</span></summary><EvidenceTable section={section} run={run} onEvidence={onEvidence}/></details>)}
      {toolMessages.length > 0 && <ul>{toolMessages.map((message, i) => <li key={i}>{message}</li>)}</ul>}
    </section>}
    {sources.length > 0 && <section className="panel report-panel"><h2>知识库引用</h2><ul className="m3-hits">{sources.map((item, index) => <li key={index}>
      <strong>{item.libraryName} · {item.locator}</strong> <a href={downloadPath(run.projectId, item.fileId, item.versionId)}>{item.path}</a>
      <p>{item.excerpt}</p></li>)}</ul></section>}
    {artifacts.length > 0 && <section className="panel report-panel"><div className="section-head"><h2>审计交付物</h2></div><div className="artifact-grid">{artifacts.map((artifact, i) => {
      const id = artifact.fileId || artifact.id;
      const href = artifact.downloadUrl || artifact.href || (id ? downloadPath(run.projectId, id, artifact.versionId) : '');
      return href && <a href={href} key={id || i} download className="artifact-link"><FileText size={18}/><div><strong>{artifact.name || artifact.filename || artifact.path?.split('/').at(-1) || '下载文件'}</strong><small>{String(artifact.format || artifact.extension || '').toUpperCase()}</small></div><ArrowDownToLine size={17}/></a>;
    })}</div></section>}
  </>;
}

const graphNodes = { route: '确认运行分支', chat: '进入对话', audit: '进入审计执行', model: '调用模型', tools: '执行工具' };
const toolNames = {
  ...titleByKind, web_search: '联网搜索', web_fetch: '读取网页', knowledge_search: '查找项目知识库',
  list_files: '浏览工作区文件', read_file: '读取工作区文件',
};
const usageStages = { answer: '回答', team: '团队协作' };
const toolEvents = new Set(['tool.started', 'tool.completed', 'tool.failed']);

function currentAttempt(events, run) {
  const started = events.findLast(event => event.type === 'run.started');
  const attempt = Math.max(run.attempt || 0, Number(started?.data?.attempt) || 0);
  const start = events.findLastIndex(event => event.type === 'run.started' && Number(event.data?.attempt) === attempt);
  return events.slice(Math.max(0, start)).filter(event => event.data?.attempt == null || Number(event.data.attempt) === attempt);
}

function tokenizeUsage(events) {
  const unique = new Map();
  for (const event of events) {
    if (event.type !== 'model.usage') continue;
    const data = event.data;
    if (data && [data.input, data.output, data.total].every(value => Number.isSafeInteger(value) && value >= 0)) {
      unique.set(data.requestId ? String(data.requestId) : `event-${event.seq}`, data);
    }
  }
  const stages = new Map();
  for (const { role, stage, input, output, total } of unique.values()) {
    const label = [role || '模型', usageStages[stage] || stage].filter(Boolean).join(' · ');
    const previous = stages.get(label) || { input: 0, output: 0, total: 0, calls: 0 };
    stages.set(label, { input: previous.input + input, output: previous.output + output,
      total: previous.total + total, calls: previous.calls + 1 });
  }
  return { stages, totals: [...stages.values()].reduce((sum, item) => ({
    input: sum.input + item.input, output: sum.output + item.output, total: sum.total + item.total,
  }), { input: 0, output: 0, total: 0 }) };
}

function TokenNumbers({ input, output, total }) {
  return <><span>输入 <b>{input.toLocaleString('zh-CN')}</b></span>
    <span>输出 <b>{output.toLocaleString('zh-CN')}</b></span>
    <span>总计 <b>{total.toLocaleString('zh-CN')}</b></span></>;
}

function RunUsage({ events, status }) {
  const { stages, totals } = tokenizeUsage(events);
  const label = <span className="run-usage-label"><Coins size={15} aria-hidden="true"/>词元统计</span>;
  if (!stages.size) return <div className="run-usage-row">{label}<span>{terminal.includes(status) ? '未提供' : '暂未报告'}</span></div>;
  return <details className="run-usage-detail">
    <summary className="run-usage-row">{label}<TokenNumbers {...totals}/><ChevronDown className="run-disclosure-chevron" size={15} aria-hidden="true"/></summary>
    <ul className="run-usage-breakdown" aria-label="供应商已报告的模型用量">
      {[...stages].map(([stage, counts]) => <li key={stage}>
        <span className="run-usage-stage">{stage} · {counts.calls} 次</span><div><TokenNumbers {...counts}/></div>
      </li>)}
    </ul>
  </details>;
}

function ExecutionTrace({ events, intent, status, mode }) {
  const [open, setOpen] = useState(false);
  const visible = events.filter(event => ['run.started', 'intent.recognized', 'model.turn', 'skill.loaded', 'agent.planned', 'context.injected', 'workflow.bound',
    'approval.requested', 'approval.decided', 'knowledge.retrieved', 'web.retrieved',
    'specialist.linked', 'workflow.linked', 'context.command', 'subagent.started', 'subagent.completed',
    'artifact.ready'].includes(event.type) || toolEvents.has(event.type) || event.type.startsWith('workflow.node_') || event.type.startsWith('sandbox.code_'));
  const nodeStreams = new Map();
  for (const event of events.filter(entry => entry.type === 'workflow.model_delta')) {
    const address = event.data.address;
    nodeStreams.set(address, (nodeStreams.get(address) || '') + event.data.text);
  }
  if (!visible.length && !mode && !intent) return null;
  const latest = visible.at(-1);
  const modeLabel = reasoningModes[mode?.effective];
  const summary = [intent?.reason, modeLabel && '实际推理档位 ' + modeLabel,
    mode?.team && '已启用团队复核',
    latest && '最近节点 ' + (latest.data?.label || eventNames[latest.type])].filter(Boolean);
  return <Collapsible.Root open={open} onOpenChange={setOpen} className="audit-trace">
    <Collapsible.Trigger className="audit-trace-trigger"><ListChecks size={17} aria-hidden="true"/>执行链路
      <small className="text-muted">{visible.length} 个事件{!terminal.includes(status) ? ' · 实时' : ''}</small>
      <ChevronDown className="audit-trace-chevron ml-auto" size={17} aria-hidden="true"/></Collapsible.Trigger>
    <Collapsible.Content className="audit-trace-content">
      <ol className="audit-trace-path">{visible.map(event => {
        const data = event.data || {};
        const title = data.label || toolNames[data.tool] || data.tool || eventNames[event.type];
        const detail = data.message || (Number.isSafeInteger(data.hits) ? '返回 ' + data.hits + ' 条来源' : '');
        return <li key={event.seq}>
          <div className="flex flex-wrap items-center gap-x-2"><span>{title}</span>
            {title !== eventNames[event.type] && <small>{eventNames[event.type]}</small>}
            <small className="ml-auto">{dateLabel(event.createdAt)}</small></div>
          {detail && <small>{detail}</small>}
          {(data.summary && typeof data.summary === 'object' || event.type === 'sandbox.code_completed' || event.type === 'sandbox.code_failed')
            && <details><summary>查看结果 JSON</summary>
              <CodeBlock language="json" value={JSON.stringify(data.summary || data, null, 2)}/></details>}
        </li>;
      })}</ol>
      {[...nodeStreams].map(([address, value]) => <details key={address} open={!terminal.includes(status) || undefined}>
        <summary>模型节点输出 · {address}</summary><pre className="whitespace-pre-wrap wrap-anywhere text-sm">{value}</pre>
      </details>)}
      {summary.length > 0 && <Collapsible.Root className="audit-trace-summary">
        <Collapsible.Trigger className="audit-trace-trigger"><Lightbulb size={16}/>思考摘要<ChevronDown className="audit-trace-chevron ml-auto" size={16}/></Collapsible.Trigger>
        <Collapsible.Content><ul className="my-1 grid gap-1 pl-6 text-sm text-muted">{summary.map((line, index) => <li key={index}>{line}</li>)}</ul></Collapsible.Content>
      </Collapsible.Root>}
    </Collapsible.Content>
  </Collapsible.Root>;
}

function safeWebSources(items) {
  const sources = new Map();
  for (const item of Array.isArray(items) ? items : []) {
    if (typeof item?.url !== 'string') continue;
    try {
      const url = new URL(item.url);
      if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password || sources.has(url.href)) continue;
      sources.set(url.href, {
        url, title: typeof item.title === 'string' ? item.title.trim() : '',
        snippet: typeof item.snippet === 'string' ? item.snippet.trim() : '',
      });
    } catch {
      // Non-web and malformed URLs are not rendered as links.
    }
  }
  return [...sources.values()];
}

function WebSources({ items, runId }) {
  const sources = safeWebSources(items);
  if (!sources.length) return null;
  return <section className="run-web-sources" aria-label="联网来源">
    <h2><Globe2 size={16} aria-hidden="true"/>联网来源</h2>
    <ul>{sources.map(({ url, title, snippet }, index) => <li key={url.href} id={'source-' + runId + '-' + (index + 1)}>
      <a href={url.href} target="_blank" rel="noopener noreferrer" referrerPolicy="no-referrer">
        <span className="run-source-number" aria-hidden="true">{index + 1}</span>
        <span>{title || url.hostname}</span><ExternalLink size={13} aria-hidden="true"/>
      </a>
      {title && <small>{url.hostname}</small>}
      {snippet && <p>{snippet}</p>}
    </li>)}</ul>
  </section>;
}

function RunHistory({ events }) {
  const timeline = events.filter(event => !['model.delta', 'workflow.model_delta', 'run.message'].includes(event.type));
  if (!timeline.length) return null;
  return <details className="run-disclosure run-history">
    <summary><Clock3 size={16} aria-hidden="true"/>运行记录 <span className="run-disclosure-count">{timeline.length}</span>
      <ChevronDown className="run-disclosure-chevron" size={15} aria-hidden="true"/></summary>
    <ol className="timeline">{timeline.map(event => {
      const data = event.data || {};
      const node = Object.hasOwn(graphNodes, data.node) ? graphNodes[data.node] : data.node;
      const tool = Object.hasOwn(toolNames, data.tool) ? toolNames[data.tool] : data.tool;
      const detail = data.message || data.role || data.name || node || data.command || tool
        || data.format || data.state || data.effective || data.mode;
      return <li key={event.seq}><span className="timeline-icon"><Clock3 size={14} aria-hidden="true"/></span>
        <div><strong>{eventNames[event.type] || event.type}</strong>{detail && <small><FieldValue value={detail}/></small>}</div>
        <time dateTime={event.createdAt}>{dateLabel(event.createdAt)}</time></li>;
    })}</ol>
  </details>;
}

function followUpTexts(items) {
  return Array.isArray(items) ? [...new Set(items.filter(item => typeof item === 'string').map(item => item.trim()).filter(Boolean))] : [];
}

function replyPlaceholder(status) {
  if (status === 'waiting_approval') return '正在等待你确认执行本次审计。';
  if (status === 'cancelled') return '本轮已取消。';
  if (terminal.includes(status)) return '本轮没有文字回复。';
  return '正在处理你的请求…';
}

export function RunView({ id, project, onOpenRun, onOpenWorkflow, onBack, onStateChange, onTurnStatus, onThread, onEvidence, onFollowUps, onUseReply }) {
  const [state, setRun] = useState(null);
  const [events, setEvents] = useState([]);
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const [reason, setReason] = useState('');
  const [earlier, setEarlier] = useState([]);
  const [restart, setRestart] = useState(0);
  const scrollPanel = useRef(null);
  const lastTurn = useRef(null);
  const runHeader = useRef(null);
  const callbacks = useRef({});
  callbacks.current = { onStateChange, onTurnStatus, onThread, onFollowUps };
  const currentId = useRef(id);
  currentId.current = id;
  const run = state?.id === id ? state : null;
  const followUps = run?.result?.followUps;
  const settled = Boolean(run && terminal.includes(run.status));
  const scope = project ? '?projectId=' + encodeURIComponent(project) : '';

  async function refreshSandboxEvents() {
    const after = events.at(-1)?.seq || 0;
    try {
      const journal = await request(`/runs/${id}/journal` + scope + (scope ? '&' : '?') + 'after=' + after);
      if (currentId.current !== id) return;
      setEvents(previous => [...previous, ...entries(journal).filter(event => event.seq > (previous.at(-1)?.seq || 0))]);
    } catch (error) { if (currentId.current === id) setNotice(error.message); }
  }

  useLayoutEffect(() => {
    const panel = scrollPanel.current;
    const turn = lastTurn.current;
    if (!panel || !turn) return;
    if (getComputedStyle(panel).overflowY === 'visible') {
      turn.scrollIntoView({ block: 'start', behavior: 'instant' });
      return;
    }
    const previous = turn.getBoundingClientRect().top - panel.getBoundingClientRect().top;
    panel.scrollTop += previous - (runHeader.current?.offsetHeight || 0) - 9;
  }, [run?.id, earlier]);

  useEffect(() => {
    callbacks.current.onFollowUps?.(settled ? followUpTexts(followUps) : []);
  }, [id, settled, followUps]);
  useEffect(() => () => callbacks.current.onFollowUps?.([]), []);

  useEffect(() => {
    let disposed = false;
    let source;
    let requested = 0;
    setRun(null); setEvents([]); setNotice(''); setReason(''); setEarlier([]); setBusy(false);
    const load = async () => {
      const snapshot = ++requested;
      const loaded = await request(`/runs/${id}` + scope);
      if (!disposed && snapshot === requested) {
        setRun(loaded);
        callbacks.current.onTurnStatus?.(loaded.status);
        callbacks.current.onThread?.(loaded.threadId || loaded.id);
      }
      return loaded;
    };
    async function loadPrevious(parent) {
      const turns = [];
      const seen = new Set([id]);
      while (parent && turns.length < 12 && !disposed && !seen.has(parent)) {
        seen.add(parent);
        const previous = await request(`/runs/${parent}` + scope).catch(() => null);
        if (!previous) break;
        turns.unshift(previous);
        parent = previous.parentRunId;
      }
      if (!disposed) setEarlier(turns);
    }
    (async () => {
      try {
        const [loaded, journal] = await Promise.all([load(), request(`/runs/${id}/journal` + scope + (scope ? '&' : '?') + 'limit=1000')]);
        if (disposed) return;
        const rows = entries(journal);
        setEvents(rows);
        if (loaded.parentRunId) void loadPrevious(loaded.parentRunId);
        if (terminal.includes(loaded.status) && rows.some(event => event.type === `run.${loaded.status}`)) return;
        const after = Math.max(0, ...rows.map(event => Number(event.seq || 0)));
        source = new EventSource(`/api/v1/runs/${id}/events` + scope + (scope ? '&' : '?') + 'after=' + after);
        for (const type of Object.keys(eventNames)) source.addEventListener(type, async message => {
          if (disposed) return;
          let event;
          try { event = JSON.parse(message.data); } catch { return; }
          if (event.runId && event.runId !== id) return;
          setEvents(previous => previous.some(item => item.seq === event.seq) ? previous : [...previous, event]);
          if (type.startsWith('run.') || type.startsWith('approval.')) {
            await load().catch(failure => { if (!disposed) setNotice(failure.message); });
            if (!disposed) callbacks.current.onStateChange?.();
          }
          if (terminal.some(status => type === `run.${status}`)) source?.close();
        });
      } catch (failure) { if (!disposed) setNotice(failure.message); }
    })();
    return () => { disposed = true; source?.close(); };
  }, [id, project, restart]);

  async function command(action, body) {
    setBusy(true); setNotice('');
    try {
      if (action === 'retry') {
        await request('/projects/' + project + '/workflow-runs/' + id + '/retry', { method: 'POST' });
        setRestart(value => value + 1);
      } else {
        await request(`/runs/${id}/${action}` + scope, { method: 'POST', body });
      }
      const updated = await request(`/runs/${id}` + scope);
      if (currentId.current === id) {
        setRun(updated);
        callbacks.current.onTurnStatus?.(updated.status);
        callbacks.current.onStateChange?.();
      }
    } catch (failure) { if (currentId.current === id) setNotice(failure.message); }
    finally { if (currentId.current === id) setBusy(false); }
  }

  const attemptEvents = run ? currentAttempt(events, run) : [];
  const initialIntent = events.find(event => event.type === 'intent.recognized');
  const traceEvents = initialIntent && !attemptEvents.includes(initialIntent) ? [initialIntent, ...attemptEvents] : attemptEvents;
  const skill = events.findLast(event => event.type === 'skill.loaded')?.data;
  const intent = events.findLast(event => event.type === 'intent.recognized')?.data;
  const modelMessage = attemptEvents.findLast(event => event.type === 'run.message' && event.data?.role === 'assistant')?.data?.text;
  const lastModelTurn = attemptEvents.findLastIndex(event => event.type === 'model.turn');
  const streamed = attemptEvents.slice(lastModelTurn + 1).filter(event => event.type === 'model.delta')
    .map(event => event.data?.text).filter(text => typeof text === 'string').join('');
  const answer = modelMessage || run?.result?.message || run?.error || streamed;
  const mode = attemptEvents.findLast(event => event.type === 'agent.mode')?.data;
  const work = run?.kind === 'workflow';
  const linked = events.filter(event => ['workflow.linked', 'specialist.linked'].includes(event.type)
    && event.data?.runId).filter((event, index, all) => all.findIndex(item => item.data.runId === event.data.runId) === index);

  return <div className="page-stack run-page" ref={scrollPanel}>
    <div className="conversation-header" ref={runHeader}>
      <Button className="button plain small" onClick={onBack}><ArrowLeft size={16}/>任务记录</Button>
      <h1>{work ? '工作流运行' : '对话'}</h1>
      {run && <>
        <Status value={run.status} needsInput={run.result?.needsInput}/>
        {work && <><span className="skill-tag">{run.inputs.workflowName} · v{run.inputs.workflowVersion}</span>
          {run.inputs.workflowId && <Button size="sm" onClick={() => onOpenWorkflow(run.inputs.workflowId, run.id)}><Workflow size={15}/>查看运行画布</Button>}</>}
        {!work && reasoningModes[run.reasoningMode] && <span className="skill-tag">{reasoningModes[run.reasoningMode]}
          {mode && mode.requested !== mode.effective ? ' → ' + (reasoningModes[mode.effective] || mode.effective) : ''}
          {mode?.team ? ' · 团队' : ''}</span>}
        {!settled && <Button className="button small" disabled={busy} onClick={() => command('cancel')}><Square size={13}/>取消任务</Button>}
        {work && run.status === 'failed' && <Button className="button small" disabled={busy} onClick={() => command('retry')}>重试未完成节点</Button>}
      </>}
    </div>
    {run && earlier.map(turn => <div className="conversation-turn past" key={turn.id}>
      <div className="message-row user-message"><div><strong>你</strong><p>{turn.prompt}</p></div><span className="message-avatar"><UserRound size={17}/></span></div>
      <div className="message-row assistant-message"><span className="message-avatar"><Bot size={18}/></span><div className="run-assistant-reply">
        <div className="run-reply-heading"><strong>审计智能体</strong><Status value={turn.status} needsInput={turn.result?.needsInput}/></div>
        <CreationAsset run={turn}/><AuditReply run={turn} text={turn.result?.message || turn.error || replyPlaceholder(turn.status)} sources={safeWebSources(turn.result?.webSources)}/>
        {turn.result && [turn.result.webSources, turn.result.evidence, turn.result.artifacts, turn.result.toolMessages,
          Object.values(turn.result.sections || {}), Object.values(turn.result.summary || {})].some(items => items?.length > 0)
          && <details className="run-disclosure past-result">
          <summary>查看本轮证据与交付<ChevronDown className="run-disclosure-chevron" size={15} aria-hidden="true"/></summary>
          <WebSources items={turn.result.webSources} runId={turn.id}/><Results run={turn} onEvidence={onEvidence}/>
        </details>}
      </div></div>
    </div>)}
    {run && <div className="conversation-turn current-turn" ref={lastTurn}>
      <div className="message-row user-message"><div><strong>你</strong><p>{run.prompt}</p></div><span className="message-avatar"><UserRound size={17}/></span></div>
      <div className="message-row assistant-message">
        <span className="message-avatar"><Bot size={18}/></span>
        <div className="run-assistant-reply">
          <div className="run-reply-heading"><strong>审计智能体</strong>{(skill || run.skillId) && <span className="skill-tag">
            <ShieldCheck size={14} aria-hidden="true"/>Skill · {skill?.name || titleByKind[run.kind] || run.skillId}
            {run.skillVersion ? ` ${run.skillVersion}` : ''}</span>}</div>
          <ExecutionTrace events={traceEvents} intent={intent} status={run.status} mode={mode}/>
          {run.result?.requiredInputs?.length > 0 && <section className="audit-clarification" aria-label="待补资料">
            <span><MessageCircleQuestion size={16} aria-hidden="true"/>需要补充资料</span>
            <ul>{run.result.requiredInputs.map((item, index) => <li key={item.key || index}>{item.label || item.key}</li>)}</ul>
          </section>}
          <CreationAsset run={run}/><AuditReply key={run.id} run={run} text={answer || replyPlaceholder(run.status)}
            sources={safeWebSources(run.result?.webSources)} settled={settled} streaming={Boolean(streamed) && !settled}
            onSandboxComplete={refreshSandboxEvents}/>
          {settled && answer && onUseReply && <div className="resource-actions">
            <button type="button" className="button small plain" onClick={()=>onUseReply('tts',answer)}>朗读这条回复</button>
            <button type="button" className="button small plain" onClick={()=>onUseReply('image',answer)}>用回复生成图片</button>
          </div>}
          <RunUsage events={attemptEvents} status={run.status}/>
          {linked.map(event => <button key={event.seq} className="button small" onClick={() => onOpenRun?.(event.data.runId)}>
            {event.data.name}{event.data.version ? ' · v' + event.data.version : ''} · 查看运行</button>)}
          <WebSources items={run.result?.webSources} runId={run.id}/>
        </div>
      </div>
    </div>}
    {notice && <div className="banner error-banner" role="alert"><CircleAlert size={18}/>{notice}</div>}
    {!run && !notice && <div className="empty-state compact" role="status"><LoaderCircle className="spinner" size={20}/>正在加载对话</div>}
    {run?.status === 'waiting_approval' && <section className="panel report-panel approval-panel"><div className="section-head"><h2><ShieldCheck size={20}/> 审计执行确认</h2></div>
      <p>{work ? '复核节点 ' + run.approval?.nodeId + ' 及本次冻结的资料。' : '确认本次工具调用与所选资料后继续。'}</p>
      {run.approval?.expiresAt && <p>复核有效至 {dateLabel(run.approval.expiresAt)}</p>}
      {work && <ul>{Object.values(run.inputVersions || {}).map(file => <li key={file.versionId}><a href={downloadPath(project, file.fileId, file.versionId)}>{file.path}</a></li>)}</ul>}
      <label>确认说明<input value={reason} onChange={event => setReason(event.target.value)} placeholder="可选"/></label>
      <div className="dialog-actions"><Button className="button" disabled={busy} onClick={() => command('decision', { approve: false, reason, requestHash: run.approval?.requestHash })}>退回</Button>
        <Button className="button primary" disabled={busy} onClick={() => command('decision', { approve: true, reason, requestHash: run.approval?.requestHash })}><Check size={16}/>确认执行</Button></div></section>}
    {run && <><Results run={run} onEvidence={onEvidence}/><RunHistory events={events}/></>}
  </div>;
}

function CreationAsset({run}){
 const {mediaFile,temporaryUrl,creation}=run.result||{};
 if(!mediaFile&&!temporaryUrl)return null;
 const href=mediaFile?downloadPath(run.projectId,mediaFile.id,mediaFile.versionId):temporaryUrl;
 const src=mediaFile?href+'&inline=true':href;
 return <div className="media-answer">
   {creation==='image'?<img src={src} alt="AI 生成图片"/>:<audio controls preload="none" src={src}/>}
   <a href={href} target="_blank" rel="noreferrer">{mediaFile?'下载作品':'未能归档，请及时保存临时文件'}</a>
 </div>;
}

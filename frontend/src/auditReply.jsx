import React, { createContext, useContext, useState } from 'react';
import DOMPurify from 'dompurify';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { Braces, Check, Code2, Copy, Download, FileText, Play, X } from 'lucide-react';
import { request } from './api';
import { Button, DialogPanel, DialogTitle, Tabs, TabsList, TabsTrigger } from './ui';

const fence = String.fromCharCode(96).repeat(3);
const markdownTables = [remarkGfm];
const ReplyContext = createContext(null);
const scriptRuntimes = { python: 'python', py: 'python', javascript: 'node', js: 'node', node: 'node' };
const htmlTags = ['article', 'section', 'div', 'span', 'p', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'ul', 'ol', 'li', 'dl', 'dt', 'dd',
  'strong', 'em', 'b', 'i', 'blockquote', 'br', 'hr', 'pre', 'code', 'table', 'caption', 'thead', 'tbody', 'tfoot', 'tr', 'th', 'td'];
const exportStyles = 'body{font:15px/1.75 system-ui,sans-serif;color:#1c2738;margin:2rem auto;padding:0 1rem;max-width:1000px}h1,h2,h3{line-height:1.35}table{border-collapse:collapse;min-width:50%}th,td{border:1px solid #d9dfe7;padding:.55rem .75rem;text-align:left}th,pre{background:#f1f4f8}pre{padding:1rem;overflow:auto;border-radius:8px}code{font-family:Consolas,monospace}blockquote{border-left:3px solid #395a89;margin-left:0;padding-left:1rem}a{color:#244d97}.table-scroll{overflow:auto}';

function parsedJson(text) {
  let value = text?.trim() || '';
  if (value.startsWith(fence + 'json\n') && value.endsWith('\n' + fence)) {
    value = value.slice(fence.length + 5, -(fence.length + 1)).trim();
  }
  if (!value.startsWith('{') && !value.startsWith('[')) return undefined;
  try { return JSON.parse(value); } catch { return undefined; }
}

function download(text, type, filename) {
  const url = URL.createObjectURL(new Blob([text], { type }));
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = filename;
  anchor.click();
  setTimeout(() => URL.revokeObjectURL(url), 1500);
}

export function CodeBlock({ value, language, run, onSandboxComplete }) {
  const [copied, setCopied] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const [execution, setExecution] = useState(null);
  const [executing, setExecuting] = useState(false);
  const runtime = scriptRuntimes[language?.toLowerCase()];
  async function execute() {
    setConfirm(false);
    setExecuting(true);
    setExecution(null);
    try {
      const result = await request('/projects/' + run.projectId + '/runs/' + run.id + '/sandbox', {
        method: 'POST', body: { runtime, code: value },
      });
      setExecution(result);
      onSandboxComplete?.();
    } catch (error) { setExecution({ error: error.message }); }
    finally { setExecuting(false); }
  }
  const words = language === 'json'
    ? value.split(/("(?:\\.|[^"\\])*"(?=\s*:)|"(?:\\.|[^"\\])*"|\b(?:true|false|null)\b|-?\d+(?:\.\d+)?(?:e[+-]?\d+)?)/gi)
    : [value];
  return <div className="audit-code">
    <div className="audit-code-bar"><Code2 size={15} aria-hidden="true"/><span>{language || '文本'}</span>
      <Button type="button" variant="ghost" size="sm" className="ml-auto" onClick={async () => {
        try { await navigator.clipboard.writeText(value); setCopied(true); }
        catch { setCopied(false); }
      }}>{copied ? <Check size={14}/> : <Copy size={14}/>} {copied ? '已复制' : '复制'}</Button>
      {run && runtime && <Button type="button" size="sm" onClick={() => setConfirm(true)} disabled={executing}>
        <Play size={14} aria-hidden="true"/>{executing ? '沙箱运行中' : '在沙箱运行'}</Button>}
    </div>
    <pre tabIndex={0} aria-label={language === 'json' ? 'JSON 数据' : '代码内容'}><code>{words.map((word, i) => i % 2
      ? <span key={i} className={word.startsWith('"') ? 'audit-json-string' : 'audit-json-value'}>{word}</span> : word)}</code></pre>
    {execution && <div className="sandbox-result" aria-label="沙箱执行结果" aria-live="polite">
      <strong>{execution.error ? '执行失败' : '沙箱执行结果'}</strong>
      {execution.stdout && <pre>{execution.stdout}</pre>}
      {execution.result != null && <CodeBlock value={JSON.stringify(execution.result, null, 2)} language="json"/>}
      {execution.error && <p role="alert">{execution.error}</p>}
      {!execution.error && !execution.stdout && execution.result == null && <p>脚本执行完成，未打印输出。</p>}
    </div>}
    {confirm && <DialogPanel close={() => setConfirm(false)} className="dialog" descriptionId="sandbox-confirm-hint">
      <header><DialogTitle>运行代码</DialogTitle><button type="button" className="icon-button" aria-label="关闭" onClick={() => setConfirm(false)}><X size={18}/></button></header>
      <p id="sandbox-confirm-hint">将在本地隔离容器中运行此代码块。沙箱没有网络，也不会挂载工作区文件。</p>
      <div className="dialog-actions"><Button onClick={() => setConfirm(false)}>取消</Button>
        <Button variant="default" onClick={execute}>确认运行</Button></div>
    </DialogPanel>}
  </div>;
}

function cite(runId, sourceCount) {
  return () => tree => {
    function visit(node) {
      if (!node.children || ['link', 'linkReference', 'code', 'inlineCode'].includes(node.type)) return;
      node.children = node.children.flatMap(child => {
        if (child.type !== 'text') { visit(child); return child; }
        return child.value.split(/(\[\d{1,2}\])/).map(value => {
          const number = /^\[(\d{1,2})\]$/.exec(value)?.[1];
          if (number && +number >= 1 && +number <= sourceCount) {
            return { type: 'link', url: '#source-' + runId + '-' + Number(number), children: [{ type: 'text', value }] };
          }
          return { type: 'text', value };
        });
      });
    }
    visit(tree);
  };
}

const regularComponents = {
  table: ({ node, ...props }) => <div className="table-scroll" tabIndex={0} role="region" aria-label="回复表格"><table {...props}/></div>,
  img: ({ alt }) => alt ? <span>{alt}</span> : null,
  a: ({ node, href, ...props }) => <a href={href} target={href?.startsWith('#') ? undefined : '_blank'} rel="noopener noreferrer" {...props}/>,
};
function htmlReport(value) {
  return DOMPurify.sanitize(value, { ALLOWED_TAGS: htmlTags, ALLOWED_ATTR: ['colspan', 'rowspan', 'scope'],
    ALLOW_DATA_ATTR: false, ALLOW_ARIA_ATTR: false });
}

function MarkdownCode({ children, exporting = false }) {
    const context = useContext(ReplyContext);
    const code = React.Children.toArray(children)[0];
    if (!React.isValidElement(code)) return <pre>{children}</pre>;
    const value = String(code.props.children || '').replace(/\n$/, '');
    const language = code.props.className?.match(/language-([\w-]+)/)?.[1];
    if (language === 'html') {
      const content = htmlReport(value);
      if (content.trim()) return <div className="audit-html" aria-label="HTML 预览">
        <div dangerouslySetInnerHTML={{ __html: content }}/>
        {!exporting && <details><summary>查看 HTML 源码</summary><CodeBlock value={value} language="html"/></details>}
      </div>;
    }
    return exporting ? <pre>{children}</pre> : <CodeBlock value={value} language={language}
      run={context?.run?.status === 'completed' ? context.run : undefined} onSandboxComplete={context?.onSandboxComplete}/>;
}

function markTaskItems() {
  return tree => {
    let index = 0;
    const text = node => node.type === 'text' ? node.value : (node.children || []).map(text).join('');
    function visit(node, item) {
      if (node.tagName === 'li') item = node;
      if (node.tagName === 'input' && node.properties.type === 'checkbox' && item) {
        node.properties.dataTaskIndex = index++;
        node.properties.ariaLabel = text(item).trim().split('\n')[0];
      }
      node.children?.forEach(child => visit(child, item));
    }
    visit(tree);
  };
}

function TaskCheckbox({ node, checked, ...props }) {
  const run = useContext(ReplyContext)?.run;
  const label = props['aria-label'];
  const key = 'shenji.reply.check.' + run?.id + '.' + props['data-task-index'];
  const [marked, setMarked] = useState(() => {
    if (!run) return Boolean(checked);
    try { return JSON.parse(localStorage.getItem(key)) ?? Boolean(checked); }
    catch { return Boolean(checked); }
  });
  return <input type="checkbox" aria-label={label || '核查项'} checked={marked} disabled={!run}
    onChange={event => {
      setMarked(event.target.checked);
      try { localStorage.setItem(key, JSON.stringify(event.target.checked)); } catch { /* The current page retains the selection. */ }
    }}/>;
}

const screenComponents = { ...regularComponents, pre: MarkdownCode, input: TaskCheckbox };
const exportComponents = { ...regularComponents, pre: props => <MarkdownCode {...props} exporting/> };

function Markdown({ text, sourceCount = 0, runId, run, exporting = false, onSandboxComplete }) {
  const remarkPlugins = sourceCount ? [remarkGfm, cite(runId, sourceCount)] : markdownTables;
  const content = /^\s*<(?:!doctype html|html|article|section)\b/i.test(text) ? fence + 'html\n' + text + '\n' + fence : text;
  return <ReplyContext.Provider value={{ run, onSandboxComplete }}>
    <div className="audit-markdown"><ReactMarkdown skipHtml remarkPlugins={remarkPlugins}
      rehypePlugins={exporting ? undefined : [markTaskItems]} components={exporting ? exportComponents : screenComponents}>{content}</ReactMarkdown></div>
  </ReplyContext.Provider>;
}

const escapeCell = value => (typeof value === 'object' && value !== null ? JSON.stringify(value) : String(value ?? '—'))
  .replaceAll('\\', '\\\\').replaceAll('|', '\\|').replace(/\r?\n/g, ' ');
const row = values => '| ' + values.map(escapeCell).join(' | ') + ' |';

function exportedMarkdown(run, answer, sources) {
  const result = run.result || {};
  const report = result.verdict || result.report || result;
  const parts = ['# 审计工作台 · ' + (run.inputs?.workflowName || '回复'), '运行标识 ' + run.id, answer];
  if (Object.keys(report.summary || {}).length > 0) {
    parts.push('## 核查摘要', [row(['项目', '值']), '| --- | --- |',
      ...Object.entries(report.summary).map(entry => row(entry))].join('\n'));
  }
  const sections = Array.isArray(report.sections)
    ? report.sections.map(section => [section.title || section.name || '明细', section.rows || section.records])
    : Object.entries(report.sections || {});
  for (const [title, records] of sections) {
    if (!Array.isArray(records) || !records.length) continue;
    const columns = [...new Set(records.flatMap(record => Object.keys(record || {})))];
    if (!columns.length) continue;
    parts.push('## ' + title, [row(columns), row(columns.map(() => '---')),
      ...records.map(record => row(columns.map(key => record?.[key])))].join('\n'));
  }
  if (result.output != null) parts.push('## 工作流输出', fence + 'json\n' + JSON.stringify(result.output, null, 2) + '\n' + fence);
  if (sources.length) parts.push('## 联网来源', sources.map(({ url }, index) => (index + 1) + '. <' + url.href + '>').join('\n'));
  if (result.artifacts?.length) parts.push('## 关联交付物', result.artifacts.map(item =>
    '- ' + (item.fileName || item.name || item.path || item.format || '')).join('\n'));
  return parts.filter(Boolean).join('\n\n') + '\n';
}

export function AuditReply({ run, text, sources = [], settled = true, streaming = false, onSandboxComplete }) {
  const direct = parsedJson(text);
  const showExport = settled && Boolean(run.result || run.error);
  const structured = { runId: run.id, projectId: run.projectId, status: run.status, kind: run.kind,
    reply: direct ?? text, result: run.result || null };
  const filename = 'audit-' + run.id;
  async function save(format) {
    if (format === 'json') {
      download(JSON.stringify(structured, null, 2), 'application/json;charset=utf-8', filename + '.json');
      return;
    }
    const markdown = exportedMarkdown(run, direct === undefined ? text : fence + 'json\n' + JSON.stringify(direct, null, 2) + '\n' + fence, sources);
    if (format === 'md') {
      download(markdown, 'text/markdown;charset=utf-8', filename + '.md');
      return;
    }
    const { renderToStaticMarkup } = await import('react-dom/server');
    const body = renderToStaticMarkup(<Markdown exporting text={markdown}/>);
    const html = '<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><meta http-equiv="Content-Security-Policy" content="default-src \'none\'; style-src \'unsafe-inline\'; base-uri \'none\'"><title>审计工作台 · 回复</title><style>'
      + exportStyles + '</style></head><body>' + body + '</body></html>';
    download(html, 'text/html;charset=utf-8', filename + '.html');
  }
  const answer = direct === undefined ? <Markdown text={text} runId={run.id} run={settled ? run : null}
    sourceCount={sources.length} onSandboxComplete={onSandboxComplete}/>
    : <CodeBlock value={JSON.stringify(direct, null, 2)} language="json"/>;
  if (!showExport) return <div>{answer}{streaming && <span className="audit-stream-cursor" aria-hidden="true"/>}</div>;
  return <Tabs.Root defaultValue="preview" className="audit-response">
    <div className="audit-response-toolbar">
      <TabsList aria-label="回复格式"><TabsTrigger value="preview"><FileText size={15}/>正文</TabsTrigger>
        <TabsTrigger value="json"><Braces size={15}/>JSON</TabsTrigger></TabsList>
      <div className="flex flex-wrap items-center gap-1.5" aria-label="下载本轮回复">
        {['html', 'md', 'json'].map(format => <Button key={format} type="button" size="sm" variant="ghost"
          onClick={() => save(format)}><Download size={14} aria-hidden="true"/>下载 {format.toUpperCase()}</Button>)}
      </div>
    </div>
    <Tabs.Content value="preview">{answer}</Tabs.Content>
    <Tabs.Content value="json"><CodeBlock value={JSON.stringify(structured, null, 2)} language="json"/></Tabs.Content>
  </Tabs.Root>;
}

import React, { useEffect, useRef, useState } from 'react';
import { Button } from "./ui";
import { ArrowDownToLine, ChevronRight, ExternalLink, FileText, Folder, FolderOpen, FolderPlus, GitCompareArrows, History, Pencil, Quote, Save, Upload, X } from 'lucide-react';
import { downloadPath, entries, request, uploadFile, workspacePath } from './api';

function FileTree({ files, selected, onSelect }) {
  const [open, setOpen] = useState({});
  const known = new Set(files.filter(entry => entry.directory).map(entry => entry.path));
  const sorted = [...files].sort((a, b) => a.path.localeCompare(b.path, 'zh-CN'));
  return <div className="file-tree">{sorted.filter(entry => !entry.path.split('/').slice(0, -1).some((_, index, components) => {
    const parent = components.slice(0, index + 1).join('/');
    return known.has(parent) && open[parent] === false;
  })).map(entry => {
    const expanded = open[entry.path] !== false;
    const Icon = entry.directory ? expanded ? FolderOpen : Folder : FileText;
    return <button key={entry.id} className={`tree-item ${selected?.id === entry.id ? 'selected' : ''}`} style={{ paddingLeft: `${12 + (entry.path.split('/').length - 1) * 14}px` }} onClick={() => entry.directory ? setOpen(state => ({ ...state, [entry.path]: !expanded })) : onSelect(entry)} title={entry.path}>
      {entry.directory && <ChevronRight className={expanded ? 'chevron-open' : ''} size={13}/>}<Icon size={16}/><span>{entry.name || entry.path.split('/').at(-1)}</span>
    </button>;
  })}</div>;
}

export function Workspace({ project, revision = 0, compact = false, onExpand, onQuote, evidence }) {
  const [files, setFiles] = useState([]);
  const [selected, setSelected] = useState(null);
  const [preview, setPreview] = useState(null);
  const [draft, setDraft] = useState('');
  const [history, setHistory] = useState([]);
  const [diff, setDiff] = useState(null);
  const [notice, setNotice] = useState('');
  const [showHistory, setShowHistory] = useState(false);
  const [showFolder, setShowFolder] = useState(false);
  const [folderName, setFolderName] = useState('');
  const [busy, setBusy] = useState(false);
  const [paragraphIndex, setParagraphIndex] = useState(null);
  const [paragraphDraft, setParagraphDraft] = useState('');
  const [sheetIndex, setSheetIndex] = useState(0);
  const input = useRef(null);
  const folderInput = useRef(null);
  const previewRequest = useRef(0);
  const panel = useRef(null);
  const base = workspacePath(project);
  const dirty = Boolean(preview?.editable && draft !== (preview.text || ''));
  const matchingEvidence = evidence?.file && evidence.file.fileId === selected?.id && evidence.file.versionId === preview?.versionId ? evidence : null;
  const evidenceRow = matchingEvidence?.row;

  async function refresh() {
    if (!project) return;
    const value = entries(await request(`${base}/tree`));
    setFiles(value);
    return value;
  }

  useEffect(() => {
    ++previewRequest.current;
    setFiles([]); setSelected(null); setPreview(null); setDiff(null); setShowHistory(false); setNotice('');
  }, [project]);
  useEffect(() => { refresh().catch(failure => setNotice(failure.message)); }, [project, revision]);
  useEffect(() => {
    if (evidence?.file?.fileId && project) {
      select({ ...evidence.file, id: evidence.file.fileId }, evidence.file.versionId, evidence.sheet);
      panel.current?.scrollIntoView({ block: 'nearest' });
    }
  }, [evidence, project]);

  async function select(entry, version = '', sheet = '') {
    const current = ++previewRequest.current;
    setSelected(entry); setPreview(null); setDiff(null); setNotice(''); setParagraphIndex(null); setSheetIndex(0);
    try {
      const value = await request(`${base}/files/${entry.id}/preview${version ? `?versionId=${encodeURIComponent(version)}` : ''}`);
      if (current !== previewRequest.current) return;
      setPreview(value); setDraft(value.text || '');
      if (sheet) setSheetIndex(Math.max(0, (value.sheets || []).findIndex(item => item.name === sheet)));
    } catch (failure) { if (current === previewRequest.current) setNotice(failure.message); }
  }

  async function upload(event) {
    const incoming = Array.from(event.target.files || []);
    event.target.value = '';
    if (!incoming.length || !project) return;
    setBusy(true); setNotice('');
    const errors = [];
    let count = 0;
    try {
      for (const file of incoming) {
        try { await uploadFile(project, file, file.webkitRelativePath || file.name); count++; }
        catch (failure) { errors.push(`${file.name}：${failure.message}`); }
      }
      await refresh();
      setNotice([count ? `已导入 ${count} 个文件。` : '', ...errors].filter(Boolean).join(' '));
    } catch (failure) { setNotice(failure.message); }
    finally { setBusy(false); }
  }

  async function createFolder(event) {
    event.preventDefault();
    if (!project || !folderName.trim()) return;
    setBusy(true);
    try {
      await request(`${base}/folders`, { method: 'POST', body: { path: folderName.trim() } });
      await refresh(); setFolderName(''); setShowFolder(false); setNotice('目录已创建。');
    } catch (failure) { setNotice(failure.message); }
    finally { setBusy(false); }
  }

  async function save() {
    setBusy(true); setNotice('');
    try {
      const saved = await request(`${base}/files/${selected.id}/content`, { method: 'PUT', body: { text: draft, baseVersionId: preview.versionId } });
      await refresh(); await select(saved?.id ? saved : selected); setNotice('修改已保存为新版本。');
      if (showHistory) await loadHistory(selected);
    } catch (failure) { setNotice(failure.status === 409 || failure.status === 412 ? '文件版本已更新，当前草稿仍保留。请查看版本历史后重新提交。' : failure.message); }
    finally { setBusy(false); }
  }

  async function loadHistory(file = selected) {
    try { setHistory(entries(await request(`${base}/files/${file.id}/versions`))); setShowHistory(true); }
    catch (failure) { setNotice(failure.message); }
  }

  async function loadDiff(oldVersion) {
    setNotice('');
    try { setDiff(await request(`${base}/files/${selected.id}/diff?fromVersionId=${encodeURIComponent(oldVersion)}&toVersionId=${encodeURIComponent(preview.versionId)}`)); }
    catch (failure) { setNotice(failure.message); }
  }

  async function saveParagraph() {
    setBusy(true); setNotice('');
    try {
      const saved = await request(`${base}/files/${selected.id}/paragraph`, { method: 'PUT', body: { baseVersionId: preview.versionId, index: paragraphIndex, text: paragraphDraft } });
      await refresh(); await select(saved?.id ? saved : selected); setNotice('段落已保存为新的 Word 版本。');
      if (showHistory) await loadHistory(selected);
    } catch (failure) { setNotice(failure.message); }
    finally { setBusy(false); }
  }

  const sheet = preview?.sheets?.[sheetIndex];
  const evidenceUrl = matchingEvidence ? downloadPath(project, selected.id, preview.versionId) + '&inline=true' : '';

  return <section ref={panel} className={`panel workspace-panel ${compact ? 'workspace-compact' : ''}`} aria-label="项目工作区">
    <header className="workspace-head"><div><FolderOpen size={19}/><h2>工作区</h2></div>{compact && <button className="icon-button" title="打开完整工作区" aria-label="打开完整工作区" onClick={onExpand}><ExternalLink size={16}/></button>}</header>
    <div className="workspace-tools"><input type="file" hidden multiple ref={input} onChange={upload}/><input type="file" hidden multiple webkitdirectory="" ref={folderInput} onChange={upload}/>
      <Button className="button small" disabled={!project || busy} onClick={() => input.current.click()}><Upload size={15}/>文件</Button><Button className="button small" disabled={!project || busy} onClick={() => folderInput.current.click()}><FolderOpen size={15}/>导入目录</Button><Button className="button small" title="新建目录" aria-label="新建目录" disabled={!project || busy} onClick={() => setShowFolder(value => !value)}><FolderPlus size={15}/>{!compact && '新建目录'}</Button>
    </div>
    {showFolder && <form className="folder-form" onSubmit={createFolder}><input aria-label="目录路径" value={folderName} onChange={event => setFolderName(event.target.value)} placeholder="例如：复核资料/附件" required/><Button className="button primary small" disabled={busy}>创建</Button></form>}
    {notice && <p className="inline-note workspace-note" role="status">{notice}</p>}
    <div className="workspace-content">
      <div className="workspace-tree">{files.length ? <FileTree files={files} selected={selected} onSelect={entry => { setShowHistory(false); select(entry); }}/> : <div className="empty-state workspace-empty"><Folder size={23}/><div><strong>工作区为空</strong><p>上传文件或含子目录的资料。</p></div></div>}</div>
      <div className="file-pane">{selected ? <>
        <div className="file-pane-header"><strong title={selected.path}>{selected.name || selected.path}</strong><div>
          <button className="icon-button" title="查看文件版本" aria-label="查看文件版本" onClick={() => showHistory ? setShowHistory(false) : loadHistory()}><History size={16}/></button>
          <a className="icon-button" title="下载文件" aria-label="下载文件" href={downloadPath(project, selected.id, preview?.versionId)} download><ArrowDownToLine size={17}/></a>
          {dirty && <Button className="button primary small" onClick={save} disabled={busy}><Save size={15}/> 保存</Button>}
        </div></div>
        {showHistory && <div className="version-list">{history.map(version => { const id = version.versionId || version.id; return <div key={id}><Button className="button plain small" onClick={() => select(selected, id)}>版本 {version.version ?? version.versionNumber ?? id?.slice(0, 6)}</Button>{id !== preview?.versionId && preview && <button className="icon-button" title="与当前预览对比" aria-label="与当前预览对比" onClick={() => loadDiff(id)}><GitCompareArrows size={15}/></button>}</div>; })}{!history.length && <p>暂无版本信息。</p>}</div>}
        {diff && <div className="diff-pane"><div><strong>{selected.path.toLowerCase().endsWith('.docx') ? 'Word 正文版本差异' : '版本差异'}</strong><button className="icon-button" aria-label="关闭差异" onClick={() => setDiff(null)}><X size={16}/></button></div>{diff.limited && <p className="inline-note">对比仅涵盖预览范围，请下载查看完整文件。</p>}{diff.lines?.length ? <pre>{diff.lines.map((line, index) => <span className={`diff-line ${line.type}`} key={index}>{line.type === 'add' ? '+ ' : line.type === 'remove' ? '− ' : '  '}{line.line}</span>)}</pre> : <pre>{diff.changed ? '请下载对应版本查看完整差异。' : '预览范围内的文字一致。'}</pre>}</div>}
        {evidenceRow && <p className="evidence-location">来源定位 · 第 {evidenceRow} 行</p>}
        {matchingEvidence && !evidenceRow && matchingEvidence.location && <p className="evidence-location">来源定位 · {matchingEvidence.location}</p>}
        {evidenceUrl && preview.mimeType === 'application/pdf' && <a className="button small" target="_blank" rel="noreferrer"
          href={evidenceUrl + '#page=' + Number(matchingEvidence.page || 1)}>打开原始 PDF · 第 {matchingEvidence.page || 1} 页</a>}
        {evidenceUrl && ['image/png', 'image/jpeg', 'image/gif', 'image/webp'].includes(preview.mimeType)
          && <img className="workspace-evidence-image" src={evidenceUrl} alt="源图像证据"/>}
        {preview?.editable && (evidenceRow ? <pre className="file-text source-preview">{String(preview.text || '').split(/\r?\n/).slice(Math.max(0, evidenceRow - 4), evidenceRow + 3).map((line, index) => {
          const number = Math.max(0, evidenceRow - 4) + index + 1;
          return <span className={number === evidenceRow ? 'evidence-highlight' : ''} key={number}>{number}  {line}</span>;
        })}</pre> : <textarea aria-label="文件内容" className="file-editor" value={draft} onChange={event => setDraft(event.target.value)} spellCheck={false}/>)}
        {preview?.paragraphs?.length > 0 && <div className="paragraphs">{preview.paragraphs.map(paragraph => <div key={paragraph.index} className="doc-paragraph">{paragraphIndex === paragraph.index ? <><textarea aria-label={`编辑段落 ${paragraph.index + 1}`} value={paragraphDraft} onChange={event => setParagraphDraft(event.target.value)}/><div className="dialog-actions"><Button className="button small" onClick={() => setParagraphIndex(null)}>取消</Button><Button className="button primary small" disabled={busy} onClick={saveParagraph}><Save size={14}/>保存段落</Button></div></> : <><p>{paragraph.text || '空段落'}</p><div className="paragraph-actions">{paragraph.editable && <Button className="button plain small" onClick={() => { setParagraphIndex(paragraph.index); setParagraphDraft(paragraph.text); }}><Pencil size={13}/>编辑</Button>}{onQuote && paragraph.text && <Button className="button plain small" onClick={() => onQuote({ path: selected.path, text: paragraph.text, location: `段落 ${paragraph.index + 1}` })}><Quote size={13}/>引用</Button>}</div></>}</div>)}</div>}
        {sheet && <div className="office-preview"><label>工作表<select value={sheetIndex} onChange={event => setSheetIndex(Number(event.target.value))}>{preview.sheets.map((item, index) => <option key={index} value={index}>{item.name}</option>)}</select></label><div className="table-scroll"><table><tbody>{sheet.rows.map((row, index) => <tr key={index} className={evidenceRow === index + 1 && (!evidence.sheet || evidence.sheet === sheet.name) ? 'evidence-highlight' : ''}><th scope="row">{index + 1}</th>{row.map((cell, cellIndex) => <td key={cellIndex}>{cell}</td>)}</tr>)}</tbody></table></div>{(sheet.truncated || evidenceRow > sheet.rows.length) && <p className="inline-note">预览只展示部分行，可下载完整原件。</p>}</div>}
        {preview && !preview.editable && !preview.paragraphs?.length && !sheet && (preview.text ? <pre className="file-text">{preview.text}</pre> : <div className="empty-state workspace-empty"><FileText size={22}/><div><strong>{preview.mimeType || '文件'}</strong><p>{preview.previewNotice || '可下载并在本机打开。'}</p></div></div>)}
      </> : !compact && <div className="empty-state workspace-empty"><FileText size={24}/><div><strong>选择要查看的文件</strong><p>文本文件可在线编辑并保存为新版本。</p></div></div>}</div>
    </div>
  </section>;
}

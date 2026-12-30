import React, { useEffect, useRef, useState } from 'react';
import { Button } from "./ui";
import { ArrowLeft, BookOpen, Database, FileText, Layers3, Plus, Search, Settings2, Trash2, Upload } from 'lucide-react';
import { downloadPath, entries, request, uploadFile } from './api';
import { Modal, dateLabel } from './main';
import './resource-workspaces.css';

const tabs = [['reader', '内容浏览', BookOpen], ['documents', '文档库', FileText], ['rag', 'RAG 知识库', Database], ['wiki', 'Wiki 知识库', BookOpen], ['search', '统一搜索', Search]];
const embeddingLabel = { indexed: '向量已索引', lexical_only: '关键词可检索', embedding_failed: '嵌入待重建' };
const strategies = {library:'跟随知识库',auto:'按文件类型自动选择',fixed:'固定字符数',paragraph:'按段落',heading:'按标题或条款',rows:'按行合并'};
function suggestedStrategy(path){
  if (/\.csv$/i.test(path)) return 'rows';
  if (/\.(md|markdown)$/i.test(path)) return 'heading';
  return /\.json$/i.test(path) ? 'fixed' : 'paragraph';
}
const splitHints = {
  library:'使用库内切片设置，优先在后半段的换行处切分。',
  fixed:'适合连续文本、JSON。按字符窗口分割，可能切开结构。',
  paragraph:'适合 Word、PDF 和 TXT。按提取文本的换行分段，超长段落再切分。',
  heading:'适合 Markdown 和制度文件。识别行首 # 标题及第几章、节、条。超长章节再切分。',
  rows:'适合 CSV。按换行合并多行，重叠仅保留完整行，超长单行会截分。'
};
const supported = /\.(?:txt|md|markdown|docx|pdf|html?|csv|json)$/i;

export default function KnowledgeWorkspace({ project, onAssetsChanged, settingsRevision }) {
  const base = '/projects/' + project + '/knowledge';
  const [libraries, setLibraries] = useState([]);
  const [documents, setDocuments] = useState([]);
  const [library, setLibrary] = useState(null);
  const [tab, setTab] = useState('documents');
  const [filter, setFilter] = useState('');
  const [indexStatus, setIndexStatus] = useState('');
  const [placement, setPlacement] = useState('');
  const [query, setQuery] = useState('');
  const [found, setFound] = useState(null);
  const [config, setConfig] = useState(null);
  const [dialog, setDialog] = useState(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [error, setError] = useState('');
  const [dragging, setDragging] = useState(false);
  const filePicker = useRef(null);
  const path = library ? base + '/libraries/' + library.id : '';

  async function updateList() {
    const data = entries(await request(base + '/libraries'));
    setLibraries(data);
    setLibrary(current => current ? data.find(item => item.id === current.id) || null : null);
  }

  async function updateDocuments(id) {
    setDocuments(entries(await request(base + '/libraries/' + id + '/documents')));
  }

  async function perform(operation, message = '') {
    setBusy(true); setError(''); setNotice('');
    try { await operation(); setNotice(message); }
    catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }

  useEffect(() => {
    perform(updateList);
  }, [base]);
  useEffect(() => {
    let active = true;
    request('/knowledge/settings').then(settings => { if (active) setConfig(settings); }).catch(() => {});
    return () => { active = false; };
  }, [settingsRevision]);

  function open(item) {
    setLibrary(item); setTab(item?.documentCount ? 'reader' : 'documents'); setDocuments([]); setFilter(''); setFound(null); setIndexStatus(''); setPlacement('');
    if (item) perform(() => updateDocuments(item.id));
    else { setError(''); setNotice(''); }
  }

  async function ingest(input) {
    const files = Array.from(input).filter(file => supported.test(file.name));
    if (!path || !files.length) { setError('请选择有可读文本的项目资料，例如 PDF、DOCX 或 Markdown。'); return; }
    await perform(async () => {
      const issues = [];
      const batch = crypto.randomUUID();
      for (const [index, file] of files.slice(0, 40).entries()) {
        try {
          const stored = await uploadFile(project, file, '知识库资料/' + batch + '/' + (file.webkitRelativePath || (index + 1) + '/' + file.name));
          await request(path + '/documents', { method: 'POST', body: { fileId: stored.id, versionId: stored.versionId } });
        } catch (failure) { issues.push(file.name + ' · ' + failure.message); }
      }
      await Promise.all([updateDocuments(library.id), updateList()]);
      onAssetsChanged?.();
      if (files.length > 40) issues.push('本次最多处理 40 份文档。');
      if (issues.length) throw new Error(issues.join('；'));
    }, '文档已导入并建立索引。');
  }

  function changePlacement(doc, field) {
    perform(async () => {
      const updated = await request(path + '/documents/' + doc.id + '/placement', { method: 'PUT', body: { [field]: !doc[field] } });
      setDocuments(current => current.map(item => item.id === doc.id ? updated : item));
    });
  }

  const shown = documents.filter(doc => (tab !== 'rag' || doc.rag) && (tab !== 'wiki' || doc.wiki)
    && (!indexStatus || doc.embeddingStatus === indexStatus)
    && (!placement || doc[placement])
    && doc.path.toLowerCase().includes(filter.toLowerCase().trim()));
  const stats = [['文档', documents.length], ['分块', documents.reduce((sum, doc) => sum + doc.chunkCount, 0)],
    ['加入 RAG', documents.filter(doc => doc.rag).length], ['加入 Wiki', documents.filter(doc => doc.wiki).length]];

  return <div className="resource-workspace page-stack">
    {!library ? <>
      <header className="resource-heading"><div className="page-heading"><span className="heading-icon"><BookOpen size={22} aria-hidden="true"/></span>
        <div><h1>知识库</h1><p>{config?.provider === 'none' ? '本地关键词检索' : '项目资料索引与检索'}</p></div></div>
        <div className="resource-actions">
          <Button className="button primary" onClick={() => setDialog({ type: 'library' })}><Plus size={17} aria-hidden="true"/>新建知识库</Button></div>
      </header>
      <div className="knowledge-library-grid">{libraries.map(item => <article className="panel knowledge-library" key={item.id}>
        <button className="knowledge-card-open" onClick={() => open(item)}><span className="heading-icon"><BookOpen size={20} aria-hidden="true"/></span>
          <span><strong>{item.name}</strong>{item.description && <small>{item.description}</small>}</span></button>
        <button className="icon-button" onClick={() => setDialog({ type: 'remove-library', item })} aria-label={'移除 ' + item.name}><Trash2 size={16} aria-hidden="true"/></button>
        <div className="knowledge-card-count"><Layers3 size={15} aria-hidden="true"/><span>{item.documentCount} 文档</span><span>{item.chunkCount} 分块</span></div>
      </article>)}</div>
      {!libraries.length && !busy && <div className="panel resource-empty"><BookOpen size={23} aria-hidden="true"/><p>新建知识库后可导入项目制度、法规和底稿资料。</p></div>}
    </> : <>
      <header className="resource-heading">
        <div className="resource-breadcrumb"><Button className="button plain small" onClick={() => open(null)}><ArrowLeft size={17} aria-hidden="true"/>知识库</Button>
          <span aria-hidden="true">/</span><h1>{library.name}</h1></div>
        <Button className="button small" onClick={() => setDialog({ type: 'library', item: library })}><Settings2 size={15} aria-hidden="true"/>知识库设置</Button>
      </header>
      <nav className="resource-tabs" aria-label="库内视图">{tabs.map(([id, label, Icon]) =>
        <button className={id === tab ? 'active' : ''} aria-pressed={id === tab} key={id} onClick={() => { setTab(id); setFilter(''); setPlacement(''); setIndexStatus(''); }}>
          <Icon size={16} aria-hidden="true"/>{label}</button>)}</nav>
      <dl className="knowledge-stats">{stats.map(([label, value]) => <div className="panel" key={label}><dt>{label}</dt><dd>{value}</dd></div>)}</dl>
      {tab === 'reader' ? <LibraryReader edit={item=>setDialog({type:'policy',item})} key={library.id} project={project} documents={documents} busy={busy} manage={() => setTab('documents')}/> : tab === 'search' ? <section className="panel resource-content">
        <form className="resource-filter" onSubmit={event => { event.preventDefault(); perform(async () => {
          setFound(await request(base + '/search', { method: 'POST', body: { libraryIds: [library.id], query, includeWiki: true } }));
        }); }}><label>搜索内容<input required maxLength={4000} value={query} onChange={event => setQuery(event.target.value)} placeholder="输入文号、主题或核查问题"/></label>
          <Button className="button primary" disabled={busy}><Search size={16} aria-hidden="true"/>检索</Button></form>
        {found?.notice && <p className="resource-note">{found.notice}</p>}
        {found && <ul className="m3-hits">{found.hits.length === 0 && <li>未找到匹配的资料片段。</li>}{found.hits.map(item =>
          <li key={item.documentId + '-' + item.position}><a href={downloadPath(project, item.fileId, item.versionId)}>{item.path}</a>
            <small>{item.locator}</small><p>{item.excerpt}</p></li>)}</ul>}
      </section> : <>
        <section className={'knowledge-import ' + (dragging ? 'dragging' : '')} onDragOver={event => {
          if (!busy) { event.preventDefault(); setDragging(true); }
        }} onDragLeave={() => setDragging(false)} onDrop={event => {
          event.preventDefault(); setDragging(false); if (!busy) ingest(event.dataTransfer.files);
        }}>
          <div className="resource-heading"><div className="resource-actions">
            <Button className="button primary" disabled={busy} onClick={() => filePicker.current.click()}><Upload size={16} aria-hidden="true"/>导入文档</Button>
            <Button className="button" disabled={busy} onClick={() => perform(async () => { setDialog({ type: 'workspace-import',
              files: entries(await request('/projects/' + project + '/workspace/tree')).filter(file => !file.directory && supported.test(file.name)) }); })}>从项目选择</Button>
            <span className="resource-note">也可拖入文件</span>
            <input ref={filePicker} type="file" multiple hidden onChange={event => { ingest(event.target.files); event.target.value = ''; }}/>
          </div><div className="resource-actions"><span className="resource-note">{library.chunkSize} 字/块 · 重叠 {library.chunkOverlap} 字</span>
            <Button className="button small" onClick={() => setDialog({ type: 'slicing' })}><Settings2 size={15} aria-hidden="true"/>切片设置</Button></div></div>
          <div className="resource-filter"><label>文档名称<input type="search" placeholder="搜索文档" value={filter} onChange={event => setFilter(event.target.value)}/></label>
            <label>索引状态<select value={indexStatus} onChange={event => setIndexStatus(event.target.value)}><option value="">全部状态</option>
              {Object.entries(embeddingLabel).map(([id, label]) => <option key={id} value={id}>{label}</option>)}</select></label>
            {tab === 'documents' && <label>归入范围<select value={placement} onChange={event => setPlacement(event.target.value)}>
              <option value="">全部文档</option><option value="rag">已加入 RAG</option><option value="wiki">已加入 Wiki</option></select></label>}</div>
        </section>
        <section className="resource-documents"><div className="section-head"><h2>{tab === 'wiki' ? 'Wiki 文档' : '文档列表'}</h2></div>
          {shown.length === 0 && <p className="resource-note">{tab === 'wiki' ? '在文档库中选择需要收录到 Wiki 的资料。' : '暂无符合条件的文档。'}</p>}
          {shown.map(item => <article className="panel resource-document" key={item.id}>
            <div className="resource-doc-title"><FileText size={18} aria-hidden="true"/><div><strong>{item.path.split('/').at(-1)}</strong>
              <small>{item.chunkCount} 分块 · {embeddingLabel[item.embeddingStatus]} · {dateLabel(item.createdAt)}</small></div></div>
            <div className="resource-actions"><label className="checkbox-row"><input type="checkbox" disabled={busy} checked={item.rag} onChange={() => changePlacement(item, 'rag')}/>RAG</label>
              <label className="checkbox-row"><input type="checkbox" disabled={busy} checked={item.wiki} onChange={() => changePlacement(item, 'wiki')}/>Wiki</label>
              <Button className="button small" onClick={() => perform(async () => {
                const preview = await request('/projects/' + project + '/workspace/files/' + item.fileId + '/preview?versionId=' + item.versionId);
                setDialog({ type: 'preview', item, preview });
              })}>查看</Button>
              <Button className="button small" disabled={busy} onClick={()=>setDialog({type:'policy',item})}>检索与分割</Button>
              <Button className="button small" disabled={busy} onClick={() => perform(async () => {
                await request(path + '/documents/' + item.id + '/reindex', { method: 'POST' });
                await Promise.all([updateDocuments(library.id), updateList()]);
              }, '已重建索引。')}>重建索引</Button>
              <Button className="button plain small" disabled={busy} onClick={() => setDialog({ type: 'remove-document', item })}>移除</Button></div>
          </article>)}
        </section>
      </>}
    </>}
    {busy && <p className="resource-note" role="status">正在处理资料…</p>}
    {notice && <p className="inline-note" role="status">{notice}</p>}
    {error && <p className="form-error" role="alert">{error}</p>}
    {dialog && <KnowledgeDialog globalK={config?.topK} view={dialog} library={library} project={project} close={() => setDialog(null)} submit={async value => {
      if (dialog.type === 'library') {
        const item = dialog.item;
        await request(base + '/libraries' + (item ? '/' + item.id : ''), { method: item ? 'PUT' : 'POST', body: value });
        await updateList();
      } else if (dialog.type === 'slicing') setLibrary(await request(path + '/slicing', { method: 'PUT', body: value }));
      else if (dialog.type === 'workspace-import') {
        const file = dialog.files.find(item => item.id === value.fileId);
        await request(path + '/documents', { method: 'POST', body: { fileId: file.id, versionId: file.versionId } });
        await Promise.all([updateDocuments(library.id), updateList()]);
      } else if (dialog.type === 'policy') {
        await request(path+'/documents/'+dialog.item.id+'/policy',{method:'PUT',body:value});
        await Promise.all([updateDocuments(library.id),updateList()]);
        setFound(null);setNotice('已保存文档设置，下次检索生效。');
      } else if (dialog.type === 'remove-library') {
        await request(base + '/libraries/' + dialog.item.id, { method: 'DELETE' });
        await updateList();
      } else if (dialog.type === 'remove-document') {
        await request(path + '/documents/' + dialog.item.id, { method: 'DELETE' });
        await Promise.all([updateDocuments(library.id), updateList()]);
      }
      onAssetsChanged?.();
      setDialog(null);
    }}/>}
  </div>;
}

function KnowledgeDialog({ globalK, view, library, project, close, submit }) {
  const titles = { policy:'文档检索与分割', library: view.item ? '知识库设置' : '新建知识库', slicing: '切片设置',
    'workspace-import': '选择项目文档', 'remove-library': '移除知识库', 'remove-document': '移除文档', preview: '源文档预览' };
  const [form, setForm] = useState(() =>
    view.type === 'policy' ? {...view.item.policy,size:view.item.policy.size??library.chunkSize,overlap:view.item.policy.overlap??library.chunkOverlap} :
    view.type === 'slicing' ? { size: library.chunkSize, overlap: library.chunkOverlap } :
      { name: view.item?.name || '', description: view.item?.description || '' });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const field = (key, value) => setForm(previous => ({ ...previous, [key]: value }));
  const policy=view.type==='policy';
  const rebuild=policy && (form.strategy!==view.item.policy.strategy ||
    (form.strategy!=='library' && (form.size!==view.item.policy.size || form.overlap!==view.item.policy.overlap)));
  const suggested=policy && suggestedStrategy(view.item.path);
  return <Modal title={titles[view.type]} close={()=>{if(!busy)close();}}>
    {view.type === 'preview' ? <div className="form-stack">
      <a href={downloadPath(project, view.item.fileId, view.item.versionId)}>{view.item.path}</a>
      <pre className="m3-preview">{view.preview.text || view.preview.notice}</pre>
    </div> : <form className="form-stack" onSubmit={async event => {
      event.preventDefault(); setBusy(true); setError('');
      try { await submit(form); } catch (failure) { setError(failure.message); } finally { setBusy(false); }
    }}>
      {view.type === 'library' && <><label>名称<input autoFocus required value={form.name} maxLength={100} onChange={event => field('name', event.target.value)}/></label>
        <label>说明<textarea rows={3} maxLength={1000} value={form.description} onChange={event => field('description', event.target.value)}/></label></>}
      {policy && <>
        <strong style={{overflowWrap:'anywhere'}}>{view.item.path.split('/').at(-1)} · 当前 {view.item.chunkCount} 块</strong>
        <div className="kb-parameters">
          <label>Top K · 最多片段数<input type="number" required min={1} max={20} value={form.topK} onChange={e=>field('topK',e.target.value===''?'':Number(e.target.value))}/></label>
          <label>Top P · 累计相关度<input type="number" required min={0.01} max={1} step={0.01} value={form.topP} onChange={e=>field('topP',e.target.value===''?'':Number(e.target.value))}/></label>
        </div>
        <p className="resource-note">先取本文得分最高的 K 块，再保留累计得分占比达到 P 的最少片段。1 表示不按占比筛选。合并各文档后默认最多返回 {globalK??'全局设置的'} 块。</p>
        <label>分割策略<select value={form.strategy} onChange={e=>field('strategy',e.target.value)}>
          {Object.entries(strategies).map(([id,label])=><option key={id} value={id}>{label}{id==='auto'?' · '+strategies[suggested]:''}</option>)}
        </select></label>
        <p className="resource-note">{splitHints[form.strategy==='auto'?suggested:form.strategy]}{form.strategy==='library' && ' 当前库默认 '+library.chunkSize+' 字，重叠 '+library.chunkOverlap+' 字。'}</p>
      </>}
      {(view.type === 'slicing'||(policy&&form.strategy!=='library')) && <><label>每块字符数<input required type="number" min={200} max={2000} value={form.size} onChange={event => field('size', Number(event.target.value))}/></label>
        <label>重叠字符数<input required type="number" min={0} max={Math.floor(form.size / 2) - 3} value={form.overlap} onChange={event => field('overlap', Number(event.target.value))}/></label>
        <p className="resource-note">{policy?'长度 200–2000 字，重叠只在同一分段内部生效。':'适用于新导入文档和重建时选择跟随知识库的文档。'}</p></>}
      {policy && <p className="resource-note" role="status">{rebuild?'保存时将重新分块并生成向量，可能调用已配置的嵌入服务。':'仅修改检索参数无需重建索引。'}</p>}
      {view.type === 'workspace-import' && <label>项目文档<select required value={form.fileId || ''} onChange={event => field('fileId', event.target.value)}>
        <option value="">选择文档版本</option>{view.files.map(file => <option value={file.id} key={file.id}>{file.path} · v{file.version}</option>)}</select></label>}
      {view.type === 'remove-library' && <p>移除「{view.item.name}」的索引与文档关联。</p>}
      {view.type === 'remove-document' && <p>将「{view.item.path.split('/').at(-1)}」移出当前知识库。</p>}
      {error && <p className="form-error" role="alert">{error}</p>}
      <div className="dialog-actions"><Button className="button" type="button" onClick={close}>取消</Button><Button className="button primary" disabled={busy}>
        {busy?'处理中…':rebuild?'保存并重建索引':view.type.startsWith('remove') ? '确认移除' : view.type === 'workspace-import' ? '导入并索引' : '保存'}</Button></div>
    </form>}
  </Modal>;
}

function LibraryReader({edit,project, documents, busy, manage}) {
  const [filter, setFilter] = useState('');
  const [selected, setSelected] = useState('');
  const list = documents.filter(d => d.path.toLowerCase().includes(filter.trim().toLowerCase()))
    .sort((a,b) => a.path.localeCompare(b.path,'zh-CN',{numeric:true}));
  const doc = list.find(d => d.id === selected) || list[0];
  return <section className="panel kb-reader">
    <aside>
      <input type="search" aria-label="筛选文件名" placeholder="筛选文件名" value={filter} onChange={e=>setFilter(e.target.value)}/>
      <div>{list.map(d => <button key={d.id} title={d.path} aria-pressed={d.id===doc?.id} onClick={()=>setSelected(d.id)}>
        <strong>{d.path.split('/').at(-1)}</strong>
        <small>{d.chunkCount} 分块 · {embeddingLabel[d.embeddingStatus] || d.embeddingStatus}</small>
      </button>)}</div>
      <Button className="button small" onClick={manage}>导入与管理文档</Button>
    </aside>
    {doc ? <IndexedPreview edit={edit} key={project + doc.id + doc.versionId} project={project} doc={doc}/> :
      <article>{busy ? '正在加载文档…' : documents.length ? '没有匹配的文件，请调整筛选条件。' : '请先导入文档。'}</article>}
  </section>;
}

function IndexedPreview({edit,project, doc}) {
  const [preview,setPreview] = useState(null);
  const [error,setError] = useState('');
  const [term,setTerm] = useState('');
  useEffect(()=>{
    let active=true;
    request('/projects/'+project+'/workspace/files/'+doc.fileId+'/preview?versionId='+doc.versionId)
      .then(data=>{if(active)setPreview(data);})
      .catch(e=>{if(active)setError(e.message);});
    return ()=>{active=false;};
  },[project,doc.fileId,doc.versionId]);
  const text = preview?.text || preview?.paragraphs?.map(p=>p.text).join('\n') ||
    preview?.sheets?.map(s=>s.name+'\n'+s.rows.map(row=>row.join('\t')).join('\n')).join('\n') || '';
  const parts = term ? text.split(term) : [text];
  return <article>
    <div className="resource-heading"><h2>{doc.path.split('/').at(-1)}</h2>
      <div className="resource-actions"><Button className="button small" onClick={()=>edit(doc)}><Settings2 size={15}/>检索与分割</Button>
      <a href={downloadPath(project,doc.fileId,doc.versionId)}>下载原文</a></div></div>
    <small>{[doc.rag && 'RAG',doc.wiki && 'Wiki',doc.chunkCount+' 分块',strategies[doc.policy.strategy],'Top K '+doc.policy.topK,'Top P '+doc.policy.topP,dateLabel(doc.createdAt)].filter(Boolean).join(' · ')}</small>
    {error ? <p role="alert">{error}</p> : !preview ? <p role="status">正在读取正文…</p> : <>
      {text && <div className="kb-find"><Search size={16}/><input type="search" aria-label="查找正文" placeholder="查找正文关键词" value={term} onChange={e=>setTerm(e.target.value)}/>{term && <span>{parts.length-1} 处</span>}</div>}
      <div className="kb-text" key={term}>{parts.map((part,index)=><React.Fragment key={index}>{index>0 && <mark>{term}</mark>}{part}</React.Fragment>)}</div>
      <small>{preview.previewNotice || (preview.truncated ? '正文已截断，请下载原文查看全部内容。' : !text ? '此文件请下载查看。' : '')}</small>
    </>}
  </article>;
}

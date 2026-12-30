import React, { useEffect, useRef, useState } from 'react';
import { Button } from "./ui";
import { BookmarkCheck, FileArchive, FileText, ListFilter, Plus, RefreshCw, Search, Upload } from 'lucide-react';
import { entries, request } from './api';
import { Modal } from './main';
import './resource-workspaces.css';

const localGroups = { reconcile: ['流水对账', '序时账', '日期窗口'], cost: ['工程造价', '清单', '量价差'],
  anomaly: ['凭证', '数据核查', '重复记录'] };
const skillSource = (id, description) => '---\nname: ' + id + '\ndescription: ' + description
  + '\n---\n\n## 核查事项\n\n## 资料与口径\n\n## 核验步骤\n\n## 底稿与复核\n';

export default function SkillsWorkspace({ project, onAssetsChanged }) {
  const base = '/projects/' + project + '/capabilities/skills';
  const builtin = '/projects/' + project + '/builtin-skills';
  const [items, setItems] = useState([]);
  const [scope, setScope] = useState('all');
  const [group, setGroup] = useState('source');
  const [tab, setTab] = useState('manage');
  const [query, setQuery] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [note, setNote] = useState('');
  const [editing, setEditing] = useState(null);
  const picker = useRef(null);

  async function refresh() {
    const [local, custom] = await Promise.all([request(builtin), request(base)]);
    setItems([...entries(local).map(item => ({ ...item, builtIn: true, keywords: localGroups[item.kind] || [] })),
      ...entries(custom).map(item => ({ ...item, builtIn: false }))]);
  }
  async function action(operation, message = '') {
    setBusy(true); setError(''); setNote('');
    try { await operation(); setNote(message); }
    catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }
  useEffect(() => { action(refresh); }, [base]);

  const view = group === 'source' ? [
    ['all', '全部技能', () => true], ['builtin', '内置技能', item => item.builtIn],
    ['custom', '自定义技能', item => !item.builtIn], ['enabled', '已启用', item => item.enabled],
    ['disabled', '已停用', item => !item.enabled],
  ] : [
    ['all', '全部技能', () => true], ['reconcile', '资金与对账', item => item.kind === 'reconcile'],
    ['cost', '工程与造价', item => item.kind === 'cost'], ['anomaly', '数据核查', item => item.kind === 'anomaly'],
    ['custom', '项目技能', item => !item.builtIn],
  ];
  const active = view.find(item => item[0] === scope) || view[0];
  const packed = items.filter(item => !item.builtIn && item.attachments?.length);
  const chosen = (tab === 'packs' ? packed : items.filter(active[2])).filter(item =>
    [item.name, item.description, ...(item.keywords || [])].join(' ').toLowerCase().includes(query.toLowerCase().trim()));

  function toggle(item) {
    action(async () => {
      const endpoint = item.builtIn ? builtin + '/' + item.id : base + '/' + item.id + '/enabled';
      await request(endpoint, { method: 'PUT', body: { enabled: !item.enabled } });
      await refresh(); onAssetsChanged?.();
    });
  }
  function changeTab(value) { setTab(value); setScope('all'); setQuery(''); }
  function create() {
    setEditing({ source: skillSource('review-materials', '复核资料范围与证据完整性') });
  }
  function importFile(file) {
    if (!file) return;
    action(async () => {
      const form = new FormData();
      form.append('file', file);
      setEditing(await request(base + '/import', { method: 'POST', body: form }));
      await refresh();
      onAssetsChanged?.();
    }, '已导入为项目技能草稿。');
  }

  return <div className="resource-workspace page-stack">
    <header className="resource-heading"><div className="page-heading"><span className="heading-icon"><BookmarkCheck size={23} aria-hidden="true"/></span>
      <div><h1>技能</h1><p>管理审计核查程序、启用状态和发布版本。</p></div></div></header>
    <nav className="resource-tabs" aria-label="技能工作区">
      <button aria-pressed={tab === 'manage'} className={tab === 'manage' ? 'active' : ''} onClick={() => changeTab('manage')}><ListFilter size={16} aria-hidden="true"/>技能管理</button>
      <button aria-pressed={tab === 'packs'} className={tab === 'packs' ? 'active' : ''} onClick={() => changeTab('packs')}><FileArchive size={16} aria-hidden="true"/>知识技能包</button>
    </nav>
    <div className="skills-layout">
      {tab === 'manage' ? <aside className="skill-filter-panel">
        <div className="resource-tabs small" aria-label="分类方式"><button className={group === 'source' ? 'active' : ''} aria-pressed={group === 'source'}
          onClick={() => { setGroup('source'); setScope('all'); }}>分类视图</button><button className={group === 'category' ? 'active' : ''} aria-pressed={group === 'category'}
          onClick={() => { setGroup('category'); setScope('all'); }}>功能分类</button></div>
        <nav className="skill-filters" aria-label="技能筛选">{view.map(([id, label, filter]) => <button className={active[0] === id ? 'active' : ''}
          key={id} aria-pressed={active[0] === id} onClick={() => setScope(id)}>{label}<span>{items.filter(filter).length}</span></button>)}</nav>
      </aside> : <aside className="skill-filter-panel"><div className="skill-filters"><button className="active" aria-current="page">已导入技能包<span>{packed.length}</span></button></div></aside>}
      <section className="skills-results">
        <div className="resource-heading"><h2>{tab === 'manage' ? active[1] : '已导入技能包'}</h2><div className="resource-actions">
          <Button className="button" disabled={busy} onClick={() => action(refresh)}><RefreshCw size={15} aria-hidden="true"/>刷新</Button>
          <Button className="button" disabled={busy} onClick={() => picker.current.click()}><Upload size={16} aria-hidden="true"/>导入技能</Button>
          <Button className="button primary" onClick={create}><Plus size={16} aria-hidden="true"/>新建技能</Button>
          <input ref={picker} hidden type="file" accept=".md,.zip,.skill" onChange={event => { importFile(event.target.files?.[0]); event.target.value = ''; }}/>
        </div></div>
        <label className="resource-search"><Search size={16} aria-hidden="true"/><input type="search" value={query} onChange={event => setQuery(event.target.value)} aria-label="搜索技能" placeholder="搜索名称、说明或标签"/></label>
        {chosen.map(item => <article className="panel skill-card" key={item.id}>
          <div><h3>{item.name}<span className="resource-pill">{item.builtIn ? '内置技能' : item.publishedVersion ? '已发布 v' + item.publishedVersion : '项目草稿'}</span></h3>
            <p>{item.description}</p>
            {item.keywords?.length > 0 && <div className="skill-tags">{item.keywords.map(tag => <span key={tag}>{tag}</span>)}</div>}
            {tab === 'packs' && <small>{item.attachments.length} 个参考文件</small>}
          </div>
          <div className="resource-actions">
            <label className="resource-toggle"><input type="checkbox" role="switch" aria-label={'启用 ' + item.name}
              checked={item.enabled} disabled={busy || !item.builtIn && !item.publishedVersion} onChange={() => toggle(item)}/></label>
            {tab === 'packs' && <a className="button small" href={'/api/v1' + base + '/' + item.id + '/source-archive'} download>下载包</a>}
            <Button className="button plain small" onClick={() => setEditing(item)}>{item.builtIn ? '查看指令' : '编辑'}</Button>
          </div>
        </article>)}
        {!chosen.length && !busy && <div className="panel resource-empty"><FileText size={21} aria-hidden="true"/><p>{tab === 'packs' ? '导入带参考资料的 Skill ZIP 可在此查看。' : '没有符合筛选条件的技能。'}</p></div>}
        {busy && <p className="resource-note" role="status">正在更新技能…</p>}
        {note && <p className="inline-note" role="status">{note}</p>}
        {error && <p className="form-error" role="alert">{error}</p>}
      </section>
    </div>
    {editing && <SkillEditor key={editing.id || 'draft'} item={editing} close={() => setEditing(null)}
      copy={() => setEditing({ source: editing.source.replace(/^name: .+$/m, 'name: ' + editing.id + '-project') })}
      store={async (source, publish) => {
        const path = base + (editing.id ? '/' + editing.id : '');
        let updated = await request(path, { method: editing.id ? 'PUT' : 'POST', body: { source, revision: editing.revision } });
        setEditing(updated);
        if (publish) {
          updated = await request(base + '/' + updated.id + '/publish', { method: 'POST', body: { revision: updated.revision } });
          setEditing(updated);
        }
        await refresh(); onAssetsChanged?.(); setEditing(null);
      }}/>}
  </div>;
}

function SkillEditor({ item, close, copy, store }) {
  const [source, setSource] = useState(item.source);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  async function save(publish) {
    if (busy || !source.trim()) return;
    setBusy(true); setError('');
    try { await store(source, publish); }
    catch (failure) { setError(failure.message); } finally { setBusy(false); }
  }
  return <Modal title={item.builtIn ? item.name : item.id ? '编辑技能' : '新建技能'} close={close}>
    <form className="form-stack" onSubmit={event => { event.preventDefault(); save(false); }}>
      {item.builtIn && <p className="resource-note">内置指令版本 {item.version}</p>}
      <label>SKILL.md<textarea className="skill-source" readOnly={item.builtIn} rows={13} value={source}
        onChange={event => setSource(event.target.value)} required/></label>
      {error && <p className="form-error" role="alert">{error}</p>}
      <div className="dialog-actions"><Button className="button" type="button" onClick={close}>关闭</Button>
        {item.builtIn ? <Button className="button primary" type="button" onClick={copy}>另存为项目技能</Button> : <>
          <Button className="button" type="submit" disabled={busy || !source.trim()}>保存草稿</Button>
          <Button className="button primary" type="button" disabled={busy || !source.trim()} onClick={() => save(true)}>保存并发布</Button></>}
      </div>
    </form>
  </Modal>;
}

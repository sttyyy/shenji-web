import React, { useEffect, useState } from 'react';
import { Button } from "./ui";
import { Database, Plus, Search } from 'lucide-react';
import { entries, request, uploadFile } from './api';
import { Modal } from './main';

const pathFor = project => '/projects/' + project + '/database-connections';
const newConnection = { id: '', name: '', host: '', port: 5432, database: '', user: '', password: '',
  schema: 'public', views: '', tls: 'verify-full' };

export function DatabaseConnections({ project, changed }) {
  const base = pathFor(project);
  const [profiles, setProfiles] = useState([]);
  const [draft, setDraft] = useState(null);
  const [deleting, setDeleting] = useState(null);
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState('');
  const [error, setError] = useState('');
  async function refresh() { setProfiles(entries(await request(base))); }
  useEffect(() => { refresh().catch(failure => setError(failure.message)); }, [base]);

  async function perform(action, message) {
    setBusy(true); setNote(''); setError('');
    try { setNote(await action() || message); }
    catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }
  function field(key, value) { setDraft(previous => ({ ...previous, [key]: value })); }
  function close() { setDraft(null); setError(''); }
  return <section className="settings-card">
    <div className="section-head"><div><h2>外部数据库</h2><p>登记项目可读取的 PostgreSQL 授权视图。</p></div>
      <Button className="button primary" onClick={() => { setError(''); setDraft(newConnection); }}><Plus size={17}/>新增连接</Button></div>
    {profiles.length === 0 && <p className="resource-note">当前项目暂无外部数据库连接。</p>}
    {profiles.map(item => <div className="model-row" key={item.id}>
      <span className="setting-icon"><Database size={18} aria-hidden="true"/></span>
      <div className="model-row-main"><strong>{item.name}</strong><small>PostgreSQL · {item.database} / {item.schema} · {item.views.length} 个授权视图</small></div>
      <div className="settings-actions">
        <Button className="button small" disabled={busy} onClick={() => perform(async () => {
          const result = await request(base + '/' + item.id + '/test', { method: 'POST' });
          return '连接已验证，可读取 ' + result.views + ' 个授权视图。';
        })}>连接测试</Button>
        <Button className="button small" onClick={() => { setError(''); setDraft({ ...item, views: item.views.join('\n'), password: '' }); }}>编辑</Button>
        <Button className="button small plain" onClick={() => { setError(''); setDeleting(item); }}>删除</Button>
      </div>
    </div>)}
    {note && <p className="inline-note" role="status">{note}</p>}
    {error && !draft && !deleting && <p className="form-error" role="alert">{error}</p>}
    {draft && <Modal title={draft.id ? '编辑数据库连接' : '新增数据库连接'} close={close} className="model-editor">
      <form className="model-form" onSubmit={event => {
        event.preventDefault();
        perform(async () => {
          const { id, ...values } = draft;
          const body = { ...values, port: Number(values.port), views: values.views.split(/[\n,，]+/).map(value => value.trim()).filter(Boolean) };
          await request(id ? base + '/' + id : base, { method: id ? 'PUT' : 'POST', body });
          setDraft(null); await refresh(); changed?.();
        }, '数据库连接已保存。');
      }}>
        <label>驱动<input readOnly value="PostgreSQL JDBC"/></label>
        <label>连接名称<input value={draft.name} required maxLength={100} onChange={event => field('name', event.target.value)}/></label>
        <label>主机<input value={draft.host} required maxLength={250} onChange={event => field('host', event.target.value)} placeholder="db.example.cn"/></label>
        <label>端口<input value={draft.port} type="number" required min={1} max={65535} onChange={event => field('port', event.target.value)}/></label>
        <label>数据库<input value={draft.database} required maxLength={63} onChange={event => field('database', event.target.value)}/></label>
        <label>Schema<input value={draft.schema} required maxLength={63} onChange={event => field('schema', event.target.value)}/></label>
        <label>只读账号<input value={draft.user} required maxLength={63} onChange={event => field('user', event.target.value)}/></label>
        <label>连接密码<input value={draft.password} required={!draft.id} type="password" autoComplete="new-password"
          placeholder={draft.id ? '已保存，留空沿用' : ''} onChange={event => field('password', event.target.value)}/></label>
        <label className="model-full">TLS 方式<select value={draft.tls} onChange={event => field('tls', event.target.value)}>
          <option value="verify-full">校验证书和主机名</option><option value="disable">关闭（仅本机开发连接）</option>
        </select></label>
        <label className="model-full">授权视图（每行一个）<textarea value={draft.views} rows={3} required onChange={event => field('views', event.target.value)}/></label>
        {error && <p className="form-error model-full" role="alert">{error}</p>}
        <div className="dialog-actions model-full"><Button type="button" className="button" onClick={close}>取消</Button>
          <Button className="button primary" disabled={busy}>保存连接</Button></div>
      </form>
    </Modal>}
    {deleting && <Modal title="删除数据库连接" close={() => setDeleting(null)}>
      <p>移除本项目的「{deleting.name}」连接与保存的凭据。</p>
      {error && <p className="form-error" role="alert">{error}</p>}
      <div className="dialog-actions"><Button className="button" onClick={() => setDeleting(null)}>取消</Button>
        <Button className="button primary" disabled={busy} onClick={() => perform(async () => {
          await request(base + '/' + deleting.id, { method: 'DELETE' });
          setDeleting(null); await refresh(); changed?.();
        }, '外部连接已移除。')}>删除连接</Button></div>
    </Modal>}
  </section>;
}

export function RemoteDatabaseExplorer({ project, revision }) {
  const base = pathFor(project);
  const [profiles, setProfiles] = useState([]);
  const [selected, setSelected] = useState('');
  const [table, setTable] = useState('');
  const [relations, setRelations] = useState([]);
  const [fields, setFields] = useState([]);
  const [filter, setFilter] = useState('');
  const [value, setValue] = useState('');
  const [order, setOrder] = useState('');
  const [limit, setLimit] = useState(100);
  const [result, setResult] = useState(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const profile = profiles.find(item => item.id === selected);
  async function perform(operation) {
    setBusy(true); setError(''); setNotice('');
    try { await operation(); } catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }
  useEffect(() => { perform(async () => {
    setProfiles(entries(await request(base))); setSelected(''); setTable(''); setResult(null); setFields([]); setRelations([]);
  }); }, [base, revision]);
  async function connect(id) {
    setSelected(id); setTable(''); setResult(null); setFields([]); setRelations([]);
    if (id) await perform(async () => setRelations(entries(await request(base + '/' + id + '/tables'))));
  }
  async function inspect(name) {
    setTable(name); setResult(null); setFields([]); setFilter(''); setValue(''); setOrder('');
    if (name) await perform(async () => setFields(entries(await request(base + '/' + selected + '/columns?table=' + encodeURIComponent(name)))));
  }
  return <div className="page-stack">
    <section className="panel settings-panel">
      <div className="settings-row">
        <label>数据库连接<select aria-label="数据库连接" value={selected} disabled={busy} onChange={event => connect(event.target.value)}>
          <option value="">选择已登记的连接</option>{profiles.map(item => <option value={item.id} key={item.id}>{item.name}</option>)}
        </select></label>
        <label>授权视图<select aria-label="授权视图" value={table} disabled={busy || !selected} onChange={event => inspect(event.target.value)}>
          <option value="">选择视图</option>{relations.map(item => <option value={item.name} key={item.name}>{item.name}</option>)}
        </select></label>
      </div>
      {!profiles.length && !busy && <p className="resource-note">可在头像右下角的「设置 → 数据库」登记项目连接。</p>}
      {profile && relations.length === 0 && !busy && !error && <p className="resource-note">登记的视图暂无可读取项。</p>}
      {fields.length > 0 && <form className="form-stack" onSubmit={event => {
        event.preventDefault(); setResult(null);
        perform(async () => setResult(await request(base + '/' + selected + '/query', { method: 'POST', body: {
          table, filterColumn: filter, equalsValue: value, orderColumn: order, limit: Number(limit), revision: profile.revision,
        } })));
      }}>
        <details><summary>查看 {fields.length} 个字段</summary><ul className="jdbc-fields">{fields.map(field =>
          <li key={field.name}><strong>{field.name}</strong><span>{field.type}</span></li>)}</ul></details>
        <div className="settings-row"><label>筛选字段<select value={filter} onChange={event => setFilter(event.target.value)}>
          <option value="">全部记录</option>{fields.map(item => <option key={item.name}>{item.name}</option>)}</select></label>
          <label>等于<input disabled={!filter} value={value} maxLength={2000} onChange={event => setValue(event.target.value)}/></label>
          <label>排序字段<select value={order} onChange={event => setOrder(event.target.value)}>
            <option value="">数据库默认顺序</option>{fields.map(item => <option key={item.name}>{item.name}</option>)}</select></label>
          <label>最大行数<input required type="number" min={1} max={500} value={limit} onChange={event => setLimit(event.target.value)}/></label>
          <Button className="button primary" disabled={busy}><Search size={16}/>执行只读查询</Button>
        </div>
      </form>}
      {busy && <p role="status" className="resource-note">正在读取数据库…</p>}
      {error && <p className="form-error" role="alert">{error}</p>}
      {notice && <p className="inline-note" role="status">{notice}</p>}
    </section>
    {result && <section className="panel settings-panel">
      <div className="section-head"><div><h2>查询结果</h2><p>{result.path} · 连接版本 {result.revision} · {result.rows.length} 行{result.truncated ? '（达到结果上限）' : ''}</p></div>
        <Button className="button" disabled={busy} onClick={() => perform(async () => {
          const filename = '外部数据库快照-' + crypto.randomUUID().slice(0, 8) + '.json';
          const blob = new File([JSON.stringify(result, null, 2)], filename, { type: 'application/json' });
          await uploadFile(project, blob, '数据库快照/' + filename);
          setNotice('已保存带来源和指纹的项目快照。');
        })}>保存项目快照</Button></div>
      <div className="table-scroll"><table><thead><tr>{result.columns.map(field => <th key={field}>{field}</th>)}</tr></thead>
        <tbody>{result.rows.map((row, i) => <tr key={i}>{row.map((cell, j) => <td key={j}>{String(cell ?? '—')}</td>)}</tr>)}</tbody></table></div>
    </section>}
  </div>;
}

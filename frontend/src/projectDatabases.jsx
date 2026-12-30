import React, { useEffect, useRef, useState } from 'react';
import { Button } from "./ui";
import { Database, FileUp, Play, Table2 } from 'lucide-react';
import { request, uploadFile } from './api';
import { RemoteDatabaseExplorer } from './remoteDatabases';
import './projectDatabases.css';

export default function ProjectDatabases({ project, revision }) {
  const base = '/projects/' + project + '/databases';
  const [files, setFiles] = useState([]);
  const [selected, setSelected] = useState('');
  const [tables, setTables] = useState([]);
  const [table, setTable] = useState('');
  const [columns, setColumns] = useState([]);
  const [sql, setSql] = useState('');
  const [result, setResult] = useState(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [tab, setTab] = useState('sqlite');
  const input = useRef(null);
  const file = files.find(item => item.id === selected);
  const path = file ? base + '/' + file.id : '';
  const frozen = file ? 'versionId=' + encodeURIComponent(file.versionId) : '';
  useEffect(() => { request(base).then(setFiles).catch(failure => setError(failure.message)); }, [base]);
  useEffect(() => {
    let active = true;
    setTables([]); setTable(''); setColumns([]); setResult(null); setSql(''); setError('');
    if (path) request(path + '/tables?' + frozen).then(items => { if (active) setTables(items); })
      .catch(failure => { if (active) setError(failure.message); });
    return () => { active = false; };
  }, [path, frozen]);
  useEffect(() => {
    let active = true;
    setColumns([]);
    if (path && table) request(path + '/columns?' + frozen + '&table=' + encodeURIComponent(table))
      .then(items => { if (active) setColumns(items); }).catch(failure => { if (active) setError(failure.message); });
    return () => { active = false; };
  }, [path, table, frozen]);

  async function add(item) {
    if (!item) return;
    setBusy(true); setError('');
    try {
      const saved = await uploadFile(project, item, '数据库/' + crypto.randomUUID() + '/' + item.name);
      setFiles(await request(base)); setSelected(saved.id);
    } catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }

  async function run(event) {
    event.preventDefault();
    if (!file || busy) return;
    setBusy(true); setError(''); setResult(null);
    try { setResult(await request(path + '/query', { method: 'POST', body: { versionId: file.versionId, sql, limit: 100 } })); }
    catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }

  return <div className="page-stack project-database">
    <div className="page-heading"><span className="heading-icon"><Database size={23} aria-hidden="true"/></span>
      <div><h1>数据库</h1><p>浏览项目文件或已授权的外部视图，执行只读查询。</p></div>
      {tab === 'sqlite' && <Button type="button" className="button database-upload" disabled={busy} onClick={() => input.current.click()}><FileUp size={16} aria-hidden="true"/>导入 SQLite</Button>}
      <input ref={input} type="file" accept=".db,.sqlite,.sqlite3" hidden onChange={event => { add(event.target.files[0]); event.target.value = ''; }}/>
    </div>
    <nav className="resource-segmented" aria-label="数据来源">
      <button aria-pressed={tab === 'sqlite'} onClick={() => setTab('sqlite')}>项目 SQLite</button>
      <button aria-pressed={tab === 'jdbc'} onClick={() => setTab('jdbc')}>外部连接</button>
    </nav>
    {tab === 'jdbc' ? <RemoteDatabaseExplorer project={project} revision={revision}/> : <div className="panel database-grid">
      <aside className="database-tables">
        <label>项目数据库<select aria-label="项目数据库" value={selected} onChange={event => setSelected(event.target.value)} disabled={busy}>
          <option value="">选择数据库文件</option>{files.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
        </select></label>
        <h2>表与视图</h2>
        {tables.length ? tables.map(item => <button className={'database-table ' + (table === item.name ? 'active' : '')} key={item.name}
          disabled={busy} onClick={() => { setTable(item.name); setSql('SELECT * FROM "' + item.name.replaceAll('"', '""') + '" LIMIT 100'); }}>
          <Table2 size={15} aria-hidden="true"/>{item.name}</button>) : <p className="subtle">{file ? '没有可浏览的表或视图' : '选择或导入项目数据库。'}</p>}
        {columns.length > 0 && <><h2>字段</h2><ul>{columns.map(item => <li key={item.name}><strong>{item.name}</strong>
          <small>{item.type || '任意'}{item.primaryKey ? ' · 主键' : ''}{item.notNull ? ' · 必填' : ''}</small></li>)}</ul></>}
      </aside>
      <div className="database-content">
        <form onSubmit={run}><label>SQL 查询<textarea aria-label="SQL 查询" value={sql} disabled={!file} onChange={event => setSql(event.target.value)} rows={7} placeholder="SELECT …"/></label>
          <Button type="submit" className="button primary" disabled={busy || !file || !sql.trim()}><Play size={16} aria-hidden="true"/>{busy ? '正在处理…' : '执行查询'}</Button>
        </form>
        {error && <p className="form-error" role="alert">{error}</p>}
        <section aria-label="查询结果"><h2>查询结果</h2>
          {result ? <><p role="status">{result.rows.length} 行{result.truncated ? ' · 已截断至查询上限' : ''} · {file.name} v{file.version}</p>
            <div className="database-result" tabIndex={0}><table><thead><tr>{result.columns.map((name, index) => <th scope="col" key={index}>{name}</th>)}</tr></thead>
              <tbody>{result.rows.map((row, index) => <tr key={index}>{row.map((value, column) => <td key={column}>{value == null ? <span className="subtle">NULL</span> : value}</td>)}</tr>)}</tbody></table></div>
          </> : <p className="subtle">执行查询后在此查看结果。</p>}
        </section>
      </div>
    </div>}
  </div>;
}

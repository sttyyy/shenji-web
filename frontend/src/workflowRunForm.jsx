import React, { useEffect, useRef, useState } from 'react';
import { Button } from "./ui";
import { FileUp, Play } from 'lucide-react';
import { entries, request, uploadFile } from './api';
import { Modal } from './main';

export function WorkflowRunForm({ project, version, close, onSubmit, chat = false, initialPrompt = '' }) {
  const fields = version.compiled.nodes[version.compiled.inputId].outputs;
  const [values, setValues] = useState(() => Object.fromEntries(fields.filter(field => field.defaultValue != null)
    .map(field => [field.name, ['array', 'object'].includes(field.type) ? JSON.stringify(field.defaultValue) : field.defaultValue])));
  const [incoming, setIncoming] = useState({});
  const [files, setFiles] = useState([]);
  const [prompt, setPrompt] = useState(initialPrompt);
  const [requireApproval, setRequireApproval] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const action = useRef('');
  const uploaded = useRef({});
  const inputTypes = { string: 'text', number: 'number', boolean: 'checkbox' };
  useEffect(() => {
    request('/projects/' + project + '/workspace/tree').then(result => setFiles(entries(result).filter(item => !item.directory)))
      .catch(failure => setError(failure.message));
  }, [project]);

  function edit(name, value) {
    action.current = '';
    setValues(current => ({ ...current, [name]: value }));
  }

  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    setBusy(true); setError('');
    action.current ||= crypto.randomUUID();
    try {
      const inputs = {};
      for (const field of fields) {
        let value = values[field.name];
        if (field.type === 'file' && incoming[field.name]) {
          const selected = incoming[field.name];
          if (!uploaded.current[field.name] || uploaded.current[field.name].source !== selected) {
            const path = '任务附件/' + action.current + '/' + field.name + '/' + selected.name;
            let file;
            try { file = await uploadFile(project, selected, path); }
            catch (failure) {
              if (failure.status !== 409) throw failure;
              file = entries(await request('/projects/' + project + '/workspace/tree')).find(item => item.path === path);
              if (!file) throw failure;
            }
            uploaded.current[field.name] = { source: selected, file };
          }
          value = uploaded.current[field.name].file.id;
        }
        if (value === '' || value == null) {
          if (field.required) throw new Error('请填写 ' + (field.description || field.name));
          continue;
        }
        if (field.type === 'file') {
          const current = files.find(item => item.id === value) || uploaded.current[field.name]?.file;
          if (!current?.versionId) throw new Error('请选择仍在当前项目中的文件版本');
          value = { fileId: value, versionId: current.versionId };
        } else if (field.type === 'number') value = Number(value);
        else if (['object', 'array'].includes(field.type) && typeof value === 'string') {
          try { value = JSON.parse(value); }
          catch { throw new Error((field.description || field.name) + ' 需要有效的 JSON'); }
        }
        inputs[field.name] = value;
      }
      await onSubmit(inputs, action.current, requireApproval, prompt.trim());
    } catch (failure) { setError(failure.message); }
    finally { setBusy(false); }
  }

  return <Modal title={chat ? '在对话中使用工作流' : '运行已发布工作流'} close={close}>
    <form className="form-stack" onSubmit={submit}>
      <div className="wf-info"><Play size={17} aria-hidden="true"/><div><strong>{version.compiled.definition.name}</strong><p>发布版本 v{version.version}</p></div></div>
      {chat && <label>任务说明<textarea value={prompt} maxLength={4000} rows={2} onChange={event => { setPrompt(event.target.value); action.current = ''; }}/></label>}
      {fields.map(field => {
        const label = field.description || field.name;
        const value = values[field.name];
        if (field.type === 'file') return <div className="wf-run-file" key={field.name}>
          <label>{label}<select value={value || ''} onChange={event => {
            setIncoming(previous => ({ ...previous, [field.name]: null })); edit(field.name, event.target.value);
          }}><option value="">选择项目文件</option>{files.map(file => <option key={file.id} value={file.id}>{file.path}</option>)}</select></label>
          <label className="button small wf-upload"><FileUp size={15} aria-hidden="true"/>{incoming[field.name]?.name || '上传文件'}
            <input type="file" aria-label={'上传 ' + label} onChange={event => {
              setIncoming(previous => ({ ...previous, [field.name]: event.target.files[0] })); edit(field.name, '');
            }}/></label>
        </div>;
        if (field.type === 'boolean') return <label key={field.name}>{label}
          <select value={value == null ? '' : String(value)} onChange={event => edit(field.name, event.target.value === '' ? null : event.target.value === 'true')} required={field.required}>
            <option value="">请选择</option><option value="true">是</option><option value="false">否</option>
          </select></label>;
        return <label key={field.name}>{label}<input type={inputTypes[field.type] || 'text'}
          min={field.name === 'date_window' ? 0 : undefined} max={field.name === 'date_window' ? 365 : undefined}
          step={field.name === 'date_window' ? 1 : field.type === 'number' ? 'any' : undefined}
          value={value ?? ''} required={field.required} onChange={event => edit(field.name, event.target.value)}/></label>;
      })}
      <label className="checkbox-row"><input type="checkbox" checked={requireApproval} onChange={event => { setRequireApproval(event.target.checked); action.current = ''; }}/>运行前由人工复核输入</label>
      {error && <p className="form-error" role="alert">{error}</p>}
      <div className="dialog-actions"><Button type="button" className="button" onClick={close}>取消</Button><Button className="button primary" type="submit" disabled={busy}>{busy ? '正在提交…' : '运行'}</Button></div>
    </form>
  </Modal>;
}

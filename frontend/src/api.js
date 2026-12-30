const BASE = '/api/v1';

export async function request(path, options = {}) {
  const { body, headers, ...other } = options;
  const form = body instanceof FormData;
  const response = await fetch(`${BASE}${path}`, {
    ...other,
    headers: { ...(!form && body !== undefined ? { 'Content-Type': 'application/json' } : {}), ...headers },
    body: body === undefined || form ? body : JSON.stringify(body),
  });
  if (!response.ok) {
    const error = await response.json().catch(() => ({}));
    throw Object.assign(new Error(error.detail || error.message || error.error || `请求失败（${response.status}）`), { status: response.status });
  }
  return response.status === 204 ? null : response.json();
}

export const workspacePath = project => `/projects/${project}/workspace`;

export function uploadFile(project, file, path) {
  const form = new FormData();
  form.append('file', file);
  form.append('path', path);
  return request(`${workspacePath(project)}/files`, { method: 'POST', body: form });
}

export function downloadPath(project, id, version) {
  const query = version ? `?versionId=${encodeURIComponent(version)}` : '';
  return `${BASE}${workspacePath(project)}/files/${id}/download${query}`;
}

export function entries(value) {
  return Array.isArray(value) ? value : value?.items || value?.entries || [];
}

const forms = {
  xlsx: /(?<![a-z])(?:excel|xlsx)(?![a-z])|电子表格/i,
  docx: /(?<![a-z])(?:word|docx)(?![a-z])/i,
  pptx: /(?<![a-z])pptx?(?![a-z])|幻灯片/i,
  pdf: /(?<![a-z])pdf(?![a-z])/i,
  html: /(?<![a-z])html(?![a-z])/i,
  md: /(?<![a-z])(?:markdown|md)(?![a-z])/i,
  json: /(?<![a-z])json(?![a-z])/i,
};

export function deliverables(text, kind) {
  const requested = Object.keys(forms).filter(k => forms[k].test(text));
  if (requested.length && /生成|导出|交付|下载|输出|制作/.test(text)) return requested;
  if (/出具报告|撰写报告|生成报告/.test(text)) return ['docx'];
  if (['cost', 'reconcile', 'anomaly'].includes(kind)) return ['xlsx'];
  return undefined;
}

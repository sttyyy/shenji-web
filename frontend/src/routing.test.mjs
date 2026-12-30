import test from 'node:test';
import assert from 'node:assert/strict';
import {deliverables} from './routing.mjs';
test('only requested formats',()=>{
 assert.equal(deliverables('你好','auto'),undefined);
 assert.deepEqual(deliverables('核查','cost'),['xlsx']);
 assert.deepEqual(deliverables('导出 Word 和 PDF','auto'),['docx','pdf']);
});

test('chat does not submit media requests',async()=>{
 const {readFile}=await import('node:fs/promises');
 const src=await readFile(new URL('./main.jsx',import.meta.url),'utf8');
 assert.doesNotMatch(src,/mediaRoute|\/media\/|setMediaResult/);
 assert.match(src,/<Creation mode=/);
 assert.match(src,/\/creations\//);
});

test('format names may touch Chinese text but cannot be embedded in English words', () => {
  assert.deepEqual(deliverables('导出MD和PPTX文件', 'auto'), ['pptx', 'md']);
  assert.deepEqual(deliverables('输出keyword和jsonlines的统计结果为PDF', 'auto'), ['pdf']);
  assert.equal(deliverables('输出password字段的数量', 'auto'), undefined);
});

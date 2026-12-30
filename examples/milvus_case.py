"""Run against an isolated Shenji instance with local BGE-M3 and Milvus."""
import requests,sys
api='http://127.0.0.1:'+str(int(sys.argv[1]))+'/api/v1'
def post(path,body):
    r=requests.post(path,json=body,timeout=100)
    r.raise_for_status()
    return r.json()
p=api+'/projects/'+post(api+'/projects',{'name':'模拟审计验收'})['id']
base=p+'/knowledge'
cases=[
 ('差旅制度','模拟制度 A17。员工出差结束后须在五个工作日内提交交通票据和住宿发票。','外勤回来多久要报销？'),
 ('采购制度','模拟制度 B29。单笔设备购置金额达到八万元，应取得三家独立供应商的书面报价。','购买机器达到多少金额要比价？'),
 ('库存制度','模拟制度 C31。仓库每季度末实施实物清点，由保管员和财务人员共同签字。','存货盘点需要谁签名？')]
lib=post(base+'/libraries',{'name':'审计制度'})['id']
other=post(base+'/libraries',{'name':'隔离参照'})['id']
def add(library,name,text):
    r=requests.post(p+'/workspace/files',files={'file':(name+'.txt',text.encode(),'text/plain')},data={'path':name+'.txt'})
    r.raise_for_status()
    f=r.json()
    doc=post(base+'/libraries/'+library+'/documents',{'fileId':f['id'],'versionId':f['versionId']})
    print(name,doc['embeddingStatus'],flush=True)
    return doc['id']
ids=[add(lib,n,t) for n,t,q in cases]
control=add(other,'隔离文件','外勤回来多久要报销？错误参照：九十天。')
def milvus(action,**kwargs):
    r=post('http://127.0.0.1:19539/v2/vectordb/entities/'+action,dict(collectionName='shenji_chunks_v1',consistencyLevel='Strong',**kwargs))
    assert r['code']==0,r.get('message')
    return r['data']
for idx,(n,t,q) in enumerate(cases):
    v=post('http://127.0.0.1:11434/v1/embeddings',dict(model='bge-m3',input=[q]))['data'][0]['embedding']
    rows=milvus('search',data=[v],filter='lib == "'+lib+'"',limit=5)
    found=post(base+'/search',dict(libraryIds=[lib],query=q,limit=3))
    print(q,rows[0]['distance'],found['mode'],found['hits'][0]['path'],flush=True)
    assert rows[0]['id'].startswith(ids[idx]+':') and found['hits'][0]['documentId']==ids[idx]
    assert all(not r['id'].startswith(control) for r in rows)
    assert all(h['libraryId']==lib for h in found['hits'])
r=requests.delete(base+'/libraries/'+other)
r.raise_for_status()
assert not milvus('query',filter='lib == "'+other+'"',outputFields=['id'])
print('PASS 3/3, scope and deletion')

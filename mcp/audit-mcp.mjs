import {createInterface} from 'node:readline';
const money = process.argv[2] === 'audit-total';
const name = money ? 'sum_cents' : 'days_between';
const tool = {name, description:money?'精确合计人民币金额，输入十进制字符串，最多两位小数':'计算两个公历日期相差天数，结束减开始',
  inputSchema:{type:'object',properties:{values:{type:'array',items:{type:'string'},minItems:money?1:2,maxItems:money?5000:2}},required:['values'],additionalProperties:false}};
function calculate(values){
  if (!Array.isArray(values)||!values.length||values.length>5000||values.some(v=>typeof v!=='string')) throw Error();
  if(money){
    const sum=values.reduce((s,v)=>{
      if(!/^-?\d{1,20}(\.\d{1,2})?$/.test(v)) throw Error();
      const [a,b='']=v.replace('-','').split('.');
      return s+(v.startsWith('-')?-1n:1n)*BigInt(a+b.padEnd(2,'0'));
    },0n);
    const digits=String(sum<0n?-sum:sum).padStart(3,'0');
    return (sum<0n?'-':'')+digits.slice(0,-2)+'.'+digits.slice(-2);
  }
  if(values.length!==2) throw Error();
  const [a,b]=values.map(v=>{
    if(!/^\d{4}-\d\d-\d\d$/.test(v)||new Date(v).toISOString().slice(0,10)!==v)throw Error();
    return Date.parse(v);
  });
  return String((b-a)/86400000);
}
for await(const line of createInterface({input:process.stdin})){
  let req;
  try{req=JSON.parse(line)}catch{continue}
  const {id,method,params}=req;
  if(id===undefined)continue;
  let result;
  switch(method){
    case 'initialize':result={protocolVersion:params.protocolVersion,capabilities:{tools:{},resources:{}},serverInfo:{name,version:'1.0.0'}};break;
    case 'ping':result={};break;
    case 'resources/list':result={resources:[]};break;
    case 'tools/list':result={tools:[tool]};break;
    case 'tools/call':
      try{
        if(params.name!==name)throw Error();
        result={content:[{type:'text',text:calculate(params.arguments.values)}]};
      }catch{result={isError:true,content:[{type:'text',text:'工具名或 values 格式错误'}]}}
  }
  console.log(JSON.stringify({jsonrpc:'2.0',id,...(result?{result}:{error:{code:-32601,message:'Method not found'}})}));
}

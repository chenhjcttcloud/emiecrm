import http from 'node:http';

const apps = {'fixture-domestic-app':'domestic', 'fixture-overseas-app':'overseas'};
const instances = new Map(), uuids = new Map(), calls = [];
let creates = 0;
const definitionsEnabled = {domestic:true, overseas:false};
const widget = (name,type,id,extra={}) => ({name,type,id,...extra});
function definition(kind, code) {
  const currency={option:{currencyRange:['CNY']}};
  const domestic=kind==='domestic';
  return {approval_code:code,status:'ACTIVE',node_list:[{need_approver:false}],form:[
    widget('订单类型','radioV2','type',{required:true,option:[{text:'销售订单',value:'sale'},{text:'预收款订单',value:'deposit'}]}),
    widget('签单人','input','owner',{required:true}),widget('客户名称','input','customer',{required:true}),
    widget('收货人','input','recipient',{required:true}),widget('收货电话','input','phone',{required:true}),widget('收货地址','input','address',{required:true}),
    widget(domestic?'订单总额':'订单总金额','amount','total',currency),
    ...(domestic?[]:[widget('应付金额','amount','payable',currency)]),widget('备注','textarea','note'),
    widget(domestic?'订单产品明细':'商品清单','fieldList','items',{children:domestic?[
      widget('产品名称','input','product'),widget('规格型号','input','model'),widget('数量','number','quantity'),widget('销售价','number','price'),widget('折扣','number','discount'),widget('总金额','number','subtotal'),
    ]:[widget('商品名称','input','product'),widget('SKU','input','sku'),widget('数量','number','quantity'),widget('单价','number','price'),widget('折扣','number','discount'),widget('小计','number','subtotal')]})]};
}
function reply(res,status,body){res.writeHead(status,{'content-type':'application/json'});res.end(JSON.stringify(body));}
async function body(req){let text='';for await(const chunk of req){text+=chunk;if(text.length>1024*1024)throw Error('fixture body too large');}return text?JSON.parse(text):{};}
http.createServer(async(req,res)=>{
  try{
    const url=new URL(req.url,'http://feishu-fixture:3000'), data=await body(req);
    if(url.pathname==='/health')return reply(res,200,{fixture:true});
    if(url.pathname==='/fixture/state')return reply(res,200,{creates,calls,instances:[...instances.values()]});
    if(url.pathname==='/fixture/definitions'&&req.method==='POST'){
      if(!['domestic','overseas'].includes(data.kind)||typeof data.enabled!=='boolean')return reply(res,400,{error:'invalid fixture definition switch'});
      definitionsEnabled[data.kind]=data.enabled;return reply(res,200,{ok:true});
    }
    if(url.pathname==='/fixture/status'&&req.method==='POST'){
      const instance=instances.get(data.instanceCode);if(!instance||!['PENDING','APPROVED','REJECTED'].includes(data.status))return reply(res,400,{error:'invalid fixture instance'});
      instance.status=data.status;return reply(res,200,{ok:true});
    }
    if(url.pathname==='/open-apis/auth/v3/tenant_access_token/internal'){
      const kind=apps[data.app_id];
      if(!kind||data.app_secret!==`fixture-${kind}-secret`)return reply(res,403,{code:99991672});
      calls.push({kind,operation:'token'});return reply(res,200,{code:0,tenant_access_token:`fixture-token-${kind}`,expire:7200});
    }
    const token=req.headers.authorization?.replace('Bearer fixture-token-','');
    if(!['domestic','overseas'].includes(token))return reply(res,401,{code:99991672});
    const expectedCode=`${token}-sales-e2e`;
    if(url.pathname===`/open-apis/approval/v4/approvals/${expectedCode}`){calls.push({kind:token,operation:'definition'});return definitionsEnabled[token]?reply(res,200,{code:0,data:definition(token,expectedCode)}):reply(res,503,{code:99991672});}
    if(url.pathname==='/open-apis/approval/v4/instances'&&req.method==='POST'){
      if(data.approval_code!==expectedCode||!data.uuid||data.open_id!==`ou_fixture_${token}`)return reply(res,200,{code:60001});
      calls.push({kind:token,operation:'create',uuid:data.uuid});
      if(uuids.has(data.uuid))return reply(res,200,{code:60012});
      const instance={instance_code:`fixture-${token}-${++creates}`,approval_code:data.approval_code,open_id:data.open_id,uuid:data.uuid,
        kind:token,status:'PENDING',form:JSON.parse(data.form),task_list:[],timeline:[]};
      instances.set(instance.instance_code,instance);uuids.set(data.uuid,instance);
      return reply(res,200,{code:0,data:{instance_code:instance.instance_code}});
    }
    if(url.pathname==='/open-apis/approval/v4/instances/cancel'&&req.method==='POST'){
      const instance=instances.get(data.instance_code);
      if(!instance||instance.kind!==token||instance.open_id!==data.user_id||instance.approval_code!==data.approval_code)return reply(res,200,{code:60009});
      calls.push({kind:token,operation:'cancel',id:instance.instance_code});instance.status='CANCELED';return reply(res,200,{code:0,data:{}});
    }
    if(url.pathname.startsWith('/open-apis/approval/v4/instances/')&&req.method==='GET'){
      const id=decodeURIComponent(url.pathname.split('/').at(-1)),instance=instances.get(id)||uuids.get(id);
      calls.push({kind:token,operation:'instance',id});
      return reply(res,200,instance?.kind===token?{code:0,data:instance}:{code:60003});
    }
    if(url.pathname==='/open-apis/contact/v3/users/batch')return reply(res,200,{code:0,data:{items:[]}});
    calls.push({kind:token,operation:'unexpected',path:url.pathname});return reply(res,404,{code:404});
  }catch(error){reply(res,500,{error:'fixture handler failed',message:error.message});}
}).listen(3000,'0.0.0.0',()=>console.log('Local Feishu HTTP fixture ready; this is not the Feishu platform.'));

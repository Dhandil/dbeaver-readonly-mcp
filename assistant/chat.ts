import {charts} from './charts'
import {context,sent} from './context'
import {diagrams} from './diagrams'
import {watch, createApp, ref, nextTick, computed, onMounted, type RenderFunction} from 'vue'
import {markdown} from './markdown'

type Row = {key:string, type:string, text:string, status?:string, duration?:number, reason?:string,charts?:object[],source?:string}
type Thread = {id:string, title:string, time:number}
type Choice = {key:string, prompt:string, choices:string[]}
type Model = {id:string, label:string, default:boolean, levels:string[], saved:string}
type Turn = {id:string, items:Row[], status:string}
type Packet = {seq?:number, result?:unknown, error?:string, event:string, id:string, turn:string,
  status:string, key:string, delta:string, item:Row} & Choice

declare global {
  interface Window {
    dbeaverChat: (data:string) => boolean|string
    receiveChat: (batch:Packet[]) => void
  }
}

function setup() {
  let sequence = 0
  const waiting = new Map<number, {resolve:(value:unknown)=>void, reject:(error:Error)=>void}>()
  const modelsReady=ref(false), modelError=ref(''), historyLoading=ref(false), historyError=ref('')
  let generation=0, historyAt=0, historyVersion=0
  const online = ref(false), loading = ref(false), running = ref(false), stopping = ref(false)
  const historyOpen = ref(false), error = ref(''), draft = ref(''), title = ref('')
  const model = ref(''), models = ref<Model[]>([]), rows = ref<Row[]>([])
  const threads = ref<Thread[]>([]), approvals = ref<Choice[]>([])
  const id = ref(''), turn = ref(''), older = ref(''), more = ref('')
  const input = ref<HTMLTextAreaElement>(), timeline = ref<HTMLElement>()
  const edit = ref<'rename'|'archive'|''>(''), name = ref('')
  const busy = computed(() => running.value || loading.value)
  const examples = ['列出我已授权的达梦连接', '帮我分析最近一次 SQL 报错', '查看当前查询结果的行列数']

  const effort=ref('')
  const labels:Record<string,string>={none:'关闭',minimal:'极低',low:'低',medium:'中',high:'高',xhigh:'极高'}
  const current=computed(()=>models.value.find(m=>m.id===model.value))
  watch(current,m=>{effort.value=m?.levels.includes(m.saved)?m.saved:''},{flush:'sync'})
  const groups=computed(()=>{
    const result:{key:string,user?:Row,items:Row[],tools:Row[],last?:Row}[]=[]
    for(const row of rows.value){
      if(row.type==='userMessage'||!result.length)
        result.push({key:row.key,items:[],tools:[]})
      const group=result.at(-1)!
      if(row.type==='userMessage') group.user=row
      else if(row.type==='mcpToolCall') group.tools.push(row)
      else {
        group.items.push(row)
        if(row.type==='agentMessage' && row.text) group.last=row
      }
    }
    return result
  })
  const searchText=ref(''),away=ref(false)
  const filtered=computed(()=>threads.value.filter(t=>t.title.toLowerCase().includes(searchText.value.trim().toLowerCase())))
  const nav=ref<{args:object,label:string,options:{id:string,label:string}[]}>()
  function navigate(source:string){
    if(!nav.value)return
    const ok=window.dbeaverChat(JSON.stringify({op:'navigate',source,...nav.value.args}))
    if(!ok)error.value='连接不可用，请检查授权。'
    nav.value=undefined
  }
  async function destination(args:object,label:string){
    try{
      const options=await call<{id:string,label:string}[]>('lookup')
      if(!options.length)throw Error('请先启动只读服务并授权连接。')
      nav.value={args,label,options}
      if(options.length===1)navigate(options[0].id)
    }catch(e){error.value=(e as Error).message}
  }
  function scroll(){
    const el=timeline.value
    away.value=!!el&&el.scrollHeight-el.scrollTop-el.clientHeight>85
  }
  function icon(t:string){
    return /SQL 报错/.test(t)?'⚠':/SQL/.test(t)?'〈〉':/结果集|选中数据/.test(t)?'▥':/字段/.test(t)?'▯':/索引/.test(t)?'⌗':'▦'
  }
  function validate(){
    for(const f of ctx.files.value)f.invalid=!window.dbeaverChat(JSON.stringify({op:'valid',key:f.key}))
    return !ctx.files.value.some(f=>f.invalid)
  }
  function chartBlock(spec:object){
    return markdown('```chart\n'+JSON.stringify(spec)+'\n```')
  }
  function paste(e:ClipboardEvent){
    const sql=e.clipboardData?.getData('text/plain')||''
    if((sql.length>600||sql.split('\n').length>=8)&&/^\s*(select|with|explain)\b/im.test(sql)){
      e.preventDefault()
      if(!window.dbeaverChat(JSON.stringify({op:'paste',sql})))error.value='未添加，请先确认授权连接。'
    }
  }
  const plot=ref('')
  watch(plot,()=>{if(timeline.value)void diagrams(timeline.value)},{flush:'post'})
  watch([groups,running,historyOpen],()=>{
    if(!historyOpen.value && timeline.value) {if(running.value)charts(timeline.value);else void diagrams(timeline.value)}
  },{flush:'post'})
  function call<T>(op:string, fields:object={}):Promise<T> {
    const seq = ++sequence
    return new Promise<T>((resolve,reject) => {
      waiting.set(seq, {resolve: v => resolve(v as T), reject})
      if (!window.dbeaverChat(JSON.stringify({seq,op,id:id.value,...fields}))) {
        waiting.delete(seq)
        reject(new Error('助手连接不可用，请重试。'))
      }
    })
  }
  const ctx=context(message=>error.value=message)
  function detach(key?:string){
    if(!key||plot.value.includes(key))plot.value=''
    ctx.remove(key)
  }
  function drawLocal(key:string){
    plot.value='```chart\n'+JSON.stringify({source:key,type:'bar',x:0,y:[1]})+'\n```'
    ctx.preview.value=undefined
    bottom(true)
  }
  function focus() { nextTick(() => input.value?.focus()) }
  function bottom(force=false) {
    const el = timeline.value
    if (force || !away.value)
      nextTick(() => { if (timeline.value) timeline.value.scrollTop = timeline.value.scrollHeight })
  }
  function upsert(row:Row) {
    const index = rows.value.findLastIndex(r => r.key===row.key)
    if (index >= 0) rows.value[index] = row
    else rows.value.push(row)
  }
  function end() {
    running.value=false; stopping.value=false; turn.value=''; approvals.value=[]
  }
  function disconnect() {
    generation++; historyVersion++; historyLoading.value=false; modelsReady.value=false
    online.value=false
    end()
    error.value='Codex 已断开。重新连接后可从历史会话继续。'
    waiting.forEach(p => p.reject(new Error(error.value)))
    waiting.clear()
  }
  function receive(e:Packet) {
    if (e.seq != null) {
      const item = waiting.get(e.seq)
      waiting.delete(e.seq)
      if (e.error) item?.reject(new Error(e.error))
      else item?.resolve(e.result)
      return
    }
    if(e.event==='notice'){error.value=e.error||'';return}
    if(e.event==='attachments'){
      ctx.add((e as unknown as {items:typeof ctx.files.value}).items)
      historyOpen.value=false;focus();return
    }
    if(e.event==='turn/completed')historyAt=0
    if (e.event==='disconnected') return disconnect()
    if (!id.value || e.id!==id.value) return
    if (e.event==='turn/started') { turn.value=e.turn; running.value=true; return }
    if (e.turn && turn.value && e.turn!==turn.value) return
    switch(e.event) {
      case 'item/started':
      case 'item/completed':
        if (e.item.type==='userMessage') {
          const i=rows.value.findIndex(r=>r.key==='sending')
          if(i>=0){rows.value.splice(i,1,e.item);break}
        }
        upsert(e.item)
        break
      case 'item/agentMessage/delta': {
        const row=rows.value.findLast(r=>r.key===e.key)
        if(row) row.text+=e.delta
        else upsert({key:e.key,type:'agentMessage',text:e.delta})
        break
      }
      case 'turn/completed':
        end()
        if (e.status==='failed') error.value='本轮未完成，请检查登录状态、网络或换一个模型重试。'
        if (e.status==='interrupted') upsert({key:e.turn,type:'note',text:'已停止生成'})
        focus()
        break
      case 'approval': approvals.value.push(e); break
      case 'serverRequest/resolved': approvals.value=approvals.value.filter(q=>q.key!==e.key); break
      case 'denied': error.value='已拒绝超出只读范围或需要额外输入的请求。'; break
    }
    bottom()
  }
  window.receiveChat = batch => batch.forEach(receive)

  async function guard(fn:()=>Promise<void>) {
    if (loading.value) return
    error.value=''; loading.value=true
    try { await fn() }
    catch(e) {error.value = (e as Error).message}
    finally {loading.value=false}
  }
  type Files=typeof ctx.files.value
  const drafts=new Map<string,{text:string,files:Files,top:number,model:string,effort:string}>()
  const submitted=new Map<string,Files>()
  function stash(){
    drafts.set(id.value,{text:draft.value,files:[...ctx.files.value],top:timeline.value?.scrollTop||0,model:model.value,effort:effort.value})
    ctx.files.value=[]
  }
  function restore(){
    const saved=drafts.get(id.value)
    if(!saved)return
    drafts.delete(id.value)
    draft.value=saved.text;ctx.add(saved.files);validate()
    if(models.value.some(m=>m.id===saved.model)){model.value=saved.model;effort.value=saved.effort}
    nextTick(()=>{resize();if(timeline.value)timeline.value.scrollTop=saved.top})
  }
  function fresh(){
    if(!id.value){historyOpen.value=false;focus();return}
    stash();clear();restore()
  }
  function repeat(row:Row,again=false){
    if(busy.value)return
    if(draft.value||ctx.files.value.length){error.value='请先处理输入区的草稿或附件。';return}
    const prior=sent(row.text)
    draft.value=prior.message
    const files=submitted.get(id.value+'|'+prior.message+JSON.stringify(prior.items))||[]
    ctx.add(files);focus();nextTick(resize)
    if(!validate()||prior.items.length!==files.length){
      error.value='原附件引用不可用，请重新添加并核对后发送。';return
    }
    if(again)send()
  }
  function clear() {
    nav.value=undefined;away.value=false
    ctx.remove();plot.value=''
    effort.value=current.value?.saved || ''
    end(); id.value=''; title.value=''; rows.value=[]; older.value=''
    error.value=''; historyOpen.value=false; edit.value=''; draft.value=''; nextTick(resize); focus()
  }
  function selectModel(list:Model[],preferred:string){
    models.value=list
    model.value=list.find(m=>m.id===preferred)?.id || list.find(m=>m.default)?.id || list[0]?.id || ''
  }
  async function refreshModels(){
    const epoch=generation
    modelError.value=''
    try{
      const {models:list}=await call<{models:Model[]}>('models')
      if(epoch!==generation)return
      const level=effort.value, previousModel=model.value
      selectModel(list,id.value?model.value:'')
      if(id.value&&previousModel===model.value&&current.value?.levels.includes(level))effort.value=level
      modelsReady.value=!!current.value
    }catch(e){if(epoch===generation)modelError.value=(e as Error).message}
  }
  async function init() {
    const epoch=++generation
    const unsent=draft.value,files=ctx.files.value
    ctx.files.value=[]
    clear(); draft.value=unsent;ctx.add(files)
    threads.value=[];more.value='';historyAt=0;historyVersion++
    historyError.value='';historyLoading.value=false;modelsReady.value=false;modelError.value=''
    try{
      const data=await call<{models:Model[]}>('init')
      if(epoch!==generation)return
      selectModel(data.models,'')
      online.value=true
      void loadHistory()
      void refreshModels()
    }catch(e){if(epoch===generation)error.value=(e as Error).message}
  }
  function history(append=false,all=false) {
    if(busy.value||!online.value)return
    if(!append)searchText.value=''
    edit.value=''; historyOpen.value=true
    if(append||!historyAt||Date.now()-historyAt>15000)void loadHistory(append,all)
  }
  async function loadHistory(append=false,all=false){
    if(historyLoading.value)return
    const version=++historyVersion
    historyLoading.value=true; historyError.value=''
    try{
      const seen=new Set<string>()
      do {
        const cursor=append?more.value:''
        if(seen.has(cursor))break
        seen.add(cursor)
        const page=await call<{data:Thread[],next:string}>('history',{cursor})
        if(version!==historyVersion)return
        threads.value=append?[...threads.value,...page.data]:page.data
        more.value=page.next
        if(!append)historyAt=Date.now()
        append=true
      }while(all&&more.value&&historyOpen.value&&searchText.value)
    }catch(e){if(version===historyVersion)historyError.value=(e as Error).message}
    finally{if(version===historyVersion)historyLoading.value=false}
  }
  async function turns() {
    const el=timeline.value, height=el?.scrollHeight || 0
    const page=await call<{data:Turn[],next:string}>('turns',{cursor:older.value})
    const prepend=!!older.value
    const visible=page.data.reverse().flatMap(t=>{
      if(t.status==='inProgress') {running.value=true; turn.value=t.id}
      if (t.status==='interrupted' || t.status==='failed')
        t.items.push({key:t.id,type:'note',text:t.status==='failed'?'本轮未完成':'已停止生成'})
      return t.items
    })
    rows.value=[...visible,...rows.value]; older.value=page.next
    if (prepend && el) nextTick(()=>{el.scrollTop+=el.scrollHeight-height})
    else bottom(true)
  }
  function open(thread:Thread) {
    guard(async()=>{
      const data=await call<{id:string,model:string,effort?:string}>('open',{id:thread.id})
      stash();clear(); id.value=data.id; title.value=thread.title
      if (!modelsReady.value || models.value.some(m=>m.id===data.model)) model.value=data.model
      if(data.effort && (!modelsReady.value || current.value?.levels.includes(data.effort))) effort.value=data.effort
      await turns();restore()
    })
  }
  function update() {
    guard(async()=>{
      await call(edit.value,{title:name.value})
      historyAt=0
      if(edit.value==='rename')threads.value=threads.value.map(t=>t.id===id.value?{...t,title:name.value}:t)
      else threads.value=threads.value.filter(t=>t.id!==id.value)
      if(edit.value==='rename') {title.value=name.value; edit.value=''}
      else {drafts.delete(id.value);clear();restore()}
    })
  }
  function send() {
    const message=draft.value.trim()
    if(!validate()){error.value='有附件失效，请移除或重新添加。';return}
    const sending=[...ctx.files.value]
    const attachments=sending.map(f=>f.key)
    if (!online.value || !modelsReady.value || !current.value || busy.value || !message) return
    guard(async()=>{
      if (!id.value) {
        const data=await call<{id:string}>('new',{model:model.value})
        historyAt=0; id.value=data.id; title.value=message.slice(0,60)
      }
      if(sending.length)submitted.set(id.value+'|'+message+JSON.stringify(sending.map(({title,body})=>({title,body}))),sending)
      draft.value=''; running.value=true
      upsert({key:'sending',type:'userMessage',text:message})
      nextTick(resize); bottom(true)
      try {
        const data=await call<{turn:string}>('send',{message,attachments,model:model.value,effort:effort.value})
        attachments.forEach(k=>ctx.remove(k,true))
        if(current.value) current.value.saved=effort.value
        if(running.value) turn.value=data.turn
      } catch(e) {
        rows.value=rows.value.filter(r=>r.key!=='sending')
        end(); draft.value=message; throw e
      }
    })
  }
  async function stop() {
    if (!turn.value || stopping.value) return
    stopping.value=true
    try {await call('stop',{turn:turn.value})}
    catch(e) {stopping.value=false; if(running.value) error.value=(e as Error).message}
  }
  async function answer(q:Choice, choice:string) {
    approvals.value=approvals.value.filter(a=>a.key!==q.key)
    try {await call('answer',{key:q.key,choice})}
    catch(e) {error.value=(e as Error).message}
  }
  const copyTimers=new WeakMap<HTMLButtonElement,number>()
  function copy(e:MouseEvent, value?:string) {
    const target=e.target as Element
    const table=target.closest<HTMLElement>('[data-table]')?.dataset.table
    if(table){
      const [schema,name]=table.split('.')
      void destination({schema,table:name},'打开 '+table)
      return
    }
    const button=target.closest('button')
    if(button?.hasAttribute('data-draft')){
      const sql=button.closest('.snippet')?.querySelector('code')?.textContent
      if(sql)void destination({sql},'新建 SQL 草稿')
      return
    }
    if(!button || (value==null && !button.hasAttribute('data-copy'))) return
    const text=value ?? button.closest('.snippet')?.querySelector('code')?.textContent
    if(!text) return
    const done=window.dbeaverChat(JSON.stringify({op:'copy',value:text}))
    const feedback=done?'已复制':'复制失败'
    if(value==null)button.textContent=feedback
    else {
      button.dataset.state=done?'ok':'error'
      button.title=feedback
      button.setAttribute('aria-label',feedback)
    }
    window.clearTimeout(copyTimers.get(button))
    copyTimers.set(button,window.setTimeout(()=>{
      if(value==null)button.textContent='复制'
      else {
        delete button.dataset.state
        button.title='复制回答'
        button.setAttribute('aria-label','复制回答')
      }
    },1500))
  }
  function resize() {
    if(input.value) {
      input.value.style.height='auto'
      input.value.style.height=Math.min(input.value.scrollHeight,150)+'px'
    }
  }
  function key(e:KeyboardEvent) {
    if(e.key==='Escape' && running.value && !e.isComposing){e.preventDefault();void stop();return}
    if(e.key==='Enter' && !e.shiftKey && !e.isComposing && e.keyCode!==229) {e.preventDefault();send()}
  }
  function format(time:number) {return new Date(time*1000).toLocaleString('zh-CN',{month:'numeric',day:'numeric',hour:'2-digit',minute:'2-digit'})}
  function batches(tools:Row[]){
    const map=new Map<string,Row[]>()
    for(const row of tools){
      if(!map.has(row.text))map.set(row.text,[])
      map.get(row.text)!.push(row)
    }
    return Array.from(map.values())
  }
  function outstanding(tools:Row[]){
    const failed=new Set<string>()
    for(const row of tools){
      if(row.status==='failed')failed.add(row.text)
      if(row.status==='completed')failed.delete(row.text)
    }
    return failed.size>0
  }
  onMounted(()=>{
    const dock=document.querySelector('footer')!
    new ResizeObserver(()=>{
      document.documentElement.style.setProperty('--dock',dock.offsetHeight+'px')
      bottom()
    }).observe(dock)
    window.setInterval(()=>{if(ctx.files.value.length)validate()},3000)
    let attempts=0
    const start=()=>{
      if(typeof window.dbeaverChat==='function') init()
      else if(++attempts<100) setTimeout(start,50)
      else error.value='无法连接 DBeaver，请关闭后重新打开助手。'
    }
    start()
  })
  return {...ctx,modelsReady,modelError,refreshModels,historyLoading,historyError,loadHistory,batches,outstanding,chartBlock,fresh,restore,repeat,icon,paste,nav,navigate,scroll,bottom,away,filtered,searchText,detach,sent,drawLocal,plot,current,labels,effort,groups,online,loading,running,stopping,historyOpen,error,draft,title,model,models,rows,threads,approvals,
    id,turn,older,more,input,timeline,edit,name,busy,examples,markdown,clear,history,open,update,send,stop,answer,
    copy,key,resize,format,init,loadOlder:()=>guard(turns),use:(s:string)=>{draft.value=s;focus();nextTick(resize)}}
}
export function mount(render: RenderFunction) {createApp({setup,render}).mount('#app')}

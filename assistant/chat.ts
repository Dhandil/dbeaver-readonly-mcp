import {createApp, ref, nextTick, computed, onMounted, type RenderFunction} from 'vue'
import {markdown} from './markdown'

type Row = {key:string, type:string, text:string, status?:string, duration?:number}
type Thread = {id:string, title:string, time:number}
type Choice = {key:string, prompt:string, choices:string[]}
type Model = {id:string, label:string, default:boolean}
type Turn = {id:string, items:Row[], status:string}
type Packet = {seq?:number, result?:unknown, error?:string, event:string, id:string, turn:string,
  status:string, key:string, delta:string, item:Row} & Choice

declare global {
  interface Window {
    dbeaverChat: (data:string) => boolean
    receiveChat: (batch:Packet[]) => void
  }
}

function setup() {
  let sequence = 0
  const waiting = new Map<number, {resolve:(value:unknown)=>void, reject:(error:Error)=>void}>()
  const online = ref(false), loading = ref(false), running = ref(false), stopping = ref(false)
  const historyOpen = ref(false), error = ref(''), draft = ref(''), title = ref('')
  const model = ref(''), models = ref<Model[]>([]), rows = ref<Row[]>([])
  const threads = ref<Thread[]>([]), approvals = ref<Choice[]>([])
  const id = ref(''), turn = ref(''), older = ref(''), more = ref('')
  const input = ref<HTMLTextAreaElement>(), timeline = ref<HTMLElement>()
  const edit = ref<'rename'|'archive'|''>(''), name = ref('')
  const busy = computed(() => running.value || loading.value)
  const examples = ['列出我已授权的达梦连接', '帮我分析最近一次 SQL 报错', '查看当前查询结果的行列数']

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
  function focus() { nextTick(() => input.value?.focus()) }
  function bottom(force=false) {
    const el = timeline.value
    if (force || !el || el.scrollHeight-el.scrollTop-el.clientHeight < 90)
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
    if (e.event==='disconnected') return disconnect()
    if (!id.value || e.id!==id.value) return
    if (e.event==='turn/started') { turn.value=e.turn; running.value=true; return }
    if (e.turn && turn.value && e.turn!==turn.value) return
    switch(e.event) {
      case 'item/started':
      case 'item/completed':
        if (e.item.type==='userMessage') rows.value=rows.value.filter(r => r.key!=='sending')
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
  function clear() {
    end(); id.value=''; title.value=''; rows.value=[]; older.value=''
    error.value=''; historyOpen.value=false; edit.value=''; draft.value=''; nextTick(resize); focus()
  }
  function init() {
    const unsent=draft.value
    clear(); draft.value=unsent
    guard(async()=>{
      const data=await call<{models:Model[]}>('init')
      models.value=data.models
      model.value=models.value.find(m=>m.default)?.id || models.value[0]?.id || ''
      online.value=true
      focus()
    })
  }
  function history(append=false) {
    if (busy.value) return
    edit.value=''; historyOpen.value=true
    guard(async()=>{
      const page=await call<{data:Thread[],next:string}>('history',{cursor:append?more.value:''})
      threads.value=append?[...threads.value,...page.data]:page.data
      more.value=page.next
    })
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
      const data=await call<{id:string,model:string}>('open',{id:thread.id})
      clear(); id.value=data.id; title.value=thread.title
      if (models.value.some(m=>m.id===data.model)) model.value=data.model
      await turns()
    })
  }
  function update() {
    guard(async()=>{
      await call(edit.value,{title:name.value})
      if(edit.value==='rename') {title.value=name.value; edit.value=''}
      else clear()
    })
  }
  function send() {
    const message=draft.value.trim()
    if (!online.value || busy.value || !message) return
    guard(async()=>{
      if (!id.value) {
        const data=await call<{id:string}>('new',{model:model.value})
        id.value=data.id; title.value=message.slice(0,60)
      }
      draft.value=''; running.value=true
      upsert({key:'sending',type:'userMessage',text:message})
      nextTick(resize); bottom(true)
      try {
        const data=await call<{turn:string}>('send',{message,model:model.value})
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
  function copy(e:MouseEvent, value?:string) {
    const button=(e.target as Element).closest('button')
    if(!button || (value==null && !button.hasAttribute('data-copy'))) return
    const text=value ?? button.closest('.snippet')?.querySelector('code')?.textContent
    if(!text) return
    const done=window.dbeaverChat(JSON.stringify({op:'copy',value:text}))
    button.textContent=done?'已复制':'复制失败'
    setTimeout(()=>button.textContent=value==null?'复制':'复制回答',1500)
  }
  function resize() {
    if(input.value) {
      input.value.style.height='auto'
      input.value.style.height=Math.min(input.value.scrollHeight,150)+'px'
    }
  }
  function key(e:KeyboardEvent) {
    if(e.key==='Enter' && !e.shiftKey && !e.isComposing && e.keyCode!==229) {e.preventDefault();send()}
  }
  function format(time:number) {return new Date(time*1000).toLocaleString('zh-CN',{month:'numeric',day:'numeric',hour:'2-digit',minute:'2-digit'})}
  onMounted(()=>{
    let attempts=0
    const start=()=>{
      if(typeof window.dbeaverChat==='function') init()
      else if(++attempts<100) setTimeout(start,50)
      else error.value='无法连接 DBeaver，请关闭后重新打开助手。'
    }
    start()
  })
  return {online,loading,running,stopping,historyOpen,error,draft,title,model,models,rows,threads,approvals,
    id,turn,older,more,input,timeline,edit,name,busy,examples,markdown,clear,history,open,update,send,stop,answer,
    copy,key,resize,format,init,loadOlder:()=>guard(turns),use:(s:string)=>{draft.value=s;focus();nextTick(resize)}}
}
export function mount(render: RenderFunction) {createApp({setup,render}).mount('#app')}

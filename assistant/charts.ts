import type * as ECharts from 'echarts'
declare global {interface Window {echarts:typeof ECharts}}
type Data={columns:string[],rows:(string|null)[][],truncated:boolean}
const types:Record<string,string>={bar:'柱状图',horizontal:'横向条形图',stacked:'堆叠柱状图',line:'折线图',
  pie:'饼图',donut:'环形图',scatter:'散点图',heatmap:'热力图',funnel:'漏斗图',radar:'雷达图',gauge:'仪表盘'}
export function button(parent:HTMLElement,title:string,click:()=>void){
  const b=document.createElement('button')
  b.textContent=title;b.onclick=click;parent.append(b)
  return b
}
export function controls(block:HTMLElement,bar:HTMLElement,graph:HTMLElement){
  const full=button(bar,'全屏',()=>{
    const active=block.classList.toggle('expanded')
    full.textContent=active?'退出全屏':'全屏'
  })
  function save(type:string){
    const svg=graph.querySelector('svg')
    if(!svg)return
    const clone=svg.cloneNode(true) as SVGElement
    const bounds=svg.getBoundingClientRect()
    if(bounds.width&&bounds.height){
      clone.setAttribute('width',String(bounds.width))
      clone.setAttribute('height',String(bounds.height))
    }
    const xml=new XMLSerializer().serializeToString(clone)
    const url='data:image/svg+xml;base64,'+btoa(Array.from(new TextEncoder().encode(xml),b=>String.fromCharCode(b)).join(''))
    const send=(value:string)=>window.dbeaverChat(JSON.stringify({op:'saveChart',value}))
    if(type==='svg'){send(url);return}
    const im=new Image()
    im.onload=()=>{
      const canvas=document.createElement('canvas')
      const rect=svg.getBoundingClientRect()
      canvas.width=Math.min(4096,2*(rect.width||im.width||900))
      canvas.height=Math.min(4096,2*(rect.height||im.height||500))
      const ctx=canvas.getContext('2d')!
      ctx.fillStyle='white';ctx.fillRect(0,0,canvas.width,canvas.height)
      ctx.drawImage(im,0,0,canvas.width,canvas.height)
      send(canvas.toDataURL('image/png'))
    }
    im.src=url
  }
  const menu=document.createElement('select')
  menu.className='exports'
  menu.setAttribute('aria-label','导出图表')
  menu.add(new Option('导出',''))
  menu.options[0].disabled=true
  for(const type of ['png','svg'])menu.add(new Option(type.toUpperCase(),type))
  menu.value=''
  menu.onchange=()=>{
    const type=menu.value
    menu.value=''
    if(type)save(type)
  }
  bar.append(menu)
}

function options(type:string,d:Data,x:number,y:number[],title:string,zoom:boolean):ECharts.EChartsOption{
  const names=d.rows.map((r,i)=>String(r[x]??('第'+(i+1)+'行')))
  const values=(c:number)=>d.rows.map(r=>{
    const v=r[c]
    return v!=null && v.trim() && Number.isFinite(Number(v)) ? Number(v):null
  })
  const labels=(i:number)=>d.columns[i]||'列'+(i+1)
  const base={animation:false,tooltip:{renderMode:'richText' as const,confine:true},
    title:{text:title.slice(0,48),textStyle:{fontSize:14},left:'center'},legend:{type:'scroll' as const,top:28}}
  const ys=y.map(values)
  if(!ys.length||ys.some((v,i)=>(type!=='heatmap'||i>0)&&v.every(a=>a===null)))throw Error('请选数值列')
  const nums=ys[0]
  const data=names.flatMap((name,i)=>nums[i]===null?[]:[{name,value:nums[i]}])
  if(type==='pie'||type==='donut'||type==='funnel'){
    if(data.some(v=>v.value<0))throw Error('请选非负数值')
    return {...base,series:[type==='funnel'?{type:'funnel',top:64,data}:
        {type:'pie',center:['50%','58%'],radius:type==='pie'?'58%':['32%','58%'],data}]}
  }
  if(type==='gauge')return {...base,series:[{type:'gauge',max:Math.max(100,data[0].value),data:[data[0]]}]}
  if(type==='radar'){
    if(y.length<3)throw Error('雷达图至少需要三列数值')
    return {...base,radar:{center:['50%','58%'],radius:'55%',indicator:y.map((c,i)=>({name:labels(c),
      max:Math.max(1,...ys[i].map(n=>n??0))}))},series:[{type:'radar',data:names.flatMap((name,i)=>
        ys.some(v=>v[i]==null)?[]:[{name,value:ys.map(v=>v[i]!)}])}]}
  }
  if(type==='heatmap'){
    if(y.length<2)throw Error('热力图需要第二维和数值列')
    const a=Array.from(new Set(names)),b=Array.from(new Set(d.rows.map(r=>String(r[y[0]]))))
    const v=ys[1].filter(n=>n!==null)
    return {...base,grid:{bottom:72},xAxis:{type:'category',data:a},yAxis:{type:'category',data:b},
      visualMap:{min:Math.min(...v),max:Math.max(...v),orient:'horizontal',bottom:0,left:'center'},
      series:[{type:'heatmap',data:d.rows.flatMap((r,i)=>ys[1][i]==null?[]:[[a.indexOf(names[i]),b.indexOf(String(r[y[0]])),ys[1][i]]])}]}
  }
  const horizontal=type==='horizontal', scatter=type==='scatter'
  const axis=scatter?{type:'value' as const}:{type:'category' as const,data:names,axisLabel:{width:100,overflow:'truncate' as const}}
  const numeric={type:'value' as const}
  const xs=values(x)
  if(scatter&&xs.every(v=>v==null))throw Error('散点图的横轴需为数值列')
  return {...base,grid:{left:12,top:65,right:zoom&&horizontal?46:18,bottom:zoom&&!horizontal?55:16,containLabel:true},xAxis:horizontal?numeric:axis,yAxis:horizontal?axis:numeric,
    dataZoom:zoom?[{type:'slider',...(horizontal?{yAxisIndex:0,right:8,width:15}:{xAxisIndex:0,bottom:8,height:18})}]:[],
    series:y.map((c,j)=>({type:scatter?'scatter':type==='line'?'line':'bar',name:labels(c),
      stack:type==='stacked'?'sum':undefined,
      data:scatter?xs.flatMap((v,i)=>v==null||ys[j][i]==null?[]:[[v,ys[j][i]]]):ys[j]}))}
}
// Load only the two trusted scripts bundled with this plugin, never model content.
export function loadLibrary(name:'echarts'|'mermaid'){
  if(window[name])return true
  const source=window.dbeaverChat(JSON.stringify({op:'library',name}))
  if(typeof source!=='string')return false
  const script=document.createElement('script')
  script.textContent=source
  document.head.append(script)
  script.remove()
  return !!window[name]
}
const instances=new Map<HTMLElement,()=>void>()
export function charts(root:HTMLElement){
  for(const [el,dispose] of instances)if(!el.isConnected){dispose();instances.delete(el)}
  for(const block of root.querySelectorAll<HTMLElement>('[data-chart]:not([data-loaded])')){
    block.dataset.loaded='1'
    const bar=block.querySelector('div')!,pre=block.querySelector('pre')!
    try{
      const spec=JSON.parse(pre.textContent!)
      if(!/^[a-f0-9-]{36}$/.test(spec.source))throw Error()
      const raw=window.dbeaverChat(JSON.stringify({op:'chart',id:spec.source}))
      if(typeof raw!=='string'||!raw)throw Error()
      const d:Data=JSON.parse(raw)
      const graph=document.createElement('div'),settings=document.createElement('div'),note=document.createElement('small')
      graph.className='plot';settings.className='settings'
      block.append(settings,graph,note);pre.hidden=true
      if(!loadLibrary('echarts'))throw Error()
      const chart=window.echarts.init(graph,undefined,{renderer:'svg'})
      const needsZoom=()=>d.rows.length>50||(d.rows.length>15&&graph.clientWidth<d.rows.length*32)
      let zoom=needsZoom()
      const observer=new ResizeObserver(()=>{
        if(!graph.clientWidth)return
        chart.resize()
        if(zoom!==needsZoom()){zoom=needsZoom();draw()}
      })
      observer.observe(graph);instances.set(block,()=>{observer.disconnect();chart.dispose()})
      function select(label:string,items:Record<string,string>,value:string) {
        const s=document.createElement('select');s.title=label;s.setAttribute('aria-label',label)
        for(const [k,v] of Object.entries(items))s.add(new Option(v,k))
        s.value=value
        const field=document.createElement('label')
        field.append(label,s);settings.append(field)
        const update=()=>{s.title=label+' · '+(s.selectedOptions[0]?.text??'请选择')}
        update()
        s.onchange=()=>{update();draw()}
        return s
      }
      const cols=Object.fromEntries(d.columns.map((v,i)=>[i,v||'列'+(i+1)]))
      const type=select('图形',types,spec.type),x=select('分类列',cols,String(spec.x??0))
      const y=select('数值列',cols,String(spec.y?.[0]??1))
      const multi=document.createElement('input')
      multi.title='附加列序号，从 1 开始，逗号分隔';multi.placeholder='附加列 3,4'
      multi.value=Array.isArray(spec.y)?spec.y.slice(1,10).filter(Number.isInteger).map((n:number)=>n+1).join(','):''
      if(d.columns.length>2)settings.append(multi)
      multi.onchange=draw
      settings.hidden=true
      const title=document.createElement('span')
      title.textContent=String(spec.title||'本地图表')
      bar.replaceChildren(title)
      const toggle=button(bar,'编辑',()=>{
        settings.hidden=!settings.hidden
        toggle.setAttribute('aria-expanded',String(!settings.hidden))
      })
      toggle.setAttribute('aria-expanded','false')
      function draw(){
        chart.clear()
        if(x.selectedIndex<0||y.selectedIndex<0||!type.value||x.value===y.value){
          settings.hidden=false
          toggle.setAttribute('aria-expanded','true')
          note.textContent='请选择不同的分类列和数值列，例如合同状态代码和合同数量。'
          return
        }
        const extra=multi.value.split(/[,，]/).map(v=>Number(v)-1).filter(v=>Number.isInteger(v)&&v>=0&&v<d.columns.length)
        try{
          chart.setOption(options(type.value,d,Number(x.value),[Number(y.value),...extra],String(spec.title??''),zoom))
          note.textContent='查询结果 '+d.rows.length+' 行'+(d.truncated?' · 结果已截断':'')+(type.value==='gauge'?' · 仅首个有效值':'')
        }catch(e){note.textContent=e instanceof Error&&/^请|^雷达|^热力|^散点/.test(e.message)?e.message:'无法绘制，请检查列选择'}
      }
      note.title='图表使用 DBeaver 本地的查询结果。按状态分组时，每行代表一个状态组。'
      controls(block,bar,graph);draw()
    }catch{bar.querySelector('span')!.textContent='本地引用无效或已过期，请重新添加结果'}
  }
}

import {controls,charts,loadLibrary} from './charts'
import purify from 'dompurify'
import type {Mermaid} from 'mermaid'
declare global {interface Window {mermaid:Mermaid}}
let index=0
export async function diagrams(root:HTMLElement) {
  charts(root)
  const blocks=root.querySelectorAll<HTMLElement>('section[data-graph]:not([data-loaded])')
  if (!blocks.length || !loadLibrary('mermaid')) return
  const lib=window.mermaid
  lib.initialize({startOnLoad:false, securityLevel:'strict',htmlLabels:false,
    flowchart:{htmlLabels:false},suppressErrorRendering:true,maxEdges:150,maxTextSize:20000})
  for (const block of blocks) {
    if (!block.isConnected || block.dataset.loaded) continue
    block.dataset.loaded='1'
    const code=block.querySelector('pre')!
    const source=code.textContent!.trim()
    const bar=block.querySelector('div')!
    try {
      if (!/^(flowchart|graph|erDiagram|classDiagram|sequenceDiagram|stateDiagram(?:-v2)?|mindmap|gantt)\b/.test(source)
          || /%%\{|^\s*(click|linkStyle|href)\s/im.test(source) || source.length>20000) throw Error()
      const {svg}=await lib.render('diagram'+(++index),source)
      const graph=document.createElement('div')
      graph.className='diagram'
      graph.innerHTML=purify.sanitize(svg,{USE_PROFILES:{svg:true,svgFilters:true},
        FORBID_TAGS:['foreignObject','a','image','script','animate','set','use']})
      if(!graph.querySelector('svg')) throw Error()
      for(const node of graph.querySelectorAll<SVGElement>('g.node,g.entity,g.entityNode')){
        const label=Array.from(node.querySelectorAll('tspan,text')).map(el=>el.textContent).join(' ')
        const match=label.match(/[A-Za-z_][\w$#]*\.[A-Za-z_][\w$#]*/)
        if(match){node.dataset.table=match[0];node.style.cursor='pointer'}
      }
      block.append(graph)
      code.hidden=true
      const toggle=document.createElement('button')
      toggle.textContent='源码'
      toggle.onclick=()=>{
        graph.hidden=!graph.hidden
        code.hidden=!graph.hidden
        toggle.textContent=graph.hidden?'图形':'源码'
      }
      const zoom=document.createElement('button')
      zoom.textContent='放大'
      zoom.onclick=()=>{
        graph.classList.toggle('zoom')
        zoom.textContent=graph.classList.contains('zoom')?'还原':'放大'
      }
      bar.append(toggle,zoom)
      controls(block,bar,graph)
    } catch {bar.querySelector('span')!.textContent='图形暂不可用，显示源码'}
  }
}

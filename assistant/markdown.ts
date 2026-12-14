import MarkdownIt from 'markdown-it'
import highlight from 'highlight.js/lib/core'
import sql from 'highlight.js/lib/languages/sql'

highlight.registerLanguage('sql', sql)
const md = new MarkdownIt({html:false, breaks:true, linkify:false})
md.disable(['link','image','autolink'])
md.renderer.rules.fence = (tokens, i) => {
  const {content, info} = tokens[i]
  const name = info.trim().split(/\s+/)[0].toLowerCase()
  const isSQL = ['sql','mysql','pgsql','plsql','dm','dameng'].includes(name)
  const code = isSQL && content.length < 64000
    ? highlight.highlight(content, {language:'sql'}).value : md.utils.escapeHtml(content)
  const label = isSQL ? 'SQL' : md.utils.escapeHtml(name.slice(0,24) || '代码')
  return '<section class="snippet"'+(name==='mermaid'?' data-graph':name==='chart'?' data-chart':'')+'><div><span>' + label +
    '</span>'+(isSQL?'<button data-draft>打开到编辑器</button>':'')+'<button data-copy>复制</button></div><pre><code>' + code + '</code></pre></section>'
}
const inline=md.renderer.rules.code_inline!
md.renderer.rules.code_inline=(tokens,i,...rest)=>{
  const name=tokens[i].content
  if(/^[A-Za-z_][\w$#]*\.[A-Za-z_][\w$#]*$/.test(name))
    return '<button class="dbref" data-table="'+name+'" title="核对并打开数据库表">'+name+'</button>'
  return inline(tokens,i,...rest)
}
export const markdown = (text:string) => md.render(text)

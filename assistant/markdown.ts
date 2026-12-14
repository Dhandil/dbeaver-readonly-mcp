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
  return '<section class="snippet"><div><span>' + label +
    '</span><button data-copy>复制</button></div><pre><code>' + code + '</code></pre></section>'
}
export const markdown = (text:string) => md.render(text)

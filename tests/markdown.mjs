import assert from 'node:assert/strict'
import {build} from '../assistant/node_modules/esbuild/lib/main.js'
const result=await build({entryPoints:['assistant/markdown.ts'],bundle:true,write:false,format:'esm'})
const {markdown}=await import('data:text/javascript;base64,'+Buffer.from(result.outputFiles[0].contents).toString('base64'))
const code=markdown('```sql\nSELECT 1 AS demo;\n```')
assert.match(code,/hljs-keyword/)
assert.match(code,/data-copy/)
const text=markdown('**安全** <script>alert(1)</script>\n![图片](https://example.invalid/img)\n[跳转](https://example.invalid)\n```sql\nSELECT \'<img src=x>\';\n```')
assert.match(text,/<strong>安全<\/strong>/)
assert.doesNotMatch(text,/<script|<img|<a\s/i)
console.log('通过 Markdown、SQL 高亮和远程内容过滤测试。')

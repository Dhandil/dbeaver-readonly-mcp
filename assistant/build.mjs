import { build } from 'esbuild'
import { compileTemplate } from 'vue/compiler-sfc'
import { mkdirSync, readFileSync, writeFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'

const target = process.argv[2]
const read = path => readFileSync(path, 'utf8')
const template = compileTemplate({source: read('view.html'), filename:'view.html', id:'chat'})
if (template.errors.length) throw template.errors[0]
const bundle = await build({
  stdin: {contents: template.code + '\nimport { mount } from "./chat"; mount(render)', resolveDir:process.cwd()},
  bundle:true, write:false, minify:true, target:'safari16', metafile:true,
  define: {'process.env.NODE_ENV':'"production"', __VUE_OPTIONS_API__:'false',
    __VUE_PROD_DEVTOOLS__:'false', __VUE_PROD_HYDRATION_MISMATCH_DETAILS__:'false'}
})
const js = bundle.outputFiles[0].text.replaceAll(/<\/script/gi, '<\\/script')
mkdirSync(target, {recursive:true})
for (const name of ['echarts','mermaid'])
  writeFileSync(join(target,name+'.js'),read('node_modules/'+name+'/dist/'+name+'.min.js'))
writeFileSync(join(target,'index.html'), `<!doctype html><html lang="zh-CN"><head>
<meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; script-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
<title>Codex 助手</title><style>${read('style.css')}</style></head>
<body><div id="app">正在加载助手…</div><script>${js}</script></body></html>`)
const packages = new Set(Object.keys(bundle.metafile.inputs).map(p => p.match(/^node_modules\/(?:@[^/]+\/)?[^/]+/)?.[0]).filter(Boolean))
const licenses = [...packages].map(dir => {
  const files = readdirSync(dir).filter(s => /^(license|licence|copyright)([-.]|$)/i.test(s))
  if (!files.length) throw new Error('缺少许可证 ' + dir)
  return dir.slice('node_modules/'.length) + '\n' + files.map(f => read(join(dir,f))).join('\n')
})
writeFileSync(join(target, 'THIRD_PARTY_NOTICES.txt'), [read('node_modules/echarts/LICENSE'),read('node_modules/zrender/LICENSE'),read('node_modules/mermaid/LICENSE'), ...licenses].join('\n\n'))

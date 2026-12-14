import {ref} from 'vue'
type FileRef={key:string,title:string,body:string,chart:boolean,invalid?:boolean}
export function context(fail:(reason:string)=>void){
  const files=ref<FileRef[]>([]), preview=ref<FileRef>()
  function add(items:FileRef[]){
    for(const item of items){
      if(files.value.some(f=>f.key===item.key))continue
      if(files.value.length>=12){fail('每条消息最多 12 个附件');break}
      files.value.push(item)
    }
  }
  function remove(key?:string,submitted=false){
    for(const file of files.value)if((!key||file.key===key)&&!submitted)
      window.dbeaverChat(JSON.stringify({op:'discard',key:file.key}))
    files.value=key?files.value.filter(f=>f.key!==key):[]
    preview.value=undefined
  }
  return {files,preview,add,remove}
}
export function sent(text:string){
  const [message,raw]=text.split('\n\n[DBeaver 上下文]\n')
  try{
    const items=JSON.parse(raw)
    if(Array.isArray(items)&&items.every(m=>typeof m?.title==='string'&&typeof m.body==='string'))
      return {message,items}
  }catch{}
  return {message:text,items:[]}
}

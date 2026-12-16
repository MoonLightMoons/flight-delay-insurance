import {settings,sync} from './retrieval.mjs'

const args=process.argv.slice(2)
if(args.length>1 || (args.length===1&&args[0]!=='--apply'))throw Error('仅支持 --apply 或不带参数预览')
const cfg=settings()
console.log(await sync(cfg,args.includes('--apply')))

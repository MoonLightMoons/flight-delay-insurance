<script setup lang="ts">
import { ref } from 'vue'
import { get } from '../../api/business'
type Instance={active?:number;idle?:number;waiting?:number;readOnly:boolean|number;slowLog:boolean|number;slowSeconds:number}
type Monitor={primary:Instance;replica:Instance&{online:boolean;age:number;flights?:number;lastFlight?:string;dailyRows?:number;lastSettlement?:string}
  reconciliation:{checked:number;mismatched:number;missing:number}
  reports:{count:number;averageMs:number;p95Ms:number;failed:number;slow:{tool:string;count:number}[]};cacheHits:number;rollup:boolean}
const report=ref<Monitor>(),busy=ref(false),error=ref('')
async function refresh(){
  if(busy.value)return
  busy.value=true;error.value=''
  try{report.value=await get<Monitor>('/analytics/monitor')}
  catch(e){report.value=undefined;error.value=(e as Error).message}
  finally{busy.value=false}
}
function pool(s:Instance){
  return '使用中 '+(s.active??'—')+' · 空闲 '+(s.idle??'—')+' · 等待 '+(s.waiting??'—')
}
function log(s:Instance){return s.slowLog?'慢查询日志已开启，阈值 '+s.slowSeconds+' 秒':'慢查询日志未开启'}
</script>
<template>
  <section class="panel monitor">
    <header class="panel-heading"><div><h2>数据库运行监控</h2><p>按需读取主从连接、复制心跳和本次服务运行期间的分析耗时。</p></div>
      <button class="button small-button" :disabled="busy" @click="refresh">{{ busy?'读取中…':report?'刷新监控':'查看监控' }}</button>
    </header>
    <p v-if="error" role="alert" class="callout tone-pink">{{ error }}</p>
    <template v-if="report">
      <div class="metrics">
        <article><small>主库</small><strong>{{ report.primary.readOnly?'只读':'在线 · 可写' }}</strong><p>{{ pool(report.primary) }}</p><p>{{ log(report.primary) }}</p></article>
        <article><small>从库 · 心跳距今</small>
          <strong>{{ report.replica.online?report.replica.age+' 秒':'连接或水位不可用' }}</strong>
          <template v-if="report.replica.online"><p v-if="!report.replica.readOnly||report.replica.age>60||report.replica.age<0" class="callout tone-pink">检查只读状态和复制水位</p><p>{{ pool(report.replica) }}</p><p>{{ log(report.replica) }}</p></template>
        </article>
        <article><small>历史航班 · 汇总覆盖</small><strong>{{ report.replica.flights?.toLocaleString()??'—' }}</strong><p>航班日期截至 {{ report.replica.lastFlight??'—' }}</p><p>产品日汇总 {{ report.replica.dailyRows??'—' }} 行，末日 {{ report.replica.lastSettlement??'—' }}</p></article>
        <article><small>本次启动以来的对账请求</small><strong>已核对 {{ report.reconciliation.checked }} 次</strong>
          <p :class="{'tone-pink':report.reconciliation.mismatched}">其中存在差额 {{ report.reconciliation.mismatched }} 次</p><p>缺少快照 {{ report.reconciliation.missing }} 次</p></article>
        <article><small>最近 {{ report.reports.count }} 次分析读取 · P95</small><strong>{{ report.reports.count?report.reports.p95Ms+' ms':'暂无样本' }}</strong>
          <p>平均 {{ report.reports.averageMs }} ms · 失败 {{ report.reports.failed }} 次</p><p>本次启动以来缓存命中 {{ report.cacheHits }} 次</p></article>
      </div>
      <p class="muted">慢读取按次数排序，统计最近最多 200 次从库读取，含排队与网络，不含模型生成。仅展示耗时达到 1 秒的工具。</p>
      <ol v-if="report.reports.slow.length"><li v-for="item in report.reports.slow" :key="item.tool">{{ item.tool }} · {{ item.count }} 次</li></ol>
      <p v-else>暂无慢读取</p>
    </template>
  </section>
</template>
<style scoped>
.metrics{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(235px,100%),1fr));gap:12px;margin-block:14px}
article{border:2px solid;border-radius:12px;padding:15px;background:#f2f6ff}
article strong{display:block;font-size:21px;margin-block:8px}
article p,.monitor li{font-size:13px;line-height:1.7}
</style>

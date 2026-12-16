// 在生产构建上运行，只替换外部 HTTP 响应，不连接数据库。
const {test, before, after} = require('node:test')
const assert = require('node:assert/strict')
const {chromium} = require('playwright-core')

let browser, server, url
before(async () => {
  const {preview} = await import('vite')
  server = await preview({preview: {host:'127.0.0.1', port:0, open:false}})
  url = 'http://127.0.0.1:' + server.httpServer.address().port + '/policies'
  browser = await chromium.launch(process.env.CHROME_PATH
    ? {executablePath:process.env.CHROME_PATH}
    : {channel:'msedge'})
})
after(async () => {
  await browser?.close()
  server?.httpServer.close()
})

const winter = {flightId:'101',flightNo:'AA9901',origin:'ATL',destination:'MIA',
  originName:'Atlanta',destinationName:'Miami',arrival:'1100',departure:'2027-01-15 09:00',
  scheduledDepartureUtc:'2027-01-15T14:00:00Z',originTimeZone:'America/New_York'}
const summer = {...winter,flightId:'205',departure:'2027-07-15 09:00',scheduledDepartureUtc:'2027-07-15T13:00:00Z'}
const offer = {productId:'2',productCode:'STD',productName:'标准版',termsVersion:'1.0',
  premiumAmount:'20.00',payoutAmount:'200.00',cancellationAmount:'200.00',cutoffMinutes:120,
  delayThresholdMinutes:120,coverageHours:48,exclusionText:'改降转人工'}
const row = {policyId:'17',flightId:winter.flightId,productId:'2',premiumAmount:'20.00',status:'ACTIVE',
  termsSnapshot:offer,effectiveAt:'2027-01-01T00:00:00Z',expiresAt:'2027-01-17T14:00:00Z'}

async function pageFor(t, flights, history=[], subsequent=flights, preview=false) {
  // 浏览器使用非中国时区，避免在北京时间开发机上掩盖偏移错误。
  const page = await browser.newPage({timezoneId:'America/Los_Angeles'})
  t.after(() => page.close())
  page.setDefaultTimeout(2500)
  let calls=0
  await page.route('**/api/**', async route => {
    const req=route.request(), path=new URL(req.url()).pathname
    const payload={
      '/api/health':{status:'UP'},
      '/api/policy-demo':{flights:calls?subsequent:flights,readOnly:preview,
        account:preview?null:{name:'旅客',balance:'500.00',reserve:'100000.00',entries:0}},
      '/api/insurance-products':{items:[offer]},
      '/api/policies':req.method()==='POST'?row:{items:history},
      '/api/policies/17':row
    }
    if(path==='/api/policy-demo')calls++
    if(!Object.hasOwn(payload,path))return route.abort()
    await route.fulfill({json:{code:0,message:'OK',data:payload[path]}})
  })
  await page.goto(url)
  await page.getByRole('heading',{name:'航班延误险'}).waitFor()
  await page.getByText('正在载入行程…').waitFor({state:'hidden'})
  return page
}

test('最近保单属于已取消或已到达的航班，首屏仍可选择其他计划航班', async t => {
  const page=await pageFor(t,[summer],[row])
  const select=page.getByLabel('航班',{exact:true})
  assert.equal(await select.count(),1)
  assert.equal(await select.inputValue(),'205')
  assert.equal(await page.getByText('确认投保并支付').isEnabled(),true)
})

test('支付刷新后原航班消失，切换到第一班有效航班', async t => {
  const page=await pageFor(t,[winter,summer],[],[summer])
  const select=page.getByLabel('航班',{exact:true})
  assert.equal(await select.inputValue(),'101')
  await page.getByText('确认投保并支付').click()
  await page.waitForFunction(()=>!document.querySelector('option[value="101"]'))
  assert.equal(await select.count(),1)
  assert.equal(await select.inputValue(),'205')
})

test('刷新后已选航班仍有效时保留选择，即使列表重新排序', async t => {
  const page=await pageFor(t,[winter,summer],[],[summer,winter])
  await page.getByText('确认投保并支付').click()
  await page.waitForFunction(()=>document.querySelector('option')?.value==='205')
  assert.equal(await page.getByLabel('航班',{exact:true}).inputValue(),'101')
})

test('无计划航班时显示空状态并隐藏支付操作',async t=>{
  const page=await pageFor(t,[],[row])
  assert.match(await page.locator('.desk section').innerText(),/没有可用的航班|暂无可投保航班/)
  assert.equal(await page.getByText('确认投保并支付').count(),0)
})

test('ATL 09:00 当地起飞，冬季和夏令时的北京时间截止分别为 20:00 和 19:00',async t=>{
  const page=await pageFor(t,[winter,summer])
  const limit=page.locator('.cut')
  assert.match(await limit.innerText(),/2027\/1\/15 20:00:00.*北京时间/)
  await page.getByLabel('航班',{exact:true}).selectOption('205')
  assert.match(await limit.innerText(),/2027\/7\/15 19:00:00.*北京时间/)
})

test('共享库只读模式仅展示航班和截止示例，不开放支付', async t=>{
  const page=await pageFor(t,[winter],[],[winter],true)
  assert.equal(await page.getByLabel('航班',{exact:true}).count(),1)
  assert.match(await page.locator('.cut').innerText(),/20:00:00/)
  assert.equal(await page.getByText('确认投保并支付').count(),0)
  assert.equal(await page.locator('.wallet').count(),0)
})

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('typescript');
const { chromium, expect } = require('playwright/test');

const source = fs.readFileSync(path.resolve(__dirname, '../src/modules/dashboard/api.ts'), 'utf8');
const block = source.slice(source.indexOf('function formatMockDateTime'), source.indexOf('function normalizeMetric'));
const fixture = JSON.parse(vm.runInNewContext(`${ts.transpile(block, { target: ts.ScriptTarget.ES2022 })}\nJSON.stringify({overview:mockOverview,inventory:mockInventoryStatus})`, { Date }));
const output = process.env.FORECAST_QA_OUTPUT
  ? path.resolve(process.env.FORECAST_QA_OUTPUT)
  : path.resolve(__dirname, '../../docs/testing/evidence/forecast-20261203');
fs.mkdirSync(output, { recursive: true });

(async () => {
  const browser = await chromium.launch({ headless: true, executablePath: 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe' });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, timezoneId: 'Asia/Shanghai' });
  await context.addInitScript(() => { localStorage.setItem('erp_auth_token', 'forecast-qa'); localStorage.setItem('erp_auth_token_name', 'x-erp-session'); });
  const page = await context.newPage();
  const errors = [], calls = [];
  let denied = false, failTasks = false, partialFailure = false, longTasks = false, mixedUnit = false;
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/api/**', async route => {
    const request = route.request(), url = new URL(request.url());
    if (!url.pathname.startsWith('/api/')) return route.continue();
    const name = url.pathname.slice(4);
    const json = data => route.fulfill({ contentType: 'application/json', body: JSON.stringify({ code: 0, message: '成功', data }) });
    if (name === '/auth/me') return json({ userId:'1', username:'qa', realName:'测试', isAdmin:!denied, roleCodes:denied?[]:['SUPER_ADMIN'], permissionCodes:[] });
    if (name === '/dashboard/overview') {
      const value = structuredClone(fixture.overview);
      for (const point of value.trend) for (const key of ['salesAmount','purchaseAmount','grossMarginAmount']) point[key] = Number(point[key]).toFixed(2);
      for (const product of value.topProducts) product.salesAmount = Number(product.salesAmount).toFixed(2);
      for (const supplier of value.supplierPerformance) if (supplier.scoreBasisAmount !== null) supplier.scoreBasisAmount = Number(supplier.scoreBasisAmount).toFixed(2);
      return json(value);
    }
    if (name === '/dashboard/inventory-status') return json(fixture.inventory);
    if (name === '/products') return json({ records: [1,2,3].map(i => ({ productId:String(i),productCode:`P00${i}`,productName:`测试商品${i}${i === 1 ? '超长商品名称经济装500毫升每瓶三瓶组合装' : ''}`,categoryId:null,status:1,quantityPrecision:0,referencePurchasePrice:'1.00',referenceSalePrice:'2.00',safetyStockQty:0 })),total:3,pageNum:1,pageSize:10 });
    if (name === '/product/categories') return json([]);
    if (name === '/warehouse/warehouses') return json({ records: [{warehouseId:'11',warehouseCode:'W01',warehouseName:'测试仓库',status:0,version:0}],total:1,pageNum:1,pageSize:10 });
    if (name === '/dashboard/forecast/results' && request.method() === 'POST') {
      const body = request.postDataJSON(); calls.push(body);
      const forecastResults = body.forecastItems.map((item, i) => {
        const points = (start, count) => Array.from({length:count}, (_, day) => {
          const quantity = 5 + i;
          return { date:new Date(Date.UTC(2026,10,start+day)).toISOString().slice(0,10),
            quantity, lower: quantity - 1.5, upper: quantity + 1.5 };
        });
        const failed = failTasks || (partialFailure && i === 1);
        return { ...item, productName:`测试商品${item.productId}${i === 0 ? '超长商品名称经济装500毫升每瓶三瓶组合装' : ''}`,
          warehouseId:item.warehouseId || null, warehouseName:item.warehouseId?'测试仓库':null, warehouseStatus:item.warehouseId?0:null,
          unitName:mixedUnit && i === 1 ? '箱' : '件', status:failed?'FAILED':'COMPLETED',
          history:failed || (item.method === 'HOLT_WINTERS' && i === 0) ? [] : longTasks?points(2,30):[{date:'2026-11-30',quantity:3+i},{date:'2026-12-01',quantity:5+i}],
          forecast:failed?[]:longTasks?points(32,30):[{date:'2026-12-02',quantity:5+i,lower:3.5+i,upper:6.5+i},{date:'2026-12-03',quantity:6+i,lower:4.5+i,upper:7.5+i}],
          backtest:failed?null:{status:'COMPLETED',horizon:30,sampleCount:3,mae:3.42,bias:-0.61,reason:null},
          reason:failed?'计算失败，请重试':item.method === 'HOLT_WINTERS' && i === 0 ? '最近 30 天历史出库单位不一致，无法展示历史曲线；负数预测截断为零' : null };
      });
      return json({ status:failTasks?'FAILED':partialFailure?'PARTIAL':'COMPLETED', dataCutoff:'2026-12-01', forecastResults });
    }
    return route.fulfill({ status:403, contentType:'application/json', body:JSON.stringify({code:403,message:'测试范围之外'}) });
  });
  try {
    await page.goto(`${process.env.DASHBOARD_QA_URL || 'http://127.0.0.1:9072'}/dashboard`);
    const panel = page.locator('[data-dashboard-forecast]');
    await expect(panel).toBeVisible();
    const trend = page.locator('.dashboard-trend-panel');
    await trend.getByRole('button', { name: '7天' }).click();
    await expect(trend.locator('.dashboard-trend-labels text')).toHaveCount(7);
    await trend.getByRole('button', { name: '30天' }).click();
    await expect(trend.locator('.dashboard-trend-labels text').first()).toBeVisible();
    assert.equal(await trend.locator('.dashboard-trend-footer').evaluate(node => getComputedStyle(node).borderTopWidth), '0px', '经营趋势图例不应出现分割线');
    async function assertEvenLabels(chart, totalDays) {
      const positions = await chart.locator('.dashboard-trend-labels text').evaluateAll(nodes => nodes.map(node => {
        const box = node.getBoundingClientRect(); return box.left + box.width / 2;
      }));
      assert(positions.length >= 2, '图表应有至少两个日期标签');
      const gaps = positions.slice(1).map((position, index) => position - positions[index]);
      const dayWidth = (positions[positions.length - 1] - positions[0]) / Math.max(1, totalDays - 1);
      assert(Math.max(...gaps) - Math.min(...gaps) <= dayWidth + 1, `日期标签间距不均：${gaps.join(',')}`);
    }
    await assertEvenLabels(trend, 30);
    const wideTrendCount = await trend.locator('.dashboard-trend-labels text').count();
    assert(wideTrendCount > 7, '宽屏 30 天应比 7 天显示更多日期');
    const trendDates = await trend.locator('.dashboard-trend-values thead th').allTextContents();
    await expect(trend.locator('.dashboard-trend-labels text').first()).toHaveText(trendDates[1]);
    await expect(trend.locator('.dashboard-trend-labels text').last()).toHaveText(trendDates[trendDates.length - 1]);
    await trend.screenshot({path:path.join(output,'trend-even-axis.png')});
    for (const [trigger, filename] of [
      [page.locator('.inventory-status-panel [role=combobox]'), 'inventory-search-tooltip-layer.png'],
      [panel.locator('.forecast-comparison [role=combobox]').nth(1), 'warehouse-search-tooltip-layer.png'],
    ]) {
    await trigger.click();
    const popover = page.locator('[data-remote-search-select-content][data-state="open"]');
    await popover.locator('[data-remote-search-hint]').hover();
    const searchTip = page.locator('[data-slot="tooltip-content"]').filter({hasText:'支持按仓库编码或名称单独搜索'});
    await expect(searchTip).toBeVisible();
    const stacking = await searchTip.evaluate((tip) => {
      const popup=document.querySelector('[data-remote-search-select-content][data-state="open"]');
      const a=tip.getBoundingClientRect(), b=popup.getBoundingClientRect();
      const left=Math.max(a.left,b.left), right=Math.min(a.right,b.right);
      const top=Math.max(a.top,b.top), bottom=Math.min(a.bottom,b.bottom);
      if (bottom <= top || right <= left) return { overlap:false };
      return { overlap:true, onTop:tip.contains(document.elementFromPoint((left+right)/2,(top+bottom)/2)) };
    });
    assert(stacking.overlap && stacking.onTop, '搜索提示与下拉面板重叠时必须显示在上方');
    await page.screenshot({path:path.join(output,filename)});
    await page.keyboard.press('Escape');
    }
    await expect(panel.locator('label').filter({hasText:'自定义（1–90天）'}).getByRole('spinbutton')).toBeVisible();
    assert.equal(await panel.getByRole('button',{name:'添加商品'}).getAttribute('data-variant'), 'default');
    for (let i=1;i<=3;i++) {
      await panel.getByRole('combobox').first().click();
      await page.locator('[data-select-option]').filter({hasText:`P00${i} 测试商品${i}`}).click();
      if (i === 1) {
        const geometry = await panel.locator('.forecast-comparison [role=combobox]').evaluateAll(nodes => nodes.map(node => ({ left:node.getBoundingClientRect().left, right:node.getBoundingClientRect().right })));
        assert(geometry[0].right + 1 <= geometry[1].left, '长商品名称不得覆盖仓库选择框');
        await expect(panel.locator('.forecast-comparison [data-overflow-tooltip]').first()).toHaveAttribute('data-overflowing', 'true');
      }
      if (i===2) {
        await panel.getByRole('combobox').nth(1).click();
        await page.locator('[data-select-option]').filter({hasText:'W01 测试仓库'}).click();
      }
      await panel.getByRole('button',{name:'添加商品'}).click();
    }
    await expect(panel.getByRole('button',{name:'添加商品'})).toBeDisabled();
    await panel.getByRole('button',{name:'开始预测'}).click();
    await expect(panel.locator('.forecast-trend-chart')).toBeVisible();
    await assertEvenLabels(panel.locator('.forecast-trend-chart'), 4);
    await expect(panel.locator('.forecast-trend-chart .dashboard-trend-labels text').first()).toHaveText('11-30');
    await expect(panel.locator('.forecast-trend-chart .dashboard-trend-labels text').last()).toHaveText('12-03');
    await panel.screenshot({path:path.join(output,'forecast-even-axis.png')});
    assert((await panel.locator('.forecast-interval-band').count()) >= 1, '预测有区间时应绘制参考区间阴影带');
    await expect(panel.locator('.forecast-legend')).toContainText('95% 近似参考区间');
    await expect(panel.locator('.forecast-interval-note')).toContainText('把鼠标移到图表上');
    const chartBox = await panel.locator('.forecast-trend-chart').boundingBox();
    assert(chartBox);
    await page.mouse.move(chartBox.x + chartBox.width * 0.85, chartBox.y + chartBox.height * 0.5);
    await expect(panel.locator('.forecast-tooltip')).toBeVisible();
    await expect(panel.locator('.forecast-tooltip')).toContainText('预测');
    await panel.locator('.forecast-trend-chart').screenshot({path:path.join(output,'forecast-interval-band-clean.png')});
    const intervalChart = panel.locator('.forecast-trend-chart');
    await intervalChart.focus();
    await intervalChart.press('End');
    await expect(panel.locator('.forecast-tooltip')).toContainText('参考范围');
    await panel.screenshot({path:path.join(output,'forecast-interval-band.png')});
    await expect(panel.locator('.forecast-legend')).toContainText('数据截至 2026-12-01');
    assert.equal(calls[0].forecastItems.length,3);
    assert.equal(calls[0].forecastItems[1].warehouseScope,'SPECIFIC');
    assert.equal(calls[0].forceRefresh, false, '首次预测不应强制刷新');
    await panel.getByRole('button',{name:'重新计算'}).click();
    await expect.poll(() => calls.length).toBe(2);
    assert.equal(calls[1].forceRefresh, true, '用户主动重新计算应强制刷新');
    await expect(panel.locator('.forecast-trend-chart')).toBeVisible();
    await expect(panel.locator('path.dashboard-trend-line')).toHaveCount(6);
    await panel.locator('.forecast-trend-chart').focus();
    await page.keyboard.press('End');
    await expect(panel.locator('.forecast-tooltip')).toContainText('2026-12-03');
    await expect(panel.locator('.forecast-tooltip .forecast-tooltip-name').first()).toBeVisible();
    await expect(panel.locator('.forecast-tooltip').first()).toContainText('6.00 件');
    await expect(panel.locator('.forecast-tooltip').first()).toContainText('参考范围 4.50–7.50 件');
    assert(await panel.locator('.forecast-tooltip-row').first().evaluate(node => {
      const name=node.querySelector('.forecast-tooltip-name').getBoundingClientRect(), value=node.querySelector('b').getBoundingClientRect();
      return name.right <= value.left && value.right <= node.getBoundingClientRect().right+1;
    }), '长名称与预测值不得互相遮挡');
    assert(await panel.locator('.forecast-tooltip-name-text').first().evaluate(node => node.scrollWidth > node.clientWidth), '长名称应截断显示');
    await panel.locator('.forecast-tooltip').screenshot({path:path.join(output,'forecast-tooltip-long-name.png')});
    await expect(panel.locator('.forecast-table tbody tr')).toHaveCount(3);
    await expect(panel.locator('.forecast-table tbody tr').first().locator('td').last()).toHaveText('6.00 件');
    await expect(panel.locator('.forecast-validation')).toContainText('平均每天相差 3.42 件；整体偏低 0.61 件');
    await expect(panel.locator('.forecast-backtest-list li')).toHaveCount(3);
    await expect(panel.locator('.forecast-validation p')).toHaveCount(1);
    assert(await panel.evaluate(node => node.getBoundingClientRect().top > document.querySelector('.dashboard-secondary-grid').getBoundingClientRect().bottom));
    await expect(panel).toContainText('已停用');
    await panel.getByRole('combobox').nth(2).click();
    await page.locator('[data-anchored-select-content]').getByText('Holt 趋势', { exact:true }).click();
    await expect.poll(() => calls.length).toBe(3);
    assert.equal(calls[2].forecastItems[0].method, 'HOLT');
    assert.equal(calls[2].forceRefresh, false, '切换算法应正常复用结果');
    await expect(panel.locator('.forecast-trend-chart')).toBeVisible();
    await panel.getByRole('combobox').nth(2).click();
    await expect(page.locator('[data-anchored-select-content]').getByText('最近值', { exact:true })).toHaveCount(0);
    await page.locator('[data-anchored-select-content]').getByText('季节性最近值', { exact:true }).click();
    await expect.poll(() => calls.length).toBe(4);
    assert.equal(calls[3].forecastItems[0].method, 'SEASONAL_NAIVE');
    assert.equal(calls[3].forceRefresh, false, '切换算法不应继承强制刷新');
    await expect(panel.locator('.forecast-trend-chart')).toBeVisible();
    await panel.getByRole('combobox').nth(2).click();
    await page.locator('[data-anchored-select-content]').getByText('Holt-Winters 周季节', { exact:true }).click();
    await expect.poll(() => calls.length).toBe(5);
    assert.equal(calls[4].forecastItems[0].method, 'HOLT_WINTERS');
    await expect(panel.locator('.forecast-validation-line').filter({hasText:'负数预测截断为零'})).toBeVisible();
    await expect(panel.locator('.forecast-validation-line').filter({hasText:'负数预测截断为零'})).toContainText('无法展示历史曲线');
    await panel.screenshot({path:path.join(output,'forecast-holt-winters.png')});
    await panel.locator('.forecast-validation-line').filter({hasText:'负数预测截断为零'}).screenshot({path:path.join(output,'forecast-holt-winters-note.png')});
    await panel.getByRole('combobox').nth(2).click();
    await page.locator('[data-anchored-select-content]').getByText('TSB 间歇需求', { exact:true }).click();
    await expect.poll(() => calls.length).toBe(6);
    assert.equal(calls[5].forecastItems[0].method, 'TSB');
    await expect(panel.locator('.forecast-trend-chart')).toBeVisible();
    longTasks = true;
    await panel.getByRole('button',{name:'重新计算'}).click();
    await expect.poll(() => calls.length).toBe(7);
    await expect(panel.locator('.forecast-trend-chart')).toBeVisible();
    await assertEvenLabels(panel.locator('.forecast-trend-chart'), 60);
    await expect(panel.locator('.forecast-trend-chart .dashboard-trend-labels text').first()).toHaveText('11-02');
    await expect(panel.locator('.forecast-trend-chart .dashboard-trend-labels text').last()).toHaveText('12-31');
    await panel.screenshot({path:path.join(output,'forecast-long-axis-1440.png')});
    await page.setViewportSize({width:390,height:844});
    await expect.poll(() => trend.locator('.dashboard-trend-labels text').count()).toBeLessThan(wideTrendCount);
    await assertEvenLabels(trend, 30);
    await panel.screenshot({path:path.join(output,'forecast-long-axis-390.png')});
    await page.setViewportSize({width:1440,height:1000});
    longTasks = false;
    partialFailure = true;
    await panel.getByRole('button',{name:'重新计算'}).click();
    await expect(panel.locator('.forecast-error').filter({hasText:'计算失败，请重试'})).toContainText('测试商品2 · 测试仓库');
    await expect(panel.locator('.forecast-trend-chart')).toBeVisible();
    assert.equal(await panel.locator('.forecast-interval-band').count(), 2, '部分失败只为成功项绘制区间');
    await panel.screenshot({path:path.join(output,'forecast-partial-failure.png')});
    partialFailure = false;
    failTasks = true;
    await panel.getByRole('button',{name:'重新计算'}).click();
    await expect(panel.getByRole('button',{name:'开始预测'})).toBeVisible();
    await expect(panel).toContainText('计算失败，请重试');
    assert.equal(await panel.locator('.forecast-interval-band').count(), 0, '全部失败不绘制区间');
    failTasks = false;
    // 单位不一致时不再隐藏图表，只提示纵轴仅作趋势参考。
    mixedUnit = true;
    await panel.getByRole('button',{name:'开始预测'}).click();
    await expect(panel.locator('.forecast-unit-note')).toContainText('单位不一致');
    await expect(panel.locator('.forecast-trend-chart')).toBeVisible();
    await expect(panel.locator('.forecast-table tbody tr')).toHaveCount(3);
    await expect(panel.locator('.forecast-table tbody tr').nth(1)).toContainText('箱');
    await panel.screenshot({path:path.join(output,'forecast-mixed-units.png')});
    mixedUnit = false;
    // 切换页面再返回时，已选对象和上次预测结果必须保留。
    await page.getByRole('button',{name:'产品中心',exact:true}).click();
    await page.locator('[data-menu-path="/product/products"]').click();
    await expect(page.getByRole('heading',{name:'产品档案'})).toBeVisible();
    await page.getByRole('button',{name:'工作台',exact:true}).click();
    await expect(panel.locator('.forecast-table tbody tr')).toHaveCount(3);
    await expect(panel.getByRole('button',{name:'重新计算'})).toBeVisible();
    await expect(panel.locator('.forecast-chip')).toHaveCount(3);
    await expect(panel.locator('.forecast-note')).toHaveCount(0);
    await expect(panel.locator('.forecast-unit-note')).toContainText('单位不一致');
    await panel.getByRole('combobox').first().click();
    await page.locator('[data-select-option]').filter({hasText:'P001 测试商品1'}).click();
    for (const [width,height] of [[1440,1000],[1115,838],[390,844],[320,800]]) {
      await page.setViewportSize({width,height});
      await panel.scrollIntoViewIfNeeded();
      await page.waitForTimeout(300);
      const controls = await panel.locator('.forecast-comparison [role=combobox]').evaluateAll(nodes => nodes.map(node => {
        const box=node.getBoundingClientRect(); return { left:box.left,right:box.right,top:box.top,bottom:box.bottom };
      }));
      assert(controls[0].right <= controls[1].left + 1 || controls[0].bottom <= controls[1].top + 1, `${width} 商品和仓库选择框重叠`);
      if (width === 320) assert.equal(await panel.locator('.forecast-days button').first().evaluate(node => getComputedStyle(node).whiteSpace), 'nowrap', '窄屏天数按钮应保持单行');
      await panel.screenshot({path:path.join(output,`forecast-${width}.png`)});
      assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth+1), `${width} 页面发生横向溢出`);
      assert(await panel.evaluate(node => node.scrollWidth <= node.clientWidth+1), `${width} 预测面板发生横向溢出`);
    }
    denied = true;
    await page.reload();
    await expect(panel).toContainText('暂无预测权限');
    await expect(panel.getByRole('combobox')).toHaveCount(0);
    assert.deepEqual(errors,[]);
    console.log('PASS 三对象选择、停用仓库、预测图、键盘数值和三种屏幕尺寸');
  } catch (error) {
    console.error('页面地址:', page.url(), '页面内容:', (await page.locator('body').innerText()).slice(0, 1200), '页面错误:', errors);
    throw error;
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode=1; });

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require('playwright');

const screenshotDir = path.resolve(__dirname, '../../docs/qa-screenshots/2026-12-27-ai-purchase-confirm-recovery');
fs.mkdirSync(screenshotDir, { recursive: true });

const user = {
  userId: '1', username: 'qa', realName: '测试用户', deptId: '2', deptName: '测试',
  isAdmin: true, roleCodes: ['SUPER_ADMIN'], permissionCodes: ['ai:assistant:use', 'purchase:create'],
};
const conversation = { conversationId: '123', title: '采购确认会话', description: '', updatedAt: '2026-12-27 10:00:00' };
const draftArguments = JSON.stringify({
  supplierId: '5', warehouseId: '6', expectedArrivalDate: '2099-12-31', remark: '',
  items: [{ productId: '4', quantity: 100, unitPrice: 10, remark: '' }],
});

/** 准备已打开采购草稿弹窗的页面，并允许场景自定义确认/执行接口响应。 */
async function openDraftPage(browser, viewport, handlers) {
  // 窄屏侧栏处于收起态，先在桌面视口建立会话并打开弹窗，再切到目标视口校验弹窗布局。
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  const errors = [];
  const writes = [];
  let resolved = false;
  page.on('pageerror', error => errors.push(error.message));
  await page.addInitScript(() => {
    localStorage.setItem('erp_auth_token', 'test-token');
    localStorage.setItem('erp_auth_token_name', 'satoken');
    const original = window.fetch.bind(window);
    window.fetch = async (...args) => {
      if (!String(args[0]).includes('/messages/stream')) return original(...args);
      const encoder = new TextEncoder();
      return new Response(new ReadableStream({
        start(controller) {
          window.__emitLive = (event, data) => controller.enqueue(encoder.encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`));
          window.__finishLive = () => controller.close();
          window.__emitLive('run_started', { runId: 'r', conversationId: '123' });
        },
      }), { headers: { 'content-type': 'text/event-stream' } });
    };
  });
  await page.route('**/api/**', async route => {
    const request = route.request();
    const url = new URL(request.url());
    if (!url.pathname.startsWith('/api/')) return route.continue();
    const pathname = url.pathname.replace(/^\/api/, '');
    const method = request.method();
    let data = null;
    let status = 200;
    let body = null;
    if (pathname === '/auth/me') data = user;
    else if (pathname === '/ai/assistant/overview') data = { refreshedAt: conversation.updatedAt, quickPrompts: [], conversations: [] };
    else if (pathname === '/ai/assistant/conversations' && method === 'POST') data = conversation;
    else if (pathname === '/ai/assistant/conversations') data = { records: [], hasMore: false, nextBeforeTime: null, nextBeforeId: null };
    else if (pathname === '/ai/assistant/conversations/123') data = conversation;
    else if (pathname.endsWith('/runtime')) data = { status: resolved ? 'COMPLETED' : 'WAITING_USER' };
    else if (pathname.endsWith('/messages')) data = {
      records: [
        { messageId: '1', requestId: 'r', seq: '1', role: 'user', kind: 'USER_INPUT', createdAt: conversation.updatedAt, content: { type: 'TEXT', data: { text: '创建采购单' } } },
        { messageId: '2', requestId: 'r', seq: '2', role: 'assistant', kind: 'TOOL_CALL', createdAt: conversation.updatedAt, content: { type: 'ORDER_TOOL', data: { callId: 'call-1', name: 'prepare_purchase_order_draft', label: '创建采购草稿单', action: 'CREATE', orderType: 'PURCHASE', status: 'waiting', arguments: draftArguments } } },
      ],
      pageNum: 1, pageSize: 50, total: 2,
    };
    else if (/drafts\/.*\/execution/.test(pathname)) {
      data = handlers.execution();
    } else if (/drafts\/.*\/confirm-create/.test(pathname)) {
      const payload = request.postDataJSON();
      writes.push({ method, pathname, payload });
      const next = handlers.confirm(payload, writes.length);
      if (next?.status) status = next.status;
      if (next?.body) body = next.body;
      else if (!next?.status) {
        data = next;
        resolved = true;
      }
    } else if (pathname.startsWith('/purchase/suppliers/')) data = { supplierCode: 'S1', supplierName: '测试供应商' };
    else if (pathname.startsWith('/purchase/supplier-products')) {
      data = {
        records: [{
          supplierProductId: '51', supplierId: '5', productId: '4', productCode: 'P1',
          productName: '测试产品', unitName: '件', quantityPrecision: 0,
          quotedPurchasePrice: '10.00', latestPurchasePrice: '10.00', minOrderQty: 1,
          scoreBasisAmount: '0.00', scoreStatus: 'NOT_READY', status: 1, version: 0,
        }],
        total: 1, pageNum: 1, pageSize: 10,
      };
    }
    const responseBody = body || JSON.stringify({ code: 0, message: '成功', data });
    return route.fulfill({ status, contentType: 'application/json', body: responseBody });
  });

  await page.goto(process.env.AI_UI_URL || 'http://127.0.0.1:5137/ai/assistant');
  await page.locator('.welcome-state').waitFor({ timeout: 10000 });
  await page.getByRole('button', { name: '新建会话' }).click();
  await page.waitForFunction(() => !document.querySelector('.conversation-switching'));
  await page.getByLabel('经营问题').fill('创建采购单');
  await page.getByRole('button', { name: '发送需求' }).click();
  await page.waitForFunction(() => typeof window.__emitLive === 'function');
  await page.evaluate(args => {
    window.__emitLive('purchase_draft', { callId: 'call-1', action: 'CREATE', orderType: 'PURCHASE', arguments: args });
    window.__emitLive('run_completed', { runId: 'r', status: 'WAITING_USER' });
    window.__finishLive();
  }, draftArguments);
  await page.locator('[data-ai-purchase-draft]').waitFor({ timeout: 10000 });
  await page.waitForTimeout(300);
  await page.getByTestId('purchase-draft-open').click();
  const dialog = page.locator('[data-purchase-draft-dialog]');
  await dialog.waitFor({ timeout: 10000 });
  await page.waitForFunction(() => !document.querySelector('[data-page-loading]'), null, { timeout: 5000 });
  if (viewport.width !== 1440) {
    await page.setViewportSize(viewport);
    await page.waitForTimeout(300);
  }
  return { page, dialog, errors, writes };
}

const createdPending = {
  outcome: 'BUSINESS_CREATED_CONFIRMATION_PENDING', confirmationStatus: 'PENDING', alreadyResolved: false,
  purchaseOrderId: '7001', orderNo: 'PO001', orderStatus: 'DRAFT', message: '',
};
const confirmed = {
  outcome: 'CONFIRMED', confirmationStatus: 'RESOLVED', alreadyResolved: false,
  purchaseOrderId: '7001', orderNo: 'PO001', orderStatus: 'DRAFT', message: '采购单已创建',
};

/** 刷新后已创建但 AI 确认未完成：只允许继续交回，不再走采购创建。 */
async function checkRefreshExecuted(browser, viewport, suffix) {
  const { page, dialog, errors, writes } = await openDraftPage(browser, viewport, {
    execution: () => ({
      executed: true, confirmationStatus: 'PENDING', purchaseOrderId: '7001', orderNo: 'PO001',
      orderStatus: 'DRAFT', executeTime: '2026-12-27 10:00:00',
      finalParams: {
        supplierId: '5', warehouseId: '6', expectedArrivalDate: '2099-12-31', remark: null,
        items: [{ productId: '4', quantity: 200, unitPrice: 10, remark: null }],
      },
    }),
    confirm: () => confirmed,
  });
  try {
    const notice = dialog.locator('[data-purchase-draft-execution]');
    await notice.waitFor({ timeout: 5000 });
    assert.ok((await notice.innerText()).includes('已创建'), '已创建提示应展示创建状态');
    const dialogText = await dialog.innerText();
    assert.equal((dialogText.match(/PO001/g) || []).length, 1, '采购单号不应在弹窗内重复展示');
    assert.ok(dialogText.includes('采购单已创建，请核对实际采购内容并继续交回 AI。'), '已创建状态说明文案应更新');
    assert.ok(dialogText.includes('当前展示的是采购单创建时的实际明细。'), '已创建状态不应继续提示创建校验规则');
    await page.waitForFunction(() => {
      const inputs = document.querySelectorAll('[data-purchase-draft-items] tbody input[type="number"]');
      return inputs.length > 0 && inputs[0].value === '200';
    }, null, { timeout: 5000 });
    assert.equal(await dialog.getByRole('button', { name: '继续交回 AI', exact: true }).isVisible(), true, '缺少继续交回按钮');
    assert.equal(await dialog.getByRole('button', { name: '驳回并说明', exact: true }).count(), 0, '已创建后不应允许驳回');
    assert.equal(await dialog.getByRole('button', { name: '编辑并补充说明', exact: true }).count(), 0, '已创建后不应允许编辑');
    await page.screenshot({ path: path.join(screenshotDir, `refresh-executed-${suffix}.png`) });
    await dialog.getByRole('button', { name: '继续交回 AI', exact: true }).click();
    await page.waitForFunction(() => !document.querySelector('[data-purchase-draft-dialog]'), null, { timeout: 8000 });
    assert.equal(writes.length, 1, '继续交回应只发一次确认请求');
    assert.equal(writes[0].payload.decision, 'APPROVE');
    assert.equal(writes[0].payload.params, undefined, '已有回执继续确认不应再提交草稿参数');
    assert.ok(!writes.some(item => item.pathname.includes('/purchase/orders')), '刷新恢复不应再调用采购创建接口');
    assert.deepEqual(errors, []);
    console.log(`confirm recovery refresh ${suffix} OK`);
  } finally {
    await page.close();
  }
}

/** 首次确认已创建但 AI 确认未完成：弹窗保留并允许继续交回。 */
async function checkPendingThenContinue(browser) {
  const { page, dialog, errors, writes } = await openDraftPage(browser, { width: 1440, height: 900 }, {
    execution: () => ({ executed: false, confirmationStatus: 'PENDING', purchaseOrderId: null, orderNo: null, orderStatus: null, executeTime: null }),
    confirm: (_payload, count) => count === 1 ? createdPending : confirmed,
  });
  try {
    await dialog.getByRole('button', { name: '确认创建', exact: true }).click();
    await page.locator('[data-confirm-dialog]').getByRole('button', { name: '确认创建', exact: true }).click();
    const notice = dialog.locator('[data-purchase-draft-execution]');
    await notice.waitFor({ timeout: 8000 });
    assert.ok((await notice.innerText()).includes('尚未完成'), '待继续确认提示应说明确认未完成');
    assert.ok((await dialog.innerText()).includes('PO001'), '弹窗应展示真实采购单号');
    await page.waitForTimeout(500);
    const continueBtn = dialog.getByRole('button', { name: '继续交回 AI', exact: true });
    assert.equal(await continueBtn.isVisible(), true, '缺少继续交回按钮');
    assert.equal(await dialog.getByRole('button', { name: '驳回并说明', exact: true }).count(), 0, '已创建后不应允许驳回');
    await page.screenshot({ path: path.join(screenshotDir, 'pending-confirmation.png') });
    await dialog.getByRole('button', { name: '继续交回 AI', exact: true }).click();
    await page.waitForFunction(() => !document.querySelector('[data-purchase-draft-dialog]'), null, { timeout: 8000 });
    assert.equal(writes.length, 2, '首次确认后应继续发送一次确认请求');
    assert.equal(writes[0].payload.decision, 'APPROVE');
    assert.equal(writes[0].payload.params.items[0].supplierProductId, '51', '确认参数应带供货关系编号');
    assert.equal(writes[0].payload.params.items[0].quantity, 100, '确认参数应使用当前表单数量');
    assert.equal(writes[1].payload.params, undefined, '已创建后继续确认不应再提交草稿参数');
    assert.ok(!writes.some(item => item.pathname.includes('/purchase/orders')), '前端不应直接调用采购创建接口');
    assert.deepEqual(errors, []);
    console.log('confirm recovery pending->continue OK');
  } finally {
    await page.close();
  }
}

/** 已作废的草稿刷新后不能继续点击创建。 */
async function checkCancelledRestore(browser) {
  const { page, dialog, errors, writes } = await openDraftPage(browser, { width: 1440, height: 900 }, {
    execution: () => ({
      executed: false, confirmationStatus: 'CANCELLED', purchaseOrderId: null, orderNo: null,
      orderStatus: null, executeTime: null, finalParams: null,
    }),
    confirm: () => confirmed,
  });
  try {
    const notice = dialog.locator('[data-purchase-draft-execution]');
    await notice.waitFor({ timeout: 5000 });
    assert.ok((await notice.innerText()).includes('已作废'), '作废状态应明确提示');
    assert.doesNotMatch(await dialog.innerText(), /创建后自动生成|保存后为草稿|创建时系统将重新校验/);
    assert.equal(await dialog.getByRole('button', { name: '确认创建', exact: true }).count(), 0, '已作废草稿不应允许创建');
    assert.equal(await dialog.getByRole('button', { name: '驳回并说明', exact: true }).count(), 0, '已作废草稿不应允许驳回');
    assert.equal(writes.length, 0);
    await page.screenshot({ path: path.join(screenshotDir, 'restore-cancelled.png') });
    assert.deepEqual(errors, []);
    console.log('confirm recovery cancelled restore OK');
  } finally {
    await page.close();
  }
}

/** 驳回结果未知后手动重试，必须继续保持驳回决定，不能变成批准创建。 */
async function checkRejectRetryStaysReject(browser) {
  const { page, dialog, errors, writes } = await openDraftPage(browser, { width: 1440, height: 900 }, {
    execution: () => ({
      executed: false, confirmationStatus: 'PENDING', purchaseOrderId: null, orderNo: null,
      orderStatus: null, executeTime: null, finalParams: null,
    }),
    confirm: (_payload, count) => count <= 3
      ? {
          outcome: 'PROCESSING', confirmationStatus: 'PENDING', alreadyResolved: false,
          purchaseOrderId: null, orderNo: null, orderStatus: null, message: '会话正在处理其他操作，请稍后重试',
        }
      : { outcome: 'REJECTED', confirmationStatus: 'REJECTED', alreadyResolved: false,
          purchaseOrderId: null, orderNo: null, orderStatus: null, message: '已驳回采购草稿' },
  });
  try {
    await dialog.getByRole('button', { name: '驳回并说明', exact: true }).click();
    const reject = page.locator('[data-purchase-draft-reject]');
    await reject.waitFor({ timeout: 5000 });
    await reject.locator('button[aria-pressed]').first().click();
    await reject.locator('textarea').fill('预算调整，暂不采购');
    await page.getByTestId('purchase-draft-reject-confirm').click();
    await page.waitForTimeout(500);
    const retryButton = dialog.getByRole('button', { name: '重试驳回', exact: true });
    await retryButton.waitFor({ timeout: 8000 });
    assert.ok(writes.length >= 3, '驳回处理中应已自动重试');
    assert.ok(writes.every(item => item.payload.decision === 'REJECT'), '自动重试必须保持驳回决定');
    await page.screenshot({ path: path.join(screenshotDir, 'reject-retry-pending.png') });
    await retryButton.click();
    await page.waitForFunction(() => !document.querySelector('[data-purchase-draft-dialog]'), null, { timeout: 8000 });
    assert.equal(writes.length, 4);
    assert.ok(writes.every(item => item.payload.decision === 'REJECT'), '手动重试不能把驳回变成批准创建');
    assert.ok(!writes.some(item => item.pathname.includes('/purchase/orders')), '前端不应直接调用采购创建接口');
    assert.deepEqual(errors, []);
    console.log('confirm recovery reject retry OK');
  } finally {
    await page.close();
  }
}

/** 清空采购单价后不能按 0 元提交。 */
async function checkEmptyUnitPriceRejected(browser) {
  const { page, dialog, errors, writes } = await openDraftPage(browser, { width: 1440, height: 900 }, {
    execution: () => ({
      executed: false, confirmationStatus: 'PENDING', purchaseOrderId: null, orderNo: null,
      orderStatus: null, executeTime: null, finalParams: null,
    }),
    confirm: () => confirmed,
  });
  try {
    await dialog.getByRole('button', { name: '编辑并补充说明', exact: true }).click();
    const priceInput = dialog.locator('[data-purchase-draft-items] tbody input[type="number"]').nth(1);
    await priceInput.fill('');
    await dialog.getByRole('button', { name: '保存并创建', exact: true }).click();
    await page.waitForTimeout(400);
    assert.equal(writes.length, 0, '空采购单价不应发出确认请求');
    const toasts = await page.locator('[data-sonner-toast]').allInnerTexts();
    assert.ok(toasts.some(text => text.includes('采购单价')), `应提示采购单价校验失败：${JSON.stringify(toasts)}`);
    await page.screenshot({ path: path.join(screenshotDir, 'empty-unit-price-rejected.png') });
    assert.deepEqual(errors, []);
    console.log('confirm recovery empty unit price OK');
  } finally {
    await page.close();
  }
}

/** 确认接口前两次返回 5xx，前端自动重试后成功。 */
async function checkConfirmRetry(browser) {
  const { page, dialog, errors, writes } = await openDraftPage(browser, { width: 1440, height: 900 }, {
    execution: () => ({ executed: false, confirmationStatus: 'PENDING', purchaseOrderId: null, orderNo: null, orderStatus: null, executeTime: null }),
    confirm: (_payload, count) => count <= 2
      ? { status: 500, body: JSON.stringify({ code: 50000, message: '服务暂时不可用', data: null }) }
      : confirmed,
  });
  try {
    await dialog.getByRole('button', { name: '确认创建', exact: true }).click();
    await page.locator('[data-confirm-dialog]').getByRole('button', { name: '确认创建', exact: true }).click();
    await page.waitForFunction(() => !document.querySelector('[data-purchase-draft-dialog]'), null, { timeout: 12000 });
    assert.equal(writes.length, 3, '结果未知时应自动重试确认请求');
    assert.ok(writes.every(item => item.payload.decision === 'APPROVE'));
    assert.deepEqual(errors, []);
    console.log('confirm recovery retry OK');
  } finally {
    await page.close();
  }
}

/** 重试必须保持首次提交的参数，不能让用户编辑一份不会发送的表单。 */
async function checkEditRetryLocked(browser) {
  const { page, dialog, errors, writes } = await openDraftPage(browser, { width: 1440, height: 900 }, {
    execution: () => ({ executed: false, confirmationStatus: 'PENDING' }),
    confirm: (_, count) => count <= 3
      ? { outcome: 'PROCESSING', confirmationStatus: 'PENDING', message: '会话正在处理其他操作，请稍后重试' }
      : confirmed,
  });
  try {
    await dialog.getByRole('button', { name: '编辑并补充说明' }).click();
    const quantity = dialog.locator('[data-purchase-draft-items] tbody input[type="number"]').first();
    await quantity.fill('120');
    await dialog.locator('textarea').last().fill('按120件采购');
    await dialog.getByRole('button', { name: '保存并创建' }).click();
    await page.locator('[data-confirm-dialog]').getByRole('button', { name: '保存并创建' }).click();
    await page.waitForTimeout(350);
    assert.ok(await quantity.isDisabled(), '自动重试期间数量必须只读');
    const retry = dialog.getByRole('button', { name: '重试确认', exact: true });
    await retry.waitFor({ timeout: 8000 });
    assert.equal(await quantity.inputValue(), '120');
    assert.ok(await quantity.isDisabled(), '手动重试时数量必须只读');
    assert.equal(await dialog.locator('input:enabled, textarea:enabled').count(), 0);
    assert.equal(await dialog.getByRole('button', { name: /添加产品|删除/ }).count(), 0);
    await page.screenshot({ path: path.join(screenshotDir, 'edit-retry-locked.png') });
    await retry.click();
    await dialog.waitFor({ state: 'detached', timeout: 8000 });
    assert.equal(writes.length, 4);
    assert.equal(writes[0].payload.params.items[0].quantity, 120);
    assert.equal(writes[0].payload.userNote, '按120件采购');
    for (const write of writes) assert.deepEqual(write.payload, writes[0].payload);
    assert.deepEqual(errors, []);
    console.log('confirm recovery edit retry locked OK');
  } finally {
    await page.close();
  }
}

(async () => {
  const browser = await chromium.launch({
    headless: true,
    executablePath: process.env.PLAYWRIGHT_BROWSER_PATH || 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
  });
  try {
    await checkEditRetryLocked(browser);
    await checkRefreshExecuted(browser, { width: 1440, height: 900 }, 'desktop');
    await checkRefreshExecuted(browser, { width: 390, height: 844 }, 'mobile');
    await checkPendingThenContinue(browser);
    await checkConfirmRetry(browser);
    await checkCancelledRestore(browser);
    await checkRejectRetryStaysReject(browser);
    await checkEmptyUnitPriceRejected(browser);
  } finally {
    await browser.close();
  }
})();

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('typescript');

const source = fs.readFileSync(path.join(__dirname, '../src/modules/dashboard/dashboard-axis.ts'), 'utf8');
const code = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS } }).outputText;
const loaded = { exports: {} };
new Function('exports', 'require', 'module', code)(loaded.exports, require, loaded);
const { dateAxisIndexes } = loaded.exports;

assert.deepEqual(dateAxisIndexes(0, 600, 60), []);
assert.deepEqual(dateAxisIndexes(1, 600, 60), [0]);
assert.deepEqual(dateAxisIndexes(7, 600, 60), [0, 1, 2, 3, 4, 5, 6]);
assert.deepEqual(dateAxisIndexes(30, 400, 60), [0, 6, 12, 17, 23, 29]);
assert.deepEqual(dateAxisIndexes(61, 400, 60), [0, 10, 20, 30, 40, 50, 60]);
assert(dateAxisIndexes(30, 900, 60).length > dateAxisIndexes(30, 400, 60).length, '宽屏应展示更多日期');
assert(dateAxisIndexes(14, 900, 60).length > dateAxisIndexes(7, 900, 60).length, '可容纳时，日期增多应增加标签');
for (const count of [2, 7, 14, 30, 61, 120]) {
  for (const width of [180, 320, 600, 1100]) {
    const indexes = dateAxisIndexes(count, width, 60);
    assert.equal(indexes[0], 0);
    assert.equal(indexes[indexes.length - 1], count - 1, '必须显示最后一天');
    assert(indexes.every(index => index < count));
    const gaps = indexes.slice(1).map((index, i) => index - indexes[i]);
    assert(Math.max(...gaps) - Math.min(...gaps) <= 1, `${count} 天、${width}px 的日期间隔应尽量均匀`);
  }
}
console.log('DASHBOARD_AXIS_OK: 首尾日期、均匀间隔及不同宽度');

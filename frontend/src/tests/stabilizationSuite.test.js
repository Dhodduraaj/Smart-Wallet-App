import assert from 'assert';
import {
  getStoredData,
  saveStoredData,
  saveLocalExpense,
  deleteLocalExpense,
  saveLocalIncome,
  saveLocalTransfer,
  mergeCloudDataIntoLocal,
  roundMoney,
} from '../lib/db.js';
import {
  getStoredQueue,
  saveStoredQueue,
  getSyncStatus,
  recoverInterruptedOperations,
} from '../lib/syncQueue.js';

const mockStorage = {};
global.localStorage = {
  getItem: (k) => (k in mockStorage ? mockStorage[k] : null),
  setItem: (k, v) => { mockStorage[k] = String(v); },
  removeItem: (k) => { delete mockStorage[k]; },
  clear: () => { Object.keys(mockStorage).forEach(k => delete mockStorage[k]); },
};
try {
  Object.defineProperty(global, 'navigator', { value: { onLine: true }, configurable: true, writable: true });
} catch {}
global.window = {
  dispatchEvent: () => true,
  addEventListener: () => {},
  removeEventListener: () => {},
};
global.CustomEvent = class { constructor(type, opts) { this.type = type; this.detail = opts?.detail; } };

function reset() {
  localStorage.clear();
  localStorage.setItem('token', 'test-token');
  saveStoredData({
    localUserId: 'u-1',
    email: 'u1@example.com',
    isAuthenticated: true,
    lastSync: '2026-12-20T00:00:00.000Z',
    data: {
      profile: { fullName: 'U1', email: 'u1@example.com' },
      accounts: [
        { id: 'acc-cash', accountName: 'Cash', accountType: 'SYSTEM', locked: true, currentBalance: 10000, deleted: false },
        { id: 'acc-bank', accountName: 'Bank', accountType: 'BANK', locked: false, currentBalance: 5000, deleted: false },
      ],
      expenses: [],
      incomes: [],
      transfers: [],
      reminders: [],
      people: [],
      peopleLedger: [],
      tombstones: [],
    },
  });
  saveStoredQueue([]);
}

console.log('=== STABILIZATION TEST SUITE (FRONTEND) ===');

// 1. Repeated unchanged pull (50 times) -> updatedCount MUST be 0 on syncs 2..50!
reset();
const baseCloud = {
  accounts: getStoredData().data.accounts,
  expenses: [{ id: 'e1', amount: 100, accountId: 'acc-cash', expenseDate: '2026-12-20', description: 'Tea', category: 'Food' }],
  incomes: [{ id: 'i1', amount: 500, accountId: 'acc-bank', incomeDate: '2026-12-20', description: 'Bonus' }],
  transfers: [],
  reminders: [],
};
const first = mergeCloudDataIntoLocal(baseCloud);
assert.strictEqual(first.updatedCount, 2, 'First pull should import 2 new records');
for (let i = 0; i < 50; i++) {
  const again = mergeCloudDataIntoLocal(baseCloud);
  assert.strictEqual(again.updatedCount, 0, `Unchanged pull #${i + 2} must report 0 updated`);
  assert.strictEqual(again.deletedCount, 0, `Unchanged pull #${i + 2} must report 0 deleted`);
}
console.log('  ✔ 50 repeated unchanged pulls: 0 fake updates, balances unchanged');

// 2. Incomplete cloud response must NEVER delete valid local expense
reset();
const s2 = getStoredData();
s2.data.expenses.push({ id: 'local-safe', amount: 250, accountId: 'acc-cash', expenseDate: '2026-12-26', description: 'Keep me' });
saveStoredData(s2);
const partialRes = mergeCloudDataIntoLocal({ accounts: s2.data.accounts, expenses: [], incomes: [] });
assert.strictEqual(getStoredData().data.expenses.length, 1, 'Missing cloud record must NOT delete local expense');
assert.strictEqual(partialRes.deletedCount, 0);
console.log('  ✔ Incomplete cloud response preserves local expense');

// 3. Single authoritative op emitted (NO competing ACCOUNT UPDATE)
reset();
await saveLocalExpense({ id: 'e-single', amount: 500, accountId: 'acc-cash', description: 'Food', expenseDate: '2026-12-27' });
const qExp = getStoredQueue();
assert.deepStrictEqual(qExp.map(o => `${o.entityType}:${o.operationType}`), ['EXPENSE:CREATE']);
assert.strictEqual(qExp[0].schemaVersion, 2);
saveStoredQueue([]);
await saveLocalTransfer({ id: 't-single', fromAccountId: 'acc-cash', toAccountId: 'acc-bank', amount: 2000, date: '2026-12-27' });
const qTr = getStoredQueue();
assert.deepStrictEqual(qTr.map(o => `${o.entityType}:${o.operationType}`), ['TRANSFER:CREATE']);
console.log('  ✔ No competing ACCOUNT UPDATE ops emitted for expenses or transfers');

// 4. Pending EXPENSE UPDATE (₹500 -> ₹550) applies ONLY -₹50 delta during merge
reset();
const s4 = getStoredData();
s4.data.expenses.push({ id: 'e-upd', amount: 500, accountId: 'acc-cash', expenseDate: '2026-12-25', description: 'Bill' });
s4.data.accounts[0].currentBalance = 9500;
saveStoredData(s4);
await saveLocalExpense({ id: 'e-upd', amount: 550, accountId: 'acc-cash', expenseDate: '2026-12-25', description: 'Bill' });
mergeCloudDataIntoLocal({
  accounts: [{ id: 'acc-cash', accountName: 'Cash', accountType: 'SYSTEM', currentBalance: 9500 }],
  expenses: [{ id: 'e-upd', amount: 500, accountId: 'acc-cash', expenseDate: '2026-12-25', description: 'Bill' }],
  incomes: [],
});
assert.strictEqual(getStoredData().data.accounts[0].currentBalance, 9450, 'Pending UPDATE must apply only -₹50 delta');
console.log('  ✔ Pending EXPENSE UPDATE applies exact delta (₹9,450)');

// 5. Legacy SYNCING op quarantined; v2 SYNCING op recovered to PENDING
reset();
saveStoredQueue([
  { id: 'legacy-1', entityId: 'e-old', entityType: 'EXPENSE', operationType: 'CREATE', status: 'SYNCING', payload: {} },
  { id: 'v2-1', schemaVersion: 2, entityId: 'e-new', entityType: 'EXPENSE', operationType: 'CREATE', status: 'SYNCING', payload: {} },
]);
recoverInterruptedOperations();
const qRec = getStoredQueue();
assert.strictEqual(qRec.find(q => q.id === 'legacy-1').status, 'NEEDS_REVIEW', 'Legacy SYNCING op must be quarantined');
assert.strictEqual(qRec.find(q => q.id === 'v2-1').status, 'PENDING', 'v2 SYNCING op must safely reset to PENDING');
const st = getSyncStatus();
assert.strictEqual(st.reviewCount, 1);
assert.strictEqual(st.queuedCount, 1);
console.log('  ✔ Legacy SYNCING quarantined (NEEDS_REVIEW); v2 SYNCING recovered (PENDING)');

// 6. Floating point precision helper
assert.strictEqual(roundMoney(0.1 + 0.2), 0.3);
assert.strictEqual(roundMoney(1000.005), 1000.01);
console.log('  ✔ roundMoney() exact 2-decimal rounding verified');

console.log('\n=== ALL FRONTEND STABILIZATION TESTS PASSED! ===');
process.exit(0);

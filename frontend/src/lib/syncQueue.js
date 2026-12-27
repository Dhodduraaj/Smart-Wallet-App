import { Preferences } from '@capacitor/preferences';
import axios from 'axios';
import { getStoredData, saveStoredData, generateUUID } from './db.js';
import { refreshAccessToken } from './api.js';

const QUEUE_STORAGE_KEY = 'smart_wallet_sync_queue';
const API_BASE_URL = (typeof import.meta !== 'undefined' && import.meta.env && import.meta.env.VITE_API_URL) || 'http://localhost:8081';

// Direct network client without offline mock adapter
export const syncClient = axios.create({
  baseURL: API_BASE_URL,
  headers: {
    'Content-Type': 'application/json',
  },
  timeout: 30000, // 30s timeout for batch sync
});

syncClient.interceptors.request.use(
  (config) => {
    const token = localStorage.getItem('token');
    if (token) {
      config.headers.Authorization = `Bearer ${token}`;
    }
    return config;
  },
  (error) => Promise.reject(error)
);

syncClient.interceptors.response.use(
  (response) => response,
  async (error) => {
    const originalConfig = error.config;
    const url = originalConfig?.url || '';
    const isAuthEndpoint = url.includes('/api/auth/');

    if (error.response?.status === 401 && !isAuthEndpoint && originalConfig && !originalConfig._retry) {
      originalConfig._retry = true;
      try {
        const newToken = await refreshAccessToken();
        originalConfig.headers = originalConfig.headers || {};
        originalConfig.headers['Authorization'] = `Bearer ${newToken}`;
        return syncClient(originalConfig);
      } catch (refreshErr) {
        return Promise.reject(refreshErr);
      }
    }
    return Promise.reject(error);
  }
);

let isProcessing = false;
let retryTimeout = null;
let lastSyncTimestamp = null;
let lastSyncError = null;
let legacyRecovered = false;

const normId = (id) => String(id || '').trim().toLowerCase();

export function getStoredQueue() {
  try {
    const raw = localStorage.getItem(QUEUE_STORAGE_KEY);
    return raw ? JSON.parse(raw) : [];
  } catch (err) {
    console.warn('[SyncQueue] Failed to parse local sync queue:', err);
    return [];
  }
}

export function saveStoredQueue(queue) {
  try {
    const raw = JSON.stringify(queue);
    localStorage.setItem(QUEUE_STORAGE_KEY, raw);
    Preferences.set({ key: QUEUE_STORAGE_KEY, value: raw }).catch(() => {});
  } catch (err) {
    console.error('[SyncQueue] Failed to save sync queue:', err);
  }
  dispatchStatusChange();
}

/**
 * Safe startup recovery for interrupted 'SYNCING' queue operations:
 * - Legacy ops (no schemaVersion >= 2) are quarantined as 'NEEDS_REVIEW' so they
 *   are NEVER blindly replayed against accounts without server-side idempotency.
 * - New v2 ops (which carry durable server-side operation_id idempotency) are
 *   safely reset to 'PENDING' for automatic retry.
 */
export function recoverInterruptedOperations() {
  const queue = getStoredQueue();
  let changed = false;
  for (const op of queue) {
    if (!op) continue;
    if (op.schemaVersion >= 2) {
      if (op.status === 'SYNCING') {
        op.status = 'PENDING';
        op.lastError = null;
        changed = true;
      }
    } else if (op.status === 'SYNCING' || op.status === 'FAILED' || op.status === 'PENDING') {
      op.status = 'NEEDS_REVIEW';
      op.lastError = `Legacy ${op.status} operation quarantined to prevent double-application or stale balance overwrite.`;
      changed = true;
    }
  }
  if (changed) {
    saveStoredQueue(queue);
  }
  legacyRecovered = true;
}

function computeStatus(queue) {
  const pendingCount = queue.filter(q => q.status === 'PENDING' || q.status === 'SYNCING').length;
  const failedCount = queue.filter(q => q.status === 'FAILED').length;
  const reviewCount = queue.filter(q => q.status === 'NEEDS_REVIEW').length;
  const activeCount = pendingCount + failedCount;
  const isOnline = typeof navigator !== 'undefined' ? navigator.onLine : true;

  let status = 'SYNCED';
  if (!isOnline) {
    status = 'OFFLINE';
  } else if (isProcessing) {
    status = 'SYNCING';
  } else if (reviewCount > 0) {
    status = 'NEEDS_REVIEW';
  } else if (failedCount > 0) {
    status = 'FAILED';
  } else if (pendingCount > 0) {
    status = 'PENDING';
  }

  return {
    status,
    pendingCount: activeCount,
    queuedCount: pendingCount,
    failedCount,
    reviewCount,
    reviewItems: queue.filter(q => q && q.status === 'NEEDS_REVIEW'),
    lastSyncTimestamp,
    lastSyncError,
    isOnline,
  };
}

const DISMISSED_LOG_KEY = 'smart_wallet_dismissed_sync_ops';

const round2Eq = (a, b) => {
  const r = (v) => {
    const n = Number(v || 0);
    if (!Number.isFinite(n)) return NaN;
    return (n < 0 ? -1 : 1) * Math.round((Math.abs(n) + Number.EPSILON) * 100);
  };
  return r(a) === r(b);
};

const normStr = (v) => String(v ?? '').trim();

const sameDateOrTs = (a, b) => {
  if (a === undefined || a === null || a === '' || b === undefined || b === null || b === '') {
    return true;
  }
  const sa = String(a).trim();
  const sb = String(b).trim();
  if (sa === sb) return true;
  // Compare date-only prefix if either is YYYY-MM-DD
  if (/^\d{4}-\d{2}-\d{2}$/.test(sa) || /^\d{4}-\d{2}-\d{2}$/.test(sb)) {
    return sa.slice(0, 10) === sb.slice(0, 10);
  }
  const ta = Date.parse(sa);
  const tb = Date.parse(sb);
  if (!Number.isNaN(ta) && !Number.isNaN(tb)) {
    return Math.abs(ta - tb) < 1000;
  }
  return sa === sb;
};

/**
 * Safely reconcile quarantined NEEDS_REVIEW operations against authoritative cloud state.
 * - Entity ID existence alone is NOT sufficient: compares key financial fields, account refs, and text.
 * - DELETE requires an explicit cloud tombstone (never treats missing cloud records as proof of deletion).
 * - Legacy ACCOUNT UPDATE is only auto-resolved when already matching cloud state (never blindly discarded).
 */
export function reconcileReviewOperations(cloudPayload) {
  if (!cloudPayload || typeof cloudPayload !== 'object') {
    return { reconciledCount: 0, remainingCount: getStoredQueue().filter(q => q?.status === 'NEEDS_REVIEW').length };
  }

  const queue = getStoredQueue();
  const reviewOps = queue.filter(q => q && q.status === 'NEEDS_REVIEW');
  if (reviewOps.length === 0) {
    return { reconciledCount: 0, remainingCount: 0 };
  }

  const recordMap = (arr) => {
    const m = new Map();
    if (Array.isArray(arr)) {
      for (const item of arr) {
        const key = normId(item?.id);
        if (key) m.set(key, item);
      }
    }
    return m;
  };
  const tombSet = new Set([
    ...(Array.isArray(cloudPayload.tombstones) ? cloudPayload.tombstones.map(t => normId(t?.id)) : []),
    ...(Array.isArray(cloudPayload.deletedIds) ? cloudPayload.deletedIds.map(id => normId(id)) : []),
  ].filter(Boolean));

  const entityMaps = {
    ACCOUNT: recordMap(cloudPayload.accounts),
    EXPENSE: recordMap(cloudPayload.expenses),
    INCOME: recordMap(cloudPayload.incomes),
    TRANSFER: recordMap(cloudPayload.transfers),
    PERSON: recordMap(cloudPayload.people),
    PEOPLE: recordMap(cloudPayload.people),
    PEOPLE_LEDGER: recordMap(cloudPayload.peopleLedger),
    PERSON_LEDGER: recordMap(cloudPayload.peopleLedger),
    REMINDER: recordMap(cloudPayload.reminders),
  };

  let reconciledCount = 0;
  const kept = [];

  for (const op of queue) {
    if (!op || op.status !== 'NEEDS_REVIEW') {
      kept.push(op);
      continue;
    }

    const type = String(op.entityType || '').trim().toUpperCase();
    const opType = String(op.operationType || '').trim().toUpperCase();
    const eId = normId(op.entityId);
    const p = op.payload || {};
    const cloudRec = entityMaps[type]?.get(eId) || null;

    // Rule D: DELETE requires explicit user-scoped tombstone (missing array item is NOT sufficient)
    if (opType === 'DELETE') {
      if (tombSet.has(eId)) {
        reconciledCount++;
        continue;
      }
      kept.push({
        ...op,
        cloudValue: cloudRec,
        reviewReason: cloudRec
          ? 'Deletion not yet confirmed on cloud — record still exists.'
          : 'No cloud tombstone found to confirm this deletion.',
      });
      continue;
    }

    // CREATE / UPDATE / TRANSFER require matching authoritative cloud record AND matching fields
    if (cloudRec && (opType === 'CREATE' || opType === 'UPDATE')) {
      let matches = false;
      let reason = 'Local and cloud values differ.';

      if (type === 'EXPENSE' || type === 'INCOME') {
        const sameAmt = p.amount === undefined || round2Eq(p.amount, cloudRec.amount);
        const sameAcc = !p.accountId || !cloudRec.accountId || normId(p.accountId) === normId(cloudRec.accountId);
        const sameDesc = p.description === undefined || normStr(p.description) === normStr(cloudRec.description);
        const sameCat = type !== 'EXPENSE' || p.category === undefined || normStr(p.category) === normStr(cloudRec.category);
        const localDate = p.date ?? p.expenseDate ?? p.incomeDate ?? p.transactionDateTime;
        const cloudDate = cloudRec.date ?? cloudRec.expenseDate ?? cloudRec.incomeDate ?? cloudRec.transactionDateTime;
        const sameDate = sameDateOrTs(localDate, cloudDate);
        matches = sameAmt && sameAcc && sameDesc && sameCat && sameDate;
        if (!matches) {
          if (!sameAmt) reason = `Amount differs (local ₹${p.amount}, cloud ₹${cloudRec.amount}).`;
          else if (!sameAcc) reason = 'Account differs between local and cloud.';
          else if (!sameDesc) reason = `Description differs (local "${p.description}", cloud "${cloudRec.description ?? ''}").`;
          else if (!sameCat) reason = `Category differs (local "${p.category}", cloud "${cloudRec.category ?? ''}").`;
          else reason = 'Date/time differs between local and cloud.';
        }
      } else if (type === 'TRANSFER') {
        const sameAmt = round2Eq(p.amount, cloudRec.amount);
        const sameFrom = normId(p.fromAccountId) === normId(cloudRec.fromAccountId);
        const sameTo = normId(p.toAccountId) === normId(cloudRec.toAccountId);
        const sameDate = sameDateOrTs(p.date, cloudRec.date);
        matches = sameAmt && sameFrom && sameTo && sameDate;
        if (!matches) reason = 'Transfer amount, accounts, or date differ between local and cloud.';
      } else if (type === 'ACCOUNT') {
        const sameBal = p.currentBalance === undefined || round2Eq(p.currentBalance, cloudRec.currentBalance);
        const sameName = p.accountName === undefined || normStr(p.accountName) === normStr(cloudRec.accountName);
        matches = sameBal && sameName;
        if (!matches) reason = `Account differs (local ₹${p.currentBalance ?? '—'}, cloud ₹${cloudRec.currentBalance ?? '—'}).`;
      } else if (type === 'PERSON' || type === 'PEOPLE') {
        const sameName = p.name === undefined || normStr(p.name) === normStr(cloudRec.name);
        const sameNote = p.note === undefined || normStr(p.note) === normStr(cloudRec.note);
        matches = sameName && sameNote;
        if (!matches) reason = 'Person name or note differs between local and cloud.';
      } else if (type === 'PEOPLE_LEDGER' || type === 'PERSON_LEDGER') {
        const sameInc = p.incomingMoney === undefined || round2Eq(p.incomingMoney, cloudRec.incomingMoney);
        const sameOut = p.outgoingMoney === undefined || round2Eq(p.outgoingMoney, cloudRec.outgoingMoney);
        const samePerson = !p.personId || !cloudRec.personId || normId(p.personId) === normId(cloudRec.personId);
        const sameDetails = p.details === undefined || normStr(p.details) === normStr(cloudRec.details);
        const sameDate = sameDateOrTs(p.date ?? p.entryDate, cloudRec.date ?? cloudRec.entryDate);
        matches = sameInc && sameOut && samePerson && sameDetails && sameDate;
        if (!matches) reason = 'Ledger amount, person, details, or date differ between local and cloud.';
      } else if (type === 'REMINDER') {
        matches = true;
      }

      if (matches) {
        reconciledCount++;
        continue;
      }
      kept.push({ ...op, cloudValue: cloudRec, reviewReason: reason });
      continue;
    }

    // No matching cloud record — preserve for explicit user review
    kept.push({
      ...op,
      cloudValue: null,
      reviewReason: op.lastError || `Legacy ${type} ${opType} could not be confirmed on cloud.`,
    });
  }

  saveStoredQueue(kept);
  dispatchStatusChange();

  return {
    reconciledCount,
    remainingCount: kept.filter(q => q && q.status === 'NEEDS_REVIEW').length,
  };
}

/**
 * Resolve a single NEEDS_REVIEW operation chosen by the user ('retry' or 'dismiss').
 * Dismissed items are logged separately so they are clearly distinguished from synced items.
 */
export function resolveReviewOperation(opId, action) {
  const queue = getStoredQueue();
  let changed = false;
  const next = [];

  for (const op of queue) {
    if (op && op.id === opId && op.status === 'NEEDS_REVIEW') {
      changed = true;
      if (action === 'retry') {
        next.push({
          ...op,
          schemaVersion: 2,
          status: 'PENDING',
          retryCount: 0,
          lastError: null,
          reviewReason: null,
          cloudValue: null,
        });
      } else if (action === 'dismiss') {
        try {
          const raw = localStorage.getItem(DISMISSED_LOG_KEY);
          const log = raw ? JSON.parse(raw) : [];
          log.push({
            id: op.id,
            entityType: op.entityType,
            entityId: op.entityId,
            operationType: op.operationType,
            resolution: 'DISMISSED_BY_USER',
            dismissedAt: new Date().toISOString(),
          });
          localStorage.setItem(DISMISSED_LOG_KEY, JSON.stringify(log.slice(-100)));
        } catch {}
      }
    } else {
      next.push(op);
    }
  }

  if (changed) {
    saveStoredQueue(next);
    dispatchStatusChange();
  }
  return changed;
}

function dispatchStatusChange() {
  const info = computeStatus(getStoredQueue());
  if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') {
    window.dispatchEvent(new CustomEvent('sync-status-changed', { detail: info }));
  }
}

export function getSyncStatus() {
  if (!legacyRecovered) {
    recoverInterruptedOperations();
  }
  return computeStatus(getStoredQueue());
}

/**
 * Enqueue a financial operation into the persistent outbox.
 * Uses case-insensitive entityId deduplication and preserves previousAmount/previousAccountId
 * for accurate offline balance reconciliation during merge.
 */
export function enqueueOperation({ entityType, operationType, entityId, payload, previousAmount, previousAccountId }) {
  if (!legacyRecovered) {
    recoverInterruptedOperations();
  }
  const store = getStoredData();
  const userId = store.localUserId || generateUUID();
  const queue = getStoredQueue();
  const targetId = normId(entityId);
  const normType = String(entityType || '').trim().toUpperCase();

  const existingIdx = queue.findIndex(
    q => normId(q.entityId) === targetId &&
         String(q.entityType || '').trim().toUpperCase() === normType &&
         (q.status === 'PENDING' || q.status === 'FAILED')
  );

  if (existingIdx !== -1) {
    const existing = queue[existingIdx];
    // CREATE + DELETE before server ever saw it: cancel cleanly
    if (existing.operationType === 'CREATE' && operationType === 'DELETE') {
      queue.splice(existingIdx, 1);
      saveStoredQueue(queue);
      return;
    }
    // CREATE + UPDATE: keep as CREATE with updated payload (rotate op id since never committed)
    if (existing.operationType === 'CREATE' && operationType === 'UPDATE') {
      queue[existingIdx].payload = { ...existing.payload, ...payload };
      queue[existingIdx].createdAt = new Date().toISOString();
      queue[existingIdx].id = generateUUID();
      saveStoredQueue(queue);
      scheduleProcess(250);
      return;
    }
    // UPDATE + UPDATE: keep original previousAmount/previousAccountId so delta stays exact!
    if (existing.operationType === 'UPDATE' && operationType === 'UPDATE') {
      queue[existingIdx].payload = { ...existing.payload, ...payload };
      queue[existingIdx].createdAt = new Date().toISOString();
      queue[existingIdx].id = generateUUID();
      saveStoredQueue(queue);
      scheduleProcess(250);
      return;
    }
    // UPDATE + DELETE: change to DELETE preserving original previousAmount/previousAccountId
    if (existing.operationType === 'UPDATE' && operationType === 'DELETE') {
      queue[existingIdx].operationType = 'DELETE';
      queue[existingIdx].payload = payload;
      queue[existingIdx].createdAt = new Date().toISOString();
      queue[existingIdx].id = generateUUID();
      saveStoredQueue(queue);
      scheduleProcess(250);
      return;
    }
  }

  const op = {
    id: generateUUID(),
    schemaVersion: 2,
    entityId: String(entityId),
    entityType: normType,
    operationType: String(operationType || 'CREATE').trim().toUpperCase(),
    userId,
    payload,
    ...(previousAmount !== undefined ? { previousAmount } : {}),
    ...(previousAccountId !== undefined ? { previousAccountId } : {}),
    createdAt: new Date().toISOString(),
    retryCount: 0,
    lastError: null,
    status: 'PENDING',
  };

  queue.push(op);
  saveStoredQueue(queue);
  scheduleProcess(250);
}

/**
 * Enqueue all local financial records for background migration/sync
 * (Used after fresh local-to-cloud account recovery only)
 */
export function enqueueAllLocalRecords() {
  const store = getStoredData();
  if (!store || !store.data) return;

  (store.data.accounts || []).forEach(acc => {
    enqueueOperation({ entityType: 'ACCOUNT', operationType: 'CREATE', entityId: acc.id, payload: acc });
  });
  (store.data.expenses || []).forEach(exp => {
    if (!exp.deleted) {
      enqueueOperation({ entityType: 'EXPENSE', operationType: 'CREATE', entityId: exp.id, payload: exp });
    }
  });
  (store.data.incomes || []).forEach(inc => {
    if (!inc.deleted) {
      enqueueOperation({ entityType: 'INCOME', operationType: 'CREATE', entityId: inc.id, payload: inc });
    }
  });
  (store.data.transfers || []).forEach(tr => {
    if (!tr.deleted) {
      enqueueOperation({ entityType: 'TRANSFER', operationType: 'CREATE', entityId: tr.id, payload: tr });
    }
  });
  (store.data.reminders || []).forEach(rem => {
    if (!rem.deleted) {
      enqueueOperation({ entityType: 'REMINDER', operationType: 'CREATE', entityId: rem.id, payload: rem });
    }
  });
  (store.data.people || []).forEach(p => {
    if (!p.deleted) {
      enqueueOperation({ entityType: 'PERSON', operationType: 'CREATE', entityId: p.id, payload: p });
    }
  });
  (store.data.peopleLedger || []).forEach(l => {
    if (!l.deleted) {
      enqueueOperation({ entityType: 'PEOPLE_LEDGER', operationType: 'CREATE', entityId: l.id, payload: l });
    }
  });

  scheduleProcess(300);
}

function scheduleProcess(delayMs = 500) {
  if (retryTimeout) clearTimeout(retryTimeout);
  retryTimeout = setTimeout(() => {
    processQueue().catch(() => {});
  }, delayMs);
}

export async function processQueue() {
  if (isProcessing) return { inProgress: true };
  if (!legacyRecovered) {
    recoverInterruptedOperations();
  }
  if (typeof navigator !== 'undefined' && !navigator.onLine) {
    dispatchStatusChange();
    return { offline: true };
  }

  const store = getStoredData();
  const token = localStorage.getItem('token');
  if (!store || !store.isAuthenticated || !store.localUserId || !token) {
    dispatchStatusChange();
    return { unauthenticated: true };
  }

  const queue = getStoredQueue();
  const pendingOps = queue.filter(q => q.status === 'PENDING' || q.status === 'FAILED');

  if (pendingOps.length === 0) {
    lastSyncError = null;
    dispatchStatusChange();
    return { processedCount: 0, rejectedCount: 0 };
  }

  isProcessing = true;
  dispatchStatusChange();

  const batch = pendingOps.slice(0, 25);
  const batchIdSet = new Set(batch.map(b => b.id));

  // Mark only this batch in-flight (preserving any concurrent ops added later)
  const freshBeforeSend = getStoredQueue().map(q =>
    batchIdSet.has(q.id) ? { ...q, status: 'SYNCING' } : q
  );
  saveStoredQueue(freshBeforeSend);

  try {
    const payload = {
      userId: store.localUserId,
      email: store.email,
      operations: batch.map(op => ({
        id: op.id,
        entityType: op.entityType,
        operationType: op.operationType,
        entityId: op.entityId,
        payload: op.payload,
        createdAt: op.createdAt,
      })),
    };

    const response = await syncClient.post('/api/sync/batch', payload);

    if (response.status === 200 && response.data) {
      const processedIds = new Set(response.data.processedIds || []);
      const rejectedIds = new Set(response.data.rejectedIds || []);

      // Re-read fresh queue so operations enqueued while HTTP was in-flight are NEVER lost!
      const latestQueue = getStoredQueue();
      const updatedQueue = [];
      for (const q of latestQueue) {
        if (processedIds.has(q.id)) {
          continue; // acknowledged by server -> remove
        }
        if (rejectedIds.has(q.id)) {
          updatedQueue.push({
            ...q,
            status: 'FAILED',
            retryCount: (q.retryCount || 0) + 1,
            lastError: 'Server rejected operation',
          });
          continue;
        }
        if (batchIdSet.has(q.id) && q.status === 'SYNCING') {
          updatedQueue.push({
            ...q,
            status: 'PENDING',
            lastError: 'Awaiting server acknowledgement',
          });
          continue;
        }
        updatedQueue.push(q);
      }
      saveStoredQueue(updatedQueue);

      if (rejectedIds.size === 0) {
        lastSyncTimestamp = new Date().toISOString();
        lastSyncError = null;
        const freshStore = getStoredData();
        freshStore.lastSync = lastSyncTimestamp;
        saveStoredData(freshStore);
      } else {
        lastSyncError = `${rejectedIds.size} operation(s) rejected by server.`;
      }

      if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') {
        window.dispatchEvent(new CustomEvent('sync-completed'));
        window.dispatchEvent(new CustomEvent('financial-data-changed'));
      }

      if (updatedQueue.some(q => q.status === 'PENDING')) {
        scheduleProcess(150);
      }

      return { processedCount: processedIds.size, rejectedCount: rejectedIds.size };
    }
  } catch (err) {
    console.warn('[SyncQueue] Batch sync failed:', err.message);
    lastSyncError = err.response?.data?.message || err.message || 'Network sync error';

    const latestQueue = getStoredQueue();
    const isAuthFailure = err.response?.status === 401;
    const updatedQueue = latestQueue.map(q => {
      if (!batchIdSet.has(q.id)) return q;
      return {
        ...q,
        status: 'FAILED',
        retryCount: (q.retryCount || 0) + (isAuthFailure ? 0 : 1),
        lastError: isAuthFailure ? 'Session expired' : lastSyncError,
      };
    });
    saveStoredQueue(updatedQueue);

    if (!isAuthFailure) {
      const maxRetries = Math.max(...updatedQueue.filter(q => batchIdSet.has(q.id)).map(b => b.retryCount || 0), 1);
      const backoffDelay = Math.min(60000, Math.max(5000, Math.pow(2, maxRetries) * 1000));
      scheduleProcess(backoffDelay);
    }

    return { processedCount: 0, rejectedCount: batch.length, error: lastSyncError };
  } finally {
    isProcessing = false;
    dispatchStatusChange();
  }
}

if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
  window.addEventListener('online', () => {
    recoverInterruptedOperations();
    const queue = getStoredQueue();
    if (queue.some(q => q.status === 'PENDING' || q.status === 'FAILED')) {
      scheduleProcess(2000);
    }
  });
  window.addEventListener('storage', (e) => {
    if (e && e.key === QUEUE_STORAGE_KEY) {
      dispatchStatusChange();
    }
  });
}

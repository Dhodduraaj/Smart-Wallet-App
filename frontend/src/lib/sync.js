import { getStoredData, saveStoredData, mergeCloudDataIntoLocal } from './db.js';
import { getStoredQueue, processQueue, getSyncStatus, recoverInterruptedOperations, reconcileReviewOperations } from './syncQueue.js';
import axios from 'axios';
import { refreshAccessToken } from './api.js';

// Network-only axios client for sync operations to bypass adapter
export const apiNetwork = axios.create({
  baseURL: (typeof import.meta !== 'undefined' && import.meta.env && import.meta.env.VITE_API_URL) || 'http://localhost:8081',
  headers: {
    'Content-Type': 'application/json',
  },
  timeout: 25000,
});

apiNetwork.interceptors.request.use(
  (config) => {
    const token = localStorage.getItem('token');
    if (token) {
      config.headers.Authorization = `Bearer ${token}`;
    }
    return config;
  },
  (error) => Promise.reject(error)
);

apiNetwork.interceptors.response.use(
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
        return apiNetwork(originalConfig);
      } catch (refreshErr) {
        return Promise.reject(refreshErr);
      }
    }
    return Promise.reject(error);
  }
);

// Single coordinated client-side lock preventing concurrent snapshot/manual syncs
let activeSyncPromise = null;

/**
 * Snapshot backup sync (People, People Ledger, settings, profile).
 * Backend /sync/update does NOT modify relational financial balances.
 */
export async function sync() {
  if (activeSyncPromise) return activeSyncPromise;
  if (typeof navigator !== 'undefined' && !navigator.onLine) return;

  const store = getStoredData();
  const token = localStorage.getItem('token');
  if (!store.email || !store.isAuthenticated || !store.localUserId || !token) {
    return;
  }

  activeSyncPromise = (async () => {
    try {
      const isNewSync = !store.lastSync;
      const url = isNewSync ? '/sync/register' : '/sync/update';

      const rawExpenses = store.data.expenses || [];
      const rawIncomes = store.data.incomes || [];
      const transactions = [
        ...rawExpenses.map(e => ({ ...e, transactionType: 'expense' })),
        ...rawIncomes.map(i => ({ ...i, transactionType: 'income' }))
      ];
      const categories = [...new Set(rawExpenses.map(e => e.category).filter(Boolean))];

      const payload = {
        localUserId: store.localUserId,
        email: store.email,
        userId: store.localUserId,
        syncedAt: new Date().toISOString(),
        payload: {
          accounts: store.data.accounts || [],
          expenses: rawExpenses,
          incomes: rawIncomes,
          transactions,
          categories,
          reminders: store.data.reminders || [],
          transfers: store.data.transfers || [],
          people: (store.data.people || []).filter(p => p && p.deleted !== true),
          peopleLedger: (store.data.peopleLedger || []).filter(l => l && l.deleted !== true),
          tombstones: store.data.tombstones || [],
          deletedIds: (store.data.tombstones || []).map(t => t.id),
          profile: store.data.profile || {},
          settings: store.data.settings || {}
        }
      };

      const response = await apiNetwork.post(url, payload);
      if (response.status === 200) {
        const freshStore = getStoredData();
        freshStore.lastSync = new Date().toISOString();
        saveStoredData(freshStore);
        if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') {
          window.dispatchEvent(new CustomEvent('sync-completed'));
        }
      }
    } catch (err) {
      console.error('[Sync Engine] Background snapshot backup failed:', err?.message || err);
    } finally {
      activeSyncPromise = null;
    }
  })();

  return activeSyncPromise;
}

export async function manualUploadToCloud() {
  if (activeSyncPromise) return { inProgress: true };
  if (typeof navigator !== 'undefined' && !navigator.onLine) {
    throw new Error('You are currently offline. Please connect to internet to upload.');
  }

  const token = localStorage.getItem('token');
  const store = getStoredData();
  if (!token || !store.isAuthenticated || !store.localUserId) {
    throw new Error('Please log in before uploading to the cloud.');
  }

  recoverInterruptedOperations();
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent('sync-status-changed', {
      detail: { ...getSyncStatus(), status: 'UPLOADING', isOnline: true }
    }));
  }

  try {
    const queue = getStoredQueue();
    const pendingBefore = queue.filter(q => q.status === 'PENDING' || q.status === 'FAILED').length;
    if (pendingBefore > 0) {
      await processQueue();
    }
    await sync();
    const statusAfter = getSyncStatus();
    if (statusAfter.failedCount > 0 || statusAfter.reviewCount > 0) {
      throw new Error(`${statusAfter.failedCount} failed, ${statusAfter.reviewCount} need review.`);
    }
    return {
      success: true,
      uploadedCount: pendingBefore,
      message: pendingBefore > 0
        ? `Successfully uploaded ${pendingBefore} change(s) to cloud.`
        : 'All data is already up to date.'
    };
  } finally {
    if (typeof window !== 'undefined') {
      window.dispatchEvent(new CustomEvent('sync-status-changed', { detail: getSyncStatus() }));
    }
  }
}

export async function manualDownloadFromCloud() {
  if (activeSyncPromise) return { inProgress: true };
  if (typeof navigator !== 'undefined' && !navigator.onLine) {
    throw new Error('You are currently offline. Please connect to internet to download.');
  }

  const token = localStorage.getItem('token');
  const store = getStoredData();
  if (!token || !store.isAuthenticated) {
    throw new Error('Please log in before downloading from the cloud.');
  }

  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent('sync-status-changed', {
      detail: { ...getSyncStatus(), status: 'DOWNLOADING', isOnline: true }
    }));
  }

  try {
    const response = await apiNetwork.get('/api/sync/pull');
    if (response.status === 200 && response.data?.payload) {
      const { updatedCount, deletedCount } = mergeCloudDataIntoLocal(response.data.payload);
      return {
        success: true,
        updatedCount,
        deletedCount,
        message: (updatedCount > 0 || deletedCount > 0)
          ? `Imported changes: ${updatedCount} updated, ${deletedCount} removed.`
          : 'All data is already up to date.'
      };
    }
    throw new Error('No cloud records found for this account.');
  } finally {
    if (typeof window !== 'undefined') {
      window.dispatchEvent(new CustomEvent('sync-status-changed', { detail: getSyncStatus() }));
    }
  }
}

/**
 * UNIFIED BIDIRECTIONAL SYNC CYCLE:
 * 1. Recover any safe interrupted v2 operations (quarantine legacy SYNCING ops)
 * 2. Upload pending local queue ops via /api/sync/batch (sole financial write path)
 * 3. Pull authoritative cloud state via read-only GET /api/sync/pull
 * 4. Merge non-destructively (missing cloud records never delete local records)
 * 5. Save JSON backup snapshot (People / People Ledger / settings) via /sync/update
 */
export async function manualUnifiedSync() {
  if (activeSyncPromise) return { inProgress: true };
  if (typeof navigator !== 'undefined' && !navigator.onLine) {
    throw new Error('You are currently offline. Please connect to internet to sync.');
  }

  const token = localStorage.getItem('token');
  const store = getStoredData();
  if (!token || !store.isAuthenticated) {
    throw new Error('Please log in before syncing with the cloud.');
  }

  recoverInterruptedOperations();

  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent('sync-status-changed', {
      detail: { ...getSyncStatus(), status: 'SYNCING', isOnline: true }
    }));
  }

  try {
    // Step 1: Upload pending batches
    const initialQueue = getStoredQueue();
    const initialPending = initialQueue.filter(q => q.status === 'PENDING' || q.status === 'FAILED').length;
    let totalUploaded = 0;

    if (initialPending > 0) {
      let guard = 0;
      while (guard < 20) {
        guard++;
        const qNow = getStoredQueue().filter(q => q.status === 'PENDING' || q.status === 'FAILED');
        if (qNow.length === 0) break;
        const batchRes = await processQueue();
        if (!batchRes || batchRes.processedCount === 0) break;
        totalUploaded += batchRes.processedCount;
      }
    }

    // Step 2: Pull latest authoritative cloud state & auto-reconcile legacy NEEDS_REVIEW ops
    let mergeResult = { updatedCount: 0, deletedCount: 0 };
    let reconciledCount = 0;
    const pullRes = await apiNetwork.get('/api/sync/pull');
    if (pullRes.status === 200 && pullRes.data?.payload) {
      mergeResult = mergeCloudDataIntoLocal(pullRes.data.payload);
      const rec = reconcileReviewOperations(pullRes.data.payload);
      reconciledCount = rec.reconciledCount || 0;
    }

    // Step 3: Save JSON backup snapshot (non-financial modules; backend preserves relational balances)
    await sync();

    const finalStatus = getSyncStatus();
    if (typeof window !== 'undefined') {
      window.dispatchEvent(new CustomEvent('sync-completed'));
      window.dispatchEvent(new CustomEvent('financial-data-changed'));
    }

    const parts = [];
    if (totalUploaded > 0) parts.push(`${totalUploaded} uploaded`);
    if (mergeResult.updatedCount > 0) parts.push(`${mergeResult.updatedCount} updated`);
    if (mergeResult.deletedCount > 0) parts.push(`${mergeResult.deletedCount} removed`);
    if (reconciledCount > 0) parts.push(`${reconciledCount} resolved`);
    if (finalStatus.failedCount > 0) parts.push(`${finalStatus.failedCount} failed`);
    if (finalStatus.reviewCount > 0) parts.push(`${finalStatus.reviewCount} need review`);

    const hasUnresolved = finalStatus.failedCount > 0 || finalStatus.reviewCount > 0;
    return {
      success: !hasUnresolved,
      uploadedCount: totalUploaded,
      updatedCount: mergeResult.updatedCount,
      deletedCount: mergeResult.deletedCount,
      reconciledCount,
      failedCount: finalStatus.failedCount,
      reviewCount: finalStatus.reviewCount,
      message: parts.length > 0
        ? (hasUnresolved ? `Sync completed with issues: ${parts.join(', ')}.` : `Sync complete: ${parts.join(', ')}.`)
        : 'All data is already up to date.'
    };
  } finally {
    if (typeof window !== 'undefined') {
      window.dispatchEvent(new CustomEvent('sync-status-changed', { detail: getSyncStatus() }));
    }
  }
}

if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
  window.addEventListener('auth-logout', () => {
    console.info('[Sync Engine] User logged out.');
  });
}

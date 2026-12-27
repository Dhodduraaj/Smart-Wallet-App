import axios from 'axios';
import { Preferences } from '@capacitor/preferences';
import * as localDb from './db.js';
import { generatePdfReportLocal } from './pdf.js';
import { sync } from './sync.js';

const api = axios.create({
  baseURL: (typeof import.meta !== 'undefined' && import.meta.env && import.meta.env.VITE_API_URL) || 'http://localhost:8081',
  timeout: 15000,
  headers: {
    'Content-Type': 'application/json',
  },
});

let isLoggingOut = false;

// Resolve the default network adapter for Axios (compatible with both Axios 0.x and 1.x+)
const getDefaultNetworkAdapter = () => {
  if (typeof axios.getAdapter === 'function') {
    try {
      const adapter = axios.getAdapter(axios.defaults.adapter);
      if (typeof adapter === 'function') return adapter;
    } catch {}
  }
  if (typeof axios.defaults.adapter === 'function') {
    return axios.defaults.adapter;
  }
  return null;
};

const customOfflineAdapter = async (config) => {
  const url = config.url || '';
  const method = (config.method || 'GET').toUpperCase();
  const cleanUrl = url.split('?')[0];

  const queryParams = {};
  const urlParts = url.split('?');
  if (urlParts.length > 1) {
    const searchParams = new URLSearchParams(urlParts[1]);
    for (const [key, value] of searchParams.entries()) {
      queryParams[key] = value;
    }
  }
  if (config.params) {
    Object.assign(queryParams, config.params);
  }

  const mockResponse = (data, status = 200) => ({
    data,
    status,
    statusText: 'OK',
    headers: {},
    config,
    request: {}
  });

  const isOnline = navigator.onLine;

  const isOnlineOnlyAction = 
    cleanUrl.includes('/api/auth/login') ||
    cleanUrl.includes('/api/auth/register') ||
    cleanUrl.includes('/api/auth/refresh') ||
    cleanUrl.includes('/api/auth/recover-and-sync') ||
    cleanUrl.includes('/api/auth/recover-account') ||
    cleanUrl.includes('/api/user/change-password');

  if (!isOnline && isOnlineOnlyAction) {
    return Promise.reject({
      response: {
        data: { message: 'Internet connection is required for this action.' },
        status: 503,
        statusText: 'Service Unavailable',
        headers: {},
        config
      }
    });
  }

  try {
    // 1. Profile Avatar
    if (cleanUrl.includes('/api/user/profile-avatar') && method === 'PUT') {
      const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
      const avatar = payload?.avatar;
      const profile = await localDb.getLocalProfile();
      if (profile) {
        profile.avatar = avatar;
        await localDb.saveLocalProfile(profile, false);
      }
      setTimeout(() => sync(), 100);
      return mockResponse({ avatar });
    }

    // 2. Auth /me (GET) - Offline only fallback
    if (cleanUrl.includes('/api/auth/me') && method === 'GET') {
      if (!isOnline) {
        const profile = await localDb.getLocalProfile();
        if (profile) {
          return mockResponse(profile);
        }
        return Promise.reject({
          response: {
            data: { message: 'Unauthorized (offline)' },
            status: 401,
            statusText: 'Unauthorized',
            headers: {},
            config
          }
        });
      }
    }

    // 3. Accounts CRUD (operation queue is sole authoritative sync path)
    if (cleanUrl.endsWith('/api/accounts')) {
      if (method === 'GET') {
        const accounts = await localDb.getLocalAccounts();
        return mockResponse(accounts);
      }
      if (method === 'POST') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const created = await localDb.saveLocalAccount(payload, false);
        return mockResponse(created, 201);
      }
    }

    const accountIdMatch = cleanUrl.match(/\/api\/accounts\/([^/]+)$/);
    if (accountIdMatch) {
      const id = accountIdMatch[1];
      if (method === 'GET') {
        const acc = await localDb.getLocalAccount(id);
        if (!acc) throw { status: 404, message: 'Account not found' };
        return mockResponse(acc);
      }
      if (method === 'PUT') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const updated = await localDb.saveLocalAccount({ ...payload, id }, false);
        return mockResponse(updated);
      }
      if (method === 'DELETE') {
        await localDb.deleteLocalAccount(id, false);
        return mockResponse(null, 204);
      }
    }

    // 4. Expenses CRUD (operation queue is sole authoritative sync path)
    if (cleanUrl.endsWith('/api/expenses')) {
      if (method === 'GET') {
        const res = await localDb.getLocalExpenses(queryParams);
        return mockResponse(res);
      }
      if (method === 'POST') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const created = await localDb.saveLocalExpense(payload, false);
        return mockResponse(created, 201);
      }
    }

    const expenseIdMatch = cleanUrl.match(/\/api\/expenses\/([^/]+)$/);
    if (expenseIdMatch) {
      const id = expenseIdMatch[1];
      if (method === 'GET') {
        const exp = await localDb.getLocalExpense(id);
        if (!exp) throw { status: 404, message: 'Expense not found' };
        return mockResponse(exp);
      }
      if (method === 'PUT') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const updated = await localDb.saveLocalExpense({ ...payload, id }, false);
        return mockResponse(updated);
      }
      if (method === 'DELETE') {
        await localDb.deleteLocalExpense(id, false);
        return mockResponse(null, 204);
      }
    }

    // 5. Incomes CRUD (operation queue is sole authoritative sync path)
    if (cleanUrl.endsWith('/api/incomes')) {
      if (method === 'GET') {
        const res = await localDb.getLocalIncomes(queryParams);
        return mockResponse(res);
      }
      if (method === 'POST') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const created = await localDb.saveLocalIncome(payload, false);
        return mockResponse(created, 201);
      }
    }

    const incomeIdMatch = cleanUrl.match(/\/api\/incomes\/([^/]+)$/);
    if (incomeIdMatch) {
      const id = incomeIdMatch[1];
      if (method === 'GET') {
        const inc = await localDb.getLocalIncome(id);
        if (!inc) throw { status: 404, message: 'Income not found' };
        return mockResponse(inc);
      }
      if (method === 'PUT') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const updated = await localDb.saveLocalIncome({ ...payload, id }, false);
        return mockResponse(updated);
      }
      if (method === 'DELETE') {
        await localDb.deleteLocalIncome(id, false);
        return mockResponse(null, 204);
      }
    }

    // 6. Reminders CRUD
    if (cleanUrl.endsWith('/api/reminders/daily')) {
      if (method === 'GET') {
        const res = await localDb.getLocalDailyReminderConfig();
        return mockResponse(res);
      }
      if (method === 'PUT') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        await localDb.saveLocalDailyReminderConfig(payload, false);
        setTimeout(() => sync(), 100);
        return mockResponse(payload);
      }
    }

    if (cleanUrl.endsWith('/api/reminders/upcoming')) {
      if (method === 'GET') {
        const res = await localDb.getLocalUpcomingPayments();
        return mockResponse(res);
      }
      if (method === 'POST') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const created = await localDb.saveLocalUpcomingPayment(payload, false);
        setTimeout(() => sync(), 100);
        return mockResponse(created, 201);
      }
    }

    const reminderIdMatch = cleanUrl.match(/\/api\/reminders\/upcoming\/([^/]+)$/);
    if (reminderIdMatch) {
      const id = reminderIdMatch[1];
      if (method === 'PUT') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const updated = await localDb.saveLocalUpcomingPayment({ ...payload, id }, false);
        setTimeout(() => sync(), 100);
        return mockResponse(updated);
      }
      if (method === 'DELETE') {
        await localDb.deleteLocalUpcomingPayment(id, false);
        setTimeout(() => sync(), 100);
        return mockResponse(null, 204);
      }
    }

    const reminderCompletedMatch = cleanUrl.match(/\/api\/reminders\/upcoming\/([^/]+)\/completed$/);
    if (reminderCompletedMatch && method === 'PATCH') {
      const id = reminderCompletedMatch[1];
      const completed = queryParams.completed === 'true' || queryParams.completed === true;
      const updated = await localDb.toggleUpcomingPaymentCompletedLocal(id, completed, false);
      setTimeout(() => sync(), 100);
      return mockResponse(updated);
    }

    // 7. Dashboard statistics
    if (cleanUrl.endsWith('/api/dashboard/summary') && method === 'GET') {
      const summary = await localDb.getLocalDashboardSummary();
      return mockResponse(summary);
    }

    // 8. Reports statistics & PDF
    if (cleanUrl.endsWith('/api/reports/data') && method === 'GET') {
      const { startDate, endDate } = queryParams;
      const res = await localDb.getLocalReportData(startDate, endDate);
      return mockResponse(res);
    }

    if (cleanUrl.endsWith('/api/reports/pdf') && method === 'GET') {
      const { startDate, endDate, omitCategory = 'false' } = queryParams;
      const reportDto = await localDb.getLocalReportData(startDate, endDate);
      const pdfBlob = generatePdfReportLocal(reportDto, omitCategory === 'true');
      return mockResponse(pdfBlob);
    }

    // 9. Onboarding completion
    if (cleanUrl.includes('/api/onboarding/complete') && method === 'POST') {
      const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
      const accounts = payload?.accounts || [];
      
      // Save all provided accounts
      for (const acc of accounts) {
        await localDb.saveLocalAccount(acc, false);
      }
      
      // Update onboarding status in profile
      const profile = await localDb.getLocalProfile();
      if (profile) {
        profile.onboardingCompleted = true;
        await localDb.saveLocalProfile(profile, false);
      }
      
      setTimeout(() => sync(), 100);
      return mockResponse({ success: true });
    }

    // 10. Transfers (operation queue is sole authoritative sync path)
    if (cleanUrl.endsWith('/api/transfers') && method === 'POST') {
      const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
      const created = await localDb.saveLocalTransfer(payload, false);
      return mockResponse(created, 201);
    }

    // 11. People & Personal Ledger CRUD
    if (cleanUrl.endsWith('/api/people')) {
      if (method === 'GET') {
        const people = await localDb.getLocalPeople(queryParams.search || '');
        return mockResponse(people);
      }
      if (method === 'POST') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const created = await localDb.saveLocalPerson(payload);
        setTimeout(() => sync(), 100);
        return mockResponse(created, 201);
      }
    }

    const personLedgerMatch = cleanUrl.match(/\/api\/people\/([^/]+)\/ledger$/);
    if (personLedgerMatch) {
      const personId = personLedgerMatch[1];
      if (method === 'GET') {
        const entries = await localDb.getLocalPersonLedger(personId);
        return mockResponse(entries);
      }
      if (method === 'POST') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const created = await localDb.saveLocalPersonLedgerEntry({ ...payload, personId });
        setTimeout(() => sync(), 100);
        return mockResponse(created, 201);
      }
      if (method === 'DELETE') {
        await localDb.deleteAllLocalPersonLedgerEntries(personId);
        setTimeout(() => sync(), 100);
        return mockResponse(null, 204);
      }
    }

    const personLedgerBulkDeleteMatch = cleanUrl.match(/\/api\/people\/([^/]+)\/ledger\/bulk-delete$/);
    if (personLedgerBulkDeleteMatch && (method === 'POST' || method === 'DELETE')) {
      const personId = personLedgerBulkDeleteMatch[1];
      const payload = typeof config.data === 'string' ? JSON.parse(config.data || '{}') : (config.data || {});
      const entryIds = payload.entryIds || [];
      await localDb.deleteSelectedLocalPersonLedgerEntries(personId, entryIds);
      setTimeout(() => sync(), 100);
      return mockResponse(null, 204);
    }

    const personNoteMatch = cleanUrl.match(/\/api\/people\/([^/]+)\/note$/);
    if (personNoteMatch && method === 'PUT') {
      const personId = personNoteMatch[1];
      const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
      const noteText = payload.noteText !== undefined ? payload.noteText : (payload.note !== undefined ? payload.note : '');
      const updated = await localDb.saveLocalPersonNote(personId, noteText);
      setTimeout(() => sync(), 100);
      return mockResponse(updated);
    }

    const personLedgerEntryMatch = cleanUrl.match(/\/api\/people\/ledger\/([^/]+)$/);
    if (personLedgerEntryMatch) {
      const entryId = personLedgerEntryMatch[1];
      if (method === 'PUT') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const updated = await localDb.saveLocalPersonLedgerEntry({ ...payload, id: entryId });
        setTimeout(() => sync(), 100);
        return mockResponse(updated);
      }
      if (method === 'DELETE') {
        await localDb.deleteLocalPersonLedgerEntry(entryId);
        setTimeout(() => sync(), 100);
        return mockResponse(null, 204);
      }
    }

    const personIdMatch = cleanUrl.match(/\/api\/people\/([^/]+)$/);
    if (personIdMatch) {
      const personId = personIdMatch[1];
      if (method === 'GET') {
        const person = await localDb.getLocalPerson(personId);
        if (!person) throw { status: 404, message: 'Person not found' };
        return mockResponse(person);
      }
      if (method === 'PUT') {
        const payload = typeof config.data === 'string' ? JSON.parse(config.data) : config.data;
        const updated = await localDb.saveLocalPerson({ ...payload, id: personId });
        setTimeout(() => sync(), 100);
        return mockResponse(updated);
      }
      if (method === 'DELETE') {
        await localDb.deleteLocalPerson(personId);
        setTimeout(() => sync(), 100);
        return mockResponse(null, 204);
      }
    }
  } catch (err) {
    console.error(`Error processing offline request for ${url}:`, err);
    return Promise.reject({
      response: {
        data: { message: err.message || 'Offline processing error' },
        status: err.status || 500,
        statusText: 'Internal Server Error',
        headers: {},
        config
      }
    });
  }

  // Fallback to network
  // To prevent infinite recursion, we MUST remove this adapter from config before calling the network adapter!
  const netConfig = { ...config };
  delete netConfig.adapter;

  const defaultAdapterFn = getDefaultNetworkAdapter();
  if (typeof defaultAdapterFn === 'function') {
    return defaultAdapterFn(netConfig);
  }

  // Final fallback using standard Axios
  return axios(netConfig);
};

export const storeAuthTokens = ({ token, refreshToken, expiresIn, refreshExpiresIn }) => {
  if (token) {
    localStorage.setItem('token', token);
    Preferences.set({ key: 'token', value: token }).catch(() => {});
  }
  if (refreshToken) {
    localStorage.setItem('refreshToken', refreshToken);
    Preferences.set({ key: 'refreshToken', value: refreshToken }).catch(() => {});
  }

  // 30-Day Session Expiry calculation:
  // 1. If refreshExpiresIn is provided (> 0), use Date.now() + refreshExpiresIn
  // 2. If refreshToken has a valid JWT exp claim, decode it (exp * 1000)
  // 3. If expiresIn is provided and is a 30-day value (> 7 days), use Date.now() + expiresIn
  // 4. Default to full 30 days: Date.now() + 30 * 24 * 60 * 60 * 1000 (2,592,000,000 ms)
  const THIRTY_DAYS_MS = 30 * 24 * 60 * 60 * 1000;
  let sessionExpiryMs = null;

  if (refreshExpiresIn && Number(refreshExpiresIn) > 0) {
    sessionExpiryMs = Date.now() + Number(refreshExpiresIn);
  } else if (refreshToken && typeof refreshToken === 'string') {
    try {
      const parts = refreshToken.split('.');
      if (parts.length === 3) {
        const base64Url = parts[1];
        const base64 = base64Url.replace(/-/g, '+').replace(/_/g, '/');
        const jsonPayload = decodeURIComponent(
          (typeof atob === 'function' ? atob(base64) : Buffer.from(base64, 'base64').toString('binary'))
            .split('')
            .map(c => '%' + ('00' + c.charCodeAt(0).toString(16)).slice(-2))
            .join('')
        );
        const decoded = JSON.parse(jsonPayload);
        if (decoded && typeof decoded.exp === 'number') {
          sessionExpiryMs = decoded.exp * 1000;
        }
      }
    } catch {}
  }

  if (!sessionExpiryMs) {
    if (expiresIn && Number(expiresIn) > 7 * 24 * 60 * 60 * 1000) {
      sessionExpiryMs = Date.now() + Number(expiresIn);
    } else {
      sessionExpiryMs = Date.now() + THIRTY_DAYS_MS;
    }
  }

  const sessionExpiry = String(sessionExpiryMs);
  localStorage.setItem('sessionExpiry', sessionExpiry);
  Preferences.set({ key: 'sessionExpiry', value: sessionExpiry }).catch(() => {});
};

export const clearAuthTokens = async () => {
  localStorage.removeItem('token');
  localStorage.removeItem('refreshToken');
  localStorage.removeItem('sessionExpiry');
  localStorage.removeItem('user');
  try {
    await Preferences.remove({ key: 'token' });
  } catch {}
  try {
    await Preferences.remove({ key: 'refreshToken' });
  } catch {}
  try {
    await Preferences.remove({ key: 'sessionExpiry' });
  } catch {}
};

let refreshPromise = null;

export const refreshAccessToken = async () => {
  if (refreshPromise) {
    return refreshPromise;
  }

  refreshPromise = (async () => {
    try {
      const refreshToken = localStorage.getItem('refreshToken');
      if (!refreshToken) {
        throw new Error('No refresh token available');
      }

      const baseURL = (typeof import.meta !== 'undefined' && import.meta.env && import.meta.env.VITE_API_URL) || 'http://localhost:8081';

      const response = await axios.post(`${baseURL}/api/auth/refresh`, {
        refreshToken: refreshToken
      }, {
        headers: { 'Content-Type': 'application/json' },
        timeout: 15000
      });

      const { token: newAccessToken, refreshToken: newRefreshToken, expiresIn, refreshExpiresIn } = response.data || {};
      if (!newAccessToken) {
        throw new Error('Refresh failed: No access token received');
      }

      storeAuthTokens({
        token: newAccessToken,
        refreshToken: newRefreshToken || refreshToken,
        expiresIn: expiresIn,
        refreshExpiresIn: refreshExpiresIn
      });

      return newAccessToken;
    } catch (err) {
      if (err.response?.status === 401 || err.response?.status === 403) {
        console.warn('[refreshAccessToken] Refresh token rejected or expired (401/403). Terminating 30-day session.');
        await logOutUser(true);
      }
      // Cold-start, network errors, timeouts, 5xx do NOT log out user!
      throw err;
    } finally {
      refreshPromise = null;
    }
  })();

  return refreshPromise;
};

// Request interceptor to add the JWT token and custom adapter
api.interceptors.request.use(
  (config) => {
    const token = localStorage.getItem('token');
    if (token) {
      config.headers.Authorization = `Bearer ${token}`;
    }
    config.adapter = customOfflineAdapter;
    return config;
  },
  (error) => Promise.reject(error)
);

// Response interceptor to handle 401 Unauthorized errors and perform silent token refresh
api.interceptors.response.use(
  (response) => response,
  async (error) => {
    const originalConfig = error.config;
    const url = originalConfig?.url || '';
    const isAuthEndpoint = url.includes('/api/auth/login') || 
                           url.includes('/api/auth/register') || 
                           url.includes('/api/auth/refresh') ||
                           url.includes('/api/auth/recover-and-sync') ||
                           url.includes('/api/auth/recover-account');

    if (error.response?.status === 401 && !isAuthEndpoint && originalConfig && !originalConfig._retry) {
      originalConfig._retry = true;
      const refreshToken = localStorage.getItem('refreshToken');
      if (!refreshToken) {
        await logOutUser(true);
        return Promise.reject(error);
      }

      try {
        const newToken = await refreshAccessToken();
        originalConfig.headers = originalConfig.headers || {};
        originalConfig.headers['Authorization'] = `Bearer ${newToken}`;
        return api(originalConfig);
      } catch (refreshErr) {
        return Promise.reject(refreshErr);
      }
    }

    return Promise.reject(error);
  }
);

export async function logOutUser(sessionExpired = false) {
  if (isLoggingOut) return;
  isLoggingOut = true;
  setTimeout(() => {
    isLoggingOut = false;
  }, 2000);

  await clearAuthTokens();

  try {
    const raw = localStorage.getItem('smart_wallet_data');
    if (raw) {
      const parsed = JSON.parse(raw);
      parsed.isAuthenticated = false;
      localStorage.setItem('smart_wallet_data', JSON.stringify(parsed));
      await Preferences.set({ key: 'smart_wallet_data', value: JSON.stringify(parsed) });
    }
  } catch (err) {
    console.warn('[logOutUser] Failed to clear Preferences:', err);
  }

  if (sessionExpired && typeof sessionStorage !== 'undefined') {
    try {
      sessionStorage.setItem('authMessage', 'Session expired. Please login again.');
    } catch {}
  }

  if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') {
    window.dispatchEvent(new Event('auth-logout'));

    if (window.location && typeof window.location.pathname === 'string' &&
        window.location.pathname !== '/login' && window.location.pathname !== '/register') {
      window.location.href = '/login';
    }
  }
}

/**
 * Auth-specific request helper handling Render free-tier cold starts with a strict 180-second overall deadline.
 * Uses a dedicated Axios client (bypassing customOfflineAdapter and the global 15s timeout):
 *   Phase 1: Lightweight GET /api/health readiness polling until the backend wakes up.
 *   Phase 2: Send the actual POST auth request once ready, retrying transient 5xx/network errors within budget.
 * Never retries client/credential errors (400–499). Fully cancellable via AbortSignal.
 */
export const authRequestWithColdStartRetry = async (url, data, options = {}) => {
  const {
    maxTotalWaitMs = 180000,
    probeTimeoutMs = 10000,
    attemptTimeoutMs = 45000,
    signal,
    onStatus,
  } = options;

  const baseURL = (typeof import.meta !== 'undefined' && import.meta.env && import.meta.env.VITE_API_URL) || 'http://localhost:8081';
  const authClient = axios.create({
    baseURL,
    headers: { 'Content-Type': 'application/json' },
  });

  const throwIfAborted = () => {
    if (signal?.aborted) {
      const abortErr = new Error('Login cancelled.');
      abortErr.name = 'AbortError';
      throw abortErr;
    }
  };

  const abortableSleep = (ms) => new Promise((resolve, reject) => {
    if (signal?.aborted) {
      const abortErr = new Error('Login cancelled.');
      abortErr.name = 'AbortError';
      return reject(abortErr);
    }
    const timer = setTimeout(() => {
      if (signal) signal.removeEventListener('abort', onAbort);
      resolve();
    }, ms);
    const onAbort = () => {
      clearTimeout(timer);
      const abortErr = new Error('Login cancelled.');
      abortErr.name = 'AbortError';
      reject(abortErr);
    };
    if (signal) {
      signal.addEventListener('abort', onAbort, { once: true });
    }
  });

  const startTime = Date.now();
  const deadline = startTime + maxTotalWaitMs;

  // Phase 1: Wait for backend readiness via lightweight /api/health probe
  let probeAttempt = 0;
  let serverReady = false;
  while (Date.now() < deadline) {
    throwIfAborted();
    probeAttempt++;
    const remainingMs = deadline - Date.now();
    const elapsedSec = Math.round((Date.now() - startTime) / 1000);
    if (probeAttempt === 1) {
      onStatus?.('Connecting to server...');
    } else {
      onStatus?.(`Starting server, please wait... (${elapsedSec}s)`);
    }

    try {
      const healthRes = await authClient.get('/api/health', {
        timeout: Math.max(1000, Math.min(probeTimeoutMs, remainingMs)),
        signal,
      });
      if (healthRes.status >= 200 && healthRes.status < 300) {
        serverReady = true;
        break;
      }
    } catch (err) {
      if (signal?.aborted || err.name === 'CanceledError' || err.code === 'ERR_CANCELED') {
        throwIfAborted();
        const abortErr = new Error('Login cancelled.');
        abortErr.name = 'AbortError';
        throw abortErr;
      }
      // If /api/health itself returns 404 (older backend without health route), proceed straight to auth
      if (err.response?.status === 404) {
        serverReady = true;
        break;
      }
    }

    const msLeft = deadline - Date.now();
    if (msLeft <= 500) break;
    await abortableSleep(Math.min(4000, 1500 + probeAttempt * 500, msLeft - 200));
  }

  if (!serverReady && Date.now() >= deadline) {
    const timeoutErr = new Error('Server did not respond within 180 seconds. Please check your connection and try again.');
    timeoutErr.code = 'ECONNABORTED';
    throw timeoutErr;
  }

  // Phase 2: Perform authentication request with remaining overall deadline budget
  let authAttempt = 0;
  let lastError;
  while (Date.now() < deadline || authAttempt === 0) {
    throwIfAborted();
    authAttempt++;
    const remainingMs = Math.max(1000, deadline - Date.now());
    onStatus?.(authAttempt === 1 ? 'Signing you in...' : `Completing sign-in... (${Math.round((Date.now() - startTime) / 1000)}s)`);

    try {
      return await authClient.post(url, data, {
        timeout: Math.min(attemptTimeoutMs, remainingMs),
        signal,
      });
    } catch (err) {
      lastError = err;
      if (signal?.aborted || err.name === 'CanceledError' || err.code === 'ERR_CANCELED') {
        const abortErr = new Error('Login cancelled.');
        abortErr.name = 'AbortError';
        throw abortErr;
      }

      const status = err.response?.status;
      // Never retry invalid credentials or client errors (400–499)
      if (status && status >= 400 && status < 500) {
        throw err;
      }

      const msLeft = deadline - Date.now();
      if (msLeft <= 500) {
        break;
      }
      await abortableSleep(Math.min(5000, authAttempt * 1500, msLeft - 200));
    }
  }

  throw lastError || new Error('Server did not respond within 180 seconds. Please try again.');
};

export default api;

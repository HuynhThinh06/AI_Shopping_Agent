import axios from 'axios';
import { getAuthToken, getAuthUser, saveAuthToken, saveAuthUser, removeAuthToken, logoutUser } from '../utils/storage';

// ── Axios Client for React app ─────────────────────────────────────────────
export const apiClient = axios.create({
  baseURL: '/api',
  timeout: 25000, // 25s cho các truy vấn dữ liệu thông thường, đảm bảo an toàn với Cloud DB (Neon)
  withCredentials: true, // Cho phép trình duyệt tự động gửi và nhận HttpOnly cookies
  headers: {
    'Content-Type': 'application/json',
  },
});

apiClient.interceptors.request.use((config) => {
  const token = getAuthToken();
  if (token) {
    config.headers.Authorization = `Bearer ${token}`;
  }
  return config;
});

// Cơ chế Silent Refresh Token Queue + Multi-tab Lock khi Access Token hết hạn (401 Unauthorized)
let isRefreshing = false;
let lastBootstrapExpired = false;
let refreshPromise: Promise<string> | null = null;
let failedQueue: Array<{
  resolve: (token: string) => void;
  reject: (error: unknown) => void;
}> = [];

const authBroadcastChannel =
  typeof window !== 'undefined' && typeof BroadcastChannel !== 'undefined'
    ? new BroadcastChannel('shopping_agent_auth')
    : null;

if (authBroadcastChannel) {
  authBroadcastChannel.onmessage = (event) => {
    const data = event?.data;
    if (data?.type === 'TOKEN_REFRESHED' && typeof data.accessToken === 'string') {
      saveAuthToken(data.accessToken);
      lastBootstrapExpired = false;
    } else if (data?.type === 'LOGOUT') {
      logoutUser();
    }
  };
}

export function wasSessionExpired(): boolean {
  return lastBootstrapExpired;
}

export function clearSessionExpiredFlag(): void {
  lastBootstrapExpired = false;
}

export function broadcastLogout(): void {
  authBroadcastChannel?.postMessage({ type: 'LOGOUT' });
}

export function broadcastTokenRefreshed(accessToken: string): void {
  if (accessToken) {
    authBroadcastChannel?.postMessage({ type: 'TOKEN_REFRESHED', accessToken });
  }
}

const processQueue = (error: unknown, token: string | null = null) => {
  failedQueue.forEach((prom) => {
    if (error) {
      prom.reject(error);
    } else if (token) {
      prom.resolve(token);
    }
  });
  failedQueue = [];
};

async function executeRefreshRequest(forceRefresh = false, rejectedToken?: string | null): Promise<string> {
  // Nếu tab khác vừa làm mới access token và phát qua BroadcastChannel/RAM, sử dụng ngay nếu không trùng token vừa bị từ chối 401
  const existingValidToken = getAuthToken();
  if (existingValidToken && (!forceRefresh || (rejectedToken != null && existingValidToken !== rejectedToken))) {
    lastBootstrapExpired = false;
    return existingValidToken;
  }
  if (forceRefresh) {
    removeAuthToken();
  }

  const refreshResponse = await axios.post<{
    token?: string;
    accessToken?: string;
    user?: {
      displayName?: string;
      username?: string;
      email: string;
      role?: string;
    };
  }>('/api/auth/refresh', {}, { withCredentials: true });

  const newAccessToken = refreshResponse.data.accessToken || refreshResponse.data.token;
  if (!newAccessToken) {
    throw new Error('Missing access token in refresh response');
  }
  saveAuthToken(newAccessToken);
  lastBootstrapExpired = false;
  authBroadcastChannel?.postMessage({ type: 'TOKEN_REFRESHED', accessToken: newAccessToken });

  if (refreshResponse.data.user) {
    const u = refreshResponse.data.user;
    const displayName = u.displayName || u.username || u.email.split('@')[0];
    const initials = displayName
      .split(' ')
      .map((n) => n[0])
      .join('')
      .slice(0, 2)
      .toUpperCase();
    saveAuthUser({
      name: displayName,
      email: u.email,
      avatarText: initials || 'U',
      role: u.role || 'user',
    });
  }

  return newAccessToken;
}

async function performSilentRefresh(forceRefresh = false, rejectedToken?: string | null): Promise<string> {
  if (refreshPromise) {
    return refreshPromise;
  }

  const run = async () => {
    if (typeof navigator !== 'undefined' && navigator.locks?.request) {
      return navigator.locks.request('shopping_agent_auth_refresh', async () =>
        executeRefreshRequest(forceRefresh, rejectedToken)
      );
    }
    return executeRefreshRequest(forceRefresh, rejectedToken);
  };

  refreshPromise = run().finally(() => {
    refreshPromise = null;
  });

  return refreshPromise;
}

/**
 * Khôi phục Access Token vào RAM từ HttpOnly Cookie khi người dùng F5 / mở lại tab.
 */
let bootstrapPromise: Promise<void> | null = null;
export function bootstrapAuthSession(): Promise<void> {
  if (getAuthToken() || !getAuthUser()) {
    return Promise.resolve();
  }
  if (!bootstrapPromise) {
    bootstrapPromise = performSilentRefresh()
      .then(() => {
        lastBootstrapExpired = false;
      })
      .catch(() => {
        lastBootstrapExpired = true;
        logoutUser();
      })
      .finally(() => {
        bootstrapPromise = null;
      });
  }
  return bootstrapPromise;
}

const PROTECTED_PREFIXES = ['/admin', '/favorites', '/history', '/my-reviews', '/settings'];

apiClient.interceptors.response.use(
  (response) => response,
  async (error) => {
    const originalRequest = error.config;
    if (!originalRequest) return Promise.reject(error);

    const isAuthEndpoint =
      originalRequest.url?.includes('/auth/login') ||
      originalRequest.url?.includes('/auth/register') ||
      originalRequest.url?.includes('/auth/forgot-password') ||
      originalRequest.url?.includes('/auth/reset-password') ||
      originalRequest.url?.includes('/auth/logout') ||
      originalRequest.url?.includes('/auth/refresh');

    if (error.response?.status === 401 && !originalRequest._retry && !isAuthEndpoint) {
      if (isRefreshing) {
        return new Promise((resolve, reject) => {
          failedQueue.push({ resolve, reject });
        })
          .then((token) => {
            originalRequest.headers.Authorization = `Bearer ${token}`;
            return apiClient(originalRequest);
          })
          .catch((err) => Promise.reject(err));
      }

      originalRequest._retry = true;
      isRefreshing = true;

      try {
        const authHeader = originalRequest.headers?.Authorization;
        const rejectedToken =
          typeof authHeader === 'string' && authHeader.startsWith('Bearer ')
            ? authHeader.slice(7).trim()
            : null;
        const newAccessToken = await performSilentRefresh(true, rejectedToken);
        processQueue(null, newAccessToken);
        originalRequest.headers.Authorization = `Bearer ${newAccessToken}`;
        return apiClient(originalRequest);
      } catch (refreshErr) {
        processQueue(refreshErr, null);
        console.warn('[API Client] Phiên làm việc đã hết hạn hoặc không thể refresh (401). Tự động dọn dẹp phiên.');
        lastBootstrapExpired = true;
        logoutUser();
        authBroadcastChannel?.postMessage({ type: 'LOGOUT' });

        if (typeof window !== 'undefined') {
          const currentPath = window.location.pathname + window.location.search;
          const isProtected = PROTECTED_PREFIXES.some((prefix) => window.location.pathname.startsWith(prefix));
          if (isProtected && !window.location.pathname.includes('/auth') && !window.location.pathname.includes('/login')) {
            window.location.href = `/auth?redirect=${encodeURIComponent(currentPath)}&expired=1`;
          }
        }
        return Promise.reject(refreshErr);
      } finally {
        isRefreshing = false;
      }
    }

    console.error('[API Error]:', error?.response?.data || error.message);
    return Promise.reject(error);
  }
);

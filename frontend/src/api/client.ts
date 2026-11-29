import axios from 'axios';
import { getAuthToken, getAuthUser, saveAuthToken, saveAuthUser, logoutUser } from '../utils/storage';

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

// Cơ chế Silent Refresh Token Queue khi Access Token hết hạn (401 Unauthorized)
let isRefreshing = false;
let failedQueue: Array<{
  resolve: (token: string) => void;
  reject: (error: unknown) => void;
}> = [];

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

async function performSilentRefresh(): Promise<string> {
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
      .then(() => undefined)
      .catch(() => {
        logoutUser();
      })
      .finally(() => {
        bootstrapPromise = null;
      });
  }
  return bootstrapPromise;
}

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
        const newAccessToken = await performSilentRefresh();
        processQueue(null, newAccessToken);
        originalRequest.headers.Authorization = `Bearer ${newAccessToken}`;
        return apiClient(originalRequest);
      } catch (refreshErr) {
        processQueue(refreshErr, null);
        console.warn('[API Client] Phiên làm việc đã hết hạn hoặc không thể refresh (401). Tự động dọn dẹp phiên.');
        logoutUser();

        if (typeof window !== 'undefined') {
          const currentPath = window.location.pathname;
          if (currentPath.startsWith('/admin') && !currentPath.includes('/auth') && !currentPath.includes('/login')) {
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

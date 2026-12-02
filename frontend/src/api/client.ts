import axios, { type InternalAxiosRequestConfig } from 'axios';
import type { Category, Product, SearchResponse, SummaryDTO, Review } from '../types';
import {
  getAuthToken,
  saveAuthToken,
  getRefreshToken,
  saveRefreshToken,
  isTokenExpired,
  syncAuthUserFromSession,
  logoutUser,
} from '../utils/storage';

// ── Axios Client for React app ─────────────────────────────────────────────
export const apiClient = axios.create({
  baseURL: '/api',
  timeout: 25000, // 25s cho các truy vấn dữ liệu thông thường, đảm bảo an toàn với Cloud DB (Neon)
  withCredentials: true, // Cho phép trình duyệt tự động gửi và nhận HttpOnly cookies
  headers: {
    'Content-Type': 'application/json',
  },
});

interface RetryableRequestConfig extends InternalAxiosRequestConfig {
  _retry?: boolean;
  _refreshAttempted?: boolean;
}

const isAuthEndpoint = (url?: string): boolean => {
  if (!url) return false;
  return (
    url.includes('/auth/login') ||
    url.includes('/auth/register') ||
    url.includes('/auth/register-initiate') ||
    url.includes('/auth/register-verify') ||
    url.includes('/auth/resend-otp') ||
    url.includes('/auth/refresh') ||
    url.includes('/auth/logout')
  );
};

// Single-flight promise đảm bảo các request đồng thời dùng chung 1 lần gọi /auth/refresh (tránh kích hoạt nhầm Theft Detection của RTR)
let refreshPromise: Promise<string | null> | null = null;

const refreshAccessToken = async (): Promise<string | null> => {
  if (refreshPromise) {
    return refreshPromise;
  }

  refreshPromise = (async () => {
    try {
      const fallbackRefreshToken = getRefreshToken();
      // Dùng axios trực tiếp để tránh vòng lặp interceptor trên apiClient
      const refreshResponse = await axios.post<{
        token?: string;
        accessToken?: string;
        refreshToken?: string;
        user?: {
          displayName?: string;
          username?: string;
          email?: string;
          role?: string;
        };
      }>(
        '/api/auth/refresh',
        { refreshToken: fallbackRefreshToken || undefined },
        { withCredentials: true }
      );

      const newAccessToken = refreshResponse.data.accessToken || refreshResponse.data.token;
      const newRefreshToken = refreshResponse.data.refreshToken;

      if (!newAccessToken) {
        throw new Error('Missing access token in refresh response');
      }

      saveAuthToken(newAccessToken);
      if (newRefreshToken) {
        saveRefreshToken(newRefreshToken);
      }
      if (refreshResponse.data.user) {
        syncAuthUserFromSession(refreshResponse.data.user);
      }

      return newAccessToken;
    } catch (refreshErr) {
      console.warn('[API Client] Phiên làm việc đã hết hạn hoặc không thể refresh (401). Tự động dọn dẹp phiên.', refreshErr);
      logoutUser();

      if (typeof window !== 'undefined') {
        const currentPath = window.location.pathname;
        if (currentPath.startsWith('/admin') && !currentPath.includes('/auth') && !currentPath.includes('/login')) {
          window.location.href = `/auth?redirect=${encodeURIComponent(currentPath)}&expired=1`;
        }
      }
      return null;
    } finally {
      refreshPromise = null;
    }
  })();

  return refreshPromise;
};

apiClient.interceptors.request.use(async (config) => {
  const reqConfig = config as RetryableRequestConfig;
  let token = getAuthToken();

  // Chủ động Silent Refresh trước khi gửi request nếu Access Token đã hết hạn
  if (!isAuthEndpoint(reqConfig.url) && token && isTokenExpired(token)) {
    reqConfig._refreshAttempted = true;
    const freshToken = await refreshAccessToken();
    token = freshToken;
  }

  if (token) {
    reqConfig.headers.Authorization = `Bearer ${token}`;
  } else if (reqConfig.headers.Authorization) {
    delete reqConfig.headers.Authorization;
  }
  return reqConfig;
});

apiClient.interceptors.response.use(
  (response) => response,
  async (error) => {
    const originalRequest = error.config as RetryableRequestConfig | undefined;
    if (!originalRequest) return Promise.reject(error);

    // Fallback: Nếu gặp 401 trên các API nghiệp vụ và chưa từng thử refresh/retry
    if (
      error.response?.status === 401 &&
      !originalRequest._retry &&
      !originalRequest._refreshAttempted &&
      !isAuthEndpoint(originalRequest.url)
    ) {
      originalRequest._retry = true;
      const newAccessToken = await refreshAccessToken();
      if (newAccessToken) {
        originalRequest.headers.Authorization = `Bearer ${newAccessToken}`;
        return apiClient(originalRequest);
      }
      return Promise.reject(error);
    }

    console.error('[API Error]:', error?.response?.data || error.message);
    return Promise.reject(error);
  }
);

// ── Native Fetch Helper Functions ──────────────────────────────────────────
const API_BASE = 'http://localhost:8080/api';

function getAuthHeaders(extraHeaders: Record<string, string> = {}): Record<string, string> {
  const token = getAuthToken();
  const headers: Record<string, string> = { ...extraHeaders };
  if (token) {
    headers['Authorization'] = `Bearer ${token}`;
  }
  return headers;
}

export async function fetchCategories(): Promise<Category[]> {
  const res = await fetch(`${API_BASE}/categories`);
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return res.json();
}

export async function fetchFeaturedProducts(limit = 8): Promise<Product[]> {
  const res = await fetch(`${API_BASE}/products/featured?limit=${limit}`);
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return res.json();
}

export async function searchProducts(query: string): Promise<SearchResponse> {
  const trimmed = query.trim();
  const res = await fetch(`${API_BASE}/search`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ queryText: trimmed, query: trimmed }),
  });
  if (!res.ok) {
    const errText = await res.text();
    throw new Error(`Search error (${res.status}): ${errText}`);
  }
  return res.json();
}

export async function fetchProductDetail(id: number | string): Promise<Product> {
  const res = await fetch(`${API_BASE}/products/${id}`);
  if (!res.ok) throw new Error(`Product not found (${res.status})`);
  return res.json();
}

export async function fetchProductSummary(id: number | string): Promise<SummaryDTO> {
  const res = await fetch(`${API_BASE}/products/${id}/summary`);
  if (!res.ok) throw new Error(`Failed to fetch AI summary (${res.status})`);
  return res.json();
}

export async function fetchProductReviews(
  id: number | string,
  page = 0,
  size = 10
): Promise<{ content: Review[]; totalElements: number }> {
  const res = await fetch(`${API_BASE}/products/${id}/reviews?page=${page}&size=${size}`);
  if (!res.ok) throw new Error(`Failed to fetch reviews (${res.status})`);
  return res.json();
}

export async function createProductReview(
  id: number | string,
  review: { reviewerName: string; rating: number; content: string }
): Promise<Review> {
  const res = await fetch(`${API_BASE}/products/${id}/reviews`, {
    method: 'POST',
    headers: getAuthHeaders({ 'Content-Type': 'application/json' }),
    body: JSON.stringify(review),
  });
  if (!res.ok) throw new Error(`Failed to create review (${res.status})`);
  return res.json();
}

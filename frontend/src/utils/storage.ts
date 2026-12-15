import { fetchUserFavoriteIds, toggleUserFavorite } from '../api/favorite';

export interface AuthUser {
  name: string;
  email: string;
  phone?: string;
  avatarText?: string;
  role?: string;
}

export interface SearchHistoryItem {
  id: string;
  queryText: string;
  categoryCode?: string;
  target?: string;
  budgetMax?: number;
  totalMatched?: number;
  timestamp: string;
}

export interface UserReviewItem {
  id: number;
  productId: number;
  productName: string;
  rating: number;
  content: string;
  createdAt: string;
  status: string;
}

const FAVORITES_KEY = 'shopping_agent_favorites';
const COMPARE_KEY = 'shopping_agent_compare';
const COMPARE_BUCKETS_KEY = 'shopping_agent_compare_buckets';
const HISTORY_KEY = 'shopping_agent_search_history';
const USER_KEY = 'shopping_agent_auth_user';
const LEGACY_TOKEN_KEY = 'shopping_agent_jwt_token';
const LEGACY_REFRESH_TOKEN_KEY = 'shopping_agent_refresh_token';
const REVIEWS_KEY = 'shopping_agent_user_reviews';
const AI_PREFS_KEY = 'shopping_agent_ai_prefs';

export interface AiPreferences {
  priority: 'balanced' | 'price' | 'specs';
  defaultCategory: string;
}

// Access Token chỉ được lưu trên RAM để tránh bị đánh cắp qua XSS nếu localStorage bị đọc.
// Refresh Token được Backend quản lý hoàn toàn qua HttpOnly Cookie.
let inMemoryAccessToken: string | null = null;

if (typeof window !== 'undefined') {
  try {
    localStorage.removeItem(LEGACY_TOKEN_KEY);
    localStorage.removeItem(LEGACY_REFRESH_TOKEN_KEY);
  } catch {
    // Ignore storage access errors
  }
}

export type CompareCategory = string;

export type CompareBuckets = Record<string, number[]> & {
  laptop: number[];
  phone: number[];
};

export interface CompareNotification {
  type: 'success' | 'warning' | 'info';
  message: string;
}

export function dispatchCompareNotify(notification: CompareNotification): void {
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent('compare-notify', { detail: notification }));
  }
}

/**
 * Phân giải khóa lưu trữ động theo định danh người dùng (User-Scoped Key Resolver).
 * Đảm bảo nguyên lý cách ly dữ liệu: Mỗi email có một vùng lưu trữ riêng biệt,
 * khách vãng lai dùng vùng '_guest'.
 */
export function getScopedKey(baseKey: string, explicitEmail?: string): string {
  const email = explicitEmail || getAuthUser()?.email;
  return email ? `${baseKey}_${email.trim().toLowerCase()}` : `${baseKey}_guest`;
}

// --- Favorites ---
export function getFavoriteIds(explicitEmail?: string): number[] {
  try {
    const key = getScopedKey(FAVORITES_KEY, explicitEmail);
    const raw = localStorage.getItem(key);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

export function toggleFavoriteId(id: number, explicitEmail?: string): boolean {
  const user = getAuthUser();
  const email = explicitEmail || user?.email;
  const key = getScopedKey(FAVORITES_KEY, email);
  const ids = getFavoriteIds(email);
  const exists = ids.includes(id);
  const next = exists ? ids.filter((x) => x !== id) : [...ids, id];

  try {
    localStorage.setItem(key, JSON.stringify(next));
    window.dispatchEvent(new Event('favorites-updated'));

    // Bắn thông báo Toast trực quan cho người dùng
    dispatchCompareNotify({
      type: exists ? 'info' : 'success',
      message: exists
        ? 'Đã xóa sản phẩm khỏi danh sách yêu thích.'
        : 'Đã lưu sản phẩm vào danh sách yêu thích!',
    });

    // Đồng bộ lên PostgreSQL Backend ngầm nếu người dùng đã đăng nhập (Optimistic Background Sync)
    if (email) {
      toggleUserFavorite(id).catch((err) => {
        console.warn('[Favorites Sync] Failed background sync to DB:', err);
      });
    }
  } catch (err) {
    console.error('[Favorites Storage] Error toggling favorite:', err);
  }
  return !exists;
}

export function isFavoriteId(id: number, explicitEmail?: string): boolean {
  return getFavoriteIds(explicitEmail).includes(id);
}

/**
 * Đồng bộ danh sách yêu thích từ Database Backend xuống client state của User.
 * Lấy Database Backend làm Source of Truth (chỉ giữ local khi API lỗi/offline).
 */
export async function syncFavoritesFromBackend(explicitEmail?: string): Promise<number[]> {
  const user = getAuthUser();
  const email = explicitEmail || user?.email;
  if (!email) return [];

  const key = getScopedKey(FAVORITES_KEY, email);
  const currentLocal = getFavoriteIds(email);

  try {
    const remoteIds = await fetchUserFavoriteIds();

    // 1. Nếu API lỗi (null) -> Giữ nguyên dữ liệu local
    if (remoteIds === null) {
      return currentLocal;
    }

    // 2. Lấy DB Backend làm Source of Truth (tránh hồi sinh mục đã xóa trên thiết bị khác)
    const authoritativeIds = Array.from(new Set(remoteIds));
    const isDifferent =
      authoritativeIds.length !== currentLocal.length ||
      authoritativeIds.some((id, idx) => id !== currentLocal[idx]);

    if (isDifferent) {
      localStorage.setItem(key, JSON.stringify(authoritativeIds));
      window.dispatchEvent(new Event('favorites-updated'));
    }
    return authoritativeIds;
  } catch (err) {
    console.warn('[Favorites Sync] Failed to sync from backend:', err);
    return currentLocal;
  }
}

// --- Compare Categories & Buckets ---
const normalizeCompareBucketKey = (category?: string | null): string => {
  const code = (category || 'laptop').toLowerCase().trim();
  if (!code) return 'laptop';
  if (code.includes('phone') || code.includes('smartphone') || code.includes('dien thoai') || code.includes('điện thoại')) {
    return 'phone';
  }
  if (code.includes('laptop') || code.includes('macbook') || code.includes('may tinh') || code.includes('máy tính')) {
    return 'laptop';
  }
  return code;
};

export function getCompareBuckets(explicitEmail?: string): CompareBuckets {
  const user = getAuthUser();
  const email = explicitEmail || user?.email;
  if (!email) return { laptop: [], phone: [] };

  try {
    const key = getScopedKey(COMPARE_BUCKETS_KEY, email);
    const raw = localStorage.getItem(key);
    if (raw) {
      const parsed = JSON.parse(raw);
      const buckets: CompareBuckets = { laptop: [], phone: [] };
      if (parsed && typeof parsed === 'object') {
        Object.entries(parsed).forEach(([k, val]) => {
          if (Array.isArray(val)) {
            buckets[k.toLowerCase()] = val.filter((x): x is number => typeof x === 'number');
          }
        });
      }
      return buckets;
    }

    // Tự động di chuyển dữ liệu cũ từ key phẳng (Migration)
    const oldKey = getScopedKey(COMPARE_KEY, email);
    const oldRaw = localStorage.getItem(oldKey);
    if (oldRaw) {
      const oldParsed = JSON.parse(oldRaw);
      if (Array.isArray(oldParsed) && oldParsed.length > 0) {
        const catKey = getScopedKey('shopping_agent_compare_category', email);
        const savedCat = normalizeCompareBucketKey(localStorage.getItem(catKey) || 'laptop');
        const migrated: CompareBuckets = { laptop: [], phone: [] };
        migrated[savedCat] = oldParsed.slice(-3);
        localStorage.setItem(key, JSON.stringify(migrated));
        return migrated;
      }
    }

    return { laptop: [], phone: [] };
  } catch {
    return { laptop: [], phone: [] };
  }
}

export function saveCompareBuckets(buckets: CompareBuckets, explicitEmail?: string): void {
  const user = getAuthUser();
  const email = explicitEmail || user?.email;
  if (!email) return;

  try {
    const normalized: CompareBuckets = { laptop: [], phone: [] };
    Object.entries(buckets).forEach(([k, val]) => {
      if (Array.isArray(val)) {
        normalized[k] = val;
      }
    });
    const key = getScopedKey(COMPARE_BUCKETS_KEY, email);
    localStorage.setItem(key, JSON.stringify(normalized));
    // Đồng bộ key phẳng để tương thích ngược
    const oldKey = getScopedKey(COMPARE_KEY, email);
    const flatIds = Array.from(new Set(Object.values(normalized).flat()));
    localStorage.setItem(oldKey, JSON.stringify(flatIds));
  } catch (err) {
    console.error('[Compare Storage] Error saving buckets:', err);
  }
}

export function getCompareIdsByCategory(category: string, explicitEmail?: string): number[] {
  const normCat = normalizeCompareBucketKey(category);
  const buckets = getCompareBuckets(explicitEmail);
  return buckets[normCat] || [];
}

export function getCompareIds(explicitEmail?: string): number[] {
  const buckets = getCompareBuckets(explicitEmail);
  return Array.from(new Set(Object.values(buckets).flat()));
}

export function setCompareCategoryIds(category: string, ids: number[], explicitEmail?: string): void {
  const normCat = normalizeCompareBucketKey(category);
  const buckets = getCompareBuckets(explicitEmail);
  buckets[normCat] = ids.slice(0, 3);
  saveCompareBuckets(buckets, emailFromOpt(explicitEmail));
  window.dispatchEvent(new Event('compare-updated'));
}

function emailFromOpt(explicitEmail?: string): string | undefined {
  return explicitEmail;
}

export function detectProductCategory(
  categoryCode?: string,
  productName?: string,
  specs?: Record<string, any>
): CompareCategory {
  if (categoryCode && categoryCode.trim()) {
    return normalizeCompareBucketKey(categoryCode);
  }

  const name = (productName || '').toLowerCase();
  if (
    name.includes('điện thoại') ||
    name.includes('dien thoai') ||
    name.includes('phone') ||
    name.includes('iphone') ||
    name.includes('galaxy s') ||
    name.includes('galaxy a') ||
    name.includes('galaxy z') ||
    name.includes('redmi') ||
    name.includes('xiaomi 1') ||
    name.includes('pixel') ||
    name.includes('oppo') ||
    name.includes('realme')
  ) {
    return 'phone';
  }

  if (
    name.includes('laptop') ||
    name.includes('macbook') ||
    name.includes('thinkpad') ||
    name.includes('vivobook') ||
    name.includes('zenbook') ||
    name.includes('legion') ||
    name.includes('tuf') ||
    name.includes('rog') ||
    name.includes('ideapad') ||
    name.includes('pavilion') ||
    name.includes('victus') ||
    name.includes('loq') ||
    name.includes('nitro')
  ) {
    return 'laptop';
  }

  if (specs) {
    const specsStr = JSON.stringify(specs).toLowerCase();
    if (specsStr.includes('mah') || specsStr.includes('camera sau') || specsStr.includes('sim')) {
      return 'phone';
    }
    if (specsStr.includes('card đồ họa') || specsStr.includes('vga') || specsStr.includes('bàn phím') || specsStr.includes('ssd')) {
      return 'laptop';
    }
  }

  return 'laptop';
}

export function getCompareCategory(explicitEmail?: string): string | null {
  const user = getAuthUser();
  const email = explicitEmail || user?.email;
  if (!email) return null;

  try {
    return localStorage.getItem(getScopedKey('shopping_agent_compare_category', email));
  } catch {
    return null;
  }
}

const formatCompareCatLabel = (cat: string): string => {
  if (cat === 'phone') return 'Điện thoại';
  if (cat === 'laptop') return 'Laptop';
  return cat.toUpperCase();
};

export function toggleCompareId(
  id: number,
  categoryCode?: string,
  explicitEmail?: string,
  productName?: string,
  specs?: Record<string, any>
): boolean {
  const user = getAuthUser();
  const email = explicitEmail || user?.email;
  if (!email) {
    dispatchCompareNotify({
      type: 'warning',
      message: 'Vui lòng đăng nhập tài khoản để so sánh sản phẩm.',
    });
    return false;
  }

  const buckets = getCompareBuckets(email);

  // Phân loại ngành hàng mục tiêu dựa trên tên/specs/categoryCode
  let normCat: CompareCategory;
  if (categoryCode || productName || specs) {
    normCat = detectProductCategory(categoryCode, productName, specs);
  } else {
    const foundBucket = Object.keys(buckets).find((k) => buckets[k]?.includes(id));
    if (foundBucket) {
      normCat = foundBucket;
    } else {
      normCat = normalizeCompareBucketKey(getCompareCategory(email) || 'laptop');
    }
  }

  const catLabel = formatCompareCatLabel(normCat);
  const currentList = buckets[normCat] || [];
  const exists = currentList.includes(id);

  if (exists) {
    // 1. Xóa khỏi danh mục so sánh
    buckets[normCat] = currentList.filter((x) => x !== id);
    saveCompareBuckets(buckets, email);
    window.dispatchEvent(new Event('compare-updated'));
    dispatchCompareNotify({
      type: 'info',
      message: `Đã bỏ sản phẩm khỏi danh sách so sánh ${catLabel}.`,
    });
    return false;
  } else {
    // 2. HARD-CAP GUARD: Giới hạn tối đa 3 sản phẩm mỗi loại
    if (currentList.length >= 3) {
      dispatchCompareNotify({
        type: 'warning',
        message: `Bạn chỉ có thể so sánh tối đa 3 sản phẩm ${catLabel}. Vui lòng bỏ bớt 1 sản phẩm trước khi thêm mới!`,
      });
      return false; // Chặn không thêm mới
    }

    // 3. Thêm mới hợp lệ
    buckets[normCat] = [...currentList, id];
    saveCompareBuckets(buckets, email);
    window.dispatchEvent(new Event('compare-updated'));
    dispatchCompareNotify({
      type: 'success',
      message: `Đã thêm vào so sánh ${catLabel} (${buckets[normCat].length}/3 sản phẩm).`,
    });
    return true;
  }
}

export function isInCompare(id: number, explicitEmail?: string): boolean {
  const user = getAuthUser();
  const email = explicitEmail || user?.email;
  if (!email) return false;
  const buckets = getCompareBuckets(email);
  return Object.values(buckets).some((list) => Array.isArray(list) && list.includes(id));
}

export function clearCompare(category?: string, explicitEmail?: string): void {
  const user = getAuthUser();
  const email = explicitEmail || user?.email;
  if (!email) return;

  try {
    if (!category || category === 'all') {
      const bucketsKey = getScopedKey(COMPARE_BUCKETS_KEY, email);
      const oldKey = getScopedKey(COMPARE_KEY, email);
      const catKey = getScopedKey('shopping_agent_compare_category', email);
      localStorage.removeItem(bucketsKey);
      localStorage.removeItem(oldKey);
      localStorage.removeItem(catKey);
      dispatchCompareNotify({
        type: 'info',
        message: 'Đã xóa toàn bộ sản phẩm khỏi danh sách so sánh.',
      });
    } else {
      const normCat = normalizeCompareBucketKey(category);
      const buckets = getCompareBuckets(email);
      buckets[normCat] = [];
      saveCompareBuckets(buckets, email);
      const catLabel = formatCompareCatLabel(normCat);
      dispatchCompareNotify({
        type: 'info',
        message: `Đã xóa danh sách so sánh ${catLabel}.`,
      });
    }
    window.dispatchEvent(new Event('compare-updated'));
  } catch (err) {
    console.error('[Compare Storage] Error clearing compare:', err);
  }
}

// --- Search History ---
export function getSearchHistory(explicitEmail?: string): SearchHistoryItem[] {
  try {
    const key = getScopedKey(HISTORY_KEY, explicitEmail);
    const raw = localStorage.getItem(key);
    if (!raw) {
      // Tài khoản mới tinh luôn luôn có danh sách rỗng []
      return [];
    }
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

export function addSearchHistory(
  queryText: string,
  categoryCode?: string | null,
  target?: string | null,
  budgetMax?: number | null,
  totalMatched?: number | null,
  explicitEmail?: string
): void {
  const key = getScopedKey(HISTORY_KEY, explicitEmail);
  const list = getSearchHistory(explicitEmail).filter((x) => x.queryText.toLowerCase() !== queryText.toLowerCase());
  const item: SearchHistoryItem = {
    id: Date.now().toString(),
    queryText,
    categoryCode: categoryCode || undefined,
    target: target || undefined,
    budgetMax: budgetMax || undefined,
    totalMatched: totalMatched || undefined,
    timestamp: new Date().toISOString(),
  };
  const next = [item, ...list].slice(0, 20); // Giữ 20 câu gần nhất
  try {
    localStorage.setItem(key, JSON.stringify(next));
    window.dispatchEvent(new Event('history-updated'));
  } catch (err) {
    console.error('[History Storage] Error:', err);
  }
}

export function clearSearchHistory(explicitEmail?: string): void {
  try {
    localStorage.removeItem(getScopedKey(HISTORY_KEY, explicitEmail));
    window.dispatchEvent(new Event('history-updated'));
  } catch (err) {
    console.error('[History Storage] Error clearing history:', err);
  }
}

// --- Auth User & Token ---
export function isTokenExpired(token: string | null): boolean {
  if (!token || typeof token !== 'string') return true;
  try {
    const parts = token.split('.');
    if (parts.length !== 3) return true;
    const base64Url = parts[1];
    const base64 = base64Url.replace(/-/g, '+').replace(/_/g, '/');
    const jsonPayload = decodeURIComponent(
      atob(base64)
        .split('')
        .map((c) => '%' + ('00' + c.charCodeAt(0).toString(16)).slice(-2))
        .join('')
    );
    const decoded = JSON.parse(jsonPayload);
    if (!decoded.exp) return false;
    // exp tính theo giây, kiểm tra trừ hao 10 giây (clock skew)
    return Date.now() >= (decoded.exp * 1000 - 10000);
  } catch {
    return true;
  }
}

export function getAuthToken(): string | null {
  if (!inMemoryAccessToken) return null;
  if (isTokenExpired(inMemoryAccessToken)) {
    inMemoryAccessToken = null;
    return null;
  }
  return inMemoryAccessToken;
}

export function saveAuthToken(token: string): void {
  inMemoryAccessToken = token || null;
}

export function removeAuthToken(): void {
  inMemoryAccessToken = null;
}

export function getAuthUser(): AuthUser | null {
  try {
    const raw = localStorage.getItem(USER_KEY);
    if (!raw) return null;
    return JSON.parse(raw);
  } catch {
    return null;
  }
}

export function saveAuthUser(user: AuthUser): void {
  try {
    localStorage.setItem(USER_KEY, JSON.stringify(user));
    window.dispatchEvent(new Event('auth-updated'));
    window.dispatchEvent(new Event('favorites-updated'));
    window.dispatchEvent(new Event('compare-updated'));
    window.dispatchEvent(new Event('history-updated'));

    // Đồng bộ danh sách yêu thích của tài khoản này từ Database Backend
    if (user.email) {
      syncFavoritesFromBackend(user.email);
    }
  } catch (err) {
    console.error(err);
  }
}

export function logoutUser(): void {
  try {
    inMemoryAccessToken = null;
    localStorage.removeItem(USER_KEY);
    localStorage.removeItem(LEGACY_TOKEN_KEY);
    localStorage.removeItem(LEGACY_REFRESH_TOKEN_KEY);
    window.dispatchEvent(new Event('auth-updated'));
    window.dispatchEvent(new Event('favorites-updated'));
    window.dispatchEvent(new Event('compare-updated'));
    window.dispatchEvent(new Event('history-updated'));
  } catch (err) {
    console.error(err);
  }
}

// --- User Reviews ---
export function getUserReviews(explicitEmail?: string): UserReviewItem[] {
  try {
    const key = getScopedKey(REVIEWS_KEY, explicitEmail);
    const raw = localStorage.getItem(key);
    if (!raw) return [];
    return JSON.parse(raw);
  } catch {
    return [];
  }
}

export function addUserReview(
  review: Omit<UserReviewItem, 'id' | 'createdAt' | 'status'> & { status?: string },
  explicitEmail?: string
): void {
  const key = getScopedKey(REVIEWS_KEY, explicitEmail);
  const list = getUserReviews(explicitEmail);
  const item: UserReviewItem = {
    ...review,
    id: Date.now(),
    createdAt: new Date().toISOString(),
    status: review.status || 'Hợp lệ (Đã duyệt)',
  };
  try {
    localStorage.setItem(key, JSON.stringify([item, ...list]));
    window.dispatchEvent(new Event('reviews-updated'));
  } catch (err) {
    console.error(err);
  }
}

// --- AI Preferences ---
export function getAiPreferences(explicitEmail?: string): AiPreferences {
  try {
    const key = getScopedKey(AI_PREFS_KEY, explicitEmail);
    const raw = localStorage.getItem(key);
    if (!raw) {
      return { priority: 'balanced', defaultCategory: 'laptop' };
    }
    const parsed = JSON.parse(raw);
    const priority =
      parsed.priority === 'price' || parsed.priority === 'specs' ? parsed.priority : 'balanced';
    return {
      priority,
      defaultCategory:
        typeof parsed.defaultCategory === 'string' && parsed.defaultCategory ? parsed.defaultCategory : 'laptop',
    };
  } catch {
    return { priority: 'balanced', defaultCategory: 'laptop' };
  }
}

export function saveAiPreferences(prefs: AiPreferences, explicitEmail?: string): void {
  try {
    const key = getScopedKey(AI_PREFS_KEY, explicitEmail);
    localStorage.setItem(key, JSON.stringify(prefs));
    window.dispatchEvent(new Event('ai-prefs-updated'));
  } catch (err) {
    console.error(err);
  }
}

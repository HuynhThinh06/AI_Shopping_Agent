import React, { Suspense, lazy, useEffect, useState } from 'react';
import { BrowserRouter, Routes, Route, Navigate, Outlet, useLocation } from 'react-router-dom';
import { AppLayout } from './components/layout/AppLayout';
import { getAuthUser, getAuthToken } from './utils/storage';
import { bootstrapAuthSession, wasSessionExpired } from './api/client';

// P0: Trang chủ load tức thì (Eager), các route phụ & Admin dùng Code Splitting (React.lazy)
import { HomePage } from './pages/HomePage';

const SearchResultsPage = lazy(() =>
  import('./pages/SearchResultsPage').then((m) => ({ default: m.SearchResultsPage }))
);
const ProductDetailPage = lazy(() =>
  import('./pages/ProductDetailPage').then((m) => ({ default: m.ProductDetailPage }))
);
const CategoryPage = lazy(() =>
  import('./pages/CategoryPage').then((m) => ({ default: m.CategoryPage }))
);
const ComparePage = lazy(() =>
  import('./pages/ComparePage').then((m) => ({ default: m.ComparePage }))
);
const FavoritesPage = lazy(() =>
  import('./pages/FavoritesPage').then((m) => ({ default: m.FavoritesPage }))
);
const HistoryPage = lazy(() =>
  import('./pages/HistoryPage').then((m) => ({ default: m.HistoryPage }))
);
const MyReviewsPage = lazy(() =>
  import('./pages/MyReviewsPage').then((m) => ({ default: m.MyReviewsPage }))
);
const AuthPage = lazy(() =>
  import('./pages/AuthPage').then((m) => ({ default: m.AuthPage }))
);
const SettingsPage = lazy(() =>
  import('./pages/SettingsPage').then((m) => ({ default: m.SettingsPage }))
);
const NotFoundPage = lazy(() =>
  import('./pages/NotFoundPage').then((m) => ({ default: m.NotFoundPage }))
);

const AdminDashboardPage = lazy(() =>
  import('./pages/admin/AdminDashboardPage').then((m) => ({ default: m.AdminDashboardPage }))
);
const AdminBenchmarkPage = lazy(() =>
  import('./pages/admin/AdminBenchmarkPage').then((m) => ({ default: m.AdminBenchmarkPage }))
);
const AdminLlmLogsPage = lazy(() =>
  import('./pages/admin/AdminLlmLogsPage').then((m) => ({ default: m.AdminLlmLogsPage }))
);
const AdminWeightsPage = lazy(() =>
  import('./pages/admin/AdminWeightsPage').then((m) => ({ default: m.AdminWeightsPage }))
);
const AdminProductsPage = lazy(() =>
  import('./pages/admin/AdminProductsPage').then((m) => ({ default: m.AdminProductsPage }))
);
const AdminReviewsPage = lazy(() =>
  import('./pages/admin/AdminReviewsPage').then((m) => ({ default: m.AdminReviewsPage }))
);
const AdminCategoriesPage = lazy(() =>
  import('./pages/admin/AdminCategoriesPage').then((m) => ({ default: m.AdminCategoriesPage }))
);
const AdminProductEditPage = lazy(() =>
  import('./pages/admin/AdminProductEditPage').then((m) => ({ default: m.AdminProductEditPage }))
);
const AdminUsersPage = lazy(() =>
  import('./pages/admin/AdminUsersPage').then((m) => ({ default: m.AdminUsersPage }))
);
const AdminAuditLogsPage = lazy(() =>
  import('./pages/admin/AdminAuditLogsPage').then((m) => ({ default: m.AdminAuditLogsPage }))
);

const RouteFallback: React.FC = () => (
  <div className="py-16 flex items-center justify-center text-xs font-bold text-warm-muted">
    Đang tải trang...
  </div>
);

// Hook đảm bảo Access Token trong RAM được khôi phục trước khi Guard quyết định redirect
function useEnsureAuthReady(): boolean {
  const [ready, setReady] = useState<boolean>(() => Boolean(getAuthToken() || !getAuthUser()));

  useEffect(() => {
    if (!getAuthToken() && getAuthUser()) {
      let active = true;
      bootstrapAuthSession().finally(() => {
        if (active) setReady(true);
      });
      return () => {
        active = false;
      };
    }
    setReady(true);
  }, []);

  return ready && Boolean(getAuthToken() || !getAuthUser());
}

// Guard bảo vệ các trang yêu cầu đăng nhập
const RequireAuth: React.FC = () => {
  const location = useLocation();
  const ready = useEnsureAuthReady();
  const user = getAuthUser();
  const token = getAuthToken();

  if (!ready) {
    return (
      <div className="py-12 flex items-center justify-center text-xs font-bold text-warm-muted">
        Đang xác thực phiên đăng nhập...
      </div>
    );
  }

  if (!user || !token) {
    const redirect = encodeURIComponent(location.pathname + location.search);
    const expiredSuffix = wasSessionExpired() ? '&expired=1' : '';
    return <Navigate to={`/auth?redirect=${redirect}${expiredSuffix}`} replace />;
  }
  return <Outlet />;
};

// Guard bảo vệ các trang quản trị
const AdminLayout: React.FC = () => {
  const location = useLocation();
  const ready = useEnsureAuthReady();
  const user = getAuthUser();
  const token = getAuthToken();

  if (!ready) {
    return (
      <div className="py-12 flex items-center justify-center text-xs font-bold text-warm-muted">
        Đang xác thực quyền quản trị...
      </div>
    );
  }

  if (!user || !token) {
    const redirect = encodeURIComponent(location.pathname + location.search);
    const expiredSuffix = wasSessionExpired() ? '&expired=1' : '';
    return <Navigate to={`/auth?redirect=${redirect}${expiredSuffix}`} replace />;
  }
  if (!user.role?.toLowerCase().includes('admin')) {
    return <Navigate to="/" replace />;
  }
  return <Outlet />;
};

export const App: React.FC = () => {
  // Khôi phục Access Token ngầm khi mở lại tab có session cũ, không chặn hiển thị các trang công khai
  useEffect(() => {
    if (!getAuthToken() && getAuthUser()) {
      bootstrapAuthSession().catch(() => {});
    }
  }, []);

  return (
    <BrowserRouter>
      <Suspense fallback={<RouteFallback />}>
        <Routes>
        <Route element={<AppLayout />}>
          {/* P0: Core User Flow */}
          <Route path="/" element={<HomePage />} />
          <Route path="/search" element={<SearchResultsPage />} />
          <Route path="/product/:id" element={<ProductDetailPage />} />

          {/* Public Catalog & Compare */}
          <Route path="/category" element={<CategoryPage />} />
          <Route path="/category/:code" element={<CategoryPage />} />
          <Route path="/compare" element={<ComparePage />} />
          <Route path="/history" element={<HistoryPage />} />
          <Route path="/auth" element={<AuthPage />} />
          <Route path="/login" element={<AuthPage />} />
          <Route path="/register" element={<AuthPage />} />
          <Route path="/forgot-password" element={<AuthPage />} />

          {/* Authenticated User Features */}
          <Route element={<RequireAuth />}>
            <Route path="/favorites" element={<FavoritesPage />} />
            <Route path="/my-reviews" element={<MyReviewsPage />} />
            <Route path="/settings" element={<SettingsPage />} />
          </Route>

          {/* P1 & P2: Admin Control Center (Yêu cầu quyền Admin) */}
          <Route element={<AdminLayout />}>
            <Route path="/admin" element={<AdminDashboardPage />} />
            <Route path="/admin/dashboard" element={<AdminDashboardPage />} />
            <Route path="/admin/benchmark" element={<AdminBenchmarkPage />} />
            <Route path="/admin/llm-logs" element={<AdminLlmLogsPage />} />
            <Route path="/admin/weights" element={<AdminWeightsPage />} />
            <Route path="/admin/products" element={<AdminProductsPage />} />
            <Route path="/admin/products/new" element={<AdminProductEditPage />} />
            <Route path="/admin/products/:id/edit" element={<AdminProductEditPage />} />
            <Route path="/admin/categories" element={<AdminCategoriesPage />} />
            <Route path="/admin/reviews" element={<AdminReviewsPage />} />
            <Route path="/admin/users" element={<AdminUsersPage />} />
            <Route path="/admin/audit-logs" element={<AdminAuditLogsPage />} />
          </Route>

          {/* Fallback 404 */}
          <Route path="*" element={<NotFoundPage />} />
        </Route>
        </Routes>
      </Suspense>
    </BrowserRouter>
  );
};

export default App;

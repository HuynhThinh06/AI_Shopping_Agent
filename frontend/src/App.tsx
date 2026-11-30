import React, { useEffect, useState } from 'react';
import { BrowserRouter, Routes, Route, Navigate, Outlet, useLocation } from 'react-router-dom';
import { AppLayout } from './components/layout/AppLayout';
import { getAuthUser, getAuthToken } from './utils/storage';
import { bootstrapAuthSession, wasSessionExpired } from './api/client';

// P0: Core User Flow
import { HomePage } from './pages/HomePage';
import { SearchResultsPage } from './pages/SearchResultsPage';
import { ProductDetailPage } from './pages/ProductDetailPage';

// P1: Admin & Experiment Flow
import { AdminDashboardPage } from './pages/admin/AdminDashboardPage';
import { AdminBenchmarkPage } from './pages/admin/AdminBenchmarkPage';
import { AdminLlmLogsPage } from './pages/admin/AdminLlmLogsPage';
import { AdminWeightsPage } from './pages/admin/AdminWeightsPage';
import { AdminProductsPage } from './pages/admin/AdminProductsPage';
import { AdminReviewsPage } from './pages/admin/AdminReviewsPage';

// P2: Extended User & Admin Features
import { CategoryPage } from './pages/CategoryPage';
import { ComparePage } from './pages/ComparePage';
import { FavoritesPage } from './pages/FavoritesPage';
import { HistoryPage } from './pages/HistoryPage';
import { MyReviewsPage } from './pages/MyReviewsPage';
import { AuthPage } from './pages/AuthPage';
import { SettingsPage } from './pages/SettingsPage';
import { AdminCategoriesPage } from './pages/admin/AdminCategoriesPage';
import { AdminProductEditPage } from './pages/admin/AdminProductEditPage';
import { AdminUsersPage } from './pages/admin/AdminUsersPage';
import { AdminAuditLogsPage } from './pages/admin/AdminAuditLogsPage';
import { NotFoundPage } from './pages/NotFoundPage';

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

  if (!user || !token || !user.role?.toLowerCase().includes('admin')) {
    const redirect = encodeURIComponent(location.pathname + location.search);
    const expiredSuffix = wasSessionExpired() ? '&expired=1' : '';
    return <Navigate to={`/auth?redirect=${redirect}${expiredSuffix}`} replace />;
  }
  return <Outlet />;
};

export const App: React.FC = () => {
  const [sessionReady, setSessionReady] = useState<boolean>(() => Boolean(getAuthToken() || !getAuthUser()));

  useEffect(() => {
    if (!sessionReady) {
      bootstrapAuthSession().finally(() => setSessionReady(true));
    }
  }, [sessionReady]);

  if (!sessionReady) {
    return (
      <div className="min-h-screen bg-warm-bg flex items-center justify-center text-xs font-bold text-warm-muted">
        Đang khôi phục phiên đăng nhập an toàn...
      </div>
    );
  }

  return (
    <BrowserRouter>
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
          <Route path="/auth" element={<AuthPage />} />
          <Route path="/login" element={<AuthPage />} />
          <Route path="/register" element={<AuthPage />} />
          <Route path="/forgot-password" element={<AuthPage />} />

          {/* Authenticated User Features */}
          <Route element={<RequireAuth />}>
            <Route path="/favorites" element={<FavoritesPage />} />
            <Route path="/history" element={<HistoryPage />} />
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
    </BrowserRouter>
  );
};

export default App;

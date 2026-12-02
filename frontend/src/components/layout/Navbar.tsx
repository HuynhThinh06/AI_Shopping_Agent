import React, { useState, useEffect } from 'react';
import { Link, useLocation, useNavigate } from 'react-router-dom';
import { queryCache } from '../../utils/queryCache';
import { apiClient, broadcastLogout } from '../../api/client';
import {
  Sparkles,
  Search,
  Laptop,
  Smartphone,
  Scale,
  Heart,
  History,
  MessageSquare,
  Settings,
  Shield,
  LogOut,
  ChevronDown,
  LogIn,
  Menu,
  X,
} from 'lucide-react';
import { getAuthUser, getAuthToken, logoutUser, getFavoriteIds, getCompareIds, type AuthUser } from '../../utils/storage';
import { authApi } from '../../api/authApi';

export const Navbar: React.FC = () => {
  const location = useLocation();
  const navigate = useNavigate();
  const [user, setUser] = useState<AuthUser | null>(getAuthUser());
  const [favoriteCount, setFavoriteCount] = useState<number>(() => {
    const u = getAuthUser();
    return u ? getFavoriteIds().length : 0;
  });
  const [compareCount, setCompareCount] = useState<number>(() => {
    const u = getAuthUser();
    return u ? getCompareIds().length : 0;
  });
  const [dropdownOpen, setDropdownOpen] = useState<boolean>(false);
  const [mobileMenuOpen, setMobileMenuOpen] = useState<boolean>(false);

  useEffect(() => {
    const handleStorageUpdate = () => {
      const u = getAuthUser();
      setUser(u);
      setFavoriteCount(u ? getFavoriteIds().length : 0);
      setCompareCount(u ? getCompareIds().length : 0);
    };

    window.addEventListener('auth-updated', handleStorageUpdate);
    window.addEventListener('favorites-updated', handleStorageUpdate);
    window.addEventListener('compare-updated', handleStorageUpdate);

    return () => {
      window.removeEventListener('auth-updated', handleStorageUpdate);
      window.removeEventListener('favorites-updated', handleStorageUpdate);
      window.removeEventListener('compare-updated', handleStorageUpdate);
    };
  }, []);

  // Close dropdown & mobile drawer on route change
  useEffect(() => {
    setDropdownOpen(false);
    setMobileMenuOpen(false);
  }, [location.pathname, location.search]);

  const isAuthenticatedAdmin = Boolean(user && getAuthToken() && user.role?.toLowerCase().includes('admin'));

  const isActive = (path: string) => location.pathname === path;

  const prefetchCategory = (code: string) => {
    const key = `category_products_${code}`;
    if (!queryCache.has(key)) {
      apiClient
        .get('/products', { params: { categoryCode: code, page: 0, size: 100 } })
        .then((res) => {
          if (res.data?.content) {
            queryCache.setPersistent(key, res.data.content, 30 * 60 * 1000);
          }
        })
        .catch(() => {});
    }
  };

  return (
    <div className="sticky top-3 z-40 max-w-7xl mx-auto w-full px-2.5 sm:px-6 lg:px-8">
      <header className="bg-warm-surface border-2 border-warm-border rounded-2xl sm:rounded-3xl shadow-brutal px-2.5 sm:px-6 py-2 sm:py-2.5 flex items-center justify-between gap-1.5 sm:gap-4 transition-all">
        {/* Mobile Hamburger + Brand Logo */}
        <div className="flex items-center gap-1.5 sm:gap-2 min-w-0 flex-1 lg:flex-initial">
          <button
            type="button"
            onClick={() => setMobileMenuOpen((prev) => !prev)}
            aria-label={mobileMenuOpen ? 'Đóng menu điều hướng' : 'Mở menu điều hướng'}
            aria-expanded={mobileMenuOpen}
            className="lg:hidden p-1.5 sm:p-2 rounded-xl border-2 border-warm-border bg-warm-bg hover:bg-warm-secondary text-warm-text shadow-brutal-xs cursor-pointer shrink-0"
          >
            {mobileMenuOpen ? <X className="w-4 h-4" /> : <Menu className="w-4 h-4" />}
          </button>

          <Link to="/" className="flex items-center gap-1.5 sm:gap-3 group focus:outline-none min-w-0">
            <div className="w-8 h-8 sm:w-11 sm:h-11 rounded-xl sm:rounded-2xl border-2 border-warm-border shadow-brutal-xs overflow-hidden group-hover:-translate-y-0.5 transition-all shrink-0 bg-gradient-to-br from-amber-400 to-amber-500 flex items-center justify-center">
              <Sparkles className="w-4 h-4 sm:w-6 sm:h-6 text-white" />
            </div>
            <div className="flex flex-col min-w-0">
              <div className="flex items-center gap-1 min-w-0">
                <span className="text-[13px] sm:text-lg font-extrabold text-warm-text tracking-tight leading-none truncate">
                  ShoppingAgent
                </span>
                <span className="hidden sm:inline-block text-[10px] font-black uppercase tracking-wider px-1.5 py-0.5 rounded-full border border-warm-border bg-warm-secondary text-warm-secondary-text shrink-0">
                  AI
                </span>
              </div>
              <span className="text-[11px] text-warm-muted hidden md:block mt-0.5 font-medium truncate">
                Trợ lý Mua sắm Công nghệ
              </span>
            </div>
          </Link>
        </div>

        {/* Primary Nav Links */}
        <nav className="hidden lg:flex items-center gap-2 xl:gap-3 text-xs sm:text-sm font-bold">
          <Link
            to="/search"
            className={`px-3 py-1.5 rounded-xl border-2 transition-all flex items-center gap-1.5 ${
              location.pathname.startsWith('/search')
                ? 'bg-warm-primary text-warm-primary-text border-warm-border shadow-brutal-xs font-black'
                : 'text-warm-text border-transparent hover:border-warm-border hover:bg-warm-subtle'
            }`}
          >
            {location.pathname.startsWith('/search') ? (
              <span className="w-2 h-2 rounded-full bg-emerald-600 animate-pulse" />
            ) : (
              <Search className="w-4 h-4" />
            )}
            <span>Tìm kiếm AI</span>
          </Link>

          <Link
            to="/category?type=laptop"
            onMouseEnter={() => prefetchCategory('laptop')}
            className={`px-3 py-1.5 rounded-xl border-2 transition-all flex items-center gap-1.5 ${
              location.pathname === '/category' && (location.search.includes('laptop') || !location.search.includes('phone'))
                ? 'bg-warm-primary text-warm-primary-text border-warm-border shadow-brutal-xs font-black'
                : 'text-warm-text border-transparent hover:border-warm-border hover:bg-warm-subtle'
            }`}
          >
            {location.pathname === '/category' && (location.search.includes('laptop') || !location.search.includes('phone')) ? (
              <span className="w-2 h-2 rounded-full bg-emerald-600 animate-pulse" />
            ) : (
              <Laptop className="w-4 h-4" />
            )}
            <span>Laptop</span>
          </Link>

          <Link
            to="/category?type=phone"
            onMouseEnter={() => prefetchCategory('phone')}
            className={`px-3 py-1.5 rounded-xl border-2 transition-all flex items-center gap-1.5 ${
              location.pathname === '/category' && location.search.includes('phone')
                ? 'bg-warm-primary text-warm-primary-text border-warm-border shadow-brutal-xs font-black'
                : 'text-warm-text border-transparent hover:border-warm-border hover:bg-warm-subtle'
            }`}
          >
            {location.pathname === '/category' && location.search.includes('phone') ? (
              <span className="w-2 h-2 rounded-full bg-emerald-600 animate-pulse" />
            ) : (
              <Smartphone className="w-4 h-4" />
            )}
            <span>Điện thoại</span>
          </Link>
        </nav>

        {/* Right Actions: Compare, Favorites, User Profile */}
        <div className="flex items-center gap-1.5 sm:gap-2.5 shrink-0">
          {/* Compare Button */}
          <Link
            to="/compare"
            title="So sánh đa sản phẩm"
            aria-label="So sánh sản phẩm"
            className={`p-2 sm:px-3 sm:py-1.5 rounded-xl border-2 border-warm-border shadow-brutal-xs flex items-center gap-1.5 transition-all text-xs font-black ${
              isActive('/compare')
                ? 'bg-amber-400 text-warm-text -translate-y-0.5'
                : 'bg-warm-surface hover:bg-warm-secondary text-warm-text'
            }`}
          >
            <Scale className="w-4 h-4" />
            <span className="hidden sm:inline">So sánh</span>
            {user && compareCount > 0 && (
              <span className="w-4 h-4 rounded-full bg-warm-text text-white text-[10px] flex items-center justify-center font-mono">
                {compareCount}
              </span>
            )}
          </Link>

          {/* Favorites Button (Chỉ hiển thị khi đã đăng nhập) */}
          {user && (
            <Link
              to="/favorites"
              title="Sản phẩm đã lưu"
              aria-label="Sản phẩm đã lưu"
              className={`hidden sm:flex p-2 sm:px-3 sm:py-1.5 rounded-xl border-2 border-warm-border shadow-brutal-xs items-center gap-1.5 transition-all text-xs font-black ${
                isActive('/favorites')
                  ? 'bg-rose-100 text-rose-800 -translate-y-0.5'
                  : 'bg-warm-surface hover:bg-rose-50 text-warm-text'
              }`}
            >
              <Heart
                className={`w-4 h-4 ${favoriteCount > 0 ? 'text-rose-500 fill-rose-500' : 'text-warm-text'}`}
              />
              <span className="hidden sm:inline">Đã lưu</span>
              {favoriteCount > 0 && (
                <span className="w-4 h-4 rounded-full bg-rose-500 text-white text-[10px] flex items-center justify-center font-mono">
                  {favoriteCount}
                </span>
              )}
            </Link>
          )}

          {/* Admin shortcut (Chỉ hiển thị khi đã đăng nhập với vai trò Admin) */}
          {isAuthenticatedAdmin && (
            <Link
              to="/admin/dashboard"
              title="Bảng điều khiển Admin"
              className="hidden sm:flex items-center gap-1 px-2.5 py-1.5 rounded-xl bg-warm-bg hover:bg-warm-secondary border border-warm-border text-xs font-bold"
            >
              <Shield className="w-3.5 h-3.5 text-warm-primary" />
              <span>Admin</span>
            </Link>
          )}

          {/* User Profile Pill & Dropdown hoặc Nút Đăng nhập cho Khách */}
          {user ? (
            <div className="relative">
              <button
                type="button"
                onClick={() => setDropdownOpen((prev) => !prev)}
                className="flex items-center gap-2 px-2 py-1.5 sm:px-2.5 sm:py-1.5 rounded-xl bg-warm-surface border-2 border-warm-border shadow-brutal-xs hover:bg-warm-secondary transition-all cursor-pointer"
              >
                <div className="w-7 h-7 rounded-lg bg-warm-primary border border-warm-border flex items-center justify-center text-warm-primary-text font-black text-xs shadow-inner">
                  {user.avatarText || 'U'}
                </div>
                <div className="hidden md:flex flex-col text-left leading-tight">
                  <span className="text-xs font-bold text-warm-text truncate max-w-[90px]">
                    {user.name.split(' ').slice(-1)[0]}
                  </span>
                  <span className="text-[10px] text-warm-muted font-medium">
                    {user.role || 'Thành viên'}
                  </span>
                </div>
                <ChevronDown
                  className={`w-3.5 h-3.5 text-warm-muted transition-transform ${
                    dropdownOpen ? 'rotate-180' : ''
                  }`}
                />
              </button>

              {/* Dropdown Menu */}
              {dropdownOpen && (
                <div className="absolute right-0 mt-2 w-56 bg-warm-surface border-2 border-warm-border rounded-2xl shadow-brutal p-2 z-50 animate-in fade-in zoom-in-95 duration-100">
                  <div className="px-3 py-2 border-b border-warm-border-subtle mb-1">
                    <div className="text-xs font-black text-warm-text">{user.name}</div>
                    <div className="text-[11px] text-warm-muted font-mono truncate">{user.email}</div>
                  </div>

                  <Link
                    to="/history"
                    className="flex items-center gap-2.5 px-3 py-2 rounded-xl text-xs font-bold text-warm-text hover:bg-warm-secondary transition-colors"
                  >
                    <History className="w-4 h-4 text-warm-primary" />
                    <span>Lịch sử tư vấn AI</span>
                  </Link>

                  <Link
                    to="/favorites"
                    className="flex items-center gap-2.5 px-3 py-2 rounded-xl text-xs font-bold text-warm-text hover:bg-warm-secondary transition-colors"
                  >
                    <Heart className="w-4 h-4 text-rose-500" />
                    <span>Sản phẩm yêu thích ({favoriteCount})</span>
                  </Link>

                  <Link
                    to="/my-reviews"
                    className="flex items-center gap-2.5 px-3 py-2 rounded-xl text-xs font-bold text-warm-text hover:bg-warm-secondary transition-colors"
                  >
                    <MessageSquare className="w-4 h-4 text-warm-muted" />
                    <span>Đánh giá của tôi</span>
                  </Link>

                  <Link
                    to="/settings"
                    className="flex items-center gap-2.5 px-3 py-2 rounded-xl text-xs font-bold text-warm-text hover:bg-warm-secondary transition-colors"
                  >
                    <Settings className="w-4 h-4 text-warm-muted" />
                    <span>Cài đặt & Tùy chọn AI</span>
                  </Link>

                  {user.role?.toLowerCase().includes('admin') && (
                    <>
                      <div className="border-t border-warm-border-subtle my-1"></div>
                      <Link
                        to="/admin/dashboard"
                        className="flex items-center gap-2.5 px-3 py-2 rounded-xl text-xs font-bold text-amber-900 bg-warm-pastel-amber border border-warm-border shadow-brutal-xs my-1"
                      >
                        <Shield className="w-4 h-4 text-warm-primary" />
                        <span>Admin Control Center</span>
                      </Link>
                    </>
                  )}

                  <div className="border-t border-warm-border-subtle my-1"></div>

                  <button
                    type="button"
                    onClick={async () => {
                      try {
                        await authApi.logout();
                      } catch (err) {
                        console.warn('[Navbar] Logout API failed, clearing local session:', err);
                      } finally {
                        logoutUser();
                        broadcastLogout();
                        setDropdownOpen(false);
                        navigate('/auth?mode=login');
                      }
                    }}
                    className="w-full flex items-center gap-2.5 px-3 py-2 rounded-xl text-xs font-bold text-rose-600 hover:bg-rose-50 transition-colors text-left cursor-pointer"
                  >
                    <LogOut className="w-4 h-4 text-rose-500" />
                    <span>Đăng xuất</span>
                  </button>
                </div>
              )}
            </div>
          ) : (
            <Link
              to="/auth"
              className="px-2.5 sm:px-4 py-1.5 sm:py-2 rounded-xl bg-warm-primary hover:bg-warm-primary-hover text-warm-primary-text font-black text-xs border-2 border-warm-border shadow-brutal-xs flex items-center gap-1.5 transition-all whitespace-nowrap"
            >
              <LogIn className="w-3.5 h-3.5" />
              <span>Đăng nhập</span>
            </Link>
          )}
        </div>
      </header>

      {/* Mobile Drawer Menu */}
      {mobileMenuOpen && (
        <nav
          aria-label="Menu điều hướng di động"
          className="lg:hidden mt-2 bg-warm-surface border-2 border-warm-border rounded-2xl shadow-brutal p-3 space-y-1.5 z-50"
        >
          <Link
            to="/search"
            className={`flex items-center gap-2.5 px-3 py-2.5 rounded-xl text-xs font-black transition-colors ${
              location.pathname.startsWith('/search')
                ? 'bg-warm-primary text-warm-primary-text border border-warm-border'
                : 'text-warm-text hover:bg-warm-subtle'
            }`}
          >
            <Search className="w-4 h-4" />
            <span>Tìm kiếm AI</span>
          </Link>

          <Link
            to="/category?type=laptop"
            className={`flex items-center gap-2.5 px-3 py-2.5 rounded-xl text-xs font-black transition-colors ${
              location.pathname === '/category' && !location.search.includes('phone')
                ? 'bg-warm-primary text-warm-primary-text border border-warm-border'
                : 'text-warm-text hover:bg-warm-subtle'
            }`}
          >
            <Laptop className="w-4 h-4" />
            <span>Danh mục Laptop</span>
          </Link>

          <Link
            to="/category?type=phone"
            className={`flex items-center gap-2.5 px-3 py-2.5 rounded-xl text-xs font-black transition-colors ${
              location.pathname === '/category' && location.search.includes('phone')
                ? 'bg-warm-primary text-warm-primary-text border border-warm-border'
                : 'text-warm-text hover:bg-warm-subtle'
            }`}
          >
            <Smartphone className="w-4 h-4" />
            <span>Danh mục Điện thoại</span>
          </Link>

          <Link
            to="/compare"
            className={`flex items-center justify-between px-3 py-2.5 rounded-xl text-xs font-black transition-colors ${
              isActive('/compare')
                ? 'bg-amber-400 text-stone-950 border border-warm-border'
                : 'text-warm-text hover:bg-warm-subtle'
            }`}
          >
            <span className="flex items-center gap-2.5">
              <Scale className="w-4 h-4" />
              <span>So sánh thiết bị</span>
            </span>
            {user && compareCount > 0 && (
              <span className="px-2 py-0.5 rounded-full bg-warm-text text-white text-[10px] font-mono">
                {compareCount}
              </span>
            )}
          </Link>

          {user && (
            <>
              <div className="border-t border-warm-border-subtle my-1"></div>
              <Link
                to="/favorites"
                className="flex items-center justify-between px-3 py-2.5 rounded-xl text-xs font-bold text-warm-text hover:bg-warm-subtle"
              >
                <span className="flex items-center gap-2.5">
                  <Heart className="w-4 h-4 text-rose-500" />
                  <span>Sản phẩm đã lưu</span>
                </span>
                <span className="text-[11px] font-mono text-warm-muted">{favoriteCount}</span>
              </Link>
              <Link
                to="/history"
                className="flex items-center gap-2.5 px-3 py-2.5 rounded-xl text-xs font-bold text-warm-text hover:bg-warm-subtle"
              >
                <History className="w-4 h-4 text-warm-primary" />
                <span>Lịch sử tìm kiếm AI</span>
              </Link>
              <Link
                to="/my-reviews"
                className="flex items-center gap-2.5 px-3 py-2.5 rounded-xl text-xs font-bold text-warm-text hover:bg-warm-subtle"
              >
                <MessageSquare className="w-4 h-4 text-warm-muted" />
                <span>Đánh giá của tôi</span>
              </Link>
              <Link
                to="/settings"
                className="flex items-center gap-2.5 px-3 py-2.5 rounded-xl text-xs font-bold text-warm-text hover:bg-warm-subtle"
              >
                <Settings className="w-4 h-4 text-warm-muted" />
                <span>Cài đặt tài khoản</span>
              </Link>
              {isAuthenticatedAdmin && (
                <Link
                  to="/admin/dashboard"
                  className="flex items-center gap-2.5 px-3 py-2.5 rounded-xl text-xs font-black text-amber-950 bg-warm-pastel-amber border border-warm-border"
                >
                  <Shield className="w-4 h-4 text-amber-700" />
                  <span>Admin Control Center</span>
                </Link>
              )}
            </>
          )}
        </nav>
      )}
    </div>
  );
};

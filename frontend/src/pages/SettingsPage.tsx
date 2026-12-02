import React, { useState, useEffect } from 'react';
import { getAuthUser, saveAuthUser, getAiPreferences, saveAiPreferences, type AiPreferences } from '../utils/storage';
import { authApi, type UserSessionDTO } from '../api/authApi';
import { categoryApi } from '../api/categoryApi';
import type { Category } from '../types';
import { formatVnDateTime } from '../utils/dateFormat';
import {
  User,
  Settings,
  Save,
  CheckCircle2,
  Sliders,
  AlertCircle,
  ShieldCheck,
  Laptop,
  Smartphone,
  Globe,
  LogOut,
  RefreshCw,
  Trash2,
} from 'lucide-react';

const VN_PHONE_REGEX = /^(0|\+84)(3[2-9]|5[2689]|7[06-9]|8[1-9]|9[0-9])[0-9]{7}$/;

export const SettingsPage: React.FC = () => {
  const currentUser = getAuthUser();
  const [name, setName] = useState(currentUser?.name || '');
  const [email] = useState(currentUser?.email || '');
  const [phone, setPhone] = useState(currentUser?.phone || '');
  const [priority, setPriority] = useState<AiPreferences['priority']>(() => getAiPreferences().priority);
  const [defaultCategory, setDefaultCategory] = useState<string>(() => getAiPreferences().defaultCategory);
  const [categories, setCategories] = useState<Category[]>([]);
  const [isSaving, setIsSaving] = useState(false);
  const [saved, setSaved] = useState(false);
  const [errors, setErrors] = useState<{ name?: string; phone?: string; general?: string }>({});

  // Đổi mật khẩu an toàn
  const [currentPassword, setCurrentPassword] = useState('');
  const [newPassword, setNewPassword] = useState('');
  const [confirmNewPassword, setConfirmNewPassword] = useState('');
  const [changingPassword, setChangingPassword] = useState(false);
  const [passwordFeedback, setPasswordFeedback] = useState<{ type: 'success' | 'error'; text: string } | null>(null);

  // Quản lý phiên đăng nhập và bảo mật
  const [sessions, setSessions] = useState<UserSessionDTO[]>([]);
  const [isLoadingSessions, setIsLoadingSessions] = useState<boolean>(false);
  const [sessionMessage, setSessionMessage] = useState<string | null>(null);

  const loadSessions = async () => {
    if (!currentUser?.email) return;
    setIsLoadingSessions(true);
    try {
      const list = await authApi.getSessions();
      setSessions(list);
    } catch (err) {
      console.warn('[Sessions] Failed to load active sessions:', err);
    } finally {
      setIsLoadingSessions(false);
    }
  };

  useEffect(() => {
    categoryApi
      .getCategories()
      .then((list) => {
        if (Array.isArray(list)) setCategories(list);
      })
      .catch(() => {});

    if (currentUser?.email) {
      loadSessions();
      authApi
        .getMe()
        .then((me) => {
          if (me?.displayName) {
            setName(me.displayName);
          }
        })
        .catch(() => {});
    }
  }, []);

  const handleRevokeSession = async (sessionId: number) => {
    if (!window.confirm('Bạn có chắc chắn muốn đăng xuất khỏi phiên đăng nhập này?')) return;
    try {
      await authApi.revokeSession(sessionId);
      setSessions((prev) => prev.filter((s) => s.id !== sessionId));
      setSessionMessage(`Đã thu hồi phiên làm việc #${sessionId}`);
      setTimeout(() => setSessionMessage(null), 3500);
    } catch (err: any) {
      alert(err?.response?.data?.message || 'Không thể thu hồi phiên đăng nhập');
    }
  };

  const handleRevokeOtherSessions = async () => {
    if (!window.confirm('Bạn có chắc muốn đăng xuất khỏi tất cả các thiết bị khác ngoài thiết bị này?')) return;
    try {
      await authApi.revokeOtherSessions();
      await loadSessions();
      setSessionMessage('Đã đăng xuất thành công khỏi tất cả các thiết bị khác!');
      setTimeout(() => setSessionMessage(null), 3500);
    } catch (err: any) {
      alert(err?.response?.data?.message || 'Không thể đăng xuất các thiết bị khác');
    }
  };

  const handleSave = async (e: React.FormEvent) => {
    e.preventDefault();
    const newErrors: { name?: string; phone?: string; general?: string } = {};

    const trimmedName = name.trim();
    if (!trimmedName || trimmedName.length < 2) {
      newErrors.name = 'Tên hiển thị phải có ít nhất 2 ký tự.';
    }

    const cleanPhone = phone.replace(/[\s.-]/g, '');
    if (cleanPhone && !VN_PHONE_REGEX.test(cleanPhone)) {
      newErrors.phone = 'Số điện thoại không hợp lệ (Phải gồm 10 số thuộc đầu số 03x, 05x, 07x, 08x, 09x).';
    }

    if (Object.keys(newErrors).length > 0) {
      setErrors(newErrors);
      return;
    }

    setErrors({});
    setIsSaving(true);
    try {
      let resolvedName = trimmedName;
      let resolvedRole = currentUser?.role || 'user';
      const lockedEmail = currentUser?.email || email.trim();

      if (currentUser?.email) {
        const updatedUser = await authApi.updateProfile({ displayName: trimmedName });
        resolvedName = updatedUser.displayName || trimmedName;
        resolvedRole = updatedUser.role || resolvedRole;
      }

      saveAiPreferences({ priority, defaultCategory }, lockedEmail);

      if (lockedEmail) {
        const initials =
          resolvedName
            .split(' ')
            .filter(Boolean)
            .map((n) => n[0])
            .join('')
            .slice(0, 2)
            .toUpperCase() || 'U';

        saveAuthUser({
          name: resolvedName,
          email: lockedEmail,
          phone: cleanPhone || undefined,
          avatarText: initials,
          role: resolvedRole,
        });
      }

      setName(resolvedName);
      setSaved(true);
      setTimeout(() => setSaved(false), 3000);
    } catch (err: any) {
      setErrors({
        general: err?.response?.data?.message || 'Không thể lưu hồ sơ lên máy chủ. Vui lòng thử lại.',
      });
    } finally {
      setIsSaving(false);
    }
  };

  const handleChangePassword = async (e: React.FormEvent) => {
    e.preventDefault();
    setPasswordFeedback(null);

    if (!currentPassword || !newPassword || !confirmNewPassword) {
      setPasswordFeedback({ type: 'error', text: 'Vui lòng điền đầy đủ thông tin mật khẩu.' });
      return;
    }
    if (newPassword.length < 8 || !/(?=.*[a-z])(?=.*[A-Z])(?=.*\d)/.test(newPassword)) {
      setPasswordFeedback({
        type: 'error',
        text: 'Mật khẩu mới phải từ 8 ký tự, gồm ít nhất 1 chữ hoa, 1 chữ thường và 1 chữ số.',
      });
      return;
    }
    if (newPassword !== confirmNewPassword) {
      setPasswordFeedback({ type: 'error', text: 'Mật khẩu mới và xác nhận không trùng khớp.' });
      return;
    }

    setChangingPassword(true);
    try {
      const res = await authApi.changePassword({ currentPassword, newPassword });
      setPasswordFeedback({ type: 'success', text: res.message || 'Đổi mật khẩu thành công!' });
      setCurrentPassword('');
      setNewPassword('');
      setConfirmNewPassword('');
      loadSessions();
    } catch (err: any) {
      setPasswordFeedback({
        type: 'error',
        text: err?.response?.data?.message || 'Không thể đổi mật khẩu. Vui lòng kiểm tra lại.',
      });
    } finally {
      setChangingPassword(false);
    }
  };

  return (
    <div className="max-w-3xl mx-auto space-y-6">
      {/* Header */}
      <div className="bg-warm-surface border-2 border-warm-text rounded-2xl p-5 sm:p-6 shadow-brutal flex flex-col sm:flex-row sm:items-center justify-between gap-4">
        <div>
          <div className="flex items-center gap-2">
            <span className="px-2.5 py-0.5 rounded-full bg-warm-secondary border border-warm-text text-warm-secondary-text text-xs font-black uppercase">
              Tùy biến cá nhân
            </span>
          </div>
          <h1 className="text-2xl sm:text-3xl font-black text-warm-text tracking-tight mt-1 flex items-center gap-2">
            <Settings className="w-7 h-7 text-warm-primary" />
            Cài Đặt Tài Khoản & Tùy Chọn AI
          </h1>
          <p className="text-xs sm:text-sm text-warm-muted font-medium mt-1">
            Quản lý thông tin hồ sơ và thiết lập gu mua sắm để trợ lý AI tư vấn sát với nhu cầu nhất.
          </p>
        </div>

        {saved && (
          <div className="flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-emerald-100 text-emerald-800 border border-emerald-300 font-black text-xs">
            <CheckCircle2 className="w-4 h-4" />
            <span>Đã lưu cài đặt!</span>
          </div>
        )}
      </div>

      <form onSubmit={handleSave} className="space-y-6">
        {/* Profile Card */}
        <div className="bg-warm-surface border-2 border-warm-text rounded-2xl p-5 sm:p-6 shadow-brutal space-y-4">
          <div className="flex items-center gap-2 pb-3 border-b-2 border-warm-border-subtle">
            <User className="w-4 h-4 text-warm-primary" />
            <h2 className="text-sm font-black text-warm-text uppercase tracking-wider">
              Thông Tin Hồ Sơ Người Dùng
            </h2>
          </div>

          <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
            <div>
              <label className="block text-xs font-black text-warm-text mb-1">
                Họ và tên <span className="text-rose-600">*</span>
              </label>
              <input
                type="text"
                value={name}
                onChange={(e) => {
                  setName(e.target.value);
                  if (errors.name) setErrors((prev) => ({ ...prev, name: undefined }));
                }}
                className={`w-full px-3 py-2 rounded-xl border-2 text-xs font-bold focus:outline-none ${
                  errors.name
                    ? 'border-rose-500 bg-rose-50 text-rose-900'
                    : 'border-warm-text bg-warm-bg text-warm-text'
                }`}
              />
              {errors.name && (
                <p className="text-[11px] text-rose-600 font-bold mt-1 flex items-center gap-1">
                  <AlertCircle className="w-3 h-3 shrink-0" />
                  <span>{errors.name}</span>
                </p>
              )}
            </div>

            <div>
              <label className="block text-xs font-black text-warm-text mb-1">
                Email <span className="text-[10px] font-bold text-warm-muted">(Đã xác thực)</span>
              </label>
              <input
                type="email"
                value={email}
                readOnly
                disabled
                className="w-full px-3 py-2 rounded-xl border-2 border-warm-text/40 bg-warm-subtle text-warm-muted text-xs font-bold cursor-not-allowed"
              />
            </div>

            <div>
              <label className="block text-xs font-black text-warm-text mb-1">Số điện thoại</label>
              <input
                type="tel"
                value={phone}
                onChange={(e) => {
                  setPhone(e.target.value);
                  if (errors.phone) setErrors((prev) => ({ ...prev, phone: undefined }));
                }}
                placeholder="0988 123 456"
                className={`w-full px-3 py-2 rounded-xl border-2 text-xs font-bold focus:outline-none ${
                  errors.phone
                    ? 'border-rose-500 bg-rose-50 text-rose-900'
                    : 'border-warm-text bg-warm-bg text-warm-text'
                }`}
              />
              {errors.phone && (
                <p className="text-[11px] text-rose-600 font-bold mt-1 flex items-center gap-1">
                  <AlertCircle className="w-3 h-3 shrink-0" />
                  <span>{errors.phone}</span>
                </p>
              )}
            </div>

            <div>
              <label className="block text-xs font-black text-warm-text mb-1">Cấp độ tài khoản</label>
              <div className="px-3 py-2 rounded-xl border-2 border-warm-text bg-warm-pastel-amber text-xs font-black text-warm-secondary-text">
                {currentUser?.role || 'Khách vãng lai (Chưa đăng nhập)'}
              </div>
            </div>
          </div>
        </div>

        {/* AI Shopping Preferences */}
        <div className="bg-warm-surface border-2 border-warm-text rounded-2xl p-5 sm:p-6 shadow-brutal space-y-4">
          <div className="flex items-center gap-2 pb-3 border-b-2 border-warm-border-subtle">
            <Sliders className="w-4 h-4 text-warm-primary" />
            <h2 className="text-sm font-black text-warm-text uppercase tracking-wider">
              Gu Mua Sắm & Thuật Toán Gợi Ý AI
            </h2>
          </div>

          <div className="space-y-4">
            <div>
              <label className="block text-xs font-black text-warm-text mb-1">
                Ngành hàng quan tâm thường xuyên
              </label>
              <select
                value={defaultCategory}
                onChange={(e) => setDefaultCategory(e.target.value)}
                className="w-full px-3 py-2 rounded-xl border-2 border-warm-text bg-warm-bg text-xs font-bold focus:outline-none"
              >
                {categories.length > 0 ? (
                  categories.map((cat) => (
                    <option key={cat.code} value={cat.code}>
                      {cat.name} ({cat.code})
                    </option>
                  ))
                ) : (
                  <>
                    <option value="laptop">Laptop (Máy tính xách tay &amp; Đồ họa)</option>
                    <option value="phone">Điện thoại (Smartphone &amp; Camera phone)</option>
                  </>
                )}
              </select>
            </div>

            <div>
              <label className="block text-xs font-black text-warm-text mb-2">
                Đặc tính bạn quan tâm hàng đầu khi mua hàng:
              </label>
              <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
                {(
                  [
                    { id: 'balanced', title: 'Cân bằng', desc: 'Hài hòa giữa giá cả, cấu hình và độ uy tín.' },
                    { id: 'price', title: 'Ưu tiên Giá tốt', desc: 'Luôn tìm sản phẩm có mức chiết khấu và giá rẻ nhất.' },
                    { id: 'specs', title: 'Cấu hình khủng', desc: 'Bắt buộc RAM lớn, chip mạnh, màn hình đẹp.' },
                  ] as const
                ).map((item) => (
                  <label
                    key={item.id}
                    onClick={() => setPriority(item.id)}
                    className={`p-3.5 rounded-xl border-2 border-warm-text cursor-pointer transition-all flex flex-col justify-between ${
                      priority === item.id
                        ? 'bg-warm-pastel-amber shadow-brutal-xs -translate-y-0.5'
                        : 'bg-warm-bg hover:bg-warm-secondary'
                    }`}
                  >
                    <div>
                      <div className="font-black text-xs text-warm-text">{item.title}</div>
                      <div className="text-[11px] text-warm-muted mt-1 leading-normal">
                        {item.desc}
                      </div>
                    </div>
                  </label>
                ))}
              </div>
            </div>
          </div>
        </div>

        {errors.general && (
          <div className="p-3 rounded-xl bg-rose-50 border-2 border-rose-500 text-rose-800 text-xs font-bold flex items-center gap-2">
            <AlertCircle className="w-4 h-4 shrink-0 text-rose-600" />
            <span>{errors.general}</span>
          </div>
        )}

        {/* Submit Button */}
        <div className="flex justify-end">
          <button
            type="submit"
            disabled={isSaving}
            className="px-6 py-2.5 rounded-xl bg-warm-primary hover:bg-warm-primary-hover text-warm-primary-text hover:text-white font-black text-xs sm:text-sm border-2 border-warm-text shadow-brutal flex items-center gap-2 cursor-pointer disabled:opacity-50"
          >
            <Save className="w-4 h-4" />
            <span>{isSaving ? 'Đang lưu...' : 'Lưu tất cả thay đổi'}</span>
          </button>
        </div>
      </form>

      {/* Change Password Card */}
      <div className="bg-warm-surface border-2 border-warm-text rounded-2xl p-5 sm:p-6 shadow-brutal space-y-4">
        <div className="flex items-center gap-2 pb-3 border-b-2 border-warm-border-subtle">
          <ShieldCheck className="w-4 h-4 text-warm-primary" />
          <h2 className="text-sm font-black text-warm-text uppercase tracking-wider">
            Đổi Mật Khẩu Bảo Mật
          </h2>
        </div>

        {passwordFeedback && (
          <div
            className={`p-3 rounded-xl border-2 text-xs font-bold flex items-center gap-2 ${
              passwordFeedback.type === 'success'
                ? 'bg-emerald-50 border-emerald-400 text-emerald-800'
                : 'bg-rose-50 border-rose-400 text-rose-700'
            }`}
          >
            {passwordFeedback.type === 'success' ? (
              <CheckCircle2 className="w-4 h-4 shrink-0" />
            ) : (
              <AlertCircle className="w-4 h-4 shrink-0" />
            )}
            <span>{passwordFeedback.text}</span>
          </div>
        )}

        <form onSubmit={handleChangePassword} className="grid grid-cols-1 sm:grid-cols-3 gap-4 items-end">
          <div>
            <label className="block text-xs font-black text-warm-text mb-1">Mật khẩu hiện tại</label>
            <input
              type="password"
              value={currentPassword}
              onChange={(e) => setCurrentPassword(e.target.value)}
              className="w-full px-3 py-2 rounded-xl border-2 border-warm-text bg-warm-bg text-xs font-bold focus:outline-none"
            />
          </div>
          <div>
            <label className="block text-xs font-black text-warm-text mb-1">Mật khẩu mới</label>
            <input
              type="password"
              value={newPassword}
              onChange={(e) => setNewPassword(e.target.value)}
              placeholder=">= 8 ký tự, Hoa/thường/số"
              className="w-full px-3 py-2 rounded-xl border-2 border-warm-text bg-warm-bg text-xs font-bold focus:outline-none"
            />
          </div>
          <div>
            <label className="block text-xs font-black text-warm-text mb-1">Xác nhận mật khẩu mới</label>
            <input
              type="password"
              value={confirmNewPassword}
              onChange={(e) => setConfirmNewPassword(e.target.value)}
              className="w-full px-3 py-2 rounded-xl border-2 border-warm-text bg-warm-bg text-xs font-bold focus:outline-none"
            />
          </div>
          <div className="sm:col-span-3 flex justify-end">
            <button
              type="submit"
              disabled={changingPassword}
              className="px-5 py-2 rounded-xl bg-warm-bg hover:bg-warm-secondary text-warm-text font-black text-xs border-2 border-warm-text shadow-brutal-xs cursor-pointer disabled:opacity-50"
            >
              {changingPassword ? 'Đang cập nhật...' : 'Cập nhật mật khẩu'}
            </button>
          </div>
        </form>
      </div>

      {/* Security & Active Sessions Card */}
      <div className="bg-warm-surface border-2 border-warm-text rounded-2xl p-5 sm:p-6 shadow-brutal space-y-4">
        <div className="flex flex-col sm:flex-row sm:items-center justify-between pb-3 border-b-2 border-warm-border-subtle gap-3">
          <div className="flex items-center gap-2.5">
            <div className="w-9 h-9 rounded-xl bg-emerald-100 border-2 border-warm-text flex items-center justify-center text-emerald-800 shadow-brutal-xs">
              <ShieldCheck className="w-5 h-5" />
            </div>
            <div>
              <h2 className="text-sm font-black text-warm-text uppercase tracking-wider">
                Bảo Mật & Quản Lý Phiên Đăng Nhập
              </h2>
              <p className="text-xs text-warm-muted font-medium">
                Kiểm soát các thiết bị và trình duyệt đang duy trì kết nối tới tài khoản của bạn.
              </p>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-2 shrink-0">
            <button
              type="button"
              onClick={loadSessions}
              disabled={isLoadingSessions}
              className="px-3 py-1.5 rounded-xl bg-warm-bg hover:bg-warm-secondary border-2 border-warm-text text-warm-text font-black text-xs shadow-brutal-xs flex items-center gap-1.5 whitespace-nowrap cursor-pointer disabled:opacity-50"
              title="Làm mới danh sách phiên"
            >
              <RefreshCw className={`w-3.5 h-3.5 ${isLoadingSessions ? 'animate-spin' : ''}`} />
              <span>Làm mới</span>
            </button>

            {sessions.filter((s) => !s.isCurrent).length > 0 && (
              <button
                type="button"
                onClick={handleRevokeOtherSessions}
                className="px-3 py-1.5 rounded-xl bg-rose-50 hover:bg-rose-100 text-rose-700 border-2 border-rose-400 font-black text-xs shadow-brutal-xs flex items-center gap-1.5 whitespace-nowrap cursor-pointer"
              >
                <LogOut className="w-3.5 h-3.5" />
                <span>Đăng xuất thiết bị khác</span>
              </button>
            )}
          </div>
        </div>

        {sessionMessage && (
          <div className="p-3 rounded-xl bg-emerald-50 border-2 border-emerald-400 text-emerald-800 text-xs font-bold flex items-center gap-2">
            <CheckCircle2 className="w-4 h-4 shrink-0 text-emerald-600" />
            <span>{sessionMessage}</span>
          </div>
        )}

        <div className="space-y-2.5">
          {sessions.length === 0 ? (
            <div className="py-6 text-center text-xs text-warm-muted font-bold">
              {isLoadingSessions ? 'Đang tải danh sách thiết bị...' : 'Chưa có thông tin phiên làm việc nào.'}
            </div>
          ) : (
            sessions.map((sess) => {
              const isPhone = sess.deviceInfo.toLowerCase().includes('phone') || sess.deviceInfo.toLowerCase().includes('android');
              return (
                <div
                  key={sess.id}
                  className={`p-3.5 rounded-xl border-2 border-warm-text flex flex-col sm:flex-row sm:items-center justify-between gap-3 transition-all ${
                    sess.isCurrent ? 'bg-amber-50/80 shadow-brutal-xs' : 'bg-warm-bg'
                  }`}
                >
                  <div className="flex items-center gap-3">
                    <div className="w-8 h-8 rounded-lg bg-warm-surface border border-warm-text flex items-center justify-center shrink-0">
                      {isPhone ? (
                        <Smartphone className="w-4 h-4 text-warm-text" />
                      ) : (
                        <Laptop className="w-4 h-4 text-warm-text" />
                      )}
                    </div>
                    <div>
                      <div className="flex items-center gap-2">
                        <span className="text-xs font-black text-warm-text">{sess.deviceInfo}</span>
                        {sess.isCurrent && (
                          <span className="px-2 py-0.5 rounded-full bg-emerald-100 text-emerald-800 border border-emerald-400 text-[10px] font-black uppercase">
                            Thiết bị này
                          </span>
                        )}
                      </div>
                      <div className="flex items-center gap-3 text-[11px] text-warm-muted font-medium mt-0.5">
                        <span className="flex items-center gap-1">
                          <Globe className="w-3 h-3 text-warm-muted" />
                          IP: {sess.ipAddress}
                        </span>
                        <span>•</span>
                        <span>Hoạt động: {formatVnDateTime(sess.lastActiveAt)}</span>
                      </div>
                    </div>
                  </div>

                  {!sess.isCurrent && (
                    <button
                      type="button"
                      onClick={() => handleRevokeSession(sess.id)}
                      className="px-2.5 py-1.5 rounded-lg bg-rose-50 hover:bg-rose-100 text-rose-700 border border-rose-300 font-bold text-xs flex items-center gap-1 self-end sm:self-center cursor-pointer transition-colors"
                      title="Hủy phiên làm việc này"
                    >
                      <Trash2 className="w-3.5 h-3.5" />
                      <span>Thu hồi</span>
                    </button>
                  )}
                </div>
              );
            })
          )}
        </div>
      </div>
    </div>
  );
};

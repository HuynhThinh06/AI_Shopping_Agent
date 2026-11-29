/**
 * Kiểm tra an toàn URL ngoài nhằm ngăn chặn XSS qua URI scheme (javascript:, data:, vbscript:...).
 */
export function getSafeExternalUrl(url?: string | null): string | null {
  if (!url || typeof url !== 'string') return null;
  const trimmed = url.trim();
  if (!trimmed) return null;
  try {
    const parsed = new URL(trimmed);
    if (parsed.protocol === 'http:' || parsed.protocol === 'https:') {
      return parsed.href;
    }
    return null;
  } catch {
    return null;
  }
}

/**
 * Kiểm tra đường dẫn redirect nội bộ an toàn (chống Open Redirect).
 * Chỉ chấp nhận đường dẫn tương đối bắt đầu bằng một dấu '/', không bắt đầu bằng '//', không chứa '\' hoặc protocol.
 */
export function getSafeRedirectPath(raw?: string | null, fallback = '/'): string {
  if (!raw || typeof raw !== 'string') return fallback;
  const trimmed = raw.trim();
  if (
    !trimmed.startsWith('/') ||
    trimmed.startsWith('//') ||
    trimmed.includes('\\') ||
    /^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(trimmed)
  ) {
    return fallback;
  }
  return trimmed;
}

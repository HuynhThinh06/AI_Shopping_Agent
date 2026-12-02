const VN_TIMEZONE = 'Asia/Ho_Chi_Minh';

function parseBackendTimestamp(input: string | Date): Date | null {
  if (input instanceof Date) {
    return Number.isNaN(input.getTime()) ? null : input;
  }
  const trimmed = String(input).trim();
  if (!trimmed) return null;

  // Backend Java LocalDateTime không gắn offset -> ưu tiên hiểu theo giờ Việt Nam (+07:00) nếu không có Z / ±HH:MM
  const hasExplicitZone = /([Zz]|[+-]\d{2}:?\d{2})$/.test(trimmed);
  const normalized = !hasExplicitZone && /^\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}/.test(trimmed)
    ? `${trimmed.replace(' ', 'T')}+07:00`
    : trimmed;

  const parsed = new Date(normalized);
  if (!Number.isNaN(parsed.getTime())) {
    return parsed;
  }
  const fallback = new Date(trimmed);
  return Number.isNaN(fallback.getTime()) ? null : fallback;
}

export function formatVnDateTime(
  input?: string | Date | null,
  options?: { dateOnly?: boolean; includeSeconds?: boolean; shortDateTime?: boolean }
): string {
  if (!input) return '—';
  const d = parseBackendTimestamp(input);
  if (!d) return String(input);

  if (options?.dateOnly) {
    return d.toLocaleDateString('vi-VN', {
      timeZone: VN_TIMEZONE,
      day: '2-digit',
      month: '2-digit',
      year: 'numeric',
    });
  }

  if (options?.shortDateTime) {
    return d.toLocaleString('vi-VN', {
      timeZone: VN_TIMEZONE,
      day: '2-digit',
      month: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
    });
  }

  return d.toLocaleString('vi-VN', {
    timeZone: VN_TIMEZONE,
    day: '2-digit',
    month: '2-digit',
    year: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    ...(options?.includeSeconds ? { second: '2-digit' } : {}),
  });
}

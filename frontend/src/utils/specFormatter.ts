const SPEC_LABELS: Record<string, string> = {
  cpu: 'Vi xử lý (CPU)',
  chipset: 'Chipset',
  gpu: 'Card đồ họa (GPU)',
  vga: 'Card đồ họa (VGA)',
  ram: 'RAM',
  ram_type: 'Loại RAM',
  bus_ram: 'Bus RAM',
  storage: 'Lưu trữ',
  storage_upgrade: 'Nâng cấp ổ cứng',
  battery: 'Pin',
  charging: 'Sạc nhanh',
  charger: 'Bộ sạc',
  camera: 'Camera sau',
  rear_camera: 'Camera sau',
  front_camera: 'Camera trước',
  screen_size: 'Màn hình',
  resolution: 'Độ phân giải',
  refresh_rate: 'Tần số quét',
  panel: 'Tấm nền',
  color_gamut: 'Độ phủ màu',
  weight: 'Trọng lượng',
  os: 'Hệ điều hành',
  sim: 'SIM',
  network: 'Kết nối mạng',
  ports: 'Cổng kết nối',
  material: 'Chất liệu',
  water_resistance: 'Kháng nước / bụi',
  bluetooth: 'Bluetooth',
  wifi: 'Wi-Fi',
  cpu_cores: 'Số nhân / luồng',
  cpu_speed: 'Xung nhịp CPU',
  dimensions: 'Kích thước',
  release_year: 'Năm ra mắt',
};

export function formatSpecLabel(key: string): string {
  const clean = (key || '').trim().toLowerCase();
  if (SPEC_LABELS[clean]) return SPEC_LABELS[clean];
  return clean
    .replace(/_/g, ' ')
    .replace(/\b\w/g, (l) => l.toUpperCase());
}

export function formatSpecValue(key: string, value: unknown, categoryCode?: string): string {
  if (value === null || value === undefined || value === '') return '—';
  const raw = typeof value === 'object' ? JSON.stringify(value) : String(value).trim();
  if (!raw) return '—';

  const cleanKey = (key || '').trim().toLowerCase();
  const isPhone = (categoryCode || '').toLowerCase().includes('phone');
  const rawUpper = raw.toUpperCase();

  switch (cleanKey) {
    case 'ram':
      return rawUpper.includes('GB') || rawUpper.includes('TB') ? raw : `${raw} GB`;
    case 'storage':
      return rawUpper.includes('GB') || rawUpper.includes('TB') ? raw : `${raw} GB`;
    case 'bus_ram':
      return rawUpper.includes('MHZ') ? raw : `${raw} MHz`;
    case 'battery':
      if (rawUpper.includes('MAH') || rawUpper.includes('WH') || rawUpper.includes('CELL')) {
        return raw;
      }
      return isPhone ? `${raw} mAh` : `${raw} Wh`;
    case 'charging':
      return rawUpper.includes('W') ? raw : `${raw}W`;
    case 'camera':
    case 'rear_camera':
    case 'front_camera':
      return rawUpper.includes('MP') ? raw : `${raw} MP`;
    case 'screen_size':
      return raw.toLowerCase().includes('inch') || raw.includes('"') ? raw : `${raw} inch`;
    case 'refresh_rate':
      return rawUpper.includes('HZ') ? raw : `${raw} Hz`;
    case 'weight': {
      const lower = raw.toLowerCase();
      if (lower.includes('kg') || /(^|\d)\s*g$/.test(lower)) return raw;
      return isPhone ? `${raw} g` : `${raw} kg`;
    }
    default:
      return raw;
  }
}

export function formatCategoryLabel(code?: string | null): string {
  if (!code) return 'Sản phẩm';
  const lower = code.trim().toLowerCase();
  if (lower.includes('phone') || lower.includes('thoai')) return 'Điện thoại';
  if (lower.includes('laptop') || lower.includes('macbook')) return 'Laptop';
  return code;
}

export function formatRatingDisplay(
  avgRating?: number | null,
  reviewCount?: number | null
): { hasRating: boolean; text: string } {
  if (!reviewCount || reviewCount <= 0 || avgRating == null || Number.isNaN(Number(avgRating))) {
    return { hasRating: false, text: 'Chưa có' };
  }
  return { hasRating: true, text: Number(avgRating).toFixed(1) };
}

const TARGET_LABELS: Record<string, string> = {
  developer: 'Lập trình viên / IT',
  it: 'Công nghệ thông tin',
  student: 'Học sinh / Sinh viên',
  office: 'Văn phòng',
  gamer: 'Chơi game',
  gaming: 'Chơi game',
  designer: 'Thiết kế & Đồ họa',
  creator: 'Sáng tạo nội dung',
  business: 'Doanh nhân / Di chuyển',
  entertainment: 'Xem phim & Giải trí',
  social: 'Lướt mạng xã hội',
  heavy_user: 'Sử dụng nhiều / Cường độ cao',
  light_user: 'Sử dụng ít / Cơ bản',
  photography: 'Chụp ảnh & Quay phim',
  camera: 'Chụp ảnh & Quay phim',
  battery: 'Pin bền bỉ',
  elderly: 'Người lớn tuổi',
  senior: 'Người lớn tuổi',
  basic: 'Nghe gọi cơ bản / Cục gạch',
  daily: 'Sử dụng hàng ngày',
  general: 'Phổ thông / Đa dụng',
};

export function formatTargetLabel(target?: string | null): string {
  if (!target) return '';
  const clean = target.trim().toLowerCase();
  if (TARGET_LABELS[clean]) return TARGET_LABELS[clean];
  return target.trim();
}

import React, { useState, useEffect, useMemo, useRef } from 'react';
import { useSearchParams, Link } from 'react-router-dom';
import { apiClient } from '../api/client';
import type { ProductDetailDTO } from '../types/product';
import type { SummaryDTO } from '../types/review';
import {
  getCompareBuckets,
  saveCompareBuckets,
  detectProductCategory,
  setCompareCategoryIds,
  toggleCompareId,
  clearCompare,
  getAuthUser,
  type AuthUser,
  type CompareCategory,
  type CompareBuckets,
} from '../utils/storage';
import {
  formatSpecLabel,
  formatSpecValue,
  formatRatingDisplay,
} from '../utils/specFormatter';
import {
  Scale,
  Trash2,
  Star,
  ExternalLink,
  CheckCircle2,
  XCircle,
  Sparkles,
  Trophy,
  Target,
  ArrowRight,
  SlidersHorizontal,
  AlertTriangle,
  Lightbulb,
  Laptop,
  Smartphone,
  Layers,
  Check,
  LogIn,
} from 'lucide-react';

interface CompareItem {
  product: ProductDetailDTO;
  summary: SummaryDTO | undefined;
}

interface ProductRecommendation {
  productId: number;
  productName: string;
  badge: string;
  badgeColor: string;
  idealFor: string;
  highlights: string[];
}

interface ComparisonVerdict {
  winnerId: number;
  winnerName: string;
  winnerReason: string;
  tradeOffSummary: string;
  intentLabel: string;
  recommendations: ProductRecommendation[];
}

interface IntentOption {
  id: string;
  label: string;
  icon: string;
  description: string;
}

const LAPTOP_INTENTS: IntentOption[] = [
  {
    id: 'all',
    label: 'Cân bằng Đa dụng',
    icon: '⚖️',
    description: 'Đánh giá tổng hòa giữa P/P, chất lượng hoàn thiện và độ hài lòng của cộng đồng.',
  },
  {
    id: 'developer_it',
    label: 'Lập trình & Kỹ thuật IT',
    icon: '💻',
    description: 'Ưu tiên tối đa RAM (≥ 16GB), CPU đa luồng mạnh và SSD rộng để chạy Docker, IDE, máy ảo.',
  },
  {
    id: 'student_office',
    label: 'Học tập & Văn phòng',
    icon: '🎓',
    description: 'Ưu tiên tối ưu chi phí (giá mềm), gọn nhẹ, đáp ứng mượt Word, Excel, lướt web và pin bền.',
  },
  {
    id: 'designer_creator',
    label: 'Đồ họa & Sáng tạo',
    icon: '🎨',
    description: 'Ưu tiên màn hình chuẩn màu (OLED, 100% sRGB, độ phân giải cao) và GPU xử lý đồ họa.',
  },
  {
    id: 'business_mobility',
    label: 'Mỏng nhẹ Di động',
    icon: '✈️',
    description: 'Ưu tiên trọng lượng siêu nhẹ (≤ 1.4kg), thiết kế sang trọng và thời lượng pin làm việc cả ngày.',
  },
];

const PHONE_INTENTS: IntentOption[] = [
  {
    id: 'all',
    label: 'Cân bằng Đa dụng',
    icon: '⚖️',
    description: 'Đánh giá tổng hòa các tiêu chí camera, hiệu năng, pin và mức giá.',
  },
  {
    id: 'camera_photo',
    label: 'Chụp ảnh & Quay video',
    icon: '📸',
    description: 'Ưu tiên cụm camera độ phân giải cao, chống rung OIS, chụp đêm và quay phim 4K sắc nét.',
  },
  {
    id: 'gaming_perf',
    label: 'Gaming & Hiệu năng cao',
    icon: '🎮',
    description: 'Ưu tiên vi xử lý đồ họa mạnh, màn hình tần số quét 120Hz/144Hz mượt mà và tản nhiệt tốt.',
  },
  {
    id: 'battery_durability',
    label: 'Pin trâu & Bền bỉ',
    icon: '🔋',
    description: 'Ưu tiên dung lượng pin lớn (≥ 5000mAh), sạc nhanh và độ bền kháng nước kháng bụi.',
  },
  {
    id: 'budget_daily',
    label: 'Phổ thông Tiết kiệm',
    icon: '💰',
    description: 'Ưu tiên giá thành hợp lý nhất cho tác vụ nghe gọi, nhắn tin, mạng xã hội hàng ngày.',
  },
];

export const ComparePage: React.FC = () => {
  const [searchParams, setSearchParams] = useSearchParams();
  const [user, setUser] = useState<AuthUser | null>(() => getAuthUser());
  const [buckets, setBuckets] = useState(() => getCompareBuckets());

  // Tự động phát hiện tab ban đầu từ URL hoặc dựa trên khoang có sản phẩm
  const initialCategory = useMemo(() => {
    const paramCat = searchParams.get('category')?.toLowerCase().trim();
    if (paramCat) return paramCat;
    const b = getCompareBuckets();
    if (b.laptop.length > 0) return 'laptop';
    if (b.phone.length > 0) return 'phone';
    const otherBucket = Object.keys(b).find((k) => Array.isArray(b[k]) && b[k].length > 0);
    return otherBucket || 'laptop';
  }, []);

  const [activeCategory, setActiveCategory] = useState<string>(initialCategory);
  const urlCategoryParam = searchParams.get('category')?.toLowerCase().trim() || '';
  const prevUrlCategoryRef = useRef(urlCategoryParam);

  useEffect(() => {
    if (urlCategoryParam !== prevUrlCategoryRef.current) {
      prevUrlCategoryRef.current = urlCategoryParam;
      if (urlCategoryParam && urlCategoryParam !== activeCategory) {
        setActiveCategory(urlCategoryParam);
      }
    }
  }, [urlCategoryParam, activeCategory]);

  const [items, setItems] = useState<CompareItem[]>([]);
  const [loading, setLoading] = useState<boolean>(true);
  const [showOnlyDifferences, setShowOnlyDifferences] = useState<boolean>(false);
  const [selectedIntent, setSelectedIntent] = useState<string>('all');

  useEffect(() => {
    setSelectedIntent('all');
  }, [activeCategory]);
  const loadSeqRef = useRef(0);
  const ignoreNextCompareEventRef = useRef(false);

  const loadComparedProducts = async () => {
    const seq = ++loadSeqRef.current;
    const currentUser = getAuthUser();
    if (!currentUser) {
      setItems([]);
      setLoading(false);
      return;
    }

    const currentBuckets = getCompareBuckets();
    setBuckets(currentBuckets);

    const idsParam = searchParams.get('ids');
    let ids: number[] = [];

    if (idsParam) {
      ids = idsParam.split(',').map((x) => parseInt(x.trim(), 10)).filter(Boolean);
    } else {
      // Tải tất cả các ID từ tất cả khoang để tự động phân loại đúng danh mục (Self-Healing)
      ids = Array.from(new Set(Object.values(currentBuckets).flat()));
    }

    if (ids.length === 0) {
      setItems([]);
      setLoading(false);
      return;
    }

    setLoading(true);
    try {
      // 1. Batch fetch products (1 SQL query duy nhất)
      const pRes = await apiClient.get<ProductDetailDTO[]>('/products/by-ids', {
        params: { ids: ids.join(',') },
      });
      if (seq !== loadSeqRef.current) return;
      const prodList = pRes.data || [];

      // 2. Tự động kiểm tra và sắp xếp lại sản phẩm vào đúng bucket thực tế (Self-Healing)
      if (!idsParam) {
        const correctBuckets: CompareBuckets = { laptop: [], phone: [] };
        prodList.forEach((p) => {
          const trueCat = detectProductCategory(p.categoryCode, p.name, p.specs);
          if (!Array.isArray(correctBuckets[trueCat])) {
            correctBuckets[trueCat] = [];
          }
          if (correctBuckets[trueCat].length < 3 && !correctBuckets[trueCat].includes(p.id)) {
            correctBuckets[trueCat].push(p.id);
          }
        });

        const allKeys = Array.from(new Set([...Object.keys(currentBuckets), ...Object.keys(correctBuckets)]));
        const isMismatched = allKeys.some((k) => {
          const cur = currentBuckets[k] || [];
          const cor = correctBuckets[k] || [];
          return cur.length !== cor.length || cur.some((id) => !cor.includes(id));
        });

        if (isMismatched) {
          saveCompareBuckets(correctBuckets);
          setBuckets(correctBuckets);
        }
      }

      // 3. Fetch AI summaries song song
      const validItems: CompareItem[] = await Promise.all(
        prodList.map(async (prod) => {
          let sData: SummaryDTO | undefined;
          try {
            const sRes = await apiClient.get<SummaryDTO>(`/products/${prod.id}/summary`);
            sData = sRes.data;
          } catch {
            // Ignore summary failure
          }
          return { product: prod, summary: sData };
        })
      );

      if (seq !== loadSeqRef.current) return;
      setItems(validItems);

      // Nếu truyền idsParam qua URL, cập nhật activeCategory đồng bộ
      if (idsParam && validItems.length > 0) {
        const firstCat = detectProductCategory(
          validItems[0].product.categoryCode,
          validItems[0].product.name,
          validItems[0].product.specs
        );
        setActiveCategory(firstCat);
      }
    } catch (err) {
      if (seq === loadSeqRef.current) {
        console.error('Failed to load compare items:', err);
      }
    } finally {
      if (seq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  };

  useEffect(() => {
    loadComparedProducts();
  }, [searchParams, activeCategory]);

  useEffect(() => {
    const handleUpdate = () => {
      setUser(getAuthUser());
      if (ignoreNextCompareEventRef.current) {
        ignoreNextCompareEventRef.current = false;
        setBuckets(getCompareBuckets());
        return;
      }
      const b = getCompareBuckets();
      setBuckets(b);
      loadComparedProducts();
    };
    window.addEventListener('auth-updated', handleUpdate);
    window.addEventListener('compare-updated', handleUpdate);
    return () => {
      window.removeEventListener('auth-updated', handleUpdate);
      window.removeEventListener('compare-updated', handleUpdate);
    };
  }, [activeCategory, searchParams]);

  // Phát hiện danh mục chéo nếu có URL params can thiệp
  const distinctCategories = useMemo(() => {
    const cats = new Set(
      items.map((x) =>
        detectProductCategory(x.product.categoryCode, x.product.name, x.product.specs)
      )
    );
    return Array.from(cats);
  }, [items]);

  const hasCategoryConflict = searchParams.get('ids') ? distinctCategories.length > 1 : false;

  // Lọc sản phẩm TUYỆT ĐỐI theo danh mục đang chọn để không bao giờ bị lẫn lộn giữa Laptop và Điện thoại
  const activeItems = useMemo(() => {
    return items.filter(
      (x) =>
        detectProductCategory(x.product.categoryCode, x.product.name, x.product.specs) ===
        activeCategory
    );
  }, [items, activeCategory]);

  const handleRemove = (id: number) => {
    loadSeqRef.current += 1;
    ignoreNextCompareEventRef.current = true;
    toggleCompareId(id, activeCategory);
    const remaining = items.filter((x) => x.product.id !== id);
    setItems(remaining);
    setBuckets(getCompareBuckets());
    if (searchParams.get('ids')) {
      if (remaining.length > 0) {
        setSearchParams({ ids: remaining.map((x) => x.product.id).join(','), category: activeCategory }, { replace: true });
      } else {
        setSearchParams({ category: activeCategory }, { replace: true });
      }
    }
  };

  const handleClearCategory = () => {
    loadSeqRef.current += 1;
    ignoreNextCompareEventRef.current = true;
    clearCompare(activeCategory as CompareCategory);
    setItems([]);
    setBuckets(getCompareBuckets());
    setLoading(false);
    setSearchParams({ category: activeCategory }, { replace: true });
  };

  const handleClearAll = () => {
    loadSeqRef.current += 1;
    ignoreNextCompareEventRef.current = true;
    clearCompare('all');
    setItems([]);
    setBuckets({ laptop: [], phone: [] });
    setLoading(false);
    setSearchParams({}, { replace: true });
  };

  const handleKeepOnlyCategory = (catToKeep: string) => {
    const keepList = items.filter(
      (x) => (x.product.categoryCode || 'laptop').toLowerCase() === catToKeep.toLowerCase()
    );
    setItems(keepList);
    setActiveCategory(catToKeep);
    setSearchParams({ ids: keepList.map((x) => x.product.id).join(','), category: catToKeep });
    setCompareCategoryIds(catToKeep, keepList.map((x) => x.product.id));
  };

  const handleAddSample = (ids: number[], cat: string) => {
    setCompareCategoryIds(cat, ids);
    setActiveCategory(cat);
    setSearchParams({ category: cat });
  };

  const formatPrice = (price: number) => {
    return new Intl.NumberFormat('vi-VN', { style: 'currency', currency: 'VND' }).format(price);
  };

  const parseFirstNumber = (raw: unknown): number => {
    if (raw === null || raw === undefined) return 0;
    const match = String(raw).replace(',', '.').match(/(\d+(?:\.\d+)?)/);
    return match ? parseFloat(match[1]) : 0;
  };

  const parseStorageGb = (raw: unknown): number => {
    if (!raw) return 0;
    const text = String(raw).toLowerCase();
    const tbMatch = text.match(/(\d+(?:\.\d+)?)\s*tb/);
    if (tbMatch) return parseFloat(tbMatch[1]) * 1024;
    const gbMatch = text.match(/(\d+(?:\.\d+)?)\s*gb/);
    if (gbMatch) return parseFloat(gbMatch[1]);
    const n = parseFirstNumber(text);
    return n > 0 && n <= 8 ? n * 1024 : n;
  };

  const parseWeightKg = (raw: unknown): number => {
    if (!raw) return 99;
    const text = String(raw).toLowerCase();
    const kgMatch = text.match(/(\d+(?:\.\d+)?)\s*kg/);
    if (kgMatch) return parseFloat(kgMatch[1]);
    const gMatch = text.match(/(\d+(?:\.\d+)?)\s*g/);
    if (gMatch) return parseFloat(gMatch[1]) / 1000;
    const n = parseFirstNumber(text);
    if (n <= 0) return 99;
    return n > 10 ? n / 1000 : n;
  };

  const getChipTierScore = (specs: Record<string, any>, nameStr: string): number => {
    const cpuText = `${specs.cpu || specs.chipset || ''} ${nameStr}`.toLowerCase();
    if (/(apple\s*(a18\s*pro|m4\s*(pro|max|ultra)|m3\s*(pro|max|ultra))|snapdragon\s*8\s*(elite|gen\s*[34])|dimensity\s*9[34]\d\d|core\s*(ultra\s*9|i9)|ryzen\s*9)/.test(cpuText)) {
      return 36;
    }
    if (/(apple\s*(a18|a17\s*pro|m4|m3|m2)|snapdragon\s*8\s*(gen\s*[12]|s)|dimensity\s*9[0-2]\d\d|tensor\s*g[34]|core\s*(ultra\s*7|i7)|ryzen\s*7)/.test(cpuText)) {
      return 28;
    }
    if (/(apple\s*(a16|a15|m1)|snapdragon\s*7\s*(gen|\+)|dimensity\s*8\d{3}|exynos\s*1[45]\d\d|core\s*(ultra\s*5|i5)|ryzen\s*5)/.test(cpuText)) {
      return 18;
    }
    if (/(snapdragon\s*[46]\d\d|helio\s*g\d+|dimensity\s*[67]\d{3}|core\s*i3|ryzen\s*3|celeron|pentium)/.test(cpuText)) {
      return 8;
    }
    return 12;
  };

  // Collect unique spec keys for active items
  const allSpecKeys = useMemo(() => {
    return Array.from(
      new Set(activeItems.flatMap((item) => Object.keys(item.product.specs || {})))
    );
  }, [activeItems]);

  const isSpecDifferent = (key: string) => {
    if (activeItems.length <= 1) return false;
    const firstVal = formatSpecValue(key, activeItems[0]?.product.specs?.[key], activeCategory)
      .trim()
      .toLowerCase();
    return activeItems.some(
      (item) =>
        formatSpecValue(key, item.product.specs?.[key], activeCategory).trim().toLowerCase() !==
        firstVal
    );
  };

  const visibleSpecKeys = useMemo(() => {
    if (!showOnlyDifferences) return allSpecKeys;
    return allSpecKeys.filter(isSpecDifferent);
  }, [allSpecKeys, showOnlyDifferences, activeItems, activeCategory]);

  const minPrice = useMemo(() => {
    if (activeItems.length === 0) return 0;
    return Math.min(...activeItems.map((x) => x.product.price));
  }, [activeItems]);

  const maxRating = useMemo(() => {
    if (activeItems.length === 0) return 0;
    return Math.max(...activeItems.map((x) => x.product.avgRating || 0));
  }, [activeItems]);

  const dynamicBucketKeys = useMemo(() => {
    const keys = new Set<string>(['laptop', 'phone']);
    Object.entries(buckets).forEach(([k, val]) => {
      if (Array.isArray(val) && val.length > 0) keys.add(k);
    });
    if (activeCategory) keys.add(activeCategory);
    return Array.from(keys);
  }, [buckets, activeCategory]);

  const totalComparedAcrossBuckets = useMemo(
    () => Object.values(buckets).reduce((sum, list) => sum + (Array.isArray(list) ? list.length : 0), 0),
    [buckets]
  );

  // Current intent options based on category
  const currentIntentOptions = activeCategory === 'phone' ? PHONE_INTENTS : LAPTOP_INTENTS;
  const effectiveIntent = currentIntentOptions.some((i) => i.id === selectedIntent) ? selectedIntent : 'all';
  const currentIntentObj =
    currentIntentOptions.find((i) => i.id === effectiveIntent) || currentIntentOptions[0];

  // AI Context-Aware Verdict & Synthesis Generator
  const verdict = useMemo<ComparisonVerdict | null>(() => {
    if (activeItems.length < 2) return null;

    const scores = activeItems.map((item) => {
      const p = item.product;
      const specs = p.specs || {};
      const specsStr = JSON.stringify(specs).toLowerCase();
      const nameStr = p.name.toLowerCase();

      let score = 50;

      const priceRatio = minPrice / (p.price || 1);
      const hasReviews = (p.reviewCount || 0) > 0 && p.avgRating != null;
      const effectiveRating = hasReviews ? Number(p.avgRating) : 3.8;
      const ramGb =
        parseFirstNumber(specs.ram) ||
        (nameStr.includes('32gb') ? 32 : nameStr.includes('16gb') ? 16 : nameStr.includes('12gb') ? 12 : nameStr.includes('8gb') ? 8 : 0);
      const storageGb = parseStorageGb(specs.storage || specs.ssd || specs.rom);
      const batteryVal = parseFirstNumber(specs.battery || specs.pin);
      const chargingW = parseFirstNumber(specs.charging || specs.fast_charging);
      const screenHz = parseFirstNumber(specs.refresh_rate || specs.screen || specs.display);
      const weightKg = parseWeightKg(specs.weight);
      const chipScore = getChipTierScore(specs, nameStr);
      const cameraStr = `${specs.rear_camera || ''} ${specs.camera || ''}`.toLowerCase();
      const cameraMp = parseFirstNumber(specs.rear_camera || specs.camera);

      // Context-aware scoring weights based on user intent
      if (effectiveIntent === 'developer_it') {
        if (ramGb >= 32) score += 35;
        else if (ramGb >= 16) score += 25;
        else if (ramGb > 0 && ramGb <= 8) score -= 12;

        score += chipScore * 0.75;
        if (storageGb >= 1000) score += 15;
        else if (storageGb >= 512) score += 10;

        score += priceRatio * 10;
        score += (effectiveRating / 5) * 10;
      } else if (effectiveIntent === 'student_office' || effectiveIntent === 'budget_daily') {
        score += priceRatio * 42;
        score += (effectiveRating / 5) * 16;
        if (weightKg <= 1.5 || (activeCategory === 'phone' && weightKg <= 0.21)) score += 12;
        if (storageGb >= 512) score += 10;
        else if (storageGb >= 256) score += 6;
        score += chipScore * 0.25;
      } else if (effectiveIntent === 'designer_creator') {
        if (/oled|amoled|retina|ltpo|mini-led/.test(specsStr)) score += 28;
        if (/100%\s*srgb|dci-p3|pantone|oled/.test(specsStr)) score += 16;
        if (/rtx|gtx|geforce|radeon|apple\s*m[234]\s*(pro|max)?/.test(specsStr + ' ' + nameStr)) score += 24;
        if (ramGb >= 16) score += 15;

        score += priceRatio * 10;
        score += (effectiveRating / 5) * 10;
      } else if (effectiveIntent === 'business_mobility') {
        if (weightKg <= 1.3) score += 32;
        else if (weightKg <= 1.5) score += 20;
        if (batteryVal >= 55) score += 15;
        if (/apple|lenovo|hp|lg|asus/.test(p.brand.toLowerCase())) score += 8;

        score += chipScore * 0.35;
        score += priceRatio * 15;
        score += (effectiveRating / 5) * 12;
      } else if (effectiveIntent === 'camera_photo') {
        if (cameraMp >= 200) score += 22;
        else if (cameraMp >= 48) score += 16;
        else if (cameraMp >= 12) score += 10;

        if (/ois|chống rung|tele|periscope|zeiss|leica|pro|ultra/.test(cameraStr + ' ' + nameStr)) score += 18;
        if (/4k|8k|dolby|prores|log/.test(cameraStr + ' ' + specsStr)) score += 10;
        score += chipScore * 0.65;
        score += priceRatio * 10;
        score += (effectiveRating / 5) * 14;
      } else if (effectiveIntent === 'gaming_perf') {
        if (screenHz >= 144) score += 22;
        else if (screenHz >= 120) score += 16;
        score += chipScore * 0.95;
        if (ramGb >= 12) score += 15;
        else if (ramGb >= 8) score += 8;
        score += priceRatio * 12;
        score += (effectiveRating / 5) * 10;
      } else if (effectiveIntent === 'battery_durability') {
        if (batteryVal >= 6000) score += 30;
        else if (batteryVal >= 5000) score += 24;
        else if (batteryVal >= 4500) score += 18;
        else if (batteryVal >= 4000) score += 12;

        if (chargingW >= 80) score += 20;
        else if (chargingW >= 45) score += 14;
        else if (chargingW >= 25) score += 8;

        if (/ip6[789]/.test(specsStr)) score += 18;
        else if (/ip6[45]/.test(specsStr)) score += 12;
        score += priceRatio * 14;
        score += (effectiveRating / 5) * 12;
      } else {
        score += priceRatio * 24;
        score += (effectiveRating / 5) * 14;
        score += chipScore * 0.45;
        if (ramGb >= 16) score += 10;
        else if (ramGb >= 12) score += 7;
        if (storageGb >= 512) score += 8;
        if (/oled|amoled|retina|ltpo/.test(specsStr)) score += 8;
      }

      return { item, score };
    });

    scores.sort((a, b) => b.score - a.score);
    const topScorer = scores[0];

    const sortedByPrice = [...activeItems].sort((a, b) => a.product.price - b.product.price);
    const cheapest = sortedByPrice[0];
    const mostExpensive = sortedByPrice[sortedByPrice.length - 1];
    const priceDiff = mostExpensive.product.price - cheapest.product.price;
    const winnerRatingText = formatRatingDisplay(
      topScorer.item.product.avgRating,
      topScorer.item.product.reviewCount
    );

    let tradeOff = '';
    let winnerReason = '';

    if (effectiveIntent === 'developer_it') {
      winnerReason = `${topScorer.item.product.name} là lựa chọn số 1 cho Lập trình viên & IT nhờ sự kết hợp tối ưu giữa RAM (${formatSpecValue('ram', topScorer.item.product.specs?.ram, activeCategory)}) và vi xử lý (${formatSpecValue('cpu', topScorer.item.product.specs?.cpu || topScorer.item.product.specs?.chipset, activeCategory)}).`;
      tradeOff =
        priceDiff > 0
          ? `Mức chênh lệch ${formatPrice(priceDiff)} giữa ${cheapest.product.name} và ${mostExpensive.product.name} đổi lấy dung lượng bộ nhớ và hiệu năng biên dịch code lâu dài hơn.`
          : `Các máy có mức giá tương đương nhau, nhưng ${topScorer.item.product.name} dẫn đầu về cấu hình cho môi trường phát triển phần mềm.`;
    } else if (effectiveIntent === 'student_office' || effectiveIntent === 'budget_daily') {
      winnerReason = `${topScorer.item.product.name} tối ưu chi phí (${formatPrice(topScorer.item.product.price)}) cho Học tập, Văn phòng & Dùng hàng ngày với hiệu năng ổn định.`;
      tradeOff =
        priceDiff > 0
          ? `Chọn máy tiết kiệm hơn (${cheapest.product.name}) giúp giữ lại tới ${formatPrice(priceDiff)} ngân sách, trong khi tác vụ cơ bản vẫn mượt mà.`
          : `Mức giá gần như tương đồng, ${topScorer.item.product.name} nổi bật hơn về tỷ lệ hiệu năng/giá.`;
    } else if (effectiveIntent === 'designer_creator') {
      winnerReason = `${topScorer.item.product.name} dẫn đầu cho tác vụ Đồ họa & Sáng tạo nhờ chất lượng màn hình và năng lực xử lý hình ảnh vượt trội.`;
      tradeOff = `Đối với công việc sáng tạo hình ảnh/video, chất lượng tấm nền màn hình và GPU/NPU quan trọng hơn khoản chênh lệch chi phí ban đầu.`;
    } else if (effectiveIntent === 'business_mobility') {
      winnerReason = `${topScorer.item.product.name} tối ưu cho người hay di chuyển nhờ trọng lượng gọn nhẹ (${formatSpecValue('weight', topScorer.item.product.specs?.weight, activeCategory)}), pin bền bỉ và hoàn thiện cao cấp.`;
      tradeOff = `Sự gọn nhẹ và tính cơ động linh hoạt mang lại trải nghiệm làm việc thoải mái khi công tác hay di chuyển liên tục.`;
    } else if (effectiveIntent === 'camera_photo') {
      winnerReason = `${topScorer.item.product.name} là lựa chọn nổi bật cho nhu cầu quay chụp nhờ cảm biến camera (${formatSpecValue('rear_camera', topScorer.item.product.specs?.rear_camera || topScorer.item.product.specs?.camera, activeCategory)}) kết hợp bộ xử lý ảnh mạnh mẽ.`;
      tradeOff = `Thuật toán xử lý ISP trên chipset cao cấp và ống kính chống rung giúp ảnh đêm, chân dung và video sắc nét vượt trội so với thông số megapixel thuần túy.`;
    } else {
      const ratingSnippet = winnerRatingText.hasRating
        ? ` và đánh giá cộng đồng (${winnerRatingText.text}★)`
        : '';
      winnerReason = `${topScorer.item.product.name} dẫn đầu nhờ sự cân đối giữa mức giá ${formatPrice(topScorer.item.product.price)}, thông số phần cứng thực tế${ratingSnippet}.`;
      tradeOff =
        priceDiff > 0
          ? `Mức chênh lệch ngân sách giữa các tùy chọn là ${formatPrice(priceDiff)}. Nếu chọn ${cheapest.product.name}, bạn tiết kiệm được chi phí ban đầu; chi thêm cho ${mostExpensive.product.name} sẽ giúp bạn có phần cứng dồi dào hơn.`
          : `Các sản phẩm có mức giá tương đương nhau. Điểm quyết định nằm ở sự khác biệt về thông số phần cứng và đánh giá thực tế.`;
    }

    // Build Recommendations with real product specs
    const recommendations: ProductRecommendation[] = activeItems.map((item) => {
      const p = item.product;
      const specs = p.specs || {};
      const isCheapest = p.price === minPrice;
      const isWinner = p.id === topScorer.item.product.id;

      const highlights: string[] = [];
      let idealFor = '';
      let badge = 'Cân bằng tốt';
      let badgeColor = 'bg-warm-secondary text-warm-secondary-text';

      if (isWinner) {
        badge = `Top 1 cho ${currentIntentObj.label}`;
        badgeColor = 'bg-amber-100 text-amber-900 border-amber-400';
        idealFor = `Lý tưởng nhất cho nhu cầu ${currentIntentObj.label.toLowerCase()} của bạn dựa trên đối chiếu thông số thực tế.`;
      } else if (isCheapest) {
        badge = 'Tối ưu ngân sách (Best Budget)';
        badgeColor = 'bg-emerald-100 text-emerald-800 border-emerald-400';
        idealFor = 'Người dùng ưu tiên tiết kiệm chi phí đầu tư ban đầu.';
        highlights.push(`Mức giá mềm nhất nhóm so sánh (${formatPrice(p.price)})`);
      } else {
        badge = 'Phương án thay thế';
        badgeColor = 'bg-stone-100 text-stone-800 border-stone-300';
        idealFor = `Phù hợp nếu bạn ưa thích hệ sinh thái hoặc thiết kế của ${p.brand}.`;
      }

      const cpuVal = formatSpecValue('cpu', specs.cpu || specs.chipset, activeCategory);
      const ramVal = formatSpecValue('ram', specs.ram, activeCategory);
      const storageVal = formatSpecValue('storage', specs.storage || specs.ssd || specs.rom, activeCategory);
      const screenVal = formatSpecValue('screen', specs.screen || specs.display, activeCategory);
      const batterySpecVal = formatSpecValue('battery', specs.battery || specs.pin, activeCategory);

      if (cpuVal && cpuVal !== '—') {
        highlights.push(`Vi xử lý: ${cpuVal}`);
      }
      if (ramVal && ramVal !== '—' && storageVal && storageVal !== '—') {
        highlights.push(`Bộ nhớ: RAM ${ramVal} • Lưu trữ ${storageVal}`);
      } else if (ramVal && ramVal !== '—') {
        highlights.push(`RAM: ${ramVal}`);
      }
      if (screenVal && screenVal !== '—') {
        highlights.push(`Màn hình: ${screenVal}`);
      } else if (batterySpecVal && batterySpecVal !== '—') {
        highlights.push(`Pin: ${batterySpecVal}`);
      }

      const itemRating = formatRatingDisplay(p.avgRating, p.reviewCount);
      if (itemRating.hasRating && Number(p.avgRating) >= 4.5) {
        highlights.push(`Đánh giá cộng đồng cao (${itemRating.text}/5★ từ ${p.reviewCount} lượt)`);
      }

      if (highlights.length === 0) {
        highlights.push('Cấu hình ổn định, độ bền chính hãng được bảo đảm');
      }

      return {
        productId: p.id,
        productName: p.name,
        badge,
        badgeColor,
        idealFor,
        highlights: highlights.slice(0, 4),
      };
    });

    return {
      winnerId: topScorer.item.product.id,
      winnerName: topScorer.item.product.name,
      winnerReason,
      tradeOffSummary: tradeOff,
      intentLabel: currentIntentObj.label,
      recommendations,
    };
  }, [activeItems, effectiveIntent, minPrice, currentIntentObj, activeCategory]);

  if (!user) {
    return (
      <div className="max-w-2xl mx-auto my-8 sm:my-14 space-y-6">
        <div className="bg-warm-surface border-2 border-warm-text rounded-3xl p-6 sm:p-10 shadow-brutal text-center space-y-6">
          <div className="w-16 h-16 sm:w-20 sm:h-20 rounded-2xl bg-amber-400 border-2 border-warm-text mx-auto flex items-center justify-center text-3xl sm:text-4xl shadow-brutal-xs">
            ⚖️
          </div>

          <div className="space-y-2">
            <span className="px-3 py-1 rounded-full bg-warm-secondary border border-warm-text text-[11px] font-black uppercase text-warm-secondary-text inline-block">
              Tính năng Đặc quyền Thành viên
            </span>
            <h1 className="text-2xl sm:text-3xl font-black text-warm-text tracking-tight">
              Ma Trận So Sánh & Phán Quyết Tư Vấn AI
            </h1>
            <p className="text-xs sm:text-sm text-warm-muted font-medium max-w-lg mx-auto leading-relaxed">
              Bạn cần đăng nhập tài khoản để mở khóa không gian đối chiếu thông số phần cứng đa chiều và nhận phán quyết mua sắm may đo từ mô hình AI.
            </p>
          </div>

          {/* 3 Value Pillars */}
          <div className="grid grid-cols-1 sm:grid-cols-3 gap-3 text-left pt-2">
            <div className="p-3.5 rounded-xl border-2 border-warm-text bg-warm-bg shadow-brutal-xs space-y-1.5">
              <div className="text-lg">⚡</div>
              <h3 className="font-black text-xs text-warm-text">Bóc Tách Khác Biệt</h3>
              <p className="text-[11px] text-warm-muted leading-snug">
                Tự động so kè từng thông số CPU, RAM, GPU, màn hình và tô sáng điểm chênh lệch.
              </p>
            </div>

            <div className="p-3.5 rounded-xl border-2 border-warm-text bg-warm-bg shadow-brutal-xs space-y-1.5">
              <div className="text-lg">🧠</div>
              <h3 className="font-black text-xs text-warm-text">Tổng Hợp Ưu/Nhược AI</h3>
              <p className="text-[11px] text-warm-muted leading-snug">
                Mô hình ngôn ngữ lớn đọc hàng trăm đánh giá thực tế để trích xuất điểm khen/chê chân thực.
              </p>
            </div>

            <div className="p-3.5 rounded-xl border-2 border-warm-text bg-warm-bg shadow-brutal-xs space-y-1.5">
              <div className="text-lg">🏆</div>
              <h3 className="font-black text-xs text-warm-text">Phán Quyết May Đo</h3>
              <p className="text-[11px] text-warm-muted leading-snug">
                Hệ thống DSS phân tích mục đích (Lập trình, Đồ họa, Pin, Giá rẻ) để chọn Top Pick chuẩn nhất.
              </p>
            </div>
          </div>

          {/* Action CTA Buttons */}
          <div className="pt-2 flex flex-col sm:flex-row items-center justify-center gap-3">
            <Link
              to="/auth?mode=login&redirect=/compare"
              className="w-full sm:w-auto px-6 py-2.5 rounded-xl bg-warm-primary hover:bg-warm-primary-hover text-warm-primary-text font-black text-xs sm:text-sm border-2 border-warm-text shadow-brutal-xs flex items-center justify-center gap-2 transition-all cursor-pointer"
            >
              <LogIn className="w-4 h-4" />
              <span>Đăng nhập để Mở khóa</span>
            </Link>

            <Link
              to="/auth?mode=register&redirect=/compare"
              className="w-full sm:w-auto px-6 py-2.5 rounded-xl bg-warm-bg hover:bg-warm-secondary text-warm-text font-black text-xs sm:text-sm border-2 border-warm-text shadow-brutal-xs flex items-center justify-center gap-2 transition-all cursor-pointer"
            >
              <span>Đăng ký Tài khoản Mới</span>
            </Link>
          </div>
        </div>
      </div>
    );
  }

  const getCategoryDisplayName = (cat: string) => {
    if (cat === 'phone') return 'Điện thoại';
    if (cat === 'laptop') return 'Laptop';
    return cat.toUpperCase();
  };

  const renderCategoryIcon = (cat: string, className = 'w-4 h-4') => {
    if (cat === 'phone') return <Smartphone className={className} />;
    if (cat === 'laptop') return <Laptop className={className} />;
    return <Layers className={className} />;
  };

  return (
    <div className="space-y-6">
      {/* Header */}
      <div className="bg-warm-surface border-2 border-warm-text rounded-2xl p-5 sm:p-6 shadow-brutal flex flex-col sm:flex-row sm:items-center justify-between gap-4">
        <div>
          <div className="flex items-center gap-2">
            <span className="px-2.5 py-0.5 rounded-full bg-warm-secondary border border-warm-text text-warm-secondary-text text-xs font-black uppercase">
              So sánh đa chiều theo ngành hàng
            </span>
            <span className="text-xs text-warm-muted font-bold font-mono">
              {activeItems.length} / 3 sản phẩm ({getCategoryDisplayName(activeCategory)})
            </span>
          </div>
          <h1 className="text-2xl sm:text-3xl font-black text-warm-text tracking-tight mt-1 flex items-center gap-2">
            <Scale className="w-7 h-7 text-warm-primary" />
            Ma Trận So Sánh Sản Phẩm & Phán Quyết AI
          </h1>
          <p className="text-xs sm:text-sm text-warm-muted font-medium mt-1">
            Đặt cạnh nhau các thông số phần cứng cùng hệ quy chiếu, đánh giá theo mục đích sử dụng cụ thể của bạn.
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2 shrink-0">
          {activeItems.length > 0 && (
            <button
              type="button"
              onClick={() => setShowOnlyDifferences(!showOnlyDifferences)}
              className={`px-3.5 py-2 rounded-xl text-xs font-black border border-warm-text shadow-brutal-xs flex items-center gap-1.5 transition-all cursor-pointer ${
                showOnlyDifferences
                  ? 'bg-amber-400 text-stone-900 border-stone-900 ring-2 ring-amber-400/50'
                  : 'bg-warm-bg text-warm-text hover:bg-warm-secondary'
              }`}
              title="Ẩn những thông số giống nhau giữa các sản phẩm"
            >
              <SlidersHorizontal className="w-3.5 h-3.5" />
              <span>{showOnlyDifferences ? 'Hiển thị tất cả' : 'Chỉ xem khác biệt'}</span>
            </button>
          )}

          {activeItems.length > 0 && (
            <button
              type="button"
              onClick={handleClearCategory}
              className="px-3.5 py-2 rounded-xl bg-warm-bg hover:bg-rose-100 text-rose-700 font-black text-xs border border-warm-text shadow-brutal-xs flex items-center gap-1.5 cursor-pointer"
              title={`Xóa danh sách so sánh ${getCategoryDisplayName(activeCategory)}`}
            >
              <Trash2 className="w-3.5 h-3.5" />
              <span>Xóa {getCategoryDisplayName(activeCategory)}</span>
            </button>
          )}

          {totalComparedAcrossBuckets > 0 && (
            <button
              type="button"
              onClick={handleClearAll}
              className="px-3 py-2 rounded-xl bg-warm-bg hover:bg-stone-200 text-stone-600 font-bold text-xs border border-warm-text/30 flex items-center gap-1 cursor-pointer"
              title="Xóa toàn bộ tất cả ngành hàng"
            >
              <span>Xóa tất cả ({totalComparedAcrossBuckets})</span>
            </button>
          )}
        </div>
      </div>

      {/* Category Buckets Tab Switcher */}
      <div className="flex flex-wrap border-b-2 border-warm-text gap-3 pt-1">
        {dynamicBucketKeys.map((bucketKey) => {
          const isTabActive = activeCategory === bucketKey;
          const bucketCount = Array.isArray(buckets[bucketKey]) ? buckets[bucketKey].length : 0;
          return (
            <button
              key={bucketKey}
              type="button"
              onClick={() => {
                setActiveCategory(bucketKey);
                setSearchParams((prev) => {
                  const p = new URLSearchParams(prev);
                  p.set('category', bucketKey);
                  p.delete('ids');
                  return p;
                });
              }}
              className={`px-5 py-3 font-black text-xs sm:text-sm border-2 border-b-0 border-warm-text rounded-t-xl flex items-center gap-2 cursor-pointer transition-all ${
                isTabActive
                  ? 'bg-amber-400 text-stone-950 shadow-brutal-xs -translate-y-1'
                  : 'bg-warm-surface text-warm-muted hover:text-warm-text hover:bg-warm-secondary'
              }`}
            >
              {renderCategoryIcon(bucketKey)}
              <span>So sánh {getCategoryDisplayName(bucketKey)}</span>
              <span
                className={`px-2 py-0.5 rounded-full text-xs font-mono font-bold ${
                  isTabActive ? 'bg-stone-950 text-amber-300' : 'bg-warm-bg text-warm-muted'
                }`}
              >
                {bucketCount}/3
              </span>
            </button>
          );
        })}
      </div>

      {/* Category Mismatch Warning Banner */}
      {hasCategoryConflict && (
        <div className="bg-amber-50 border-2 border-amber-500 rounded-2xl p-4 shadow-brutal space-y-3 animate-fade-in">
          <div className="flex items-start gap-3">
            <div className="w-9 h-9 rounded-xl bg-amber-400 border border-amber-600 flex items-center justify-center shrink-0 text-stone-950 font-black">
              <AlertTriangle className="w-5 h-5 text-amber-950" />
            </div>
            <div className="flex-1 min-w-0">
              <h3 className="text-sm font-black text-amber-950">
                Phát hiện sản phẩm khác ngành hàng trong danh sách (Không cùng hệ quy chiếu kỹ thuật)
              </h3>
              <p className="text-xs text-amber-900 font-medium mt-0.5 leading-relaxed">
                Về mặt nguyên lý so sánh, không thể đối đầu trực tiếp giữa <strong>Điện thoại</strong> và{' '}
                <strong>Laptop</strong> (khác biệt hoàn toàn về công năng, kích thước, hệ điều hành và giá trị sử dụng). Hệ thống đã tự động tách riêng để kết luận AI không bị sai lệch:
              </p>

              <div className="flex flex-wrap items-center gap-2 pt-2.5">
                <span className="text-xs font-black text-amber-950">Chọn ngành hàng để so sánh:</span>
                {distinctCategories.map((cat) => {
                  const count = items.filter(
                    (x) => (x.product.categoryCode || 'laptop').toLowerCase() === cat
                  ).length;
                  const isActive = activeCategory === cat;
                  return (
                    <button
                      key={cat}
                      type="button"
                      onClick={() => handleKeepOnlyCategory(cat)}
                      className={`px-3 py-1.5 rounded-xl text-xs font-black border-2 border-warm-text shadow-brutal-xs flex items-center gap-1.5 cursor-pointer transition-all ${
                        isActive
                          ? 'bg-amber-400 text-stone-950 -translate-y-0.5'
                          : 'bg-warm-bg text-warm-text hover:bg-warm-secondary'
                      }`}
                    >
                      {renderCategoryIcon(cat, 'w-3.5 h-3.5')}
                      <span>
                        Chỉ so sánh {getCategoryDisplayName(cat)} ({count} máy)
                      </span>
                    </button>
                  );
                })}
              </div>
            </div>
          </div>
        </div>
      )}

      {loading ? (
        <div className="bg-warm-surface border-2 border-warm-text rounded-2xl p-6 shadow-brutal space-y-6 animate-pulse">
          <div className="h-6 w-64 bg-warm-bg rounded-md"></div>
          <div className="grid grid-cols-1 md:grid-cols-3 gap-6">
            {Array.from({ length: 3 }).map((_, idx) => (
              <div key={idx} className="bg-warm-bg border-2 border-warm-text/20 rounded-xl p-4 space-y-4">
                <div className="w-full h-40 bg-warm-surface rounded-lg"></div>
                <div className="h-4 bg-warm-surface rounded w-3/4"></div>
                <div className="h-5 bg-warm-surface rounded w-1/2"></div>
                <div className="space-y-2 pt-2 border-t border-warm-text/10">
                  <div className="h-3 bg-warm-surface rounded w-full"></div>
                  <div className="h-3 bg-warm-surface rounded w-5/6"></div>
                  <div className="h-3 bg-warm-surface rounded w-4/6"></div>
                </div>
              </div>
            ))}
          </div>
        </div>
      ) : activeItems.length === 0 ? (
        <div className="bg-warm-surface border-2 border-warm-text rounded-2xl p-8 sm:p-12 shadow-brutal text-center space-y-4">
          <div className="w-16 h-16 rounded-2xl bg-warm-secondary border-2 border-warm-text mx-auto flex items-center justify-center text-3xl shadow-brutal-xs">
            {activeCategory === 'phone' ? '📱' : activeCategory === 'laptop' ? '💻' : '📦'}
          </div>
          <div className="max-w-md mx-auto">
            <h2 className="text-lg font-black text-warm-text">
              Chưa có sản phẩm {getCategoryDisplayName(activeCategory)} nào trong bảng so sánh (Tối đa 3 máy)
            </h2>
            <p className="text-xs text-warm-muted mt-1 leading-relaxed">
              Bạn có thể bấm vào biểu tượng cán cân (⚖️) trên bất kỳ thẻ sản phẩm nào ở trang Tìm kiếm hoặc Danh mục để đưa vào khoang {getCategoryDisplayName(activeCategory)}.
            </p>
          </div>

          <div className="pt-4 flex flex-wrap items-center justify-center gap-3">
            {activeCategory === 'laptop' ? (
              <button
                type="button"
                onClick={() => handleAddSample([169, 171], 'laptop')}
                className="px-4 py-2 rounded-xl bg-warm-primary text-warm-primary-text font-black text-xs border-2 border-warm-text shadow-brutal-xs hover:bg-warm-primary-hover cursor-pointer"
              >
                Thử so sánh mẫu Laptop: MacBook Air M5 vs Vivobook 16
              </button>
            ) : activeCategory === 'phone' ? (
              <button
                type="button"
                onClick={() => handleAddSample([192, 193], 'phone')}
                className="px-4 py-2 rounded-xl bg-warm-primary text-warm-primary-text font-black text-xs border-2 border-warm-text shadow-brutal-xs hover:bg-warm-primary-hover cursor-pointer"
              >
                Thử so sánh mẫu Điện thoại: Nothing Phone (4a) vs Galaxy A37
              </button>
            ) : null}
            <Link
              to={`/category?type=${activeCategory}`}
              className="px-4 py-2 rounded-xl bg-warm-bg text-warm-text font-bold text-xs border border-warm-text shadow-brutal-xs hover:bg-warm-secondary"
            >
              Duyệt danh mục {getCategoryDisplayName(activeCategory)}
            </Link>
          </div>
        </div>
      ) : (
        <>
          {/* USER INTENT / GOAL SELECTOR BAR */}
          <div className="bg-warm-surface border-2 border-warm-text rounded-2xl p-4 sm:p-5 shadow-brutal space-y-3">
            <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-2">
              <div className="flex items-center gap-2">
                <Target className="w-4 h-4 text-warm-primary" />
                <h3 className="text-xs sm:text-sm font-black uppercase tracking-wider text-warm-text">
                  Bạn đang tìm {getCategoryDisplayName(activeCategory).toLowerCase()} phục vụ cho nhu cầu gì?
                </h3>
              </div>
              <span className="text-[11px] text-warm-muted font-bold">
                (AI sẽ đổi trọng số phán quyết may đo theo mục đích này)
              </span>
            </div>

            <div className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-5 gap-2 pt-1">
              {currentIntentOptions.map((intent) => {
                const isSelected = effectiveIntent === intent.id;
                return (
                  <button
                    key={intent.id}
                    type="button"
                    onClick={() => setSelectedIntent(intent.id)}
                    className={`p-2.5 rounded-xl border-2 text-left transition-all cursor-pointer flex flex-col justify-between ${
                      isSelected
                        ? 'border-stone-900 bg-amber-400 text-stone-950 shadow-brutal-xs -translate-y-0.5'
                        : 'border-warm-border-subtle bg-warm-bg hover:bg-warm-secondary text-warm-text'
                    }`}
                  >
                    <div>
                      <div className="text-base mb-1">{intent.icon}</div>
                      <div className="font-black text-xs leading-snug">{intent.label}</div>
                    </div>
                    <div className="text-[10px] text-stone-700 font-medium line-clamp-2 mt-1 opacity-80">
                      {intent.description}
                    </div>
                  </button>
                );
              })}
            </div>
          </div>

          {/* AI Final Verdict & Recommendation Section */}
          {verdict && (
            <div className="bg-gradient-to-br from-amber-50 via-warm-surface to-emerald-50/40 border-2 border-warm-text rounded-2xl p-5 sm:p-6 shadow-brutal space-y-5">
              <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 border-b-2 border-warm-text pb-4">
                <div className="flex items-center gap-2.5">
                  <div className="w-10 h-10 rounded-xl bg-amber-400 border-2 border-warm-text flex items-center justify-center shadow-brutal-xs">
                    <Sparkles className="w-5 h-5 text-stone-900" />
                  </div>
                  <div>
                    <h2 className="text-lg sm:text-xl font-black text-warm-text tracking-tight flex items-center gap-2">
                      Phán Quyết & Tư Vấn May Đo Cho: {verdict.intentLabel}
                    </h2>
                    <p className="text-xs text-warm-muted font-bold">
                      Hệ thống DSS phân tích đa thuộc tính (MADM) theo ngữ cảnh thực tế của người dùng
                    </p>
                  </div>
                </div>

                <div className="flex items-center gap-2 bg-emerald-100 border border-emerald-400 rounded-xl px-3 py-1.5 shadow-brutal-xs">
                  <Trophy className="w-4 h-4 text-emerald-800 shrink-0" />
                  <div className="text-xs">
                    <span className="font-medium text-emerald-900">Chiến thắng: </span>
                    <strong className="font-black text-emerald-950">{verdict.winnerName}</strong>
                  </div>
                </div>
              </div>

              {/* Core Trade-off Narrative */}
              <div className="bg-warm-bg/90 border border-warm-text rounded-xl p-4 shadow-brutal-xs">
                <div className="flex items-start gap-2.5">
                  <Lightbulb className="w-4 h-4 text-amber-600 shrink-0 mt-0.5" />
                  <div className="space-y-1">
                    <h3 className="text-xs font-black uppercase tracking-wider text-warm-text">
                      Góc nhìn tư vấn cho nhu cầu [{verdict.intentLabel}]:
                    </h3>
                    <p className="text-xs text-warm-text leading-relaxed font-semibold">
                      {verdict.winnerReason}
                    </p>
                    <p className="text-[11px] text-warm-muted font-medium pt-1">
                      ⚖️ {verdict.tradeOffSummary}
                    </p>
                  </div>
                </div>
              </div>

              {/* Actionable Recommendations Cards */}
              <div>
                <h3 className="text-xs font-black uppercase tracking-wider text-warm-muted mb-3 flex items-center gap-1.5">
                  <Target className="w-3.5 h-3.5 text-warm-text" />
                  <span>Lời khuyên chi tiết cho từng máy:</span>
                </h3>

                <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-3.5">
                  {verdict.recommendations.map((rec) => (
                    <div
                      key={rec.productId}
                      className={`rounded-xl border-2 border-warm-text p-4 shadow-brutal-xs bg-warm-surface flex flex-col justify-between ${
                        rec.productId === verdict.winnerId ? 'ring-2 ring-emerald-500' : ''
                      }`}
                    >
                      <div className="space-y-2.5">
                        <div className="flex items-start justify-between gap-2">
                          <span
                            className={`px-2 py-0.5 rounded text-[10px] font-black uppercase border ${rec.badgeColor}`}
                          >
                            {rec.badge}
                          </span>
                          {rec.productId === verdict.winnerId && (
                            <span className="px-1.5 py-0.5 rounded bg-amber-400 text-stone-900 text-[10px] font-black border border-warm-text">
                              Khuyên dùng 🏆
                            </span>
                          )}
                        </div>

                        <h4 className="font-black text-sm text-warm-text line-clamp-1">
                          {rec.productName}
                        </h4>

                        <div className="text-xs text-warm-text bg-warm-bg rounded-lg p-2.5 border border-warm-border-subtle">
                          <span className="font-black text-[11px] text-warm-primary-text block mb-1">
                            🎯 Đánh giá theo nhu cầu:
                          </span>
                          <p className="font-medium text-[11px] leading-relaxed text-warm-text">
                            {rec.idealFor}
                          </p>
                        </div>

                        <div className="space-y-1">
                          <span className="text-[10px] font-black uppercase text-warm-muted">
                            Ưu thế nổi trội:
                          </span>
                          <ul className="space-y-1 text-xs">
                            {rec.highlights.map((h, idx) => (
                              <li key={idx} className="flex items-start gap-1.5 text-[11px] text-warm-text font-medium">
                                <Check className="w-3.5 h-3.5 text-emerald-600 shrink-0 mt-0.5" />
                                <span>{h}</span>
                              </li>
                            ))}
                          </ul>
                        </div>
                      </div>

                      <div className="pt-3 mt-3 border-t border-warm-border-subtle">
                        <Link
                          to={`/product/${rec.productId}`}
                          className="w-full py-1.5 px-3 rounded-lg bg-warm-secondary hover:bg-warm-secondary-hover text-warm-secondary-text font-black text-xs border border-warm-text shadow-brutal-xs flex items-center justify-center gap-1.5 transition-colors"
                        >
                          <span>Xem chi tiết máy</span>
                          <ArrowRight className="w-3 h-3" />
                        </Link>
                      </div>
                    </div>
                  ))}
                </div>
              </div>
            </div>
          )}

          {/* Comparison Matrix Table */}
          <div className="bg-warm-surface border-2 border-warm-text rounded-2xl shadow-brutal overflow-hidden">
            <div className="overflow-x-auto">
              <table className="w-full text-left text-xs border-collapse">
                <thead>
                  <tr className="bg-warm-bg border-b-2 border-warm-text">
                    <th className="p-3 sm:p-4 w-36 sm:w-48 font-black uppercase text-[11px] text-warm-muted align-middle">
                      <div>
                        <span>Tiêu chí đối chiếu</span>
                        {showOnlyDifferences && (
                          <span className="block text-[10px] text-amber-700 font-bold mt-0.5 normal-case">
                            (Đang lọc chỉ hiện thuộc tính khác biệt)
                          </span>
                        )}
                      </div>
                    </th>
                    {activeItems.map((item) => {
                      const isCheapest = item.product.price === minPrice;
                      const isTopRated = (item.product.avgRating || 0) === maxRating;
                      const isWinner = item.product.id === verdict?.winnerId;
                      const itemRatingDisplay = formatRatingDisplay(item.product.avgRating, item.product.reviewCount);

                      return (
                        <th key={item.product.id} className="p-3 sm:p-4 min-w-[200px] sm:min-w-[260px] align-top bg-warm-surface">
                          <div className="space-y-3">
                            {/* Product Image Thumbnail */}
                            <div className="w-full h-36 bg-warm-bg border-2 border-warm-text rounded-xl overflow-hidden relative group flex items-center justify-center shadow-brutal-xs">
                              {item.product.imageUrls && item.product.imageUrls.length > 0 ? (
                                <img
                                  src={item.product.imageUrls[0]}
                                  alt={item.product.name}
                                  className="w-full h-full object-contain p-2 group-hover:scale-105 transition-transform"
                                  loading="lazy"
                                />
                              ) : (
                                <span className="text-4xl text-warm-muted">
                                  {activeCategory === 'phone' ? '📱' : activeCategory === 'laptop' ? '💻' : '📦'}
                                </span>
                              )}

                              {isWinner && (
                                <div className="absolute top-2 left-2 px-2 py-0.5 rounded-full bg-amber-400 text-stone-900 font-black text-[10px] border border-warm-text shadow-brutal-xs flex items-center gap-1">
                                  <Trophy className="w-3 h-3" />
                                  Top Pick
                                </div>
                              )}

                              <button
                                type="button"
                                onClick={() => handleRemove(item.product.id)}
                                className="absolute top-2 right-2 w-6 h-6 rounded-lg bg-warm-surface/90 hover:bg-rose-100 text-rose-700 font-black text-xs border border-warm-text shadow-brutal-xs flex items-center justify-center cursor-pointer"
                                title="Xóa sản phẩm này"
                                aria-label={`Xóa ${item.product.name} khỏi danh sách so sánh`}
                              >
                                ✕
                              </button>
                            </div>

                            <div className="space-y-1.5">
                              <div className="flex items-center gap-1.5 flex-wrap">
                                <span className="px-2 py-0.5 rounded bg-warm-secondary border border-warm-text text-[10px] font-black uppercase text-warm-secondary-text">
                                  {item.product.brand}
                                </span>
                                {isCheapest && (
                                  <span className="px-2 py-0.5 rounded bg-emerald-100 border border-emerald-400 text-emerald-900 text-[10px] font-black">
                                    Giá tốt nhất
                                  </span>
                                )}
                                {isTopRated && (item.product.reviewCount || 0) > 0 && (
                                  <span className="px-2 py-0.5 rounded bg-amber-100 border border-amber-400 text-amber-900 text-[10px] font-black">
                                    Đánh giá cao
                                  </span>
                                )}
                              </div>

                              <Link
                                to={`/product/${item.product.id}`}
                                className="font-extrabold text-sm text-warm-text hover:text-warm-primary block line-clamp-2 leading-snug"
                              >
                                {item.product.name}
                              </Link>

                              <div className="text-base font-black font-mono text-warm-primary-text flex items-center gap-2">
                                <span>{formatPrice(item.product.price)}</span>
                              </div>

                              <div className="flex items-center gap-1 text-xs">
                                <Star className={`w-3.5 h-3.5 ${itemRatingDisplay.hasRating ? 'text-amber-500 fill-amber-500' : 'text-stone-300'}`} />
                                <span className={`font-bold ${itemRatingDisplay.hasRating ? 'text-warm-text' : 'text-warm-muted'}`}>
                                  {itemRatingDisplay.text}
                                </span>
                                <span className="text-[10px] text-warm-muted">
                                  ({item.product.reviewCount ?? 0} đánh giá)
                                </span>
                              </div>

                              <Link
                                to={`/product/${item.product.id}`}
                                className="inline-flex items-center gap-1 text-[11px] font-black text-warm-primary-text hover:underline pt-1"
                              >
                                <span>Xem trang chi tiết</span>
                                <ExternalLink className="w-3 h-3" />
                              </Link>
                            </div>
                          </div>
                        </th>
                      );
                    })}
                  </tr>
                </thead>

                <tbody className="divide-y-2 divide-warm-border-subtle font-medium">
                  {/* AI Review Summary Pros */}
                  {activeItems.some((item) => Boolean(item.summary?.pros?.trim())) && (
                  <tr className="bg-emerald-50/50">
                    <td className="p-3 sm:p-4 font-black text-emerald-900 flex items-center gap-1.5">
                      <CheckCircle2 className="w-4 h-4 text-emerald-700 shrink-0" />
                      <span>Ưu điểm AI tóm tắt</span>
                    </td>
                    {activeItems.map((item) => (
                      <td key={item.product.id} className="p-3 sm:p-4 align-top text-xs text-warm-text leading-relaxed">
                        {item.summary?.pros ? (
                          <div className="whitespace-pre-line text-emerald-950 font-semibold bg-emerald-100/60 p-2.5 rounded-lg border border-emerald-300">
                            {item.summary.pros}
                          </div>
                        ) : (
                          <span className="text-warm-muted italic">Chưa có đủ đánh giá để tóm tắt.</span>
                        )}
                      </td>
                    ))}
                  </tr>
                  )}

                  {/* AI Review Summary Cons */}
                  {activeItems.some((item) => Boolean(item.summary?.cons?.trim())) && (
                  <tr className="bg-rose-50/50">
                    <td className="p-3 sm:p-4 font-black text-rose-900 flex items-center gap-1.5">
                      <XCircle className="w-4 h-4 text-rose-700 shrink-0" />
                      <span>Nhược điểm AI tóm tắt</span>
                    </td>
                    {activeItems.map((item) => (
                      <td key={item.product.id} className="p-3 sm:p-4 align-top text-xs text-warm-text leading-relaxed">
                        {item.summary?.cons ? (
                          <div className="whitespace-pre-line text-rose-950 font-semibold bg-rose-100/60 p-2.5 rounded-lg border border-rose-300">
                            {item.summary.cons}
                          </div>
                        ) : (
                          <span className="text-warm-muted italic">Chưa có đủ đánh giá để tóm tắt.</span>
                        )}
                      </td>
                    ))}
                  </tr>
                  )}

                  {/* Specs Rows */}
                  {visibleSpecKeys.length === 0 ? (
                    <tr>
                      <td colSpan={activeItems.length + 1} className="p-6 text-center text-warm-muted font-bold italic">
                        Không có thuộc tính nào khác biệt trong các sản phẩm đã chọn.
                      </td>
                    </tr>
                  ) : (
                    visibleSpecKeys.map((key) => {
                      const isDiff = isSpecDifferent(key);
                      return (
                        <tr
                          key={key}
                          className={`transition-colors ${
                            isDiff ? 'bg-amber-50/20 hover:bg-amber-50/40' : 'hover:bg-warm-bg/60'
                          }`}
                        >
                          <td className="p-3 sm:p-4 font-bold text-xs text-warm-muted">
                            <div className="flex items-center gap-1.5">
                              {isDiff && <span className="w-1.5 h-1.5 rounded-full bg-amber-500 shrink-0" title="Thông số khác nhau" />}
                              <span>{formatSpecLabel(key)}</span>
                            </div>
                          </td>
                          {activeItems.map((item) => {
                            const val = item.product.specs?.[key];
                            const formattedVal = formatSpecValue(key, val, activeCategory);
                            return (
                              <td
                                key={item.product.id}
                                className={`p-3 sm:p-4 font-bold text-xs ${
                                  isDiff ? 'text-warm-text font-black' : 'text-warm-muted'
                                }`}
                              >
                                {formattedVal !== '—' ? (
                                  formattedVal
                                ) : (
                                  <span className="text-warm-muted font-normal">-</span>
                                )}
                              </td>
                            );
                          })}
                        </tr>
                      );
                    })
                  )}
                </tbody>
              </table>
            </div>
          </div>
        </>
      )}
    </div>
  );
};

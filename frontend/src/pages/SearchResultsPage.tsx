import React, { useState, useEffect, useMemo, useRef } from 'react';
import { useSearchParams, Link, useNavigate, useLocation } from 'react-router-dom';
import { searchApi } from '../api/searchApi';
import { categoryApi } from '../api/categoryApi';
import type { SearchResponse, RankedProduct, CategoryFacetDTO, FacetOptionDTO } from '../types/search';
import {
  addSearchHistory,
  getAuthUser,
  getAuthToken,
  getAiPreferences,
  toggleCompareId,
  getCompareIds,
  clearCompare,
  detectProductCategory,
  type AiPreferences,
} from '../utils/storage';
import { formatSpecLabel, formatSpecValue, formatTargetLabel } from '../utils/specFormatter';
import {
  Sparkles,
  Search,
  ArrowRight,
  Star,
  Cpu,
  AlertCircle,
  Loader2,
  Trophy,
  SlidersHorizontal,
  Filter,
  RefreshCw,
  Scale,
  Edit3,
  LayoutGrid,
  LayoutList,
} from 'lucide-react';

type AlgoPreset = 'balanced' | 'spec' | 'price' | 'review';
type SortOrder = 'score' | 'price_asc' | 'price_desc' | 'rating';

export const getProductName = (item?: { productName?: string; name?: string } | null): string => {
  return item?.productName || item?.name || 'Sản phẩm';
};

export const getSpecs = (item?: { specs?: any } | null): Record<string, any> => {
  if (!item || !item.specs) return {};
  if (typeof item.specs === 'string') {
    try {
      return JSON.parse(item.specs);
    } catch {
      return {};
    }
  }
  return typeof item.specs === 'object' ? item.specs : {};
};

/**
 * Hàm kiểm tra sự phù hợp của sản phẩm với một tiêu chí bộ lọc động.
 * Phục vụ Metadata-Driven Faceted Search:
 * 1. Khớp theo queryPattern (Regex) cho dòng CPU / Chipset / Tính năng chuỗi
 * 2. Khớp theo specKey và toán tử (>=, <=, ==) cho các thông số số liệu (Hz, MP, Wh, kg, inch)
 */
export const testFacetOptionMatch = (
  item: RankedProduct,
  specs: Record<string, any>,
  opt: FacetOptionDTO
): boolean => {
  const pName = getProductName(item);

  // 1. Kiểm tra qua queryPattern (Regex)
  if (opt.queryPattern) {
    try {
      const reg = new RegExp(opt.queryPattern, 'i');
      const isChipFilter =
        opt.specKey === 'cpu' ||
        opt.specKey === 'chipset' ||
        /^(apple_a|apple_m|snapdragon|dimensity|exynos|intel_|amd_)/.test(opt.id || '');
      const cpuOnly = String(specs.cpu || specs.chipset || '').trim();
      if (isChipFilter && cpuOnly) {
        if (reg.test(cpuOnly.toLowerCase())) {
          return true;
        }
      } else {
        const cpuStr = (cpuOnly + ' ' + pName).toLowerCase();
        const specsStr = (JSON.stringify(specs) + ' ' + pName).toLowerCase();
        if (reg.test(cpuStr) || reg.test(specsStr)) {
          return true;
        }
      }
    } catch {
      // bỏ qua nếu pattern không hợp lệ
    }
  }

  // 2. Kiểm tra qua SpecKey và Toán tử
  if (opt.specKey) {
    const rawVal = specs[opt.specKey];
    if (rawVal != null) {
      if (opt.operator === '>=' || opt.operator === '<=') {
        const numVal = parseFloat(String(rawVal));
        const targetNum = typeof opt.value === 'number' ? opt.value : parseFloat(String(opt.value || 0));
        if (!isNaN(numVal) && !isNaN(targetNum)) {
          if (opt.operator === '>=') return numVal >= targetNum;
          if (opt.operator === '<=') return numVal > 0 && numVal <= targetNum;
        }
      }
      if (opt.operator === '==') {
        return String(rawVal).toLowerCase() === String(opt.value).toLowerCase();
      }
    }
  }

  return false;
};

/**
 * Dữ liệu bộ lọc dự phòng (Graceful Degradation / Progressive Enhancement)
 * Tự động kích hoạt khi Backend chưa hoàn tất hoặc offline
 */
export const getDefaultFacets = (categoryCode: string): CategoryFacetDTO[] => {
  const isPhone = categoryCode.includes('phone') || categoryCode.includes('thoai');
  if (isPhone) {
    return [
      {
        groupKey: 'price',
        groupLabel: 'Mức giá',
        filterType: 'preset',
        options: [
          { id: 'p1', label: '< 5 triệu', min: 0, max: 5000000 },
          { id: 'p2', label: '5 - 10 triệu', min: 5000000, max: 10000000 },
          { id: 'p3', label: '10 - 15 triệu', min: 10000000, max: 15000000 },
          { id: 'p4', label: '15 - 20 triệu', min: 15000000, max: 20000000 },
          { id: 'p5', label: 'Trên 20 triệu', min: 20000000, max: null },
        ],
      },
      {
        groupKey: 'chipset',
        groupLabel: 'Thế hệ Chip xử lý',
        filterType: 'multiselect',
        options: [
          { id: 'apple_a', label: 'Apple A-Series Bionic', queryPattern: 'apple\\s*a\\d+|bionic|\\ba1[5-9]\\s*(?:pro|bionic)\\b' },
          { id: 'snapdragon', label: 'Snapdragon (Qualcomm)', queryPattern: 'snapdragon|qualcomm|8 gen|7 gen|778|695|870|888' },
          { id: 'dimensity', label: 'MediaTek Dimensity / Helio', queryPattern: 'dimensity|helio|mediatek|mtk' },
          { id: 'exynos', label: 'Samsung Exynos', queryPattern: 'exynos' },
        ],
      },
      {
        groupKey: 'ram',
        groupLabel: 'Dung lượng RAM',
        filterType: 'multiselect',
        options: ['4GB', '6GB', '8GB', '12GB', '16GB'].map((r) => ({
          id: r.toLowerCase(),
          label: r,
          queryPattern: r,
        })),
      },
      {
        groupKey: 'feature',
        groupLabel: 'Tính năng & Tiện ích nổi bật',
        filterType: 'multiselect',
        options: [
          { id: 'phone_camera', label: 'Camera xịn (≥ 50MP / OIS)', specKey: 'camera', operator: '>=', value: 50, queryPattern: '50mp|108mp|200mp|ois' },
          { id: 'phone_battery', label: 'Pin trâu (≥ 5000 mAh)', specKey: 'battery', operator: '>=', value: 5000 },
          { id: 'phone_amoled', label: 'Màn hình AMOLED / 120Hz', queryPattern: 'amoled|120hz|oled' },
        ],
      },
    ];
  }

  // Laptop default
  return [
    {
      groupKey: 'price',
      groupLabel: 'Mức giá',
      filterType: 'preset',
      options: [
        { id: 'p1', label: '< 15 triệu', min: 0, max: 15000000 },
        { id: 'p2', label: '15 - 20 triệu', min: 15000000, max: 20000000 },
        { id: 'p3', label: '20 - 25 triệu', min: 20000000, max: 25000000 },
        { id: 'p4', label: '25 - 30 triệu', min: 25000000, max: 30000000 },
        { id: 'p5', label: 'Trên 30 triệu', min: 30000000, max: null },
      ],
    },
    {
      groupKey: 'chipset',
      groupLabel: 'Thế hệ Chip xử lý',
      filterType: 'multiselect',
      options: [
        { id: 'intel_ultra', label: 'Intel Core Ultra (AI Boost)', queryPattern: 'ultra|core ultra|125h|155h|165h' },
        { id: 'intel_core_i7_i9', label: 'Intel Core i7 / i9 / Core 7', queryPattern: 'i7|i9|core 7|13700|13620|13650|14700|14900|150u' },
        { id: 'intel_core_i5', label: 'Intel Core i5 / Core 5', queryPattern: 'i5|core 5|13420|13450|13500|12450|12500|1334u' },
        { id: 'intel_core_i3', label: 'Intel Core i3 / Core 3', queryPattern: 'i3|core 3|1215u|1315u' },
        { id: 'amd_ryzen', label: 'AMD Ryzen (5 / 7 / 8000 Series)', queryPattern: 'ryzen|amd|7535|7735|7840|8845' },
        { id: 'apple_m', label: 'Apple Silicon (M1 / M2 / M3 / M4)', queryPattern: 'apple\\s*m\\d|\\bm[1-5]\\s*(?:pro|max|ultra)?\\b' },
        { id: 'snapdragon', label: 'Snapdragon X Elite / Plus', queryPattern: 'snapdragon|x elite|x plus' },
      ],
    },
    {
      groupKey: 'ram',
      groupLabel: 'Dung lượng RAM',
      filterType: 'multiselect',
      options: ['8GB', '16GB', '32GB', '64GB'].map((r) => ({
        id: r.toLowerCase(),
        label: r,
        queryPattern: r,
      })),
    },
    {
      groupKey: 'feature',
      groupLabel: 'Tính năng & Tiện ích nổi bật',
      filterType: 'multiselect',
      options: [
        { id: 'screen_high_hz', label: 'Màn hình tần số cao (≥ 90Hz / 120Hz)', specKey: 'refresh_rate', operator: '>=', value: 90, queryPattern: '90hz|120hz|144hz|165hz' },
        { id: 'screen_large', label: 'Màn hình lớn (≥ 15.6 inch)', specKey: 'screen_size', operator: '>=', value: 15.6 },
        { id: 'screen_compact', label: 'Màn hình gọn nhẹ (≤ 14.0 inch)', specKey: 'screen_size', operator: '<=', value: 14.0 },
        { id: 'pin_high', label: 'Pin dung lượng cao (≥ 50 Wh)', specKey: 'battery', operator: '>=', value: 50 },
        { id: 'ultra_light', label: 'Mỏng nhẹ di động (≤ 1.5 kg)', specKey: 'weight', operator: '<=', value: 1.5 },
        { id: 'discrete_gpu', label: 'Có Card đồ họa rời (RTX / GTX)', specKey: 'gpu', queryPattern: 'rtx|gtx|geforce|radeon rx|dedicated' },
      ],
    },
  ];
};

export const SearchResultsPage: React.FC = () => {
  const [searchParams, setSearchParams] = useSearchParams();
  const navigate = useNavigate();
  const location = useLocation();
  const queryParam = searchParams.get('q') || '';
  const [user, setUser] = useState(getAuthUser());

  const [queryInput, setQueryInput] = useState(queryParam);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<SearchResponse | null>(null);

  // Progressive loading & Display layout
  const [displayedCount, setDisplayedCount] = useState<number>(6);
  const [layoutView, setLayoutView] = useState<'list' | 'grid'>('list');

  const mapPrefToAlgoPreset = (pref: AiPreferences['priority']): AlgoPreset => {
    if (pref === 'price') return 'price';
    if (pref === 'specs') return 'spec';
    return 'balanced';
  };

  // Algorithm MCDM Presets & Sorting (khởi tạo mặc định từ Tùy chọn AI cá nhân)
  const [algoPreset, setAlgoPreset] = useState<AlgoPreset>(() =>
    mapPrefToAlgoPreset(getAiPreferences().priority)
  );
  const [sortOrder, setSortOrder] = useState<SortOrder>('score');

  // Sidebar Facet Filters
  const [activePricePresetIndex, setActivePricePresetIndex] = useState<number | null>(null);
  const [customMinPrice, setCustomMinPrice] = useState<number | null>(null);
  const [customMaxPrice, setCustomMaxPrice] = useState<number | null>(null);
  const [selectedBrands, setSelectedBrands] = useState<Set<string>>(new Set());
  const [selectedRams, setSelectedRams] = useState<Set<string>>(new Set());
  const [selectedChips, setSelectedChips] = useState<Set<string>>(new Set());
  const [selectedFeatures, setSelectedFeatures] = useState<Set<string>>(new Set());

  // Compare IDs list
  const [compareIds, setCompareIds] = useState<number[]>(getCompareIds());

  // Edit Criteria Modal
  const [isEditModalOpen, setIsEditModalOpen] = useState(false);
  const [editBrand, setEditBrand] = useState<string>('');
  const [editBudgetMax, setEditBudgetMax] = useState<string>('');
  const [editRam, setEditRam] = useState<string>('');
  const [editTarget, setEditTarget] = useState<string>('');
  const [editScreenHz, setEditScreenHz] = useState<string>('');
  const [editBattery, setEditBattery] = useState<string>('');
  const [editCamera, setEditCamera] = useState<string>('');
  const [editWeight, setEditWeight] = useState<string>('');
  const [toastMessage, setToastMessage] = useState<string | null>(null);

  // Deduplication guard against React 18 StrictMode duplicate invocations
  const lastSearchedQueryRef = useRef<string>('');

  useEffect(() => {
    const handleCompareUpdate = () => {
      setCompareIds(getCompareIds());
    };
    const handleAuthUpdate = () => {
      setUser(getAuthUser());
      setCompareIds(getCompareIds());
      setAlgoPreset(mapPrefToAlgoPreset(getAiPreferences().priority));
    };
    const handleAiPrefsUpdate = () => {
      setAlgoPreset(mapPrefToAlgoPreset(getAiPreferences().priority));
    };
    window.addEventListener('compare-updated', handleCompareUpdate);
    window.addEventListener('auth-updated', handleAuthUpdate);
    window.addEventListener('ai-prefs-updated', handleAiPrefsUpdate);
    return () => {
      window.removeEventListener('compare-updated', handleCompareUpdate);
      window.removeEventListener('auth-updated', handleAuthUpdate);
      window.removeEventListener('ai-prefs-updated', handleAiPrefsUpdate);
    };
  }, []);

  const showToast = (msg: string) => {
    setToastMessage(msg);
    setTimeout(() => setToastMessage(null), 3000);
  };

  const fetchResults = async (text: string) => {
    if (!text.trim()) return;
    setLoading(true);
    setError(null);
    try {
      const data = await searchApi.searchProducts(text.trim());
      setResult(data);
      setDisplayedCount(6);

      // Populate edit criteria modal values from extractedCriteria
      if (data.extractedCriteria) {
        setEditBrand(data.extractedCriteria.brand || '');
        setEditBudgetMax(data.extractedCriteria.budgetMax ? String(data.extractedCriteria.budgetMax) : '');
        setEditRam(data.extractedCriteria.requiredSpecs?.ram || '');
        setEditTarget(data.extractedCriteria.target || '');
        setEditScreenHz(data.extractedCriteria.requiredSpecs?.refresh_rate || '');
        setEditBattery(data.extractedCriteria.requiredSpecs?.battery || '');
        setEditCamera(data.extractedCriteria.requiredSpecs?.camera || data.extractedCriteria.requiredSpecs?.rear_camera || '');
        setEditWeight(data.extractedCriteria.requiredSpecs?.weight || '');
      }

      // Add to search history
      addSearchHistory(
        text.trim(),
        data.extractedCriteria?.categoryCode,
        data.extractedCriteria?.target,
        data.extractedCriteria?.budgetMax,
        data.totalMatched ?? (data.results ? data.results.length : 0)
      );
    } catch (err: any) {
      console.error('Search error:', err);
      const apiMsg = err?.response?.data?.detail || err?.response?.data?.message;
      if (typeof apiMsg === 'string' && apiMsg.trim().length > 0 && !apiMsg.trim().startsWith('<')) {
        setError(apiMsg.trim());
      } else {
        setError('Đã có lỗi xảy ra trong quá trình phân tích truy vấn. Vui lòng thử lại.');
      }
    } finally {
      setLoading(false);
    }
  };

  const handleSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    const nextQ = queryInput.trim();
    if (!nextQ) return;
    resetAllFilters(false);
    if (nextQ === queryParam.trim()) {
      fetchResults(nextQ);
    } else {
      setSearchParams({ q: nextQ });
    }
  };

  const formatVnd = (price: number) => {
    return new Intl.NumberFormat('vi-VN').format(price) + ' đ';
  };

  // Category Detection (hỗ trợ ngành hàng động từ backend)
  const category = useMemo<string>(() => {
    const rawCatCode = (result?.extractedCriteria?.categoryCode || '').trim().toLowerCase();
    if (rawCatCode) {
      if (rawCatCode.includes('phone') || rawCatCode.includes('thoai') || rawCatCode.includes('mobile')) {
        return 'phone';
      }
      if (rawCatCode.includes('laptop') || rawCatCode.includes('may tinh') || rawCatCode.includes('macbook')) {
        return 'laptop';
      }
      return rawCatCode;
    }
    const q = queryParam.toLowerCase();
    if (q.includes('điện thoại') || q.includes('dien thoai') || q.includes('phone') || q.includes('iphone') || q.includes('smartphone')) {
      return 'phone';
    }
    if (q.includes('laptop') || q.includes('máy tính xách tay') || q.includes('may tinh') || q.includes('macbook')) {
      return 'laptop';
    }
    if (result?.results && result.results.length > 0) {
      const firstName = getProductName(result.results[0]).toLowerCase();
      if (firstName.includes('điện thoại') || firstName.includes('phone') || firstName.includes('galaxy') || firstName.includes('iphone') || firstName.includes('redmi')) {
        return 'phone';
      }
    }
    return 'laptop';
  }, [result, queryParam]);

  // Dynamic Facets loaded from Backend API (with Metadata Fallback)
  const [facetGroups, setFacetGroups] = useState<CategoryFacetDTO[]>(() => getDefaultFacets(category));

  useEffect(() => {
    let isMounted = true;
    categoryApi
      .getCategoryFacets(category)
      .then((res) => {
        if (isMounted && res && res.length > 0) {
          setFacetGroups(res);
        }
      })
      .catch(() => {
        if (isMounted) {
          setFacetGroups(getDefaultFacets(category));
        }
      });
    return () => {
      isMounted = false;
    };
  }, [category]);

  const priceGroup = useMemo(() => facetGroups.find((g) => g.groupKey === 'price'), [facetGroups]);
  const chipGroup = useMemo(() => facetGroups.find((g) => g.groupKey === 'chipset'), [facetGroups]);
  const ramGroup = useMemo(() => facetGroups.find((g) => g.groupKey === 'ram'), [facetGroups]);
  const featureGroup = useMemo(() => facetGroups.find((g) => g.groupKey === 'feature'), [facetGroups]);

  // Dynamic brand extraction & counts
  const brandCounts = useMemo(() => {
    const counts: Record<string, number> = {};
    if (!result?.results) return counts;
    result.results.forEach((p) => {
      if (p.brand) {
        const b = p.brand.trim();
        counts[b] = (counts[b] || 0) + 1;
      }
    });
    return counts;
  }, [result]);

  const sortedBrands = useMemo(() => {
    return Object.keys(brandCounts).sort((a, b) => brandCounts[b] - brandCounts[a]);
  }, [brandCounts]);

  // Dynamic chip family counts
  const chipCounts = useMemo(() => {
    const counts: Record<string, number> = {};
    if (!result?.results || !chipGroup) return counts;
    result.results.forEach((p) => {
      const specs = getSpecs(p);
      chipGroup.options.forEach((opt) => {
        if (testFacetOptionMatch(p, specs, opt)) {
          counts[opt.id] = (counts[opt.id] || 0) + 1;
        }
      });
    });
    return counts;
  }, [result, chipGroup]);

  // Dynamic feature counts
  const featureCounts = useMemo(() => {
    const counts: Record<string, number> = {};
    if (!result?.results || !featureGroup) return counts;
    result.results.forEach((p) => {
      const specs = getSpecs(p);
      featureGroup.options.forEach((opt) => {
        if (testFacetOptionMatch(p, specs, opt)) {
          counts[opt.id] = (counts[opt.id] || 0) + 1;
        }
      });
    });
    return counts;
  }, [result, featureGroup]);

  // Reset all filters
  const resetAllFilters = (notify = false) => {
    setActivePricePresetIndex(null);
    setCustomMinPrice(null);
    setCustomMaxPrice(null);
    setSelectedBrands(new Set());
    setSelectedRams(new Set());
    setSelectedChips(new Set());
    setSelectedFeatures(new Set());
    setDisplayedCount(6);
    if (notify) {
      showToast('Đã thiết lập lại bộ lọc!');
    }
  };

  useEffect(() => {
    const cleanQ = queryParam.trim();
    if (cleanQ && lastSearchedQueryRef.current !== cleanQ) {
      lastSearchedQueryRef.current = cleanQ;
      setQueryInput(cleanQ);
      resetAllFilters(false);
      fetchResults(cleanQ);
    }
  }, [queryParam]);

  // Toggle filter helpers
  const handlePricePresetSelect = (idx: number) => {
    if (activePricePresetIndex === idx) {
      setActivePricePresetIndex(null);
      setCustomMinPrice(null);
      setCustomMaxPrice(null);
    } else {
      const presets = priceGroup?.options || [];
      const preset = presets[idx];
      if (preset) {
        setActivePricePresetIndex(idx);
        setCustomMinPrice(preset.min != null ? preset.min : null);
        setCustomMaxPrice(preset.max != null ? preset.max : null);
      }
    }
    setDisplayedCount(6);
  };

  const toggleBrand = (b: string) => {
    const bLower = b.toLowerCase();
    const next = new Set(selectedBrands);
    if (next.has(bLower)) next.delete(bLower);
    else next.add(bLower);
    setSelectedBrands(next);
    setDisplayedCount(6);
  };

  const toggleRam = (r: string) => {
    const next = new Set(selectedRams);
    if (next.has(r)) next.delete(r);
    else next.add(r);
    setSelectedRams(next);
    setDisplayedCount(6);
  };

  const toggleChip = (id: string) => {
    const next = new Set(selectedChips);
    if (next.has(id)) next.delete(id);
    else next.add(id);
    setSelectedChips(next);
    setDisplayedCount(6);
  };

  const toggleFeature = (id: string) => {
    const next = new Set(selectedFeatures);
    if (next.has(id)) next.delete(id);
    else next.add(id);
    setSelectedFeatures(next);
    setDisplayedCount(6);
  };

  // MCDM / SAW Multi-Criteria Decision Making scoring & filtering pipeline
  const processedProducts = useMemo(() => {
    if (!result?.results || result.results.length === 0) return [];

    // 1. Log-scale price Min / Max & Bayesian Rating pool stats (matching Backend RankingService)
    let minLogPrice = Infinity;
    let maxLogPrice = -Infinity;
    const validRatings: number[] = [];
    result.results.forEach((item) => {
      if (item.price != null && item.price > 0) {
        const lp = Math.log(item.price);
        if (lp < minLogPrice) minLogPrice = lp;
        if (lp > maxLogPrice) maxLogPrice = lp;
      }
      if (item.avgRating != null && !Number.isNaN(Number(item.avgRating))) {
        validRatings.push(Number(item.avgRating));
      }
    });

    const BAYES_M = 10.0;
    const poolMeanRating =
      validRatings.length > 0
        ? validRatings.reduce((acc, v) => acc + v, 0) / validRatings.length
        : 4.0;
    let minBayes = Infinity;
    let maxBayes = -Infinity;
    const computeBayesRating = (item: RankedProduct): number | null => {
      if (item.avgRating == null || Number.isNaN(Number(item.avgRating))) return null;
      const r = Number(item.avgRating);
      const v = item.reviewCount != null && item.reviewCount > 0 ? Number(item.reviewCount) : 5.0;
      return (v * r + BAYES_M * poolMeanRating) / (v + BAYES_M);
    };
    result.results.forEach((item) => {
      const b = computeBayesRating(item);
      if (b != null) {
        if (b < minBayes) minBayes = b;
        if (b > maxBayes) maxBayes = b;
      }
    });

    // 2. Filter items by facets
    const filtered = result.results.filter((item) => {
      const p = item.price || 0;
      if (customMinPrice != null && p < customMinPrice) return false;
      if (customMaxPrice != null && p > customMaxPrice) return false;

      // Brand
      if (selectedBrands.size > 0) {
        const b = (item.brand || '').toLowerCase().trim();
        if (!selectedBrands.has(b)) return false;
      }

      const specs = getSpecs(item);
      const nameLower = getProductName(item).toLowerCase();

      // RAM (so khớp chính xác giá trị RAM số, tránh match nhầm dung lượng bộ nhớ 128GB/256GB/64GB)
      if (selectedRams.size > 0) {
        const rawSpecRam = specs.ram ?? specs.RAM;
        const specRamMatch = rawSpecRam != null ? String(rawSpecRam).match(/\d+/) : null;
        const specRamNum = specRamMatch ? parseInt(specRamMatch[0], 10) : NaN;
        let ramMatched = false;
        for (const selRam of selectedRams) {
          const selNum = parseInt(selRam.replace(/\D/g, ''), 10);
          if (Number.isNaN(selNum)) continue;
          if (!Number.isNaN(specRamNum) && specRamNum > 0) {
            if (specRamNum === selNum) {
              ramMatched = true;
              break;
            }
          } else {
            const nameSlashMatch = nameLower.match(/(?:^|\s|-)(\d+)\s*gb\s*\//);
            const nameExplicitRamMatch = nameLower.match(/\bram\s*(\d+)\s*gb\b/);
            const parsedNameRam = nameExplicitRamMatch
              ? parseInt(nameExplicitRamMatch[1], 10)
              : nameSlashMatch
                ? parseInt(nameSlashMatch[1], 10)
                : NaN;
            if (!Number.isNaN(parsedNameRam) && parsedNameRam === selNum) {
              ramMatched = true;
              break;
            }
          }
        }
        if (!ramMatched) return false;
      }

      // Chip (Dynamic Metadata Match)
      if (selectedChips.size > 0 && chipGroup) {
        let chipMatched = false;
        for (const chipId of selectedChips) {
          const opt = chipGroup.options.find((c) => c.id === chipId);
          if (opt && testFacetOptionMatch(item, specs, opt)) {
            chipMatched = true;
            break;
          }
        }
        if (!chipMatched) return false;
      }

      // Feature (Dynamic Metadata Match)
      if (selectedFeatures.size > 0 && featureGroup) {
        let featMatched = false;
        for (const featId of selectedFeatures) {
          const opt = featureGroup.options.find((f) => f.id === featId);
          if (opt && testFacetOptionMatch(item, specs, opt)) {
            featMatched = true;
            break;
          }
        }
        if (!featMatched) return false;
      }

      return true;
    });

    // 3. Score items with SAW / MCDM
    const computeHardwareStrength = (item: RankedProduct): number => {
      const sp = getSpecs(item);
      const nameStr = getProductName(item).toLowerCase();
      const brandStr = (item.brand || '').toLowerCase();
      const osStr = String(sp.os || '').toLowerCase();
      const screenNum = sp.screen_size != null ? parseFloat(String(sp.screen_size)) : NaN;
      const isFeaturePhone =
        /series\s*30|s30\+|kaios|mocor|rtos/.test(osStr) ||
        (!Number.isNaN(screenNum) && screenNum > 0 && screenNum < 4.5) ||
        (sp.ram == null && sp.storage == null && sp.camera == null &&
          (brandStr === 'masstel' || /cục gạch|phổ thông|\bizi\b|\bfami\b|nokia\s*(105|106|110|215|220)/.test(nameStr)));
      if (isFeaturePhone) {
        return 0.10;
      }

      const isIos = osStr.includes('ios') || brandStr.includes('iphone') || nameStr.includes('iphone');
      const rawChip = String(sp.cpu || sp.chipset || '').toLowerCase();
      const cpuStr = `${rawChip} ${nameStr}`.toLowerCase();
      const isAppleDevice =
        isIos ||
        brandStr.includes('apple') ||
        brandStr.includes('mac') ||
        nameStr.includes('macbook') ||
        rawChip.includes('apple') ||
        rawChip.includes('bionic');

      let ramVal = typeof sp.ram === 'number' ? sp.ram : parseFloat(String(sp.ram || ''));
      if (Number.isNaN(ramVal)) {
        const ramMatch = nameStr.match(/(\d+)\s*gb/i);
        ramVal = ramMatch ? parseInt(ramMatch[1], 10) : (isIos ? (cpuStr.includes('pro') ? 12 : 8) : 0);
      }
      const ramScore = ramVal >= 32 ? 1.0 : ramVal >= 16 ? 0.90 : ramVal >= 12 ? 0.80 : ramVal >= 8 ? 0.68 : ramVal >= 6 ? 0.52 : 0.30;

      const stoDirect = typeof sp.storage === 'number' ? sp.storage : parseFloat(String(sp.storage || ''));
      let stoGb = !Number.isNaN(stoDirect) ? stoDirect : 0;
      if (stoGb <= 0) {
        const storageRaw = String(sp.storage || sp.ssd || sp.rom || nameStr).toLowerCase();
        const tbMatch = storageRaw.match(/(\d+(?:\.\d+)?)\s*tb/);
        const gbMatch = storageRaw.match(/(\d+)\s*gb/);
        if (tbMatch) stoGb = parseFloat(tbMatch[1]) * 1024;
        else if (gbMatch) stoGb = parseInt(gbMatch[1], 10);
      }
      const storageScore = stoGb >= 512 ? 0.95 : stoGb >= 256 ? 0.85 : stoGb >= 128 ? 0.70 : stoGb >= 64 ? 0.45 : 0.25;

      let chipScore = 0.5;
      if (
        (isAppleDevice && /(?<![a-z0-9])(a19|a18(?:\s*pro)?|m[45]|m3\s*(?:pro|max))(?![a-z0-9])/.test(cpuStr)) ||
        /(snapdragon\s*8\s*(elite|gen\s*[34])|dimensity\s*9[345]00|exynos\s*2[456]00|ultra\s*9|i9|ryzen\s*9)/.test(cpuStr)
      ) {
        chipScore = 1.0;
      } else if (
        (isAppleDevice && /(?<![a-z0-9])(a17|a16|m3|m2)(?![a-z0-9])/.test(cpuStr)) ||
        /(snapdragon\s*8|snapdragon\s*7|dimensity\s*9|dimensity\s*8|dimensity\s*7400|dimensity\s*7100|exynos\s*1[45]80|ultra\s*7|core\s*7|i7|ryzen\s*7)/.test(cpuStr)
      ) {
        chipScore = 0.85;
      } else if (
        (isAppleDevice && /(?<![a-z0-9])m1(?![a-z0-9])/.test(cpuStr)) ||
        /(snapdragon\s*6|dimensity\s*[67]|exynos\s*13|helio\s*g[12]00|ultra\s*5|core\s*5|i5|ryzen\s*5)/.test(cpuStr)
      ) {
        chipScore = 0.68;
      } else if (/(unisoc\s*t1|unisoc\s*ums)/.test(cpuStr)) {
        chipScore = 0.15;
      }

      const hzDirect = typeof sp.refresh_rate === 'number' ? sp.refresh_rate : parseFloat(String(sp.refresh_rate || ''));
      const hzMatch = String(sp.refresh_rate || sp.screen || sp.display || '').match(/(\d+)\s*hz/i);
      const hzVal = !Number.isNaN(hzDirect) ? hzDirect : (hzMatch ? parseInt(hzMatch[1], 10) : 0);
      const hzScore = hzVal >= 120 ? 0.95 : hzVal >= 90 ? 0.75 : 0.55;

      return 0.35 * ramScore + 0.35 * chipScore + 0.15 * storageScore + 0.15 * hzScore;
    };

    const scored = filtered.map((item) => {
      const effectiveBackendSpec = Math.max(
        0.0,
        Math.min(1.0, item.effectiveSpecScore ?? item.specMatchScore ?? item.score ?? 0)
      );
      const explicitBackendSpec = Math.max(
        0.0,
        Math.min(1.0, item.specMatchScore ?? item.effectiveSpecScore ?? item.score ?? 0)
      );
      const hwStrength = computeHardwareStrength(item);
      const sSpec = algoPreset === 'spec'
        ? Math.max(0.0, Math.min(1.0, 0.55 * explicitBackendSpec + 0.45 * hwStrength))
        : effectiveBackendSpec;

      let sPrice = 0.0;
      const price = item.price || 0;
      const targetBudget = result.extractedCriteria?.targetBudget;
      if (price > 0 && targetBudget && targetBudget > 0 && algoPreset !== 'price') {
        const logRatio = Math.log(price / targetBudget);
        sPrice = Math.max(0.0, Math.min(1.0, Math.exp(-Math.pow(logRatio / 0.35, 2))));
      } else if (price > 0 && Number.isFinite(minLogPrice) && Number.isFinite(maxLogPrice)) {
        if (Math.abs(maxLogPrice - minLogPrice) < 1e-9) {
          sPrice = 1.0;
        } else {
          const lp = Math.log(price);
          sPrice = Math.max(0.0, Math.min(1.0, (maxLogPrice - lp) / (maxLogPrice - minLogPrice)));
        }
      }

      const hasRating = item.avgRating != null;
      const ratingNum = hasRating ? Number(item.avgRating) : null;
      const bayes = computeBayesRating(item);
      let sRating = 0.5;
      if (bayes != null && Number.isFinite(minBayes) && Number.isFinite(maxBayes)) {
        sRating = Math.abs(maxBayes - minBayes) < 1e-9
          ? Math.max(0.0, Math.min(1.0, bayes / 5.0))
          : Math.max(0.0, Math.min(1.0, (bayes - minBayes) / (maxBayes - minBayes)));
      } else if (validRatings.length > 0) {
        sRating = 0.0;
      }

      let composite: number;
      let score100: number;
      let reasoning = item.reasoning;

      if (algoPreset === 'balanced') {
        composite = item.score != null ? Number(item.score) : 0;
        score100 = Math.max(0, Math.min(100, Math.round(composite * 100)));
        reasoning = reasoning || 'Đề xuất tối ưu theo điểm tổng hợp đa tiêu chí MCDM từ hệ thống.';
      } else {
        let wSpec = 0.60, wPrice = 0.20, wRating = 0.20;
        if (algoPreset === 'price') {
          wSpec = 0.20; wPrice = 0.60; wRating = 0.20;
        } else if (algoPreset === 'review') {
          wSpec = 0.25; wPrice = 0.25; wRating = 0.50;
        }
        composite = (wSpec * sSpec) + (wPrice * sPrice) + (wRating * sRating);
        score100 = Math.max(0, Math.min(100, Math.round(composite * 100)));

        const ratingLabel = ratingNum != null ? `${ratingNum.toFixed(1)}/5 sao` : 'Chưa có đánh giá';
        if (algoPreset === 'price') {
          if (sPrice >= 0.95 && ratingNum != null && ratingNum < 4.2) {
            reasoning = `Mức giá ${formatVnd(price)} tiết kiệm chi phí hàng đầu (tối ưu giá ${Math.round(sPrice * 100)}%). Điểm đánh giá thực tế đạt ${ratingLabel}, thuật toán cân đối để tránh đánh đổi độ bền.`;
          } else if (sPrice >= 0.85) {
            reasoning = `Mức giá ${formatVnd(price)} cực kỳ mềm và tối ưu chi phí, đạt điểm tương thích giá ${Math.round(sPrice * 100)}% trong phân khúc.`;
          } else {
            reasoning = `Mức giá ${formatVnd(price)} hợp lý, đạt điểm giá ${Math.round(sPrice * 100)}% cùng độ hài lòng ${ratingLabel}.`;
          }
        } else if (algoPreset === 'spec') {
          reasoning = `Cấu hình phần cứng tối ưu hiệu năng với điểm kỹ thuật ${Math.round(sSpec * 100)}%, đáp ứng tác vụ chuyên sâu.`;
        } else {
          reasoning = `Đánh giá thực tế từ người dùng: ${ratingLabel}, bảo đảm độ tin cậy và trải nghiệm ổn định.`;
        }
      }

      return {
        ...item,
        calculatedComposite: composite,
        calculatedScorePercent: score100,
        calculatedReasoning: reasoning,
        sSpec,
        sPrice,
        sRating,
      };
    });

    // 4. Sort
    if (sortOrder === 'score') {
      if (algoPreset === 'balanced') {
        scored.sort(
          (a, b) =>
            (a.rankPosition ?? Number.MAX_SAFE_INTEGER) - (b.rankPosition ?? Number.MAX_SAFE_INTEGER) ||
            b.calculatedComposite - a.calculatedComposite
        );
      } else {
        scored.sort((a, b) => b.calculatedComposite - a.calculatedComposite);
      }
    } else if (sortOrder === 'price_asc') {
      scored.sort((a, b) => (a.price || 0) - (b.price || 0));
    } else if (sortOrder === 'price_desc') {
      scored.sort((a, b) => (b.price || 0) - (a.price || 0));
    } else if (sortOrder === 'rating') {
      scored.sort((a, b) => (Number(b.avgRating) || 0) - (Number(a.avgRating) || 0));
    }

    return scored;
  }, [result, customMinPrice, customMaxPrice, selectedBrands, selectedRams, selectedChips, selectedFeatures, algoPreset, sortOrder, chipGroup, featureGroup]);

  const visibleProducts = useMemo(() => {
    return processedProducts.slice(0, displayedCount);
  }, [processedProducts, displayedCount]);

  const getRankBadge = (pos: number) => {
    if (pos === 1) {
      return (
        <span className="inline-flex items-center gap-1 px-3 py-1 rounded-xl bg-amber-400 text-amber-950 font-black text-xs border-2 border-warm-border shadow-brutal-xs">
          <Trophy className="w-3.5 h-3.5 fill-current" />
          <span>Top 1 Phù Hợp Nhất</span>
        </span>
      );
    }
    if (pos === 2) {
      return (
        <span className="inline-flex items-center gap-1 px-2.5 py-1 rounded-xl bg-slate-200 text-slate-800 font-extrabold text-xs border border-warm-border">
          <span>Top 2 Cân Nhắc</span>
        </span>
      );
    }
    if (pos === 3) {
      return (
        <span className="inline-flex items-center gap-1 px-2.5 py-1 rounded-xl bg-amber-100 text-amber-900 font-bold text-xs border border-warm-border">
          <span>Top 3</span>
        </span>
      );
    }
    return (
      <span className="inline-flex items-center px-2 py-0.5 rounded-lg bg-warm-bg text-warm-muted font-bold text-xs border border-warm-border">
        <span>#{pos}</span>
      </span>
    );
  };

  const handleApplyCriteriaEdit = (e: React.FormEvent) => {
    e.preventDefault();
    if (!result) return;

    const newQueryTerms: string[] = [];
    if (editBrand) newQueryTerms.push(editBrand);
    if (category === 'phone') newQueryTerms.push('điện thoại');
    else newQueryTerms.push('laptop');

    if (editTarget) newQueryTerms.push(editTarget);
    if (editBudgetMax) {
      const budgetNum = parseInt(editBudgetMax.replace(/\D/g, ''), 10);
      if (!isNaN(budgetNum)) {
        newQueryTerms.push(`dưới ${Math.round(budgetNum / 1000000)} triệu`);
      }
    }
    if (editRam) newQueryTerms.push(`RAM ${editRam}`);
    if (editScreenHz) newQueryTerms.push(editScreenHz);
    if (editBattery) newQueryTerms.push(`pin ${editBattery}`);
    if (category === 'phone' && editCamera) newQueryTerms.push(`camera ${editCamera}`);
    if (category === 'laptop' && editWeight) newQueryTerms.push(`nặng ${editWeight}`);

    const generatedQuery = newQueryTerms.join(', ');
    setIsEditModalOpen(false);
    showToast('Đang cập nhật tìm kiếm theo tiêu chí mới...');
    resetAllFilters(false);
    setSearchParams({ q: generatedQuery });
  };

  return (
    <div className="space-y-6 py-4">
      {/* Toast Notification */}
      {toastMessage && (
        <div className="fixed top-20 right-4 z-50 bg-emerald-500 text-white font-extrabold px-4 py-2.5 rounded-xl border-2 border-warm-border shadow-brutal-md text-xs sm:text-sm animate-bounce">
          {toastMessage}
        </div>
      )}

      {/* 1. Search Omnibox */}
      <section className="brutal-card p-4 bg-warm-surface">
        <form onSubmit={handleSubmit} className="flex flex-col sm:flex-row items-stretch sm:items-center gap-3">
          <div className="hidden sm:flex w-10 h-10 rounded-xl bg-amber-200 border-2 border-warm-border items-center justify-center text-warm-text shadow-brutal-xs shrink-0">
            <Search className="w-5 h-5 text-amber-900" />
          </div>

          <div className="flex-1 relative flex items-center">
            <input
              type="text"
              value={queryInput}
              onChange={(e) => setQueryInput(e.target.value)}
              placeholder="Nhập câu hỏi tìm kiếm tự nhiên, ví dụ: 'Laptop lập trình web tầm 20 đến 25 triệu, RAM 16GB'..."
              className="w-full pl-4 pr-4 py-2.5 rounded-xl border-2 border-warm-border bg-warm-bg text-warm-text font-bold text-xs sm:text-sm focus:outline-none focus:bg-white focus:border-amber-500 shadow-brutal-xs"
            />
          </div>

          <button
            type="submit"
            disabled={loading}
            className="brutal-btn px-6 py-2.5 text-xs sm:text-sm font-extrabold shadow-brutal shrink-0 disabled:opacity-50 cursor-pointer"
          >
            {loading ? <Loader2 className="w-4 h-4 animate-spin" /> : <Sparkles className="w-4 h-4" />}
            <span>{loading ? 'Đang phân tích...' : 'Phân tích & Tìm'}</span>
          </button>
        </form>
      </section>

      {/* Loading Skeleton Banner */}
      {loading && (
        <div className="brutal-card p-8 bg-warm-surface text-center space-y-4">
          <div className="w-12 h-12 rounded-2xl bg-amber-200 border-2 border-warm-border flex items-center justify-center text-amber-900 mx-auto shadow-brutal-xs">
            <Loader2 className="w-6 h-6 animate-spin text-amber-600" />
          </div>

          <div className="space-y-1">
            <h3 className="font-extrabold text-lg text-warm-text">Google Gemini đang phân tích truy vấn...</h3>
            <p className="text-xs text-warm-muted">
              Đang trích xuất ràng buộc ngôn ngữ tự nhiên → Lọc qua CSDL PostgreSQL GIN Index → Tính điểm xếp hạng Weighted Scoring.
            </p>
          </div>
        </div>
      )}

      {/* Error Banner */}
      {error && !loading && (
        <div className="brutal-card p-4 bg-rose-50 border-rose-500 text-rose-900 flex items-center gap-3">
          <AlertCircle className="w-5 h-5 text-rose-600 shrink-0" />
          <p className="text-xs font-bold">{error}</p>
        </div>
      )}

      {/* 2. LLM Intent Extraction Banner */}
      {result && !loading && (
        <section className="brutal-card p-5 sm:p-6 bg-warm-surface space-y-4">
          {/* Top Meta */}
          <div className="flex flex-wrap items-center justify-between gap-3 pb-3 border-b-2 border-warm-border/10">
            <div className="flex items-center gap-2">
              <span className="inline-flex items-center gap-1.5 px-3 py-1 rounded-full border border-warm-border bg-amber-100 text-amber-950 font-extrabold text-xs shadow-brutal-xs">
                <span className="w-2 h-2 rounded-full bg-emerald-500 animate-pulse"></span>
                Google Gemini • Tiêu chí đã trích xuất
              </span>
              <span className="text-xs text-warm-muted font-semibold hidden md:inline">
                Tìm thấy <strong>{result.totalMatched}</strong> sản phẩm ứng viên
              </span>
            </div>

            <div className="flex items-center gap-3 text-xs">
              {user && getAuthToken() && user.role?.toLowerCase().includes('admin') && (
                <Link
                  to="/admin/llm-logs"
                  className="text-xs font-bold text-amber-700 hover:underline flex items-center gap-1"
                >
                  <span>Xem log LLM</span>
                  <ArrowRight className="w-3 h-3" />
                </Link>
              )}
              <div className="flex items-center gap-2">
                <span className="text-warm-muted font-medium">Độ khớp nhu cầu:</span>
                <span className="px-2.5 py-0.5 rounded-md bg-emerald-100 text-emerald-900 border border-emerald-400 font-extrabold text-xs">
                  {processedProducts.length > 0 ? `${processedProducts[0]?.calculatedScorePercent || 98}% Tự tin` : '0% Trùng khớp'}
                </span>
              </div>
            </div>
          </div>

          {/* Current Query Title */}
          <div className="flex flex-col md:flex-row md:items-center justify-between gap-3">
            <div>
              <span className="text-[11px] font-bold uppercase tracking-wider text-warm-muted block mb-0.5">
                Câu hỏi gốc từ bạn:
              </span>
              <h1 className="text-base sm:text-lg font-extrabold text-warm-text tracking-tight flex items-center gap-1">
                <span className="text-amber-600 font-serif text-xl">&ldquo;</span>
                <span>{queryParam}</span>
                <span className="text-amber-600 font-serif text-xl">&rdquo;</span>
              </h1>
            </div>

            <button
              type="button"
              onClick={() => setIsEditModalOpen(true)}
              className="brutal-btn self-start md:self-auto px-3.5 py-1.5 text-xs font-bold shadow-brutal-xs flex items-center gap-1.5 cursor-pointer"
            >
              <Edit3 className="w-3.5 h-3.5" />
              <span>Sửa tiêu chí AI</span>
            </button>
          </div>

          {/* Extracted Pills Row */}
          <div className="pt-3 border-t border-warm-border/10">
            <div className="text-[11px] font-extrabold text-warm-muted uppercase tracking-wider mb-2">
              Các ràng buộc hệ thống đã trích xuất &amp; áp dụng xếp hạng:
            </div>
            <div className="flex flex-wrap items-center gap-2 text-xs">
              <div className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-sky-100 border-2 border-warm-border font-extrabold text-sky-950 shadow-brutal-xs">
                <span className="text-warm-muted font-medium">Ngành hàng:</span>
                <span className="uppercase">{category === 'phone' ? 'Điện thoại' : 'Laptop'}</span>
              </div>

              {result.extractedCriteria?.brand && (
                <div className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-rose-100 border-2 border-warm-border font-extrabold text-rose-950 shadow-brutal-xs">
                  <span className="text-warm-muted font-medium">Thương hiệu:</span>
                  <span className="uppercase">{result.extractedCriteria.brand}</span>
                  <button
                    type="button"
                    onClick={() => setIsEditModalOpen(true)}
                    className="hover:text-rose-700 ml-1 font-bold cursor-pointer"
                    title="Chỉnh sửa thương hiệu"
                  >
                    ✎
                  </button>
                </div>
              )}

              {result.extractedCriteria?.excludedBrands && result.extractedCriteria.excludedBrands.length > 0 && (
                <div className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-red-100 border-2 border-warm-border font-extrabold text-red-950 shadow-brutal-xs">
                  <span className="text-warm-muted font-medium">Loại trừ hãng:</span>
                  <span className="uppercase">{result.extractedCriteria.excludedBrands.join(', ')}</span>
                </div>
              )}

              {(result.extractedCriteria?.budgetMin || result.extractedCriteria?.budgetMax || result.extractedCriteria?.targetBudget) && (
                <div className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-emerald-100 border-2 border-warm-border font-extrabold text-emerald-950 shadow-brutal-xs">
                  <span className="text-warm-muted font-medium">Ngân sách:</span>
                  <span>
                    {result.extractedCriteria.targetBudget
                      ? `Tầm ${formatVnd(result.extractedCriteria.targetBudget)} (${
                          result.extractedCriteria.budgetMin ? formatVnd(result.extractedCriteria.budgetMin) : '0'
                        } — ${
                          result.extractedCriteria.budgetMax ? formatVnd(result.extractedCriteria.budgetMax) : 'Không giới hạn'
                        })`
                      : `${result.extractedCriteria.budgetMin ? formatVnd(result.extractedCriteria.budgetMin) : '0'} — ${
                          result.extractedCriteria.budgetMax ? formatVnd(result.extractedCriteria.budgetMax) : 'Không giới hạn'
                        }`}
                  </span>
                  <button
                    type="button"
                    onClick={() => setIsEditModalOpen(true)}
                    className="hover:text-amber-700 ml-1 font-bold cursor-pointer"
                    title="Chỉnh sửa"
                  >
                    ✎
                  </button>
                </div>
              )}

              {result.extractedCriteria?.target && (
                <div className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-purple-100 border-2 border-warm-border font-extrabold text-purple-950 shadow-brutal-xs">
                  <span className="text-warm-muted font-medium">Đối tượng:</span>
                  <span>{formatTargetLabel(result.extractedCriteria.target)}</span>
                </div>
              )}

              {result.extractedCriteria?.requiredSpecs &&
                Object.entries(result.extractedCriteria.requiredSpecs).map(([k, v]) => (
                  <div
                    key={k}
                    className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-amber-100 border-2 border-warm-border font-extrabold text-amber-950 shadow-brutal-xs"
                  >
                    <span className="text-warm-muted font-medium">{formatSpecLabel(k)}:</span>
                    <span>{formatSpecValue(k, v, category)}</span>
                    <button
                      type="button"
                      onClick={() => setIsEditModalOpen(true)}
                      className="hover:text-amber-700 ml-1 font-bold cursor-pointer"
                      title="Chỉnh sửa"
                    >
                      ✎
                    </button>
                  </div>
                ))}
            </div>
          </div>

          {/* 3. Weighted Scoring Preset Bar */}
          <div className="pt-3 border-t-2 border-warm-border/10 flex flex-col md:flex-row md:items-center justify-between gap-3 text-xs">
            <div className="flex items-center gap-2">
              <span className="font-extrabold text-warm-text flex items-center gap-1">
                <SlidersHorizontal className="w-4 h-4 text-amber-600" />
                Thuật toán Weighted Scoring:
              </span>
              <span className="text-warm-muted hidden sm:inline">Chọn chiến lược ưu tiên:</span>
            </div>

            <div className="flex flex-wrap items-center gap-1.5">
              <button
                type="button"
                onClick={() => {
                  setAlgoPreset('balanced');
                  setSortOrder('score');
                  setDisplayedCount(6);
                }}
                className={`px-3 py-1.5 rounded-xl border-2 border-warm-border font-extrabold text-xs shadow-brutal-xs cursor-pointer transition-all ${
                  algoPreset === 'balanced'
                    ? 'bg-amber-400 text-amber-950 font-black'
                    : 'bg-warm-surface text-warm-text hover:bg-warm-secondary'
                }`}
              >
                ⚖️ Cân bằng AI (Mặc định)
              </button>

              <button
                type="button"
                onClick={() => {
                  setAlgoPreset('spec');
                  setSortOrder('score');
                  setDisplayedCount(6);
                }}
                className={`px-3 py-1.5 rounded-xl border-2 border-warm-border font-extrabold text-xs shadow-brutal-xs cursor-pointer transition-all ${
                  algoPreset === 'spec'
                    ? 'bg-amber-400 text-amber-950 font-black'
                    : 'bg-warm-surface text-warm-text hover:bg-warm-secondary'
                }`}
              >
                🚀 Ưu tiên Cấu hình (60%)
              </button>

              <button
                type="button"
                onClick={() => {
                  setAlgoPreset('price');
                  setSortOrder('score');
                  setDisplayedCount(6);
                }}
                className={`px-3 py-1.5 rounded-xl border-2 border-warm-border font-extrabold text-xs shadow-brutal-xs cursor-pointer transition-all ${
                  algoPreset === 'price'
                    ? 'bg-amber-400 text-amber-950 font-black'
                    : 'bg-warm-surface text-warm-text hover:bg-warm-secondary'
                }`}
              >
                💰 Ưu tiên Giá mềm (60%)
              </button>

              <button
                type="button"
                onClick={() => {
                  setAlgoPreset('review');
                  setSortOrder('score');
                  setDisplayedCount(6);
                }}
                className={`px-3 py-1.5 rounded-xl border-2 border-warm-border font-extrabold text-xs shadow-brutal-xs cursor-pointer transition-all ${
                  algoPreset === 'review'
                    ? 'bg-amber-400 text-amber-950 font-black'
                    : 'bg-warm-surface text-warm-text hover:bg-warm-secondary'
                }`}
              >
                ⭐ Ưu tiên Review tốt (50%)
              </button>
            </div>
          </div>

          {/* Strategy Hint */}
          <div className="text-[11px] text-warm-muted bg-warm-bg p-2 rounded-lg border border-warm-border/10">
            {algoPreset === 'price' && (
              <span>
                <strong className="text-amber-800">⚡ Đang ưu tiên giá mềm:</strong> Cân bằng 60% Giá + 20% Đánh giá + 20% Cấu hình (Các sản phẩm giá rẻ nhất sẽ vươn lên dẫn đầu bảng xếp hạng).
              </span>
            )}
            {algoPreset === 'spec' && (
              <span>
                <strong className="text-amber-800">⚡ Đang ưu tiên cấu hình:</strong> Trọng số 60% Phần cứng kỹ thuật + 20% Giá + 20% Đánh giá người dùng.
              </span>
            )}
            {algoPreset === 'review' && (
              <span>
                <strong className="text-amber-800">⚡ Đang ưu tiên đánh giá:</strong> Trọng số 50% Đánh giá thực tế + 25% Giá + 25% Phần cứng.
              </span>
            )}
            {algoPreset === 'balanced' && (
              <span>
                Giữ nguyên thứ tự và điểm tổng hợp MCDM từ Backend (theo trọng số ngành hàng trong CSDL / ý định AI kết hợp LLM Reranking nếu có).
              </span>
            )}
          </div>
        </section>
      )}

      {/* 4. Main Layout: Sidebar Filters + Results */}
      {result && !loading && (
        <div className="grid grid-cols-1 lg:grid-cols-12 gap-8 items-start">
          {/* Left Sidebar: Faceted Filters */}
          <aside className="lg:col-span-4 brutal-card p-5 bg-warm-surface space-y-6">
            <div className="flex items-center justify-between pb-3 border-b-2 border-warm-border/10">
              <h2 className="text-sm font-extrabold uppercase tracking-wide text-warm-text flex items-center gap-2">
                <Filter className="w-4 h-4 text-amber-600" />
                <span>Bộ Lọc Nâng Cao</span>
              </h2>
              <button
                type="button"
                onClick={() => resetAllFilters(true)}
                className="text-[11px] font-bold text-amber-700 hover:underline cursor-pointer flex items-center gap-1"
              >
                <RefreshCw className="w-3 h-3" />
                <span>Thiết lập lại</span>
              </button>
            </div>

            {/* Filter 1: Price Range */}
            <div>
              <div className="flex items-center justify-between mb-2">
                <label className="text-xs font-extrabold text-warm-text">Khoảng giá mong muốn:</label>
                {activePricePresetIndex !== null && (
                  <span className="text-[11px] font-bold text-amber-700">
                    ({priceGroup?.options[activePricePresetIndex]?.label})
                  </span>
                )}
              </div>
              <div className="grid grid-cols-2 gap-2 text-xs mb-3">
                {(priceGroup?.options || []).map((p, idx) => {
                  const isActive = activePricePresetIndex === idx;
                  return (
                    <button
                      key={p.id || p.label}
                      type="button"
                      onClick={() => handlePricePresetSelect(idx)}
                      className={`px-2.5 py-1.5 rounded-xl border-2 text-xs font-bold transition-all shadow-brutal-xs cursor-pointer ${
                        isActive
                          ? 'border-warm-border bg-amber-400 text-amber-950 font-black'
                          : 'border-warm-border bg-warm-bg text-warm-text hover:bg-amber-100'
                      }`}
                    >
                      {p.label} {isActive ? '✓' : ''}
                    </button>
                  );
                })}
              </div>

              {/* Custom Min / Max Inputs */}
              <div className="flex items-center gap-2 text-xs font-mono">
                <input
                  type="number"
                  placeholder="Từ (đ)"
                  value={customMinPrice != null ? customMinPrice : ''}
                  onChange={(e) => {
                    setActivePricePresetIndex(null);
                    setCustomMinPrice(e.target.value ? Number(e.target.value) : null);
                    setDisplayedCount(6);
                  }}
                  className="w-full bg-warm-bg border border-warm-border rounded-lg px-2.5 py-1.5 text-center font-bold text-warm-text text-xs"
                />
                <span>–</span>
                <input
                  type="number"
                  placeholder="Đến (đ)"
                  value={customMaxPrice != null ? customMaxPrice : ''}
                  onChange={(e) => {
                    setActivePricePresetIndex(null);
                    setCustomMaxPrice(e.target.value ? Number(e.target.value) : null);
                    setDisplayedCount(6);
                  }}
                  className="w-full bg-warm-bg border border-warm-border rounded-lg px-2.5 py-1.5 text-center font-bold text-warm-text text-xs"
                />
              </div>
            </div>

            {/* Filter 2: Brands (Dynamic from search results) */}
            <div className="pt-4 border-t border-warm-border/10">
              <div className="flex items-center justify-between mb-2">
                <label className="text-xs font-extrabold text-warm-text">Thương hiệu:</label>
                <span className="text-[11px] text-warm-muted font-bold">{sortedBrands.length} thương hiệu</span>
              </div>
              <div className="space-y-1 text-xs font-medium max-h-52 overflow-y-auto pr-1">
                {sortedBrands.length === 0 ? (
                  <p className="text-xs text-warm-muted">Không có dữ liệu thương hiệu</p>
                ) : (
                  sortedBrands.map((b) => {
                    const isChecked = selectedBrands.has(b.toLowerCase());
                    const count = brandCounts[b] || 0;
                    return (
                      <label
                        key={b}
                        className="flex items-center justify-between p-1.5 rounded-lg hover:bg-warm-subtle/50 cursor-pointer"
                      >
                        <span className="flex items-center gap-2">
                          <input
                            type="checkbox"
                            checked={isChecked}
                            onChange={() => toggleBrand(b)}
                            className="w-4 h-4 accent-amber-500 rounded cursor-pointer"
                          />
                          <span className={isChecked ? 'font-black text-amber-900' : 'font-bold text-warm-text'}>
                            {b}
                          </span>
                        </span>
                        <span className="text-warm-muted text-[11px] font-bold">{count} máy</span>
                      </label>
                    );
                  })
                )}
              </div>
            </div>

            {/* Filter 3: RAM Capacity (Dynamic Metadata) */}
            {ramGroup && ramGroup.options.length > 0 && (
              <div className="pt-4 border-t border-warm-border/10">
                <label className="block text-xs font-extrabold text-warm-text mb-2">
                  {ramGroup.groupLabel}:
                </label>
                <div className="flex flex-wrap gap-2 text-xs">
                  {ramGroup.options.map((opt) => {
                    const isChecked = selectedRams.has(opt.label);
                    return (
                      <button
                        key={opt.id}
                        type="button"
                        onClick={() => toggleRam(opt.label)}
                        className={`px-3 py-1.5 rounded-xl border-2 text-xs font-bold transition-all shadow-brutal-xs cursor-pointer ${
                          isChecked
                            ? 'border-warm-border bg-amber-400 text-amber-950 font-black'
                            : 'border-warm-border bg-warm-bg text-warm-text hover:bg-amber-100'
                        }`}
                      >
                        {opt.label} {isChecked ? '✓' : ''}
                      </button>
                    );
                  })}
                </div>
              </div>
            )}

            {/* Filter 4: Processor / Chip family (Dynamic Metadata) */}
            {chipGroup && chipGroup.options.length > 0 && (
              <div className="pt-4 border-t border-warm-border/10">
                <label className="block text-xs font-extrabold text-warm-text mb-2">
                  {chipGroup.groupLabel}:
                </label>
                <div className="space-y-1.5 text-xs">
                  {chipGroup.options.map((chip) => {
                    const isChecked = selectedChips.has(chip.id);
                    const count = chipCounts[chip.id] || 0;
                    return (
                      <label
                        key={chip.id}
                        className="flex items-center justify-between p-1.5 rounded-lg hover:bg-warm-subtle/40 cursor-pointer"
                      >
                        <span className="flex items-center gap-2">
                          <input
                            type="checkbox"
                            checked={isChecked}
                            onChange={() => toggleChip(chip.id)}
                            className="w-4 h-4 accent-amber-500 rounded cursor-pointer"
                          />
                          <span className={isChecked ? 'font-black text-amber-900' : 'font-bold text-warm-text'}>
                            {chip.label}
                          </span>
                        </span>
                        {count > 0 && <span className="text-warm-muted text-[11px] font-bold">{count} máy</span>}
                      </label>
                    );
                  })}
                </div>
              </div>
            )}

            {/* Filter 5: Dynamic Features (Dynamic Metadata) */}
            {featureGroup && featureGroup.options.length > 0 && (
              <div className="pt-4 border-t border-warm-border/10">
                <label className="block text-xs font-extrabold text-warm-text mb-2">
                  {featureGroup.groupLabel}:
                </label>
                <div className="space-y-1.5 text-xs">
                  {featureGroup.options.map((feat) => {
                    const isChecked = selectedFeatures.has(feat.id);
                    const count = featureCounts[feat.id] || 0;
                    return (
                      <label
                        key={feat.id}
                        className="flex items-center justify-between p-1.5 rounded-lg hover:bg-warm-subtle/40 cursor-pointer"
                      >
                        <span className="flex items-center gap-2">
                          <input
                            type="checkbox"
                            checked={isChecked}
                            onChange={() => toggleFeature(feat.id)}
                            className="w-4 h-4 accent-amber-500 rounded cursor-pointer"
                          />
                          <span className={isChecked ? 'font-black text-amber-900' : 'font-bold text-warm-text'}>
                            {feat.label}
                          </span>
                        </span>
                        {count > 0 && <span className="text-warm-muted text-[11px] font-bold">{count} máy</span>}
                      </label>
                    );
                  })}
                </div>
              </div>
            )}
          </aside>

          {/* Right Area: Results List & Toolbar */}
          <div className="lg:col-span-8 space-y-5">
            {/* Toolbar */}
            <div className="brutal-card p-4 bg-warm-surface flex flex-wrap items-center justify-between gap-3">
              <div>
                <span className="text-xs text-warm-muted font-bold block">Tổng số sản phẩm phù hợp:</span>
                <span className="text-base sm:text-lg font-black text-warm-text">
                  {processedProducts.length} thiết bị
                </span>
              </div>

              <div className="flex flex-wrap items-center gap-3">
                {/* Sort Order Selector */}
                <div className="flex items-center gap-1.5 text-xs">
                  <span className="text-warm-muted font-bold">Sắp xếp:</span>
                  <select
                    value={sortOrder}
                    onChange={(e) => setSortOrder(e.target.value as SortOrder)}
                    className="bg-warm-bg border-2 border-warm-border rounded-xl px-2.5 py-1.5 font-bold text-xs text-warm-text focus:outline-none"
                  >
                    <option value="score">Điểm số đa tiêu chí (MCDM)</option>
                    <option value="price_asc">Giá: Thấp đến cao</option>
                    <option value="price_desc">Giá: Cao đến thấp</option>
                    <option value="rating">Đánh giá sao cao nhất</option>
                  </select>
                </div>

                {/* Layout View Toggle */}
                <div className="flex items-center border-2 border-warm-border rounded-xl overflow-hidden shadow-brutal-xs">
                  <button
                    type="button"
                    onClick={() => setLayoutView('list')}
                    className={`p-1.5 cursor-pointer ${layoutView === 'list' ? 'bg-amber-400 text-amber-950' : 'bg-warm-bg text-warm-text'}`}
                    title="Dạng danh sách"
                  >
                    <LayoutList className="w-4 h-4" />
                  </button>
                  <button
                    type="button"
                    onClick={() => setLayoutView('grid')}
                    className={`p-1.5 cursor-pointer ${layoutView === 'grid' ? 'bg-amber-400 text-amber-950' : 'bg-warm-bg text-warm-text'}`}
                    title="Dạng lưới"
                  >
                    <LayoutGrid className="w-4 h-4" />
                  </button>
                </div>
              </div>
            </div>

            {/* Empty State */}
            {processedProducts.length === 0 ? (
              <div className="brutal-card p-12 text-center bg-warm-surface space-y-3">
                <AlertCircle className="w-10 h-10 text-warm-muted mx-auto" />
                <h3 className="font-extrabold text-base text-warm-text">Không tìm thấy sản phẩm phù hợp</h3>
                <p className="text-xs text-warm-muted max-w-md mx-auto">
                  Hãy thử mở rộng khoảng ngân sách hoặc nhấn &quot;Thiết lập lại&quot; để gỡ bỏ bớt các bộ lọc tiêu chí.
                </p>
                <button
                  type="button"
                  onClick={() => resetAllFilters(true)}
                  className="brutal-btn px-4 py-2 text-xs font-bold inline-flex items-center gap-1.5 mt-2 cursor-pointer"
                >
                  <RefreshCw className="w-3.5 h-3.5" />
                  <span>Xóa bộ lọc</span>
                </button>
              </div>
            ) : (
              /* Product List or Grid */
              <div className={layoutView === 'grid' ? 'grid grid-cols-1 md:grid-cols-2 gap-5' : 'grid grid-cols-1 gap-5'}>
                {visibleProducts.map((product: any, idx: number) => {
                  const isTopOne = idx === 0 && algoPreset !== 'price';
                  const isComp = compareIds.includes(product.productId);

                  return (
                    <div
                      key={product.productId}
                      className={`brutal-card p-5 bg-warm-surface flex flex-col ${
                        layoutView === 'list' ? 'md:flex-row' : ''
                      } items-start justify-between gap-5 transition-all ${
                        isTopOne ? 'border-amber-500 ring-2 ring-amber-300' : ''
                      }`}
                    >
                      {/* Left: Image & Info */}
                      <div className="flex items-start gap-4 flex-1 w-full">
                        <div className="w-24 h-24 sm:w-28 sm:h-28 rounded-2xl border-2 border-warm-border bg-warm-subtle shrink-0 p-2 flex items-center justify-center overflow-hidden shadow-brutal-xs">
                          {product.primaryImageUrl ? (
                            <img
                              src={product.primaryImageUrl}
                              alt={getProductName(product)}
                              loading="lazy"
                              className="w-full h-full object-contain"
                              onError={(e) => {
                                (e.target as any).src = 'https://images.unsplash.com/photo-1517336714731-489689fd1ca8?w=300';
                              }}
                            />
                          ) : (
                            <Cpu className="w-8 h-8 text-warm-hint" />
                          )}
                        </div>

                        <div className="space-y-1.5 flex-1 min-w-0">
                          <div className="flex flex-wrap items-center gap-2">
                            {getRankBadge(idx + 1)}
                            {product.brand && (
                              <span className="text-[11px] font-extrabold uppercase px-2 py-0.5 rounded-md bg-warm-subtle text-warm-muted border border-warm-border">
                                {product.brand}
                              </span>
                            )}
                          </div>

                          <h3 className="font-extrabold text-base text-warm-text hover:text-amber-700 transition-colors">
                            <Link to={`/product/${product.productId}`}>
                              {getProductName(product)}
                            </Link>
                          </h3>

                          <div className="flex items-center gap-3 text-xs font-bold text-warm-muted">
                            <div className="flex items-center gap-1 text-amber-600">
                              <Star className="w-3.5 h-3.5 fill-current" />
                              <span>{product.avgRating != null ? Number(product.avgRating).toFixed(1) : 'Chưa có'}</span>
                            </div>
                            <span>•</span>
                            <span>{product.reviewCount || 0} đánh giá</span>
                          </div>

                          {/* Reasoning Badge */}
                          {product.calculatedReasoning && (
                            <p className="text-[11px] text-amber-900 bg-amber-50 border border-amber-200 p-2 rounded-lg font-medium leading-relaxed">
                              {product.calculatedReasoning}
                            </p>
                          )}

                          {/* Specs Badges */}
                          {Object.keys(getSpecs(product)).length > 0 && (
                            <div className="flex flex-wrap gap-1.5 pt-1 text-[11px] font-semibold text-warm-muted">
                              {Object.entries(getSpecs(product)).slice(0, 4).map(([k, v]) => (
                                <span key={k} className="px-2 py-0.5 rounded bg-warm-bg border border-warm-border/20">
                                  {formatSpecLabel(k)}: {formatSpecValue(k, v, category)}
                                </span>
                              ))}
                            </div>
                          )}
                        </div>
                      </div>

                      {/* Right: Scores & Actions */}
                      <div
                        className={`w-full ${
                          layoutView === 'list'
                            ? 'md:w-64 pt-4 md:pt-0 border-t md:border-t-0 md:border-l border-warm-border/10 md:pl-5'
                            : 'pt-4 border-t border-warm-border/10'
                        } flex flex-col justify-between shrink-0 space-y-3`}
                      >
                        <div>
                          <div className="text-xs text-warm-muted font-bold flex flex-wrap items-center gap-1.5">
                            <span>
                              {(product.offerCount ?? 0) > 1
                                ? `Giá tốt nhất (${product.offerCount} nơi bán):`
                                : product.originalPrice && product.originalPrice > product.price
                                ? 'Giá ưu đãi hôm nay:'
                                : 'Giá bán tham khảo:'}
                            </span>
                            {product.originalPrice && product.originalPrice > product.price && (
                              <span className="px-1.5 py-0.5 rounded bg-rose-100 text-rose-800 border border-rose-300 text-[10px] font-black">
                                -{product.discountPercent || Math.round(((product.originalPrice - product.price) / product.originalPrice) * 100)}%
                              </span>
                            )}
                            {(product.offerCount ?? 0) > 1 && (
                              <span className="px-1.5 py-0.5 rounded bg-indigo-100 text-indigo-800 border border-indigo-300 text-[10px] font-black">
                                So sánh {product.offerCount} nơi bán
                              </span>
                            )}
                          </div>
                          <div className="flex flex-wrap items-baseline gap-2">
                            <span className="text-xl sm:text-2xl font-black text-amber-700">
                              {formatVnd(product.price)}
                            </span>
                            {product.originalPrice && product.originalPrice > product.price && (
                              <span className="text-xs font-bold text-warm-muted line-through">
                                {formatVnd(product.originalPrice)}
                              </span>
                            )}
                          </div>

                          {/* Score metrics box */}
                          <div className="mt-2.5 p-2.5 rounded-xl border border-warm-border bg-warm-subtle space-y-1.5 text-xs font-bold">
                            <div className="flex items-center justify-between text-warm-text">
                              <span>Điểm Đa Tiêu Chí:</span>
                              <span className="px-1.5 py-0.5 rounded bg-amber-400 text-amber-950 font-black">
                                {product.calculatedScorePercent} / 100
                              </span>
                            </div>

                            {product.specMatchScore !== undefined && (
                              <div className="flex items-center justify-between text-[11px] text-warm-muted">
                                <span>Khớp cấu hình:</span>
                                <span className="text-emerald-700 font-extrabold">
                                  {(product.specMatchScore * 100).toFixed(0)}%
                                </span>
                              </div>
                            )}
                          </div>
                        </div>

                        <div className="flex items-center gap-2">
                          <button
                            type="button"
                            onClick={() => {
                              if (!getAuthUser()) {
                                navigate('/auth?mode=login&redirect=' + encodeURIComponent(location.pathname + location.search));
                                return;
                              }
                              const pCat = detectProductCategory(
                                (product as any).categoryCode || result?.extractedCriteria?.categoryCode,
                                product.name || product.productName,
                                product.specs
                              );
                              toggleCompareId(product.productId, pCat, undefined, product.name || product.productName, product.specs);
                              setCompareIds(getCompareIds());
                            }}
                            className={`flex-1 py-2 rounded-xl border-2 border-warm-border text-xs font-extrabold shadow-brutal-xs flex items-center justify-center gap-1 cursor-pointer transition-all ${
                              isComp
                                ? 'bg-emerald-500 text-white'
                                : 'bg-warm-secondary text-warm-secondary-text hover:bg-amber-300'
                            }`}
                          >
                            <Scale className="w-3.5 h-3.5" />
                            <span>{isComp ? '✓ Đang so sánh' : '+ So sánh'}</span>
                          </button>

                          <Link
                            to={`/product/${product.productId}`}
                            className="brutal-btn flex-1 py-2 text-xs font-extrabold shadow-brutal-xs flex items-center justify-center gap-1"
                          >
                            <Sparkles className="w-3.5 h-3.5" />
                            <span>Chi tiết</span>
                          </Link>
                        </div>
                      </div>
                    </div>
                  );
                })}
              </div>
            )}

            {/* 5. Progressive Pagination */}
            {processedProducts.length > displayedCount && (
              <div className="text-center pt-4">
                <button
                  type="button"
                  onClick={() => setDisplayedCount((prev) => prev + 3)}
                  className="brutal-btn px-8 py-3 text-sm font-black shadow-brutal inline-flex items-center gap-2 cursor-pointer"
                >
                  <RefreshCw className="w-4 h-4" />
                  <span>
                    Tải thêm 3 sản phẩm tiếp theo (Còn {processedProducts.length - displayedCount} máy)
                  </span>
                </button>
              </div>
            )}

            {processedProducts.length > 0 && processedProducts.length <= displayedCount && (
              <div className="text-center py-4 text-xs font-bold text-warm-muted">
                ✓ Đã hiển thị toàn bộ {processedProducts.length} sản phẩm phù hợp
              </div>
            )}
          </div>
        </div>
      )}

      {/* Floating Compare Bar */}
      {compareIds.length > 0 && (
        <aside
          aria-label="Thanh so sánh nổi"
          className="fixed bottom-4 left-1/2 -translate-x-1/2 z-40 w-11/12 max-w-2xl bg-warm-surface border-2 border-warm-border rounded-2xl p-3 shadow-brutal-md flex items-center justify-between gap-3 animate-fade-in"
        >
          <div className="flex items-center gap-2">
            <span className="w-8 h-8 rounded-xl bg-amber-400 text-amber-950 font-black flex items-center justify-center text-xs border border-warm-border shadow-brutal-xs">
              {compareIds.length}
            </span>
            <div className="text-xs">
              <strong className="text-warm-text block">Đã chọn {compareIds.length} sản phẩm (tối đa 3/ngành hàng)</strong>
              <span className="text-warm-muted text-[11px]">Sẵn sàng so sánh thông số đối đầu</span>
            </div>
          </div>

          <div className="flex items-center gap-2">
            <button
              type="button"
              onClick={() => {
                clearCompare();
                setCompareIds([]);
              }}
              className="text-xs font-bold text-warm-muted hover:text-rose-600 px-2.5 py-1.5 cursor-pointer"
            >
              Xóa hết
            </button>
            <Link
              to={`/compare?ids=${compareIds.join(',')}`}
              className="brutal-btn px-4 py-2 text-xs font-black shadow-brutal-xs flex items-center gap-1.5"
            >
              <span>So sánh ngay</span>
              <ArrowRight className="w-3.5 h-3.5" />
            </Link>
          </div>
        </aside>
      )}

      {/* 6. Edit Criteria Modal */}
      {isEditModalOpen && (
        <div className="fixed inset-0 z-[60] bg-black/50 backdrop-blur-sm flex items-center justify-center p-4 overflow-y-auto">
          <div className="brutal-card p-6 bg-warm-surface w-full max-w-lg space-y-4 my-auto">
            <div className="flex items-center justify-between pb-3 border-b-2 border-warm-border/10">
              <h3 className="text-base font-extrabold text-warm-text flex items-center gap-2">
                <Edit3 className="w-4 h-4 text-amber-600" />
                <span>Chỉnh Sửa Tiêu Chí Phân Tích AI</span>
              </h3>
              <button
                type="button"
                onClick={() => setIsEditModalOpen(false)}
                className="text-warm-muted hover:text-warm-text font-black text-sm p-1 cursor-pointer"
              >
                ✕
              </button>
            </div>

            <form onSubmit={handleApplyCriteriaEdit} className="space-y-3.5 text-xs">
              <div>
                <label className="block font-bold text-warm-text mb-1">
                  Thương hiệu mong muốn:
                </label>
                <input
                  type="text"
                  value={editBrand}
                  onChange={(e) => setEditBrand(e.target.value)}
                  placeholder="Ví dụ: MacBook, Asus, Dell, iPhone, Samsung..."
                  className="w-full bg-warm-bg border-2 border-warm-border rounded-xl px-3 py-2 font-bold text-xs"
                />
              </div>

              <div>
                <label className="block font-bold text-warm-text mb-1">
                  Mức ngân sách tối đa (VNĐ):
                </label>
                <input
                  type="text"
                  value={editBudgetMax}
                  onChange={(e) => setEditBudgetMax(e.target.value)}
                  placeholder="Ví dụ: 25000000"
                  className="w-full bg-warm-bg border-2 border-warm-border rounded-xl px-3 py-2 font-bold text-xs"
                />
              </div>

              <div>
                <label className="block font-bold text-warm-text mb-1">
                  Dung lượng RAM tối thiểu:
                </label>
                <input
                  type="text"
                  value={editRam}
                  onChange={(e) => setEditRam(e.target.value)}
                  placeholder="Ví dụ: 16GB"
                  className="w-full bg-warm-bg border-2 border-warm-border rounded-xl px-3 py-2 font-bold text-xs"
                />
              </div>

              <div>
                <label className="block font-bold text-warm-text mb-1">
                  Nhu cầu trọng tâm:
                </label>
                <input
                  type="text"
                  value={editTarget}
                  onChange={(e) => setEditTarget(e.target.value)}
                  placeholder="Ví dụ: Lập trình web, đồ họa, chơi game nhẹ..."
                  className="w-full bg-warm-bg border-2 border-warm-border rounded-xl px-3 py-2 font-bold text-xs"
                />
              </div>

              <div>
                <label className="block font-bold text-warm-text mb-1">
                  Màn hình / Tần số quét:
                </label>
                <input
                  type="text"
                  value={editScreenHz}
                  onChange={(e) => setEditScreenHz(e.target.value)}
                  placeholder="Ví dụ: 120Hz, 100% sRGB..."
                  className="w-full bg-warm-bg border-2 border-warm-border rounded-xl px-3 py-2 font-bold text-xs"
                />
              </div>

              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <div>
                  <label className="block font-bold text-warm-text mb-1">
                    Dung lượng Pin tối thiểu:
                  </label>
                  <input
                    type="text"
                    value={editBattery}
                    onChange={(e) => setEditBattery(e.target.value)}
                    placeholder={category === 'phone' ? 'Ví dụ: 5000 mAh' : 'Ví dụ: 60 Wh'}
                    className="w-full bg-warm-bg border-2 border-warm-border rounded-xl px-3 py-2 font-bold text-xs"
                  />
                </div>

                {category === 'phone' ? (
                  <div>
                    <label className="block font-bold text-warm-text mb-1">
                      Camera mong muốn:
                    </label>
                    <input
                      type="text"
                      value={editCamera}
                      onChange={(e) => setEditCamera(e.target.value)}
                      placeholder="Ví dụ: 50 MP, chống rung OIS"
                      className="w-full bg-warm-bg border-2 border-warm-border rounded-xl px-3 py-2 font-bold text-xs"
                    />
                  </div>
                ) : (
                  <div>
                    <label className="block font-bold text-warm-text mb-1">
                      Trọng lượng tối đa:
                    </label>
                    <input
                      type="text"
                      value={editWeight}
                      onChange={(e) => setEditWeight(e.target.value)}
                      placeholder="Ví dụ: dưới 1.5 kg"
                      className="w-full bg-warm-bg border-2 border-warm-border rounded-xl px-3 py-2 font-bold text-xs"
                    />
                  </div>
                )}
              </div>

              <div className="pt-3 flex items-center justify-end gap-2 border-t border-warm-border/10">
                <button
                  type="button"
                  onClick={() => setIsEditModalOpen(false)}
                  className="px-4 py-2 rounded-xl border border-warm-border bg-warm-bg font-bold text-warm-text cursor-pointer"
                >
                  Hủy
                </button>
                <button
                  type="submit"
                  className="brutal-btn px-5 py-2 text-xs font-black shadow-brutal-xs cursor-pointer"
                >
                  Áp dụng &amp; Chạy lại AI
                </button>
              </div>
            </form>
          </div>
        </div>
      )}

      {/* Initial / Empty State with Suggestion Chips */}
      {!result && !loading && (
        <div className="brutal-card p-8 sm:p-12 text-center bg-warm-surface space-y-6">
          <div className="w-16 h-16 rounded-2xl bg-amber-200 border-2 border-warm-border flex items-center justify-center text-warm-text mx-auto shadow-brutal-xs">
            <Sparkles className="w-8 h-8 text-amber-900" />
          </div>

          <div className="space-y-2">
            <h2 className="text-xl sm:text-2xl font-black text-warm-text">
              Tìm Kiếm Mua Sắm Bằng Trợ Lý Google Gemini
            </h2>

            <p className="text-xs sm:text-sm text-warm-muted max-w-2xl mx-auto font-medium">
              Không cần lọc thông số phức tạp thủ công. Hãy diễn tả nhu cầu và ngân sách của bạn,
              Google Gemini sẽ trích xuất tiêu chí và xếp hạng sản phẩm tối ưu nhất.
            </p>

            {/* Prompt Suggestion Chips */}
            <div className="pt-4 max-w-3xl mx-auto text-left">
              <div className="text-xs font-black uppercase tracking-wider text-warm-muted mb-3 flex items-center gap-1.5">
                <Sparkles className="w-3.5 h-3.5 text-amber-500" />
                <span>Gợi ý câu hỏi tìm kiếm nhanh (Click để thử ngay):</span>
              </div>
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
                {[
                  {
                    title: 'Laptop sinh viên IT pin trâu',
                    query: 'Laptop sinh viên 15 củ học IT pin trâu RAM 16GB',
                  },
                  {
                    title: 'Điện thoại chụp ảnh đẹp < 10 triệu',
                    query: 'Điện thoại chụp ảnh đẹp RAM 8GB dưới 10 triệu pin trâu',
                  },
                  {
                    title: 'Laptop Gaming đồ họa mượt',
                    query: 'Laptop gaming i7 RAM 16GB SSD 512 tầm 25 củ',
                  },
                  {
                    title: 'MacBook mỏng nhẹ văn phòng',
                    query: 'MacBook mỏng nhẹ cho dân văn phòng pin dùng cả ngày dưới 22 triệu',
                  },
                ].map((item, idx) => (
                  <button
                    key={idx}
                    type="button"
                    onClick={() => {
                      setQueryInput(item.query);
                      setSearchParams({ q: item.query });
                    }}
                    className="w-full min-w-0 overflow-hidden p-3 rounded-xl border-2 border-warm-border bg-warm-bg hover:bg-warm-secondary hover:-translate-y-0.5 text-warm-text shadow-brutal-xs transition-all text-left flex items-center justify-between group cursor-pointer"
                  >
                    <div className="flex flex-col min-w-0 flex-1">
                      <span className="text-xs font-extrabold group-hover:text-warm-primary transition-colors truncate">
                        {item.title}
                      </span>
                      <span className="text-[11px] text-warm-muted truncate mt-0.5">
                        &ldquo;{item.query}&rdquo;
                      </span>
                    </div>
                    <ArrowRight className="w-4 h-4 text-warm-primary group-hover:translate-x-1 transition-transform shrink-0 ml-2" />
                  </button>
                ))}
              </div>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};

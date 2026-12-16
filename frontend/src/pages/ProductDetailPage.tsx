import React, { useState, useEffect, useCallback } from 'react';
import { useParams, Link, useLocation, useNavigate } from 'react-router-dom';
import { apiClient } from '../api/client';
import { productApi } from '../api/productApi';
import { reviewApi } from '../api/reviewApi';
import type { ProductDetailDTO } from '../types/product';
import type { PageResponse, SummaryDTO, ReviewResponseDTO, ReviewCreateRequest } from '../types/review';
import { formatCategoryLabel, formatRatingDisplay, formatSpecLabel, formatSpecValue } from '../utils/specFormatter';
import { formatVnDateTime } from '../utils/dateFormat';
import {
  getAuthUser,
  addUserReview,
  toggleFavoriteId,
  isFavoriteId,
  toggleCompareId,
  isInCompare,
  type AuthUser,
} from '../utils/storage';
import { getSafeExternalUrl } from '../utils/urlSecurity';
import { PriceHistoryChart } from '../components/product/PriceHistoryChart';
import {
  Sparkles,
  Star,
  ExternalLink,
  Cpu,
  CheckCircle2,
  AlertCircle,
  AlertTriangle,
  RefreshCw,
  MessageSquare,
  Send,
  Check,
  Loader2,
  Heart,
  Scale,
  ShieldCheck,
  Truck,
  RotateCcw,
  ChevronDown,
  ChevronUp,
  Database,
  LogIn,
} from 'lucide-react';

export const ProductDetailPage: React.FC = () => {
  const { id } = useParams<{ id: string }>();
  const productId = Number(id);
  const location = useLocation();
  const navigate = useNavigate();

  const [user, setUser] = useState<AuthUser | null>(getAuthUser());
  const [product, setProduct] = useState<ProductDetailDTO | null>(null);
  const [summary, setSummary] = useState<SummaryDTO | null>(null);
  const [reviews, setReviews] = useState<ReviewResponseDTO[]>([]);
  const [relatedProducts, setRelatedProducts] = useState<ProductDetailDTO[]>([]);
  const [loadingProduct, setLoadingProduct] = useState(true);
  const [isFav, setIsFav] = useState<boolean>(() => (productId ? isFavoriteId(productId) : false));
  const [isComp, setIsComp] = useState<boolean>(() => (productId ? isInCompare(productId) : false));
  const [loadingSummary, setLoadingSummary] = useState(true);
  const [refreshingSummary, setRefreshingSummary] = useState(false);
  const [error, setError] = useState<string | null>(null);

  // Gallery Active Image
  const [activeImage, setActiveImage] = useState<string>('');

  // Specs Expand / Collapse
  const [specsExpanded, setSpecsExpanded] = useState<boolean>(false);

  // Ask AI Modal
  const [isAskAiOpen, setIsAskAiOpen] = useState<boolean>(false);
  const [aiQuestion, setAiQuestion] = useState<string>('');
  const [aiAnswer, setAiAnswer] = useState<string | null>(null);
  const [aiThinking, setAiThinking] = useState<boolean>(false);

  // Form review state
  const [rating, setRating] = useState(5);
  const [content, setContent] = useState('');
  const [submittingReview, setSubmittingReview] = useState(false);
  const [submitSuccess, setSubmitSuccess] = useState(false);
  const [submitIsSpam, setSubmitIsSpam] = useState(false);
  const [reviewError, setReviewError] = useState<string | null>(null);

  useEffect(() => {
    const handleStorageUpdate = () => {
      setUser(getAuthUser());
      if (productId) {
        setIsFav(isFavoriteId(productId));
        setIsComp(isInCompare(productId));
      }
    };
    window.addEventListener('auth-updated', handleStorageUpdate);
    window.addEventListener('favorites-updated', handleStorageUpdate);
    window.addEventListener('compare-updated', handleStorageUpdate);
    return () => {
      window.removeEventListener('auth-updated', handleStorageUpdate);
      window.removeEventListener('favorites-updated', handleStorageUpdate);
      window.removeEventListener('compare-updated', handleStorageUpdate);
    };
  }, [productId]);

  const handleFavoriteToggle = () => {
    if (!user) {
      navigate('/auth?redirect=' + encodeURIComponent(location.pathname));
      return;
    }
    const nextState = toggleFavoriteId(productId);
    setIsFav(nextState);
  };

  const handleCompareToggle = () => {
    if (!user) {
      navigate('/auth?mode=login&redirect=' + encodeURIComponent(location.pathname));
      return;
    }
    toggleCompareId(productId, product?.categoryCode, undefined, product?.name, product?.specs);
    setIsComp(isInCompare(productId));
  };

  const loadSummary = useCallback(async (isCurrent: () => boolean = () => true) => {
    setLoadingSummary(true);
    try {
      const sumData = await reviewApi.getSummary(productId);
      if (!isCurrent()) return;
      setSummary(sumData);
    } catch (err) {
      if (!isCurrent()) return;
      console.error('Error fetching summary:', err);
    } finally {
      if (isCurrent()) {
        setLoadingSummary(false);
      }
    }
  }, [productId]);

  const handleRefreshSummary = async () => {
    setRefreshingSummary(true);
    try {
      const sumData = await reviewApi.getSummary(productId);
      setSummary(sumData);
    } catch (err) {
      console.error('Error refreshing summary:', err);
    } finally {
      setRefreshingSummary(false);
    }
  };

  const loadReviews = useCallback(async (isCurrent: () => boolean = () => true) => {
    try {
      const revData = await reviewApi.listReviews(productId, 0, 20);
      if (!isCurrent()) return;
      setReviews(revData.content || []);
    } catch (err) {
      if (!isCurrent()) return;
      console.error('Error fetching reviews:', err);
    }
  }, [productId]);

  const loadRelatedProducts = useCallback(async (prodData: ProductDetailDTO, isCurrent: () => boolean) => {
    // Load related products cùng ngành hàng và cùng phân khúc giá (±35%, mở rộng ±60% nếu thiếu) ở nền
    try {
      const minBand = Math.max(0, Math.round(prodData.price * 0.65));
      const maxBand = Math.round(prodData.price * 1.35);
      const relRes = await apiClient.get<PageResponse<ProductDetailDTO>>('/products', {
        params: {
          categoryCode: prodData.categoryCode,
          minPrice: minBand,
          maxPrice: maxBand,
          page: 0,
          size: 16,
        },
      });
      if (!isCurrent()) return;
      let candidates = (relRes.data?.content || []).filter((p) => p.id !== productId);
      if (candidates.length < 3) {
        const wideRes = await apiClient.get<PageResponse<ProductDetailDTO>>('/products', {
          params: {
            categoryCode: prodData.categoryCode,
            minPrice: Math.max(0, Math.round(prodData.price * 0.40)),
            maxPrice: Math.round(prodData.price * 1.60),
            page: 0,
            size: 16,
          },
        });
        if (!isCurrent()) return;
        candidates = (wideRes.data?.content || []).filter((p) => p.id !== productId);
      }
      if (candidates.length === 0) {
        const sameCatRes = await apiClient.get<PageResponse<ProductDetailDTO>>('/products', {
          params: { categoryCode: prodData.categoryCode, page: 0, size: 12 },
        });
        if (!isCurrent()) return;
        candidates = (sameCatRes.data?.content || []).filter((p) => p.id !== productId);
      }
      candidates.sort((a, b) => Math.abs(a.price - prodData.price) - Math.abs(b.price - prodData.price));
      setRelatedProducts(candidates.slice(0, 3));
    } catch (e) {
      console.warn('Lỗi tải gợi ý liên quan:', e);
    }
  }, [productId]);

  const loadData = useCallback(async (isCurrent: () => boolean = () => true) => {
    if (!productId) return;
    setIsFav(isFavoriteId(productId));
    setIsComp(isInCompare(productId));
    setLoadingProduct(true);
    setError(null);
    setRelatedProducts([]);
    setSummary(null);
    setReviews([]);

    // Kích hoạt song song summary & reviews ngay từ đầu (không đợi product xong mới gọi)
    void loadSummary(isCurrent);
    void loadReviews(isCurrent);

    try {
      const prodData = await productApi.getProductById(productId);
      if (!isCurrent()) return;
      setProduct(prodData);
      if (prodData.imageUrls && prodData.imageUrls.length > 0) {
        setActiveImage(prodData.imageUrls[0]);
      } else {
        setActiveImage('');
      }
      setLoadingProduct(false);
      void loadRelatedProducts(prodData, isCurrent);
    } catch (err: any) {
      if (!isCurrent()) return;
      console.error('Error fetching product:', err);
      setError('Không thể tìm thấy thông tin sản phẩm này.');
      setLoadingProduct(false);
    }
  }, [productId, loadSummary, loadReviews, loadRelatedProducts]);

  useEffect(() => {
    let active = true;
    const timer = window.setTimeout(() => {
      void loadData(() => active);
    }, 0);
    window.scrollTo({ top: 0, behavior: 'smooth' });
    return () => {
      active = false;
      window.clearTimeout(timer);
    };
  }, [loadData]);

  const handleReviewSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!user) return;
    if (!content.trim()) return;

    setSubmittingReview(true);
    setSubmitSuccess(false);
    setSubmitIsSpam(false);
    setReviewError(null);
    try {
      const payload: ReviewCreateRequest = {
        reviewerName: user.name,
        rating,
        content: content.trim(),
      };
      const created = await reviewApi.createReview(productId, payload);
      const isFlaggedSpam = Boolean(created?.isSpam);
      setSubmitIsSpam(isFlaggedSpam);

      if (product) {
        addUserReview({
          productId: product.id,
          productName: product.name,
          rating,
          content: content.trim(),
          status: isFlaggedSpam ? 'Nghi vấn Spam (Đang tạm ẩn)' : 'Hợp lệ (Đã duyệt)',
        });
      }

      setSubmitSuccess(true);
      setContent('');
      setRating(5);

      await loadReviews();
      const updatedProd = await productApi.getProductById(productId);
      setProduct(updatedProd);
    } catch (err: any) {
      console.error('Submit review error:', err);
      const apiMsg =
        err?.response?.data?.message ||
        err?.response?.data?.detail ||
        'Không thể gửi đánh giá lúc này. Vui lòng thử lại.';
      setReviewError(String(apiMsg));
    } finally {
      setSubmittingReview(false);
    }
  };

  const formatVnd = (price: number) => {
    return new Intl.NumberFormat('vi-VN').format(price) + ' đ';
  };

  // Vendor Provenance Detection
  const getVendorProvenance = (p: ProductDetailDTO) => {
    const url = p.productUrl || '';
    const sku = (p.sku || '').toUpperCase();
    if (url.includes('thegioididong.com') || sku.includes('TGDD')) {
      return {
        name: 'Thế Giới Di Động (Hệ thống phân phối toàn quốc)',
        badge: 'TGDĐ',
        isPartner: true,
      };
    }
    if (url.includes('fptshop.com.vn') || sku.includes('FPT')) {
      return {
        name: 'FPT Shop (Hệ thống bán lẻ ủy quyền)',
        badge: 'FPT Shop',
        isPartner: true,
      };
    }
    if (url.includes('cellphones.com.vn') || sku.includes('CPS')) {
      return {
        name: 'CellphoneS (Hệ thống thiết bị công nghệ)',
        badge: 'CellphoneS',
        isPartner: true,
      };
    }
    if (url.includes('phongvu.vn')) {
      return {
        name: 'Phong Vũ (Đại lý phân phối công nghệ)',
        badge: 'Phong Vũ',
        isPartner: true,
      };
    }
    return {
      name: 'Hệ thống đối soát chính hãng',
      badge: 'Chính Hãng',
      isPartner: false,
    };
  };

  // Handle Ask AI submit via real Gemini endpoint
  const handleAskAiSubmit = async (qText: string) => {
    const cleanQ = qText.trim();
    if (!cleanQ || !product) return;
    setAiThinking(true);
    setAiAnswer(null);

    try {
      const res = await productApi.askAi(product.id, cleanQ);
      setAiAnswer(res.answer || 'Chưa nhận được phản hồi từ trợ lý AI.');
    } catch (err: any) {
      const msg =
        err?.response?.data?.message ||
        'Không thể kết nối Google Gemini lúc này. Vui lòng thử lại sau ít giây.';
      setAiAnswer(msg);
    } finally {
      setAiThinking(false);
    }
  };

  if (loadingProduct) {
    return (
      <div className="py-20 text-center space-y-4">
        <Loader2 className="w-10 h-10 animate-spin text-amber-500 mx-auto" />
        <p className="font-bold text-warm-muted">Đang tải thông tin chi tiết sản phẩm...</p>
      </div>
    );
  }

  if (error || !product) {
    return (
      <div className="brutal-card p-12 text-center bg-warm-surface space-y-4 max-w-lg mx-auto my-12">
        <AlertTriangle className="w-12 h-12 text-rose-500 mx-auto" />
        <h2 className="text-xl font-black text-warm-text">Không Tìm Thấy Sản Phẩm</h2>
        <p className="text-xs text-warm-muted">{error || 'Sản phẩm không tồn tại hoặc đã bị xóa.'}</p>
        <Link to="/search" className="brutal-btn inline-block px-6 py-2.5 text-xs font-black shadow-brutal-xs">
          Quay lại tìm kiếm
        </Link>
      </div>
    );
  }

  const catLower = (product.categoryCode || '').toLowerCase();
  const isPhone = catLower.includes('phone');
  const isLaptop = !isPhone && (catLower === '' || catLower.includes('laptop') || catLower.includes('macbook'));
  const vendorInfo = getVendorProvenance(product);
  const retailerOffers = (product.offers || []).filter((o) => o.isActive !== false);
  const activeOfferPrices = retailerOffers.filter((o) => o.inStock && o.price > 0).map((o) => o.price);
  const minOfferPrice = activeOfferPrices.length > 0 ? Math.min(...activeOfferPrices) : product.price;
  const maxOfferPrice = activeOfferPrices.length > 0 ? Math.max(...activeOfferPrices) : product.price;
  const offerSpread = maxOfferPrice - minOfferPrice;

  const getRetailerBadgeStyle = (code?: string) => {
    const c = (code || '').toUpperCase();
    if (c === 'TGDD' || c === 'DMX' || c === 'TOPZONE') {
      return 'bg-amber-100 text-amber-950 border-amber-400';
    }
    if (c === 'CELLPHONES') {
      return 'bg-rose-100 text-rose-900 border-rose-400';
    }
    if (c === 'FPTSHOP') {
      return 'bg-indigo-100 text-indigo-900 border-indigo-400';
    }
    return 'bg-warm-surface text-warm-text border-warm-border';
  };
  const specs = (typeof product.specs === 'object' && product.specs) || {};

  // Quick specs calculation (TUYỆT ĐỐI không bịa thông số mặc định khi trường dữ liệu thiếu)
  const quickSpecs = isPhone
    ? [
        {
          title: 'Chipset',
          val: specs.chipset || specs.cpu || 'Chưa cập nhật',
          desc: specs.os ? String(specs.os) : 'Thông số thực tế',
        },
        {
          title: 'Bộ Nhớ RAM',
          val: specs.ram
            ? (String(specs.ram).toUpperCase().includes('GB') ? String(specs.ram) : `${specs.ram} GB`)
            : 'Chưa cập nhật',
          desc: specs.storage
            ? (String(specs.storage).toUpperCase().includes('GB') || String(specs.storage).toUpperCase().includes('TB')
                ? `Bộ nhớ ${specs.storage}`
                : `Bộ nhớ ${specs.storage} GB`)
            : (specs.ram_type ? String(specs.ram_type) : 'Bộ nhớ trong'),
        },
        {
          title: 'Màn Hình',
          val: specs.screen_size
            ? `${specs.screen_size}"${specs.panel ? ' ' + specs.panel : ''}`
            : (specs.panel ? String(specs.panel) : 'Chưa cập nhật'),
          desc: specs.refresh_rate ? `${specs.refresh_rate} Hz` : (specs.resolution ? String(specs.resolution) : 'Hiển thị'),
        },
        {
          title: 'Pin & Sạc',
          val: specs.battery
            ? (String(specs.battery).toUpperCase().includes('MAH') ? String(specs.battery) : `${specs.battery} mAh`)
            : 'Chưa cập nhật',
          desc: specs.charging
            ? `Sạc ${String(specs.charging).toUpperCase().includes('W') ? specs.charging : specs.charging + 'W'}`
            : 'Pin thực tế',
        },
      ]
    : isLaptop
      ? [
          {
            title: 'Vi Xử Lý (CPU)',
            val: specs.cpu ? String(specs.cpu) : 'Chưa cập nhật',
            desc: specs.vga ? String(specs.vga) : 'Thông số thực tế',
          },
          {
            title: 'Bộ Nhớ RAM',
            val: specs.ram
              ? (String(specs.ram).toUpperCase().includes('GB') ? String(specs.ram) : `${specs.ram} GB`)
              : 'Chưa cập nhật',
            desc: specs.bus_ram ? `Bus ${specs.bus_ram} MHz` : (specs.ram_type ? String(specs.ram_type) : 'Bộ nhớ'),
          },
          {
            title: 'Màn Hình',
            val: specs.screen_size
              ? `${specs.screen_size}"${specs.resolution ? ' ' + specs.resolution : ''}`
              : (specs.resolution ? String(specs.resolution) : 'Chưa cập nhật'),
            desc: [
              specs.refresh_rate ? `${specs.refresh_rate} Hz` : '',
              specs.panel ? String(specs.panel) : '',
            ].filter(Boolean).join(' • ') || 'Hiển thị',
          },
          {
            title: 'Lưu Trữ & Pin',
            val: specs.storage
              ? (String(specs.storage).toUpperCase().includes('GB') || String(specs.storage).toUpperCase().includes('TB')
                  ? String(specs.storage)
                  : `SSD ${specs.storage} GB`)
              : 'Chưa cập nhật',
            desc: [
              specs.battery ? (String(specs.battery).toUpperCase().includes('WH') ? String(specs.battery) : `${specs.battery} Wh`) : '',
              specs.weight ? (String(specs.weight).toUpperCase().includes('KG') ? String(specs.weight) : `${specs.weight} kg`) : '',
            ].filter(Boolean).join(' • ') || 'Lưu trữ & Di động',
          },
        ]
      : Object.entries(specs)
          .filter(([, v]) => v !== null && v !== undefined && String(v).trim() !== '')
          .slice(0, 4)
          .map(([k, v]) => ({
            title: formatSpecLabel(k),
            val: formatSpecValue(k, v, product.categoryCode),
            desc: formatCategoryLabel(product.categoryCode || ''),
          }));

  // Full specs grouping definition
  const laptopGroups = [
    {
      title: '1. Bộ Xử Lý & Đồ Họa',
      fields: [
        { key: 'cpu', label: 'Vi xử lý (CPU)' },
        { key: 'cpu_cores', label: 'Số nhân / Số luồng' },
        { key: 'cpu_speed', label: 'Tốc độ xung nhịp' },
        { key: 'vga', label: 'Card đồ họa (GPU)' },
      ],
    },
    {
      title: '2. Bộ Nhớ RAM & Ổ Cứng',
      fields: [
        { key: 'ram', label: 'Dung lượng RAM', format: (v: any) => String(v).includes('GB') ? v : `${v} GB` },
        { key: 'bus_ram', label: 'Tốc độ Bus RAM', format: (v: any) => String(v).includes('MHz') ? v : `${v} MHz` },
        { key: 'storage', label: 'Ổ cứng lưu trữ', format: (v: any) => String(v).includes('GB') || String(v).includes('TB') ? v : `SSD ${v} GB` },
        { key: 'storage_upgrade', label: 'Khả năng nâng cấp ổ cứng' },
      ],
    },
    {
      title: '3. Màn Hình & Hiển Thị',
      fields: [
        { key: 'screen_size', label: 'Kích thước màn hình', format: (v: any) => String(v).includes('inch') || String(v).includes('"') ? v : `${v} inch` },
        { key: 'resolution', label: 'Độ phân giải' },
        { key: 'refresh_rate', label: 'Tần số quét', format: (v: any) => String(v).includes('Hz') ? v : `${v} Hz` },
        { key: 'panel', label: 'Công nghệ tấm nền' },
        { key: 'color_gamut', label: 'Độ bao phủ màu & Độ sáng' },
      ],
    },
    {
      title: '4. Pin, Cổng Kết Nối & Trọng Lượng',
      fields: [
        { key: 'battery', label: 'Dung lượng Pin', format: (v: any) => String(v).includes('Wh') || String(v).includes('cell') ? v : `${v} Wh` },
        { key: 'charger', label: 'Bộ sạc & Công nghệ sạc' },
        { key: 'weight', label: 'Trọng lượng máy', format: (v: any) => String(v).includes('kg') ? v : `${v} kg` },
        { key: 'ports', label: 'Cổng kết nối vật lý' },
        { key: 'os', label: 'Hệ điều hành tích hợp' },
      ],
    },
  ];

  const phoneGroups = [
    {
      title: '1. Vi Xử Lý & Hiệu Năng',
      fields: [
        { key: 'chipset', label: 'Vi xử lý (Chipset)' },
        { key: 'gpu', label: 'Chip đồ họa (GPU)' },
        { key: 'os', label: 'Hệ điều hành' },
      ],
    },
    {
      title: '2. Bộ Nhớ RAM & Dung Lượng Lưu Trữ',
      fields: [
        { key: 'ram', label: 'Dung lượng RAM', format: (v: any) => String(v).includes('GB') ? v : `${v} GB` },
        { key: 'storage', label: 'Bộ nhớ trong (ROM)', format: (v: any) => String(v).includes('GB') || String(v).includes('TB') ? v : `${v} GB` },
        { key: 'sim', label: 'SIM & Khay thẻ' },
      ],
    },
    {
      title: '3. Màn Hình & Camera',
      fields: [
        { key: 'screen_size', label: 'Kích thước màn hình', format: (v: any) => String(v).includes('inch') || String(v).includes('"') ? v : `${v} inch` },
        { key: 'resolution', label: 'Độ phân giải màn hình' },
        { key: 'refresh_rate', label: 'Tần số quét màn hình', format: (v: any) => String(v).includes('Hz') ? v : `${v} Hz` },
        { key: 'panel', label: 'Công nghệ màn hình' },
        { key: 'rear_camera', label: 'Camera sau', format: (v: any) => formatSpecValue('rear_camera', v, 'phone') },
        { key: 'front_camera', label: 'Camera trước', format: (v: any) => formatSpecValue('front_camera', v, 'phone') },
      ],
    },
    {
      title: '4. Pin, Sạc & Thiết Kế',
      fields: [
        { key: 'battery', label: 'Dung lượng Pin', format: (v: any) => String(v).includes('mAh') ? v : `${v} mAh` },
        { key: 'charging', label: 'Công nghệ sạc nhanh', format: (v: any) => String(v).includes('W') ? v : `${v}W` },
        { key: 'weight', label: 'Trọng lượng máy', format: (v: any) => String(v).includes('g') ? v : `${v} g` },
        { key: 'network', label: 'Mạng di động' },
      ],
    },
  ];

  const dynamicCustomGroups = [
    {
      title: 'Thông Số Kỹ Thuật Chính',
      fields: Object.keys(specs)
        .filter((k) => specs[k] !== null && specs[k] !== undefined && String(specs[k]).trim() !== '')
        .map((k) => ({
          key: k,
          label: formatSpecLabel(k),
          format: (v: any) => formatSpecValue(k, v, product.categoryCode),
        })),
    },
  ];

  const categoryType = catLower || 'laptop';
  const specGroups = isPhone ? phoneGroups : isLaptop ? laptopGroups : dynamicCustomGroups;
  const renderedKeys = new Set<string>();
  const effectiveReviewCount = product.reviewCount ?? reviews.length ?? 0;
  const productRatingDisplay = formatRatingDisplay(product.avgRating, effectiveReviewCount);
  const askAiSuggestions = isPhone
    ? [
        'Camera máy này chụp đêm và quay video 4K có ổn không?',
        'Thời lượng pin và tốc độ sạc dùng hỗn hợp cả ngày thế nào?',
        'Chipset này chơi game Liên Quân, Genshin Impact có mượt không?',
      ]
    : isLaptop
      ? [
          'Máy này chơi game eSports hay đồ họa nặng ổn không?',
          'Thời lượng pin thực tế dùng văn phòng được mấy tiếng?',
          'Cấu hình này lập trình, chạy Docker và chỉnh sửa ảnh mượt không?',
        ]
      : [
          'Sản phẩm này phù hợp với nhu cầu sử dụng nào nhất?',
          'Điểm mạnh nổi bật nhất dựa trên thông số kỹ thuật là gì?',
          'Trong tầm giá hiện tại sản phẩm này có đáng mua không?',
        ];
  const brandCategoryUrl = product.brand
    ? `/category?type=${categoryType}&brand=${encodeURIComponent(product.brand.trim())}`
    : `/category?type=${categoryType}`;

  return (
    <div className="space-y-8 py-4">
      {/* 1. Dynamic Breadcrumbs */}
      <nav aria-label="Breadcrumb" className="flex items-center gap-2 text-xs font-bold text-warm-muted">
        <Link to="/" className="hover:text-amber-700">Trang chủ</Link>
        <span>/</span>
        <Link to={`/category?type=${categoryType}`} className="hover:text-amber-700">
          {formatCategoryLabel(categoryType)}
        </Link>
        <span>/</span>
        <Link to={brandCategoryUrl} className="hover:text-amber-700 uppercase">
          {product.brand}
        </Link>
        <span>/</span>
        <span className="text-warm-text truncate max-w-xs sm:max-w-md">{product.name}</span>
      </nav>

      {/* 2. Main Product Info Card */}
      <section className="brutal-card p-6 sm:p-8 bg-warm-surface grid grid-cols-1 lg:grid-cols-12 gap-8 items-start">
        {/* Left: Active Gallery */}
        <div className="lg:col-span-5 space-y-4">
          <div className="w-full aspect-square rounded-2xl border-2 border-warm-border bg-white p-6 flex items-center justify-center overflow-hidden shadow-brutal-sm">
            {activeImage || (product.imageUrls && product.imageUrls[0]) ? (
              <img
                src={activeImage || product.imageUrls![0]}
                alt={product.name}
                className="max-h-full max-w-full object-contain transition-all duration-200"
                onError={(e) => {
                  (e.target as any).src = 'https://images.unsplash.com/photo-1517336714731-489689fd1ca8?w=500';
                }}
              />
            ) : (
              <Cpu className="w-20 h-20 text-warm-hint" />
            )}
          </div>

          {/* Active Thumbnails List (Render only if > 1 image) */}
          {product.imageUrls && product.imageUrls.length > 1 && (
            <div className="space-y-2">
              <div className="text-[11px] font-bold text-warm-muted text-center">
                Bộ sưu tập {product.imageUrls.length} ảnh chi tiết • Nhấp để đổi ảnh
              </div>
              <div className="flex flex-wrap items-center justify-center gap-2">
                {product.imageUrls.map((img, idx) => {
                  const isActive = (activeImage || product.imageUrls![0]) === img;
                  return (
                    <button
                      key={idx}
                      type="button"
                      onClick={() => setActiveImage(img)}
                      className={`w-14 h-14 rounded-xl border-2 p-1 overflow-hidden flex items-center justify-center transition-all cursor-pointer ${
                        isActive
                          ? 'border-amber-500 bg-amber-100 shadow-brutal-xs scale-105'
                          : 'border-warm-border bg-white hover:border-amber-400'
                      }`}
                    >
                      <img src={img} alt={`Ảnh ${idx + 1}`} className="w-full h-full object-contain" />
                    </button>
                  );
                })}
              </div>
            </div>
          )}

          {/* Trust Guarantee Badges */}
          <div className="pt-2 grid grid-cols-3 gap-2 text-center text-[11px] font-bold text-warm-muted">
            <div className="p-2 rounded-xl border border-warm-border bg-warm-subtle flex flex-col items-center gap-1">
              <ShieldCheck className="w-4 h-4 text-emerald-600" />
              <span>Chính hãng 100%</span>
            </div>
            <div className="p-2 rounded-xl border border-warm-border bg-warm-subtle flex flex-col items-center gap-1">
              <Truck className="w-4 h-4 text-amber-600" />
              <span>Giao hàng nhanh</span>
            </div>
            <div className="p-2 rounded-xl border border-warm-border bg-warm-subtle flex flex-col items-center gap-1">
              <RotateCcw className="w-4 h-4 text-sky-600" />
              <span>Đổi trả 30 ngày</span>
            </div>
          </div>
        </div>

        {/* Right: Product Details & Purchase Actions */}
        <div className="lg:col-span-7 space-y-5">
          <div className="flex flex-wrap items-center gap-2">
            <span className="px-3 py-1 rounded-lg border-2 border-warm-border bg-amber-200 text-amber-950 text-xs font-black uppercase tracking-wider shadow-brutal-xs">
              {product.brand ? `${product.brand.toUpperCase()} CHÍNH HÃNG` : 'CHÍNH HÃNG 100%'}
            </span>
            <span className="px-2.5 py-0.5 rounded-lg border border-warm-border bg-sky-100 text-sky-900 text-xs font-bold">
              {formatCategoryLabel(product.categoryCode)}
            </span>
            {product.sku && (
              <span className="text-[11px] text-warm-muted font-mono font-bold">
                Mã SP: {product.sku}
              </span>
            )}
          </div>

          {product.isActive === false && (
            <div className="p-3 rounded-xl bg-amber-50 border-2 border-amber-400 text-amber-900 text-xs font-bold flex items-center gap-2">
              <AlertCircle className="w-4 h-4 shrink-0 text-amber-600" />
              <span>Sản phẩm này hiện đang ở trạng thái Ngừng bán (chỉ Quản trị viên mới xem được).</span>
            </div>
          )}

          <h1 className="text-xl sm:text-2xl lg:text-3xl font-black text-warm-text tracking-tight">
            {product.name}
          </h1>

          <div className="flex items-center gap-3 text-xs font-bold text-warm-muted">
            <div className="flex items-center gap-1 text-amber-600">
              <Star className={`w-4 h-4 ${productRatingDisplay.hasRating ? 'fill-current' : 'text-warm-muted'}`} />
              <span>{productRatingDisplay.hasRating ? productRatingDisplay.text : 'Chưa có đánh giá'}</span>
            </div>
            <span>•</span>
            <span>{effectiveReviewCount} bài đánh giá xác thực từ người dùng</span>
          </div>

          {/* Promotional & List Pricing Block */}
          <div className="p-5 rounded-2xl border-2 border-warm-border bg-warm-bg flex flex-col sm:flex-row sm:items-center justify-between gap-4 shadow-brutal-xs">
            <div>
              <div className="text-xs text-warm-muted font-bold flex flex-wrap items-center gap-2">
                <span>
                  {retailerOffers.length >= 2
                    ? `Giá tốt nhất từ ${retailerOffers.length} nơi bán:`
                    : product.originalPrice && product.originalPrice > product.price
                    ? 'Giá khuyến mãi hôm nay:'
                    : 'Giá bán hiện tại:'}
                </span>
                {product.isActive === false ? (
                  <span className="px-2 py-0.5 rounded-md bg-rose-100 text-rose-800 text-[10px] font-black border border-rose-300">
                    Ngừng bán
                  </span>
                ) : (
                  <span className="px-2 py-0.5 rounded-md bg-emerald-100 text-emerald-800 text-[10px] font-black border border-emerald-300">
                    {product.stockQuantity && product.stockQuantity > 0 ? 'Còn hàng' : 'Sẵn sàng giao'}
                  </span>
                )}
                {product.originalPrice && product.originalPrice > product.price && (
                  <span className="px-2 py-0.5 rounded-md bg-rose-100 text-rose-800 text-[10px] font-black border border-rose-300">
                    -{product.discountPercent || Math.round(((product.originalPrice - product.price) / product.originalPrice) * 100)}%
                  </span>
                )}
              </div>
              <div className="flex flex-wrap items-baseline gap-2.5 mt-1">
                <span className="text-3xl sm:text-4xl font-black text-amber-700">
                  {formatVnd(product.price)}
                </span>
                {product.originalPrice && product.originalPrice > product.price && (
                  <span className="text-sm sm:text-base font-bold text-warm-muted line-through">
                    {formatVnd(product.originalPrice)}
                  </span>
                )}
              </div>
              <div className="mt-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] font-bold">
                {product.originalPrice && product.originalPrice > product.price && (
                  <span className="text-emerald-700">
                    Tiết kiệm {formatVnd(product.originalPrice - product.price)}
                  </span>
                )}
                {product.priceUpdatedAt && (
                  <span className="text-warm-muted">
                    Cập nhật giá: {formatVnDateTime(product.priceUpdatedAt)}
                  </span>
                )}
              </div>
            </div>

            <div className="flex flex-wrap items-center gap-2 shrink-0">
              <button
                type="button"
                onClick={handleFavoriteToggle}
                className={`px-3 py-2.5 rounded-xl border-2 transition-all flex items-center gap-1.5 text-xs font-black shadow-brutal-xs whitespace-nowrap shrink-0 cursor-pointer ${
                  isFav
                    ? 'bg-rose-100 border-rose-600 text-rose-800'
                    : 'bg-warm-surface border-warm-border text-warm-text hover:bg-rose-50'
                }`}
              >
                <Heart className={`w-4 h-4 shrink-0 ${isFav ? 'text-rose-600 fill-rose-600' : 'text-warm-muted'}`} />
                <span>{isFav ? 'Đã lưu' : 'Lưu'}</span>
              </button>

              <button
                type="button"
                onClick={handleCompareToggle}
                className={`px-3 py-2.5 rounded-xl border-2 transition-all flex items-center gap-1.5 text-xs font-black shadow-brutal-xs whitespace-nowrap shrink-0 cursor-pointer ${
                  isComp
                    ? 'bg-amber-400 border-warm-border text-warm-text'
                    : 'bg-warm-surface border-warm-border text-warm-text hover:bg-warm-secondary'
                }`}
              >
                <Scale className="w-4 h-4 shrink-0 text-warm-text" />
                <span>{isComp ? '✓ Đang so sánh' : '+ So sánh'}</span>
              </button>

              <button
                type="button"
                onClick={() => setIsAskAiOpen(true)}
                className="brutal-btn px-4 py-2.5 text-xs font-black shadow-brutal-xs flex items-center gap-1.5 whitespace-nowrap shrink-0 cursor-pointer"
              >
                <Sparkles className="w-3.5 h-3.5 shrink-0" />
                <span>Hỏi AI</span>
              </button>
            </div>
          </div>

          {/* Multi-Retailer Price Comparison Matrix */}
          <div className="p-4 rounded-xl border-2 border-warm-border bg-warm-subtle space-y-3 text-xs">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div>
                <span className="text-[11px] font-extrabold text-warm-muted uppercase tracking-wider block">
                  So Sánh Giá Tại Các Hệ Thống Bán Lẻ
                </span>
                <p className="text-[11px] font-bold text-warm-text mt-0.5">
                  {retailerOffers.length >= 2
                    ? offerSpread > 0
                      ? `Đang đối soát ${retailerOffers.length} nơi bán • Chênh lệch đến ${formatVnd(offerSpread)}`
                      : `Đang đối soát ${retailerOffers.length} hệ thống bán lẻ chính hãng`
                    : vendorInfo.name}
                </p>
              </div>
              {retailerOffers.length >= 2 && offerSpread > 0 && (
                <span className="px-2.5 py-1 rounded-lg bg-emerald-100 text-emerald-900 border border-emerald-400 text-[10px] font-black">
                  Tiết kiệm tối đa {formatVnd(offerSpread)}
                </span>
              )}
            </div>

            {retailerOffers.length > 0 ? (
              <div className="space-y-2">
                {retailerOffers.map((offer) => {
                  const safeUrl = getSafeExternalUrl(offer.productUrl);
                  const discount =
                    offer.discountPercent ||
                    (offer.originalPrice && offer.originalPrice > offer.price
                      ? Math.round(((offer.originalPrice - offer.price) / offer.originalPrice) * 100)
                      : null);
                  return (
                    <div
                      key={offer.id || offer.productUrl}
                      className={`p-3 rounded-xl border-2 bg-white flex flex-col sm:flex-row sm:items-center justify-between gap-2.5 transition-all ${
                        offer.bestPrice
                          ? 'border-emerald-500 ring-1 ring-emerald-200 shadow-brutal-xs'
                          : 'border-warm-border'
                      }`}
                    >
                      <div className="space-y-1 min-w-0">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span
                            className={`px-2 py-0.5 rounded-md border text-[10px] font-black uppercase ${getRetailerBadgeStyle(
                              offer.retailerCode
                            )}`}
                          >
                            {offer.retailerName}
                          </span>
                          {offer.bestPrice && (
                            <span className="px-2 py-0.5 rounded-md bg-emerald-500 text-white text-[10px] font-black">
                              Giá tốt nhất
                            </span>
                          )}
                          <span
                            className={`px-2 py-0.5 rounded-md border text-[10px] font-bold ${
                              offer.inStock
                                ? 'bg-emerald-50 text-emerald-800 border-emerald-300'
                                : 'bg-stone-100 text-stone-600 border-stone-300'
                            }`}
                          >
                            {offer.inStock ? 'Còn hàng' : 'Tạm hết hàng'}
                          </span>
                        </div>
                        {offer.lastSyncedAt && (
                          <div className="text-[10px] text-warm-muted font-medium">
                            Đồng bộ: {formatVnDateTime(offer.lastSyncedAt, { shortDateTime: true })}
                          </div>
                        )}
                      </div>

                      <div className="flex flex-wrap items-center justify-between sm:justify-end gap-3 shrink-0">
                        <div className="text-left sm:text-right">
                          <div className="flex items-baseline gap-1.5 sm:justify-end">
                            <span
                              className={`text-sm font-black font-mono ${
                                offer.bestPrice ? 'text-emerald-700' : 'text-amber-700'
                              }`}
                            >
                              {formatVnd(offer.price)}
                            </span>
                            {discount && discount > 0 && (
                              <span className="px-1 py-0.5 rounded bg-rose-100 text-rose-800 border border-rose-300 text-[10px] font-black">
                                -{discount}%
                              </span>
                            )}
                          </div>
                          {offer.originalPrice && offer.originalPrice > offer.price && (
                            <div className="text-[11px] font-bold font-mono text-warm-muted line-through">
                              {formatVnd(offer.originalPrice)}
                            </div>
                          )}
                        </div>

                        {safeUrl && (
                          <a
                            href={safeUrl}
                            target="_blank"
                            rel="noopener noreferrer"
                            className="brutal-btn px-3 py-1.5 text-xs font-bold shadow-brutal-xs inline-flex items-center gap-1 whitespace-nowrap"
                          >
                            <span>Đến nơi bán</span>
                            <ExternalLink className="w-3.5 h-3.5" />
                          </a>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            ) : (
              <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-2 pt-1">
                <div className="font-black text-warm-text flex items-center gap-1.5">
                  <CheckCircle2 className="w-4 h-4 text-emerald-600" />
                  <span>{vendorInfo.name}</span>
                </div>
                {(() => {
                  const safeProductUrl = getSafeExternalUrl(product.productUrl);
                  return safeProductUrl ? (
                    <a
                      href={safeProductUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="brutal-btn px-3 py-1.5 text-xs font-bold shadow-brutal-xs flex items-center justify-center gap-1 self-start sm:self-auto"
                    >
                      <span>Xem tại {vendorInfo.badge}</span>
                      <ExternalLink className="w-3.5 h-3.5" />
                    </a>
                  ) : null;
                })()}
              </div>
            )}
          </div>

          {/* Category-Aware Quick Specs Highlights Matrix */}
          <div className="pt-2">
            <h3 className="text-xs font-extrabold uppercase tracking-wider text-warm-muted mb-2">
              Thông số phần cứng cốt lõi:
            </h3>
            <div className="grid grid-cols-2 sm:grid-cols-4 gap-2 text-xs">
              {quickSpecs.map((c) => (
                <div key={c.title} className="p-3 rounded-xl border-2 border-warm-border bg-white text-center shadow-brutal-xs">
                  <span className="text-[11px] font-bold text-warm-muted uppercase block">{c.title}</span>
                  <span className="font-black text-sm text-warm-text mt-0.5 block truncate" title={c.val}>
                    {c.val}
                  </span>
                  <span className="text-[10px] text-warm-muted truncate block mt-0.5" title={c.desc}>
                    {c.desc}
                  </span>
                </div>
              ))}
            </div>
          </div>
        </div>
      </section>

      {/* 2.5 Daily Promotional Price History Chart */}
      <PriceHistoryChart productId={product.id} />

      {/* 3. AI Smart Summary Section */}
      <section className="brutal-card p-6 sm:p-8 bg-warm-surface space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3 pb-3 border-b-2 border-warm-border/10">
          <div className="flex items-center gap-2">
            <div className="w-8 h-8 rounded-xl bg-amber-200 border-2 border-warm-border flex items-center justify-center text-amber-900 shadow-brutal-xs">
              <Sparkles className="w-4 h-4" />
            </div>
            <div>
              <h2 className="text-base sm:text-lg font-black text-warm-text">
                Tóm Tắt Đánh Giá Bằng Google Gemini
              </h2>
              <span className="text-xs text-warm-muted">
                Tổng hợp tự động từ {product.reviewCount || reviews.length || 0} bài đánh giá của người dùng
              </span>
            </div>
          </div>

          <div className="flex items-center gap-2">
            {summary && (effectiveReviewCount > 0 || Boolean(summary.pros) || Boolean(summary.cons)) && (
              <span
                className={`inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl border-2 border-warm-border text-xs font-black shadow-brutal-xs ${
                  summary.cached
                    ? 'bg-emerald-100 text-emerald-950'
                    : 'bg-amber-200 text-amber-950'
                }`}
              >
                {summary.cached ? (
                  <>
                    <Database className="w-3.5 h-3.5 text-emerald-700" />
                    <span>⚡ Đọc tức thì từ Cache Postgres</span>
                  </>
                ) : (
                  <>
                    <Sparkles className="w-3.5 h-3.5 text-amber-700" />
                    <span>✨ Vừa tóm tắt mới bằng Google Gemini</span>
                  </>
                )}
              </span>
            )}

            <button
              type="button"
              onClick={handleRefreshSummary}
              disabled={refreshingSummary}
              className="brutal-btn px-3 py-1.5 text-xs font-bold shadow-brutal-xs flex items-center gap-1.5 disabled:opacity-50 cursor-pointer"
            >
              <RefreshCw className={`w-3.5 h-3.5 ${refreshingSummary ? 'animate-spin' : ''}`} />
              <span>Làm mới tóm tắt</span>
            </button>
          </div>
        </div>

        {loadingSummary ? (
          <div className="py-8 text-center text-warm-muted flex items-center justify-center gap-2">
            <Loader2 className="w-5 h-5 animate-spin text-amber-500" />
            <span>Đang tạo tóm tắt AI đa chiều...</span>
          </div>
        ) : summary && effectiveReviewCount > 0 ? (
          <div className="space-y-4">
            <div className="p-4 rounded-xl border border-warm-border bg-amber-50/70 text-xs sm:text-sm font-medium text-amber-950 leading-relaxed">
              {summary.summaryText}
            </div>

            {(() => {
              const parseProsCons = (val: string | string[] | undefined): string[] => {
                if (!val) return [];
                if (Array.isArray(val)) return val;
                try {
                  const parsed = JSON.parse(val);
                  if (Array.isArray(parsed)) return parsed;
                } catch {
                  // ignore
                }
                return String(val)
                  .split('\n')
                  .map((s) => s.replace(/^[•\-*]\s*/, '').trim())
                  .filter(Boolean);
              };

              const prosList = parseProsCons(summary.pros);
              const consList = parseProsCons(summary.cons);

              if (prosList.length === 0 && consList.length === 0) {
                return null;
              }

              return (
                <div className="grid grid-cols-1 md:grid-cols-2 gap-4 text-xs">
                  {/* Pros */}
                  <div className="p-4 rounded-xl border-2 border-emerald-400 bg-emerald-50 space-y-2">
                    <div className="font-extrabold text-emerald-900 flex items-center gap-1.5 text-xs uppercase tracking-wider">
                      <CheckCircle2 className="w-4 h-4 text-emerald-600" />
                      <span>Ưu điểm nổi bật</span>
                    </div>
                    {prosList.length > 0 ? (
                      <ul className="space-y-1 font-semibold text-emerald-950 pl-5 list-disc">
                        {prosList.map((pro, i) => <li key={i}>{pro}</li>)}
                      </ul>
                    ) : (
                      <p className="font-medium text-emerald-900">Chưa có đủ ý kiến để tách ưu điểm cụ thể.</p>
                    )}
                  </div>

                  {/* Cons */}
                  <div className="p-4 rounded-xl border-2 border-amber-400 bg-amber-50 space-y-2">
                    <div className="font-extrabold text-amber-900 flex items-center gap-1.5 text-xs uppercase tracking-wider">
                      <AlertTriangle className="w-4 h-4 text-amber-600" />
                      <span>Điểm cần lưu ý</span>
                    </div>
                    {consList.length > 0 ? (
                      <ul className="space-y-1 font-semibold text-amber-950 pl-5 list-disc">
                        {consList.map((con, i) => <li key={i}>{con}</li>)}
                      </ul>
                    ) : (
                      <p className="font-medium text-amber-900">Chưa ghi nhận phản hồi tiêu cực nổi bật.</p>
                    )}
                  </div>
                </div>
              );
            })()}
          </div>
        ) : (
          <div className="p-4 rounded-xl border border-dashed border-warm-border bg-warm-bg text-center text-warm-muted text-xs font-semibold">
            {summary?.summaryText || 'Chưa có đánh giá nào từ người dùng để AI tổng hợp. Hãy là người đầu tiên chia sẻ trải nghiệm bên dưới!'}
          </div>
        )}
      </section>

      {/* 4. Category-Aware Dynamic Full Specifications Table */}
      <section className="brutal-card p-6 sm:p-8 bg-warm-surface space-y-4">
        <div className="flex items-center justify-between pb-3 border-b-2 border-warm-border/10">
          <h2 className="text-base sm:text-lg font-black text-warm-text flex items-center gap-2">
            <Cpu className="w-5 h-5 text-amber-600" />
            <span>Thông Số Kỹ Thuật Chi Tiết</span>
          </h2>
          <button
            type="button"
            onClick={() => setSpecsExpanded((prev) => !prev)}
            className="text-xs font-bold text-amber-700 hover:underline flex items-center gap-1 cursor-pointer"
          >
            <span>{specsExpanded ? 'Thu gọn' : 'Xem toàn bộ'}</span>
            {specsExpanded ? <ChevronUp className="w-4 h-4" /> : <ChevronDown className="w-4 h-4" />}
          </button>
        </div>

        <div className="space-y-6">
          {specGroups.map((grp) => {
            const rows = grp.fields
              .map((f) => {
                let val = specs[f.key];
                if (val === undefined || val === null || val === '') {
                  const matchKey = Object.keys(specs).find((k) => k.toLowerCase() === f.key.toLowerCase());
                  if (matchKey) val = specs[matchKey];
                }
                if (val !== undefined && val !== null && val !== '') {
                  renderedKeys.add(f.key.toLowerCase());
                  const displayVal = (f as any).format ? (f as any).format(val) : String(val);
                  return { label: f.label, val: displayVal };
                }
                return null;
              })
              .filter(Boolean);

            if (rows.length === 0) return null;

            return (
              <div key={grp.title} className="space-y-3">
                <h3 className="font-black text-sm text-warm-text flex items-center gap-2">
                  <span className="w-2.5 h-2.5 rounded-full bg-amber-400 border border-warm-border"></span>
                  <span>{grp.title}</span>
                </h3>
                <div className="grid grid-cols-1 md:grid-cols-2 gap-y-2 gap-x-6 text-xs">
                  {rows.map((row: any, i) => (
                    <div key={i} className="flex justify-between py-1.5 border-b border-warm-border/10">
                      <span className="text-warm-muted font-medium">{row.label}</span>
                      <span className="font-bold text-warm-text text-right max-w-[60%] break-words">
                        {row.val}
                      </span>
                    </div>
                  ))}
                </div>
              </div>
            );
          })}

          {/* Extra Custom Specs if expanded */}
          {specsExpanded && (
            <div className="pt-4 border-t border-warm-border/10 space-y-3">
              <h3 className="font-black text-sm text-warm-text flex items-center gap-2">
                <span className="w-2.5 h-2.5 rounded-full bg-sky-400 border border-warm-border"></span>
                <span>Thông Số Mở Rộng Bổ Sung</span>
              </h3>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-y-2 gap-x-6 text-xs">
                {Object.keys(specs)
                  .filter((k) => !renderedKeys.has(k.toLowerCase()) && specs[k] !== null && specs[k] !== undefined && specs[k] !== '')
                  .map((k) => {
                    const label = formatSpecLabel(k);
                    const formattedVal = formatSpecValue(k, specs[k], product.categoryCode);
                    return (
                      <div key={k} className="flex justify-between py-1.5 border-b border-warm-border/10">
                        <span className="text-warm-muted font-medium">{label}</span>
                        <span className="font-bold text-warm-text text-right max-w-[60%] break-words">
                          {formattedVal}
                        </span>
                      </div>
                    );
                  })}
              </div>
            </div>
          )}
        </div>
      </section>

      {/* 5. Related Products Suggestions */}
      {relatedProducts.length > 0 && (
        <section className="space-y-4">
          <div className="flex items-center justify-between">
            <h2 className="text-lg font-black text-warm-text flex items-center gap-2">
              <Scale className="w-5 h-5 text-amber-600" />
              <span>Sản Phẩm Cùng Phân Khúc Nên Cân Nhắc</span>
            </h2>
            <Link to="/search" className="text-xs font-bold text-amber-700 hover:underline">
              Xem thêm các dòng máy khác →
            </Link>
          </div>

          <div className="grid grid-cols-1 sm:grid-cols-3 gap-5">
            {relatedProducts.map((item, idx) => {
              const itemSpecs = (typeof item.specs === 'object' && item.specs) || {};
              const sub = [
                itemSpecs.cpu || itemSpecs.chipset || '',
                itemSpecs.ram ? formatSpecValue('ram', itemSpecs.ram, item.categoryCode) + ' RAM' : '',
                itemSpecs.storage ? formatSpecValue('storage', itemSpecs.storage, item.categoryCode) : '',
              ].filter(Boolean).join(' • ');

              const badges = [
                { text: 'Cùng tầm giá', cls: 'bg-amber-100 text-amber-900 border-amber-300' },
                { text: 'Đáng cân nhắc', cls: 'bg-sky-100 text-sky-900 border-sky-300' },
                { text: 'Cùng phân khúc', cls: 'bg-emerald-100 text-emerald-900 border-emerald-300' },
              ];
              const badge = badges[idx % badges.length];
              const relRating = formatRatingDisplay(item.avgRating, item.reviewCount);

              return (
                <div key={item.id} className="brutal-card p-5 bg-warm-surface flex flex-col justify-between">
                  <div>
                    <div className="flex justify-between items-start">
                      <span className={`px-2 py-0.5 rounded text-[11px] font-extrabold border ${badge.cls}`}>
                        {badge.text}
                      </span>
                      <span className="text-xs font-black text-emerald-700 bg-emerald-100 px-2 py-0.5 rounded-full">
                        {relRating.hasRating ? `★ ${relRating.text}` : 'Mới'}
                      </span>
                    </div>

                    <div className="w-full aspect-[4/3] rounded-xl border-2 border-warm-border bg-warm-subtle mt-3 p-3 flex items-center justify-center overflow-hidden shadow-brutal-xs">
                      <img
                        src={(item.imageUrls && item.imageUrls[0]) || 'https://images.unsplash.com/photo-1517336714731-489689fd1ca8?w=300'}
                        alt={item.name}
                        loading="lazy"
                        className="w-full h-full object-contain"
                        onError={(e) => {
                          (e.target as any).src = 'https://images.unsplash.com/photo-1517336714731-489689fd1ca8?w=300';
                        }}
                      />
                    </div>

                    <h3 className="font-extrabold text-base text-warm-text mt-3 truncate" title={item.name}>
                      {item.name}
                    </h3>
                    <p className="text-xs text-warm-muted mt-1 line-clamp-2">
                      {sub || 'Thông số chuẩn chính hãng'}
                    </p>
                    <div className="mt-3">
                      <span className="text-lg font-black text-amber-700">{formatVnd(item.price)}</span>
                    </div>
                  </div>

                  <div className="pt-4 mt-4 border-t border-warm-border/10 flex gap-2">
                    <Link
                      to={`/product/${item.id}`}
                      className="flex-1 text-center py-2 rounded-xl bg-warm-bg hover:bg-amber-100 text-warm-text font-bold text-xs border border-warm-border"
                    >
                      Chi tiết
                    </Link>
                    <Link
                      to={`/compare?ids=${product.id},${item.id}`}
                      className="brutal-btn flex-1 text-center py-2 text-xs font-black shadow-brutal-xs"
                    >
                      So sánh ngay
                    </Link>
                  </div>
                </div>
              );
            })}
          </div>
        </section>
      )}

      {/* 6. Verified User Reviews & Review Submission Form */}
      <section className="brutal-card p-6 sm:p-8 bg-warm-surface space-y-6">
        <div className="flex items-center justify-between pb-3 border-b-2 border-warm-border/10">
          <div>
            <h2 className="text-base sm:text-lg font-black text-warm-text flex items-center gap-2">
              <MessageSquare className="w-5 h-5 text-amber-600" />
              <span>Đánh Giá Từ Người Dùng</span>
            </h2>
            <span className="text-xs text-warm-muted font-medium">
              ({reviews.length} đánh giá đã được kiểm duyệt nội dung)
            </span>
          </div>

          <div className="flex items-center gap-2">
            <span className="text-2xl font-black text-amber-500">
              {productRatingDisplay.hasRating ? productRatingDisplay.text : '—'}
            </span>
            <span className="text-xs font-bold text-warm-muted">
              {productRatingDisplay.hasRating ? '/ 5 sao' : 'Chưa có đánh giá'}
            </span>
          </div>
        </div>

        {/* Review Form */}
        <div className="p-4 sm:p-5 rounded-2xl border-2 border-warm-border bg-warm-bg space-y-3">
          <div className="flex items-center justify-between">
            <h3 className="font-extrabold text-sm text-warm-text">
              {user ? `Gửi đánh giá với tư cách: ${user.name}` : 'Đăng nhập để gửi đánh giá'}
            </h3>
            {user && (
              <div className="flex items-center gap-1">
                {[1, 2, 3, 4, 5].map((star) => (
                  <button
                    key={star}
                    type="button"
                    aria-label={`Chọn ${star} sao`}
                    onClick={() => setRating(star)}
                    className="p-1 text-amber-500 hover:scale-110 transition-transform cursor-pointer"
                  >
                    <Star
                      className={`w-5 h-5 ${star <= rating ? 'fill-current' : 'text-warm-border'}`}
                    />
                  </button>
                ))}
              </div>
            )}
          </div>

          {user ? (
            <form onSubmit={handleReviewSubmit} className="space-y-3">
              <textarea
                value={content}
                onChange={(e) => setContent(e.target.value)}
                placeholder="Chia sẻ trải nghiệm thực tế về thời lượng pin, độ mượt khi sử dụng, chất lượng màn hình..."
                rows={3}
                className="w-full bg-white border-2 border-warm-border rounded-xl p-3 text-xs sm:text-sm font-medium focus:outline-none focus:border-amber-500"
              />

              {reviewError && (
                <div className="p-2.5 rounded-lg text-xs font-bold flex items-center gap-2 bg-rose-100 text-rose-900 border border-rose-300">
                  <AlertCircle className="w-4 h-4 text-rose-700 shrink-0" />
                  <span>{reviewError}</span>
                </div>
              )}

              {submitSuccess && (
                <div
                  className={`p-2.5 rounded-lg text-xs font-bold flex items-center gap-2 ${
                    submitIsSpam
                      ? 'bg-amber-100 text-amber-900 border border-amber-300'
                      : 'bg-emerald-100 text-emerald-900'
                  }`}
                >
                  {submitIsSpam ? (
                    <>
                      <AlertTriangle className="w-4 h-4 text-amber-700 shrink-0" />
                      <span>
                        Đánh giá đã được lưu nhưng tạm ẩn chờ kiểm duyệt do bộ lọc phát hiện dấu hiệu Spam/Quảng cáo/Vận chuyển.
                      </span>
                    </>
                  ) : (
                    <>
                      <Check className="w-4 h-4 text-emerald-600 shrink-0" />
                      <span>Cảm ơn bạn! Đánh giá đã được ghi nhận vào hệ thống thành công.</span>
                    </>
                  )}
                </div>
              )}

              <div className="flex justify-end">
                <button
                  type="submit"
                  disabled={submittingReview || !content.trim()}
                  className="brutal-btn px-5 py-2 text-xs font-black shadow-brutal-xs flex items-center gap-1.5 disabled:opacity-50 cursor-pointer"
                >
                  <Send className="w-3.5 h-3.5" />
                  <span>{submittingReview ? 'Đang gửi...' : 'Gửi Đánh Giá'}</span>
                </button>
              </div>
            </form>
          ) : (
            <div className="text-center py-4 space-y-2">
              <p className="text-xs text-warm-muted">
                Chỉ thành viên đã đăng nhập mới có thể gửi nhận xét và đánh giá sản phẩm.
              </p>
              <Link
                to={`/auth?redirect=${encodeURIComponent(location.pathname)}`}
                className="brutal-btn px-6 py-2 text-xs font-black shadow-brutal-xs inline-flex items-center gap-1.5"
              >
                <LogIn className="w-3.5 h-3.5" />
                <span>Đăng nhập để chia sẻ đánh giá</span>
              </Link>
            </div>
          )}
        </div>

        {/* Reviews List */}
        <div className="space-y-3">
          {reviews.length === 0 ? (
            <div className="text-center py-8 text-warm-muted text-xs font-bold">
              Chưa có đánh giá nào cho sản phẩm này. Hãy là người đầu tiên chia sẻ cảm nhận!
            </div>
          ) : (
            reviews.map((rev) => (
              <div
                key={rev.id}
                className="p-4 rounded-xl border border-warm-border bg-white space-y-1.5 text-xs shadow-brutal-xs"
              >
                <div className="flex items-center justify-between">
                  <div className="flex items-center gap-2">
                    <div className="w-6 h-6 rounded-full bg-amber-200 border border-warm-border flex items-center justify-center font-black text-[10px] text-amber-900">
                      {rev.reviewerName.charAt(0).toUpperCase()}
                    </div>
                    <span className="font-extrabold text-warm-text">{rev.reviewerName}</span>
                    <span className="text-[10px] text-emerald-700 bg-emerald-100 px-1.5 py-0.5 rounded font-bold">
                      ✓ Đã mua hàng
                    </span>
                  </div>

                  <div className="flex items-center text-amber-500">
                    {Array.from({ length: rev.rating || 5 }).map((_, i) => (
                      <Star key={i} className="w-3.5 h-3.5 fill-current" />
                    ))}
                  </div>
                </div>

                <p className="text-warm-text font-medium leading-relaxed pt-1">{rev.content}</p>

                {rev.createdAt && (
                  <div className="text-[10px] text-warm-muted">
                    {formatVnDateTime(rev.createdAt, { dateOnly: true })}
                  </div>
                )}
              </div>
            ))
          )}
        </div>
      </section>

      {/* 7. Interactive "Hỏi AI về sản phẩm" Modal */}
      {isAskAiOpen && (
        <div className="fixed inset-0 z-[60] bg-black/50 backdrop-blur-sm flex items-center justify-center p-4">
          <div className="brutal-card p-6 bg-warm-surface w-full max-w-lg space-y-4">
            <div className="flex items-center justify-between pb-3 border-b-2 border-warm-border/10">
              <h3 className="text-base font-extrabold text-warm-text flex items-center gap-2">
                <Sparkles className="w-5 h-5 text-amber-600" />
                <span>Trợ Lý Google Gemini Phân Tích: {product.name}</span>
              </h3>
              <button
                type="button"
                aria-label="Đóng hộp thoại Hỏi AI"
                onClick={() => setIsAskAiOpen(false)}
                className="text-warm-muted hover:text-warm-text font-black text-sm p-1 cursor-pointer"
              >
                ✕
              </button>
            </div>

            {/* Quick Questions Chips */}
            <div className="space-y-1.5 text-xs">
              <span className="font-bold text-warm-muted text-[11px] uppercase">Gợi ý câu hỏi nhanh:</span>
              <div className="flex flex-wrap gap-1.5">
                {askAiSuggestions.map((chip, idx) => (
                  <button
                    key={idx}
                    type="button"
                    onClick={() => {
                      setAiQuestion(chip);
                      handleAskAiSubmit(chip);
                    }}
                    className="p-1.5 rounded-lg border border-warm-border bg-warm-bg text-[11px] font-bold text-warm-text hover:bg-amber-100 text-left cursor-pointer"
                  >
                    {chip}
                  </button>
                ))}
              </div>
            </div>

            {/* Input Form */}
            <form
              onSubmit={(e) => {
                e.preventDefault();
                handleAskAiSubmit(aiQuestion);
              }}
              className="flex items-center gap-2"
            >
              <input
                type="text"
                value={aiQuestion}
                onChange={(e) => setAiQuestion(e.target.value)}
                placeholder="Nhập câu hỏi của bạn về chiếc máy này..."
                className="flex-1 bg-warm-bg border-2 border-warm-border rounded-xl px-3 py-2 text-xs font-bold focus:outline-none"
              />
              <button
                type="submit"
                disabled={aiThinking || !aiQuestion.trim()}
                className="brutal-btn px-4 py-2 text-xs font-black shadow-brutal-xs disabled:opacity-50 cursor-pointer"
              >
                {aiThinking ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Send className="w-3.5 h-3.5" />}
              </button>
            </form>

            {/* AI Answer Preview */}
            {aiThinking && (
              <div className="p-4 rounded-xl border border-warm-border bg-amber-50 text-xs font-semibold text-amber-900 flex items-center gap-2">
                <Loader2 className="w-4 h-4 animate-spin text-amber-600" />
                <span>Google Gemini đang phân tích bảng thông số kỹ thuật...</span>
              </div>
            )}

            {aiAnswer && !aiThinking && (
              <div className="p-4 rounded-xl border-2 border-amber-400 bg-amber-50 text-xs text-amber-950 font-medium leading-relaxed space-y-1">
                <div className="font-extrabold text-[11px] text-amber-900 uppercase">Câu trả lời từ Google Gemini:</div>
                <p>{aiAnswer}</p>
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  );
};

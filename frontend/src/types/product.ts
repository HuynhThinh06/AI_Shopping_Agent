export interface ProductOfferDTO {
  id: number;
  productId: number;
  retailerCode: string;
  retailerName: string;
  productUrl: string;
  retailerSku?: string | null;
  price: number;
  originalPrice?: number | null;
  discountPercent?: number | null;
  inStock: boolean;
  isActive: boolean;
  lastSyncedAt?: string | null;
  lastSyncNote?: string | null;
  bestPrice: boolean;
}

export interface ProductOfferRequest {
  retailerCode?: string;
  retailerName?: string;
  productUrl: string;
  retailerSku?: string | null;
  price: number;
  originalPrice?: number | null;
  inStock?: boolean;
  isActive?: boolean;
}

export interface ProductDetailDTO {
  id: number;
  categoryCode: string;
  sku?: string;
  name: string;
  brand: string;
  price: number;
  originalPrice?: number | null;
  discountPercent?: number | null;
  priceUpdatedAt?: string | null;
  stockQuantity?: number;
  isActive?: boolean;
  productUrl?: string;
  avgRating?: number;
  reviewCount?: number;
  specs?: Record<string, any>;
  imageUrls?: string[];
  offerCount?: number;
  offers?: ProductOfferDTO[];
}

export interface PriceHistoryPointDTO {
  date: string;
  price: number;
  originalPrice?: number | null;
  discountPercent?: number | null;
  source: string;
  note?: string | null;
}

export interface ProductPriceHistoryDTO {
  productId: number;
  productName: string;
  currentPrice: number;
  originalPrice?: number | null;
  discountPercent?: number | null;
  priceUpdatedAt?: string | null;
  lowestPrice: number;
  highestPrice: number;
  averagePrice: number;
  previousPrice?: number | null;
  priceChange: number;
  priceChangePercent: number;
  isLowestInPeriod: boolean;
  days: number;
  points: PriceHistoryPointDTO[];
}

export interface AutoPriceSyncStatusDTO {
  enabled: boolean;
  cronExpression: string;
  scheduleDescription: string;
  running: boolean;
  triggerType: string;
  totalTargets: number;
  processedCount: number;
  scrapedCount: number;
  updatedCount: number;
  unchangedCount: number;
  skippedAnomalyCount: number;
  failedCount: number;
  lastStartedAt?: string | null;
  lastFinishedAt?: string | null;
  lastMessage?: string | null;
  recentWarnings: string[];
}

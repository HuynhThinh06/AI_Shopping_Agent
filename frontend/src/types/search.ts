export interface SearchRequest {
  queryText: string;
  sessionId?: string;
  userEmail?: string;
  userId?: number;
  topK?: number;
}

export interface ExtractedCriteria {
  categoryCode?: string;
  brand?: string | null;
  excludedBrands?: string[];
  budgetMin?: number | null;
  budgetMax?: number | null;
  targetBudget?: number | null;
  target?: string | null;
  requiredSpecs?: Record<string, string>;
}

export interface RankedProduct {
  productId: number;
  productName?: string;
  name?: string;
  brand?: string;
  price: number;
  originalPrice?: number | null;
  discountPercent?: number | null;
  priceUpdatedAt?: string | null;
  avgRating?: number;
  reviewCount?: number;
  primaryImageUrl?: string;
  productUrl?: string;
  offerCount?: number;
  specs?: Record<string, any>;
  rankPosition: number;
  score: number;
  specMatchScore?: number;
  effectiveSpecScore?: number;
  priceScore?: number;
  ratingScore?: number;
  reasoning?: string;
  calculatedReasoning?: string;
}

export interface SearchResponse {
  queryId: number;
  extractedCriteria: ExtractedCriteria;
  results: RankedProduct[];
  totalMatched: number;
}

export interface FacetOptionDTO {
  id: string;
  label: string;
  queryPattern?: string;
  min?: number | null;
  max?: number | null;
  specKey?: string;
  operator?: string;
  value?: any;
  count?: number;
}

export interface CategoryFacetDTO {
  groupKey: string;
  groupLabel: string;
  filterType: 'preset' | 'multiselect' | 'boolean';
  options: FacetOptionDTO[];
}

export interface AdminRecentQueryDTO {
  id: number;
  queryText: string;
  category: string;
  criteriaSummary: string;
  topRecommendation: string;
  latencyMs: number;
  status: string;
  createdAt: string;
}

export interface SystemStatsDTO {
  totalProducts: number;
  laptopProducts?: number;
  phoneProducts?: number;
  totalReviews: number;
  activeReviews?: number;
  spamReviews?: number;
  totalQueries: number;
  totalSearches?: number;
  totalLlmCalls: number;
  successLlmCalls: number;
  failedLlmCalls: number;
  avgLatencyMs: number;
  totalTokensUsed: number;
  totalTokens?: number;
  estimatedCostUsd: number;
  recentQueries?: AdminRecentQueryDTO[];
}

export interface LlmLogItem {
  id: number;
  queryId?: number | null;
  requestType: string;
  status: string;
  retryCount: number;
  latencyMs: number;
  tokensUsed: number;
  promptExcerpt: string;
  responseExcerpt: string;
  promptText?: string;
  responseText?: string;
  createdAt: string;
}

export interface AdminReviewDTO {
  id: number;
  productId: number;
  productName: string;
  reviewerName: string;
  rating: number;
  content: string;
  isSpam: boolean;
  isActive: boolean;
  createdAt: string;
}

export interface GinBenchmarkRequest {
  categoryCode?: string;
  specKey?: string;
  specValue?: string;
  iterations?: number;
}

export interface GinBenchmarkResult {
  categoryCode: string;
  specKey: string;
  specValue: string;
  iterations: number;
  seqScanAvgLatencyMs: number;
  ginIndexAvgLatencyMs: number;
  speedupRatio: number;
  speedupPercent: number;
  matchedCount: number;
  seqScanExecutionPlan: string;
  ginIndexExecutionPlan: string;
  seqScanSamples: number[];
  ginIndexSamples: number[];
}

export interface LatencyBreakdownItem {
  stage: string;
  latencyMs: number;
  note?: string;
}

export interface BenchmarkStats {
  totalGroundTruthQueries: number;
  totalGroundTruthLabels?: number;
  evaluatedQueries?: number;
  metricsSource?: 'LIVE_DB' | 'HISTORICAL_FALLBACK' | string;
  baselinePrecision: number;
  baselineRecall: number;
  baselineMacroF1: number;
  stage2Precision: number;
  stage2Recall: number;
  stage2MacroF1: number;
  stage3Precision: number;
  stage3Recall: number;
  stage3MacroF1: number;
  precisionGainPct: number;
  f1GainPct: number;
  scalingRowCount: number;
  scalingTestQuery: string;
  scalingSeqScanAvgMs: number;
  scalingGinIndexAvgMs: number;
  scalingSpeedupRatio: number;
  scalingLatencyReductionPct: number;
  latencyBreakdown: LatencyBreakdownItem[];
}

export interface AdminUserDTO {
  id: number;
  username: string;
  email: string;
  displayName?: string;
  role: string;
  isActive: boolean;
  createdAt: string;
  updatedAt?: string;
}

export interface CategoryAttributeOption {
  id?: number;
  attributeKey: string;
  attributeLabel: string;
  unit?: string;
  dataType: string;
  isFilterable?: boolean;
  displayOrder?: number;
}

export interface CategoryOption {
  id: number;
  code: string;
  name: string;
  description?: string;
  isActive?: boolean;
  attributes?: CategoryAttributeOption[];
}

export interface AuditLogDTO {
  id: number;
  adminId?: number | null;
  adminUsername: string;
  action: string;
  entityType: string;
  entityId?: string | null;
  summary: string;
  details?: Record<string, any> | null;
  ipAddress?: string | null;
  createdAt: string;
}

export interface BulkActionRequest {
  ids: number[];
  action: string;
}

export interface BulkActionResultDTO {
  action: string;
  requested: number;
  processed: number;
  skippedIds: number[];
}

export interface TrendPointDTO {
  date: string;
  searches: number;
  llmCalls: number;
  llmFailed: number;
  avgLatencyMs: number;
  tokens: number;
  newReviews: number;
  newUsers: number;
}

export interface DashboardTrendsDTO {
  days: number;
  from: string;
  to: string;
  series: TrendPointDTO[];
  totals: Record<string, number>;
  previousTotals: Record<string, number>;
}


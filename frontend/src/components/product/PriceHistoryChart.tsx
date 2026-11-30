import React, { useEffect, useState } from 'react';
import {
  ResponsiveContainer,
  AreaChart,
  Area,
  XAxis,
  YAxis,
  CartesianGrid,
  Tooltip,
} from 'recharts';
import { productApi } from '../../api/productApi';
import type { ProductPriceHistoryDTO } from '../../types/product';
import {
  TrendingDown,
  TrendingUp,
  Minus,
  Calendar,
  Loader2,
  Award,
  AlertCircle,
} from 'lucide-react';

interface PriceHistoryChartProps {
  productId: number;
}

const PERIOD_OPTIONS: Array<7 | 30 | 90> = [7, 30, 90];

const SOURCE_LABELS: Record<string, string> = {
  AUTO_SYNC: 'Đồng bộ tự động',
  ADMIN_MANUAL: 'Cập nhật thủ công',
  EXCEL_IMPORT: 'Nhập Excel',
  INITIAL: 'Khởi tạo',
  CURRENT: 'Giá hiện tại',
};

function formatVnd(price: number): string {
  return new Intl.NumberFormat('vi-VN').format(price) + ' đ';
}

function formatShortDate(dateStr: string): string {
  if (!dateStr || dateStr.length < 10) return dateStr;
  const parts = dateStr.split('-');
  if (parts.length === 3) {
    return `${parts[2]}/${parts[1]}`;
  }
  return dateStr;
}

function formatAxisMillion(val: number, highPrecision = false): string {
  if (val >= 1_000_000) {
    const millions = val / 1_000_000;
    if (highPrecision) {
      return `${Number(millions.toFixed(2))}tr`;
    }
    return `${Number.isInteger(millions) ? millions : millions.toFixed(1)}tr`;
  }
  if (val >= 1_000) {
    return `${Math.round(val / 1_000)}k`;
  }
  return String(val);
}

interface CustomTooltipProps {
  active?: boolean;
  payload?: Array<{ payload?: any }>;
}

const PriceTooltip: React.FC<CustomTooltipProps> = ({ active, payload }) => {
  if (!active || !payload || payload.length === 0) return null;
  const pt = payload[0]?.payload;
  if (!pt) return null;

  return (
    <div className="bg-warm-surface border-2 border-warm-text rounded-xl p-3 shadow-brutal-sm text-xs space-y-1">
      <div className="font-black text-warm-text">Ngày {formatShortDate(pt.date)}</div>
      <div className="font-black text-amber-700 text-sm">{formatVnd(pt.price)}</div>
      {pt.originalPrice && pt.originalPrice > pt.price && (
        <div className="text-[11px] text-warm-muted">
          Niêm yết: <span className="line-through">{formatVnd(pt.originalPrice)}</span>{' '}
          {pt.discountPercent ? <span className="text-rose-700 font-black">(-{pt.discountPercent}%)</span> : null}
        </div>
      )}
      <div className="text-[11px] font-bold text-warm-muted">
        Nguồn: {SOURCE_LABELS[pt.source] || pt.source}
      </div>
      {pt.note && (
        <div className="text-[11px] text-emerald-800 font-medium max-w-[220px] truncate" title={pt.note}>
          {pt.note}
        </div>
      )}
    </div>
  );
};

export const PriceHistoryChart: React.FC<PriceHistoryChartProps> = ({ productId }) => {
  const [days, setDays] = useState<7 | 30 | 90>(30);
  const [data, setData] = useState<ProductPriceHistoryDTO | null>(null);
  const [loading, setLoading] = useState<boolean>(true);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    setError(null);
    productApi
      .getPriceHistory(productId, days)
      .then((res) => {
        if (!cancelled) setData(res);
      })
      .catch(() => {
        if (!cancelled) setError('Không thể tải biểu đồ biến động giá.');
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [productId, days]);

  const chartData = (data?.points || []).map((pt) => ({
    ...pt,
    shortDate: formatShortDate(pt.date),
  }));

  const prices = chartData.map((pt) => pt.price).filter((p) => typeof p === 'number' && !Number.isNaN(p));
  const minChartPrice = prices.length > 0 ? Math.min(...prices) : 0;
  const maxChartPrice = prices.length > 0 ? Math.max(...prices) : 0;
  const priceSpread = maxChartPrice - minChartPrice;
  const isFlatPrice = prices.length > 0 && priceSpread === 0;
  const useHighPrecisionAxis = priceSpread > 0 && priceSpread < 1_000_000;
  const yDomain: [number | string, number | string] = isFlatPrice
    ? [Math.max(0, Math.floor(minChartPrice * 0.92)), Math.ceil(maxChartPrice * 1.08)]
    : [
        Math.max(0, Math.floor(minChartPrice - Math.max(priceSpread * 0.15, 200_000))),
        Math.ceil(maxChartPrice + Math.max(priceSpread * 0.15, 200_000)),
      ];
  const yTicks = isFlatPrice
    ? [Math.max(0, Math.round(minChartPrice * 0.95)), minChartPrice, Math.round(minChartPrice * 1.05)]
    : undefined;

  const hasDelta = data?.previousPrice != null;
  const priceChange = data?.priceChange || 0;
  const changePct = data?.priceChangePercent || 0;

  return (
    <section className="brutal-card p-6 sm:p-8 bg-warm-surface space-y-5">
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 pb-3 border-b-2 border-warm-border/10">
        <div>
          <div className="flex flex-wrap items-center gap-2">
            <h2 className="text-base sm:text-lg font-black text-warm-text flex items-center gap-2">
              <Calendar className="w-4 h-4 text-amber-600" />
              <span>Biến Động Giá Khuyến Mãi Theo Ngày</span>
            </h2>
            {data?.isLowestInPeriod && (data?.points?.length || 0) >= 2 && (
              <span className="inline-flex items-center gap-1 px-2.5 py-0.5 rounded-full bg-emerald-100 text-emerald-900 border border-emerald-400 text-[11px] font-black">
                <Award className="w-3 h-3" />
                <span>Giá tốt nhất trong {days} ngày</span>
              </span>
            )}
          </div>
          <p className="text-xs text-warm-muted mt-0.5">
            Theo dõi xu hướng giá bán thực tế để chọn đúng thời điểm mua ưu đãi nhất.
          </p>
        </div>

        <div className="flex items-center gap-1.5 self-start sm:self-auto">
          {PERIOD_OPTIONS.map((opt) => (
            <button
              key={opt}
              type="button"
              onClick={() => setDays(opt)}
              className={`px-3 py-1.5 rounded-xl border-2 text-xs font-black transition-all cursor-pointer ${
                days === opt
                  ? 'bg-amber-300 border-warm-text text-warm-text shadow-brutal-xs'
                  : 'bg-warm-bg border-warm-border text-warm-muted hover:text-warm-text'
              }`}
            >
              {opt} ngày
            </button>
          ))}
        </div>
      </div>

      {loading ? (
        <div className="py-10 flex items-center justify-center gap-2 text-xs font-bold text-warm-muted">
          <Loader2 className="w-4 h-4 animate-spin text-amber-600" />
          <span>Đang tải lịch sử giá...</span>
        </div>
      ) : error ? (
        <div className="p-4 rounded-xl bg-rose-50 border border-rose-300 text-rose-800 text-xs font-bold flex items-center gap-2">
          <AlertCircle className="w-4 h-4 flex-shrink-0" />
          <span>{error}</span>
        </div>
      ) : data ? (
        <>
          <div className="grid grid-cols-2 lg:grid-cols-4 gap-3 text-xs">
            <div className="p-3 rounded-xl border-2 border-warm-border bg-warm-bg">
              <div className="text-[11px] font-bold text-warm-muted">Thấp nhất ({days}N)</div>
              <div className="text-sm sm:text-base font-black text-emerald-700 mt-0.5 font-mono">
                {formatVnd(data.lowestPrice)}
              </div>
            </div>
            <div className="p-3 rounded-xl border-2 border-warm-border bg-warm-bg">
              <div className="text-[11px] font-bold text-warm-muted">Cao nhất ({days}N)</div>
              <div className="text-sm sm:text-base font-black text-rose-700 mt-0.5 font-mono">
                {formatVnd(data.highestPrice)}
              </div>
            </div>
            <div className="p-3 rounded-xl border-2 border-warm-border bg-warm-bg">
              <div className="text-[11px] font-bold text-warm-muted">Giá trung bình</div>
              <div className="text-sm sm:text-base font-black text-warm-text mt-0.5 font-mono">
                {formatVnd(data.averagePrice)}
              </div>
            </div>
            <div className="p-3 rounded-xl border-2 border-warm-border bg-warm-bg">
              <div className="text-[11px] font-bold text-warm-muted">So với kỳ trước</div>
              <div className="mt-0.5 flex items-center gap-1 font-black text-sm">
                {!hasDelta || priceChange === 0 ? (
                  <span className="text-warm-muted flex items-center gap-1">
                    <Minus className="w-3.5 h-3.5" /> Ổn định
                  </span>
                ) : priceChange < 0 ? (
                  <span className="text-emerald-700 flex items-center gap-1">
                    <TrendingDown className="w-4 h-4" />
                    {formatVnd(Math.abs(priceChange))} ({changePct}%)
                  </span>
                ) : (
                  <span className="text-rose-700 flex items-center gap-1">
                    <TrendingUp className="w-4 h-4" />
                    +{formatVnd(priceChange)} (+{changePct}%)
                  </span>
                )}
              </div>
            </div>
          </div>

          {chartData.length <= 1 ? (
            <div className="p-4 rounded-xl border-2 border-dashed border-warm-border bg-warm-bg text-xs font-medium text-warm-muted flex items-center justify-between gap-3">
              <span>
                Mới có 1 mốc giá ghi nhận gần nhất ({formatShortDate(chartData[0]?.date || '')}:{' '}
                <strong className="text-warm-text">{formatVnd(data.currentPrice)}</strong>). Biểu đồ đường sẽ hiển thị tự động khi có thêm các lần cập nhật giá theo ngày tiếp theo.
              </span>
            </div>
          ) : (
            <div className="h-[240px] w-full pt-2">
              <ResponsiveContainer width="100%" height="100%">
                <AreaChart data={chartData} margin={{ top: 10, right: 12, left: 0, bottom: 0 }}>
                  <defs>
                    <linearGradient id={`priceGrad-${productId}`} x1="0" y1="0" x2="0" y2="1">
                      <stop offset="5%" stopColor="#d97706" stopOpacity={0.32} />
                      <stop offset="95%" stopColor="#d97706" stopOpacity={0.03} />
                    </linearGradient>
                  </defs>
                  <CartesianGrid strokeDasharray="3 3" stroke="#e5e0d8" />
                  <XAxis
                    dataKey="shortDate"
                    tick={{ fontSize: 11, fontWeight: 700, fill: '#6b655e' }}
                    tickLine={false}
                  />
                  <YAxis
                    tickFormatter={(v) => formatAxisMillion(Number(v), useHighPrecisionAxis)}
                    width={58}
                    domain={yDomain as any}
                    ticks={yTicks}
                    tick={{ fontSize: 11, fontWeight: 700, fill: '#6b655e' }}
                    tickLine={false}
                  />
                  <Tooltip content={<PriceTooltip />} />
                  <Area
                    type="monotone"
                    dataKey="price"
                    stroke="#b45309"
                    strokeWidth={3}
                    fill={`url(#priceGrad-${productId})`}
                    activeDot={{ r: 5, stroke: '#1f1b18', strokeWidth: 2, fill: '#fbbf24' }}
                  />
                </AreaChart>
              </ResponsiveContainer>
            </div>
          )}
        </>
      ) : null}
    </section>
  );
};

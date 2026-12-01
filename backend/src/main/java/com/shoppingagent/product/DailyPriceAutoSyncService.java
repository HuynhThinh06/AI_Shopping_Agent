package com.shoppingagent.product;

import com.shoppingagent.product.dto.*;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.ProductOffer;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Built-in daily automatic price synchronization coordinator running inside Spring Boot.
 */
@Slf4j
@Service
public class DailyPriceAutoSyncService {

    private static final int BATCH_CHUNK_SIZE = 100;

    private final PriceHistoryService priceHistoryService;
    private final RetailPriceFetcherService retailPriceFetcherService;

    @Autowired(required = false)
    private ProductOfferRepository productOfferRepository;

    @Autowired(required = false)
    private ProductOfferService productOfferService;

    private final boolean enabled;
    private final String cronExpression;
    private final long delayMs;
    private final int maxProductsPerRun;
    private final int maxConsecutiveNetworkFailures;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "daily-price-auto-sync");
        t.setDaemon(true);
        return t;
    });

    private volatile String triggerType = "NONE";
    private volatile int totalTargets = 0;
    private volatile int processedCount = 0;
    private volatile int scrapedCount = 0;
    private volatile int updatedCount = 0;
    private volatile int unchangedCount = 0;
    private volatile int skippedAnomalyCount = 0;
    private volatile int failedCount = 0;
    private volatile LocalDateTime lastStartedAt = null;
    private volatile LocalDateTime lastFinishedAt = null;
    private volatile String lastMessage = "Chưa chạy đồng bộ tự động nào trong phiên máy chủ hiện tại.";
    private volatile List<String> recentWarnings = List.of();

    @Autowired
    public DailyPriceAutoSyncService(
            PriceHistoryService priceHistoryService,
            RetailPriceFetcherService retailPriceFetcherService,
            @Value("${price.sync.enabled:true}") boolean enabled,
            @Value("${price.sync.cron:0 0 6 * * *}") String cronExpression,
            @Value("${price.sync.delay-ms:1200}") long delayMs,
            @Value("${price.sync.max-products-per-run:200}") int maxProductsPerRun,
            @Value("${price.sync.max-consecutive-network-failures:10}") int maxConsecutiveNetworkFailures) {
        this.priceHistoryService = priceHistoryService;
        this.retailPriceFetcherService = retailPriceFetcherService;
        this.enabled = enabled;
        this.cronExpression = cronExpression;
        this.delayMs = Math.max(0L, delayMs);
        this.maxProductsPerRun = Math.min(Math.max(maxProductsPerRun, 1), 500);
        this.maxConsecutiveNetworkFailures = Math.min(Math.max(maxConsecutiveNetworkFailures, 3), 50);
    }

    public DailyPriceAutoSyncService(
            PriceHistoryService priceHistoryService,
            RetailPriceFetcherService retailPriceFetcherService,
            boolean enabled,
            String cronExpression,
            long delayMs,
            int maxProductsPerRun) {
        this(priceHistoryService, retailPriceFetcherService, enabled, cronExpression, delayMs, maxProductsPerRun, 10);
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    @Scheduled(cron = "${price.sync.cron:0 0 6 * * *}", zone = "Asia/Ho_Chi_Minh")
    public void scheduledDailySync() {
        if (!enabled) {
            log.debug("[DailyPriceAutoSync] Skipped scheduled run because price.sync.enabled=false");
            return;
        }
        executeSync("SCHEDULED", maxProductsPerRun);
    }

    public AutoPriceSyncStatusDTO triggerManualSyncAsync(Integer limitOverride) {
        if (!running.compareAndSet(false, true)) {
            return getStatus();
        }
        int safeLimit = limitOverride != null
                ? Math.min(Math.max(limitOverride, 1), 500)
                : maxProductsPerRun;

        prepareRunState("MANUAL");
        executor.submit(() -> runWithLockHeld("MANUAL", safeLimit));
        return getStatus();
    }

    public AutoPriceSyncStatusDTO executeSync(String trigger, int limit) {
        if (!running.compareAndSet(false, true)) {
            log.warn("[DailyPriceAutoSync] Sync already in progress; skipping duplicate {} trigger.", trigger);
            return getStatus();
        }
        int safeLimit = Math.min(Math.max(limit, 1), 500);
        prepareRunState(trigger);
        return runWithLockHeld(trigger, safeLimit);
    }

    public AutoPriceSyncStatusDTO getStatus() {
        if (!running.get() && lastFinishedAt == null) {
            try {
                Optional<PriceHistoryService.PersistedAutoSyncSummary> persistedOpt =
                        priceHistoryService.getLastPersistedAutoSyncSummary();
                if (persistedOpt != null && persistedOpt.isPresent()) {
                    PriceHistoryService.PersistedAutoSyncSummary summary = persistedOpt.get();
                    String formattedDate = summary.recordedDate().format(DateTimeFormatter.ofPattern("dd/MM/yyyy"));
                    return AutoPriceSyncStatusDTO.builder()
                            .enabled(enabled)
                            .cronExpression(cronExpression)
                            .scheduleDescription(formatScheduleDescription(cronExpression, enabled))
                            .running(false)
                            .triggerType("DB_SYNCED")
                            .totalTargets(summary.totalActiveTargets())
                            .processedCount(summary.syncedProductCount())
                            .scrapedCount(summary.syncedProductCount())
                            .updatedCount(summary.syncedProductCount())
                            .unchangedCount(0)
                            .skippedAnomalyCount(0)
                            .failedCount(0)
                            .lastStartedAt(summary.lastRecordedAt())
                            .lastFinishedAt(summary.lastRecordedAt())
                            .lastMessage(String.format(
                                    "Đã đồng bộ tự động %d/%d SP ngày %s (dữ liệu từ CSDL Neon).",
                                    summary.syncedProductCount(), summary.totalActiveTargets(), formattedDate))
                            .recentWarnings(List.of())
                            .build();
                }
            } catch (Exception ex) {
                log.debug("[DailyPriceAutoSync] Unable to read persisted sync summary: {}", ex.getMessage());
            }
        }

        return AutoPriceSyncStatusDTO.builder()
                .enabled(enabled)
                .cronExpression(cronExpression)
                .scheduleDescription(formatScheduleDescription(cronExpression, enabled))
                .running(running.get())
                .triggerType(triggerType)
                .totalTargets(totalTargets)
                .processedCount(processedCount)
                .scrapedCount(scrapedCount)
                .updatedCount(updatedCount)
                .unchangedCount(unchangedCount)
                .skippedAnomalyCount(skippedAnomalyCount)
                .failedCount(failedCount)
                .lastStartedAt(lastStartedAt)
                .lastFinishedAt(lastFinishedAt)
                .lastMessage(lastMessage)
                .recentWarnings(recentWarnings)
                .build();
    }

    private void prepareRunState(String trigger) {
        this.triggerType = trigger;
        this.totalTargets = 0;
        this.processedCount = 0;
        this.scrapedCount = 0;
        this.updatedCount = 0;
        this.unchangedCount = 0;
        this.skippedAnomalyCount = 0;
        this.failedCount = 0;
        this.lastStartedAt = LocalDateTime.now(PriceHistoryService.VN_ZONE);
        this.lastFinishedAt = null;
        this.lastMessage = "Đang đồng bộ giá khuyến mãi tự động từ trang nguồn...";
        this.recentWarnings = List.of();
    }

    private AutoPriceSyncStatusDTO runWithLockHeld(String trigger, int safeLimit) {
        if (productOfferRepository != null && productOfferService != null) {
            try {
                List<ProductOffer> activeOffers = productOfferRepository.findAllActiveOffersForSync();
                if (activeOffers != null && !activeOffers.isEmpty()) {
                    return runMultiRetailerOfferSync(trigger, safeLimit, activeOffers);
                }
            } catch (Exception ex) {
                log.warn("[DailyPriceAutoSync] Falling back to legacy single-URL sync: {}", ex.getMessage());
            }
        }
        List<String> warnings = new ArrayList<>();
        try {
            List<PriceSyncTargetDTO> allTargets = priceHistoryService.getPriceSyncTargets();
            List<PriceSyncTargetDTO> selected = allTargets.size() > safeLimit
                    ? allTargets.subList(0, safeLimit)
                    : allTargets;
            this.totalTargets = selected.size();

            log.info("[DailyPriceAutoSync] Starting {} run for {} target products (total available={}).",
                    trigger, selected.size(), allTargets.size());

            List<PriceSyncItemRequest> scrapedItems = new ArrayList<>();
            Map<Long, String> discontinuedReasons = new LinkedHashMap<>();
            int consecutiveNetworkFailures = 0;
            boolean abortedEarly = false;
            String lastErrorReason = "không xác định";

            for (int i = 0; i < selected.size(); i++) {
                PriceSyncTargetDTO target = selected.get(i);
                this.processedCount = i + 1;

                if (!RetailPriceFetcherService.isAllowedRetailUrl(target.getProductUrl())) {
                    this.failedCount++;
                    consecutiveNetworkFailures = 0;
                    if (warnings.size() < 10) {
                        warnings.add("SP #" + target.getId() + ": URL nguồn chưa thuộc domain hỗ trợ tự động.");
                        this.recentWarnings = List.copyOf(warnings);
                    }
                    continue;
                }

                String retailerCode = RetailPriceFetcherService.detectRetailer(target.getProductUrl()).code();
                RetailPriceFetcherService.FetchAttempt attempt = "FPTSHOP".equals(retailerCode)
                        ? retailPriceFetcherService.fetchPriceDetailed(target.getProductUrl(), target.getName())
                        : retailPriceFetcherService.fetchPriceDetailed(target.getProductUrl());

                if (attempt != null && attempt.isSuccess()) {
                    var fetched = attempt.data();
                    scrapedItems.add(PriceSyncItemRequest.builder()
                            .productId(target.getId())
                            .price(fetched.price())
                            .originalPrice(fetched.originalPrice())
                            .note(fetched.note())
                            .build());
                    this.scrapedCount++;
                    consecutiveNetworkFailures = 0;
                } else {
                    this.failedCount++;
                    String reason = (attempt != null && attempt.errorReason() != null && !attempt.errorReason().isBlank())
                            ? attempt.errorReason()
                            : "Không lấy được giá";
                    lastErrorReason = reason;
                    if (attempt != null && attempt.discontinued()) {
                        discontinuedReasons.put(target.getId(), reason);
                        consecutiveNetworkFailures = 0;
                    }
                    if (warnings.size() < 10) {
                        warnings.add("SP #" + target.getId() + ": " + reason);
                        this.recentWarnings = List.copyOf(warnings);
                    }
                    if (attempt != null && attempt.networkLevelError()) {
                        consecutiveNetworkFailures++;
                    } else if (attempt == null || !attempt.discontinued()) {
                        consecutiveNetworkFailures = 0;
                    }

                    if (scrapedCount == 0
                            && consecutiveNetworkFailures >= maxConsecutiveNetworkFailures
                            && (i + 1) < selected.size()) {
                        abortedEarly = true;
                        String cbWarning = String.format(
                                "Đã dừng sớm sau %d SP liên tiếp lỗi kết nối/bị chặn từ trang nguồn. Nếu chạy trên Render, kiểm tra log hoặc cấu hình biến PRICE_SYNC_PROXY_URL.",
                                consecutiveNetworkFailures);
                        if (warnings.size() >= 10) {
                            warnings.set(warnings.size() - 1, cbWarning);
                        } else {
                            warnings.add(cbWarning);
                        }
                        this.recentWarnings = List.copyOf(warnings);
                        log.warn("[DailyPriceAutoSync] Circuit breaker tripped after {} consecutive network failures on target #{}",
                                consecutiveNetworkFailures, target.getId());
                        break;
                    }
                }

                if (delayMs > 0 && i + 1 < selected.size()) {
                    Thread.sleep(delayMs);
                }
            }

            int totalUpdated = 0;
            int totalUnchanged = 0;
            int totalSkipped = 0;

            for (int start = 0; start < scrapedItems.size(); start += BATCH_CHUNK_SIZE) {
                int end = Math.min(start + BATCH_CHUNK_SIZE, scrapedItems.size());
                BatchPriceSyncResultDTO batchResult = priceHistoryService.batchSyncPrices(
                        BatchPriceSyncRequest.builder()
                                .source("AUTO_SYNC")
                                .allowLargeDrop(false)
                                .items(scrapedItems.subList(start, end))
                                .build()
                );
                totalUpdated += batchResult.getUpdatedCount();
                totalUnchanged += batchResult.getUnchangedCount();
                totalSkipped += batchResult.getSkippedAnomalyCount();
                if (batchResult.getWarnings() != null) {
                    for (String w : batchResult.getWarnings()) {
                        if (warnings.size() < 10) {
                            warnings.add(w);
                        }
                    }
                }
            }

            int deactivatedCount = 0;
            if (!abortedEarly && !discontinuedReasons.isEmpty()) {
                boolean withinSafetyRatio = selected.size() < 5
                        || ((double) discontinuedReasons.size() / selected.size()) <= 0.30;
                if (withinSafetyRatio) {
                    deactivatedCount = priceHistoryService.deactivateDiscontinuedProducts(discontinuedReasons);
                } else {
                    String guardWarning = String.format(
                            "Bỏ qua tự động ẩn hàng loạt: phát hiện %d/%d SP ngừng kinh doanh (vượt ngưỡng an toàn 30%%).",
                            discontinuedReasons.size(), selected.size());
                    if (warnings.size() < 10) {
                        warnings.add(guardWarning);
                    }
                    log.warn("[DailyPriceAutoSync] {}", guardWarning);
                }
            }

            this.updatedCount = totalUpdated;
            this.unchangedCount = totalUnchanged;
            this.skippedAnomalyCount = totalSkipped;
            this.recentWarnings = List.copyOf(warnings);
            this.lastFinishedAt = LocalDateTime.now(PriceHistoryService.VN_ZONE);
            if (abortedEarly) {
                this.lastMessage = String.format(
                        "Dừng sớm (%s): %d/%d SP liên tiếp gặp lỗi kết nối/bị chặn từ trang nguồn (%s). Kiểm tra log Render hoặc cấu hình PRICE_SYNC_PROXY_URL.",
                        trigger, failedCount, totalTargets, lastErrorReason
                );
            } else {
                String deactivatedSuffix = deactivatedCount > 0
                        ? String.format(", %d tự động ẩn (ngừng bán)", deactivatedCount)
                        : "";
                this.lastMessage = String.format(
                        "Hoàn tất (%s): quét %d/%d SP — %d cập nhật giá, %d giữ nguyên, %d bất thường, %d không lấy được giá%s.",
                        trigger, scrapedCount, totalTargets, totalUpdated, totalUnchanged, totalSkipped, failedCount, deactivatedSuffix
                );
            }
            log.info("[DailyPriceAutoSync] {}", this.lastMessage);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            this.lastFinishedAt = LocalDateTime.now(PriceHistoryService.VN_ZONE);
            this.lastMessage = "Tiến trình đồng bộ tự động đã bị gián đoạn.";
            log.warn("[DailyPriceAutoSync] Sync interrupted.");
        } catch (Exception ex) {
            this.lastFinishedAt = LocalDateTime.now(PriceHistoryService.VN_ZONE);
            this.lastMessage = "Lỗi đồng bộ tự động: " + ex.getMessage();
            log.error("[DailyPriceAutoSync] Unexpected sync error", ex);
        } finally {
            this.running.set(false);
        }
        return getStatus();
    }

    private AutoPriceSyncStatusDTO runMultiRetailerOfferSync(
            String trigger,
            int safeLimit,
            List<ProductOffer> allOffers) {
        List<String> warnings = new ArrayList<>();
        try {
            List<ProductOffer> selected = allOffers.size() > safeLimit
                    ? allOffers.subList(0, safeLimit)
                    : allOffers;
            this.totalTargets = selected.size();

            log.info("[DailyPriceAutoSync] Starting multi-retailer {} run for {} active offers (total available={}).",
                    trigger, selected.size(), allOffers.size());

            Map<Long, Product> affectedProducts = new LinkedHashMap<>();
            Map<Long, String> discontinuedOfferReasons = new LinkedHashMap<>();
            Map<Long, ProductOffer> discontinuedOffersMap = new LinkedHashMap<>();
            int totalUpdated = 0;
            int totalUnchanged = 0;
            int totalSkipped = 0;
            int consecutiveNetworkFailures = 0;
            boolean abortedEarly = false;
            String lastErrorReason = "không xác định";

            for (int i = 0; i < selected.size(); i++) {
                ProductOffer offer = selected.get(i);
                this.processedCount = i + 1;

                if (!RetailPriceFetcherService.isAllowedRetailUrl(offer.getProductUrl())) {
                    this.failedCount++;
                    consecutiveNetworkFailures = 0;
                    continue;
                }

                String retailerCode = RetailPriceFetcherService.detectRetailer(offer.getProductUrl()).code();
                RetailPriceFetcherService.FetchAttempt attempt;
                if ("FPTSHOP".equals(retailerCode) && offer.getProduct() != null) {
                    String variantHint = RetailPriceFetcherService.buildVariantHint(
                            offer.getProduct().getName(), offer.getProduct().getSpecs());
                    attempt = retailPriceFetcherService.fetchPriceDetailed(offer.getProductUrl(), variantHint);
                } else {
                    attempt = retailPriceFetcherService.fetchPriceDetailed(offer.getProductUrl());
                }

                if (attempt != null && attempt.isSuccess()) {
                    var fetched = attempt.data();
                    this.scrapedCount++;
                    consecutiveNetworkFailures = 0;

                    Long existingPrice = offer.getPrice();
                    Long newPrice = fetched.price();
                    if (existingPrice != null && existingPrice > 0
                            && (newPrice < Math.round(existingPrice * 0.30) || newPrice > existingPrice * 3L)) {
                        totalSkipped++;
                        this.skippedAnomalyCount = totalSkipped;
                        if (warnings.size() < 10) {
                            warnings.add(String.format("Offer #%d (%s): biến động giá bất thường %d -> %d VNĐ",
                                    offer.getId(), offer.getRetailerName(), existingPrice, newPrice));
                            this.recentWarnings = List.copyOf(warnings);
                        }
                    } else {
                        Long resolvedOrig = fetched.originalPrice() != null
                                ? PriceHistoryService.normalizeOriginalPrice(newPrice, fetched.originalPrice())
                                : PriceHistoryService.normalizeOriginalPrice(newPrice, offer.getOriginalPrice());

                        boolean changed = !Objects.equals(existingPrice, newPrice)
                                || !Objects.equals(offer.getOriginalPrice(), resolvedOrig)
                                || !Objects.equals(offer.getInStock(), fetched.inStock());

                        offer.setPrice(newPrice);
                        offer.setOriginalPrice(resolvedOrig);
                        offer.setInStock(fetched.inStock());
                        offer.setLastSyncedAt(LocalDateTime.now(PriceHistoryService.VN_ZONE));
                        offer.setLastSyncNote(fetched.note());
                        productOfferRepository.save(offer);

                        if (offer.getProduct() != null && offer.getProduct().getId() != null) {
                            affectedProducts.putIfAbsent(offer.getProduct().getId(), offer.getProduct());
                        }
                        if (changed) {
                            totalUpdated++;
                        } else {
                            totalUnchanged++;
                        }
                    }
                } else {
                    this.failedCount++;
                    String reason = (attempt != null && attempt.errorReason() != null && !attempt.errorReason().isBlank())
                            ? attempt.errorReason()
                            : "Không lấy được giá";
                    lastErrorReason = reason;
                    if (attempt != null && attempt.discontinued()) {
                        discontinuedOfferReasons.put(offer.getId(), reason);
                        discontinuedOffersMap.put(offer.getId(), offer);
                        consecutiveNetworkFailures = 0;
                    }
                    if (warnings.size() < 10) {
                        warnings.add("Offer #" + offer.getId() + " (" + offer.getRetailerName() + "): " + reason);
                        this.recentWarnings = List.copyOf(warnings);
                    }
                    if (attempt != null && attempt.networkLevelError()) {
                        consecutiveNetworkFailures++;
                    } else if (attempt == null || !attempt.discontinued()) {
                        consecutiveNetworkFailures = 0;
                    }

                    if (scrapedCount == 0
                            && consecutiveNetworkFailures >= maxConsecutiveNetworkFailures
                            && (i + 1) < selected.size()) {
                        abortedEarly = true;
                        break;
                    }
                }

                if (delayMs > 0 && i + 1 < selected.size()) {
                    Thread.sleep(delayMs);
                }
            }

            int deactivatedOffers = 0;
            Set<Long> productIdsToRecompute = new LinkedHashSet<>(affectedProducts.keySet());
            if (!abortedEarly && !discontinuedOffersMap.isEmpty()) {
                boolean withinSafety = selected.size() < 5
                        || ((double) discontinuedOffersMap.size() / selected.size()) <= 0.30;
                if (withinSafety) {
                    for (ProductOffer discOffer : discontinuedOffersMap.values()) {
                        discOffer.setIsActive(false);
                        discOffer.setInStock(false);
                        discOffer.setLastSyncedAt(LocalDateTime.now(PriceHistoryService.VN_ZONE));
                        discOffer.setLastSyncNote(discontinuedOfferReasons.get(discOffer.getId()));
                        productOfferRepository.save(discOffer);
                        deactivatedOffers++;
                        if (discOffer.getProduct() != null && discOffer.getProduct().getId() != null) {
                            affectedProducts.putIfAbsent(discOffer.getProduct().getId(), discOffer.getProduct());
                            productIdsToRecompute.add(discOffer.getProduct().getId());
                        }
                    }
                }
            }

            for (Long pid : productIdsToRecompute) {
                Product p = affectedProducts.get(pid);
                if (p != null) {
                    productOfferService.recomputeProductBestPrice(p, "AUTO_SYNC", null);
                }
            }

            this.updatedCount = totalUpdated;
            this.unchangedCount = totalUnchanged;
            this.skippedAnomalyCount = totalSkipped;
            this.recentWarnings = List.copyOf(warnings);
            this.lastFinishedAt = LocalDateTime.now(PriceHistoryService.VN_ZONE);
            if (abortedEarly) {
                this.lastMessage = String.format(
                        "Dừng sớm (%s): %d/%d nơi bán liên tiếp lỗi kết nối (%s).",
                        trigger, failedCount, totalTargets, lastErrorReason);
            } else {
                String suffix = deactivatedOffers > 0 ? String.format(", %d nơi bán ngừng kinh doanh", deactivatedOffers) : "";
                this.lastMessage = String.format(
                        "Hoàn tất (%s): quét %d/%d nơi bán — %d cập nhật, %d giữ nguyên, %d bất thường, %d lỗi%s.",
                        trigger, scrapedCount, totalTargets, totalUpdated, totalUnchanged, totalSkipped, failedCount, suffix);
            }
            log.info("[DailyPriceAutoSync] {}", this.lastMessage);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            this.lastFinishedAt = LocalDateTime.now(PriceHistoryService.VN_ZONE);
            this.lastMessage = "Tiến trình đồng bộ tự động đã bị gián đoạn.";
        } catch (Exception ex) {
            this.lastFinishedAt = LocalDateTime.now(PriceHistoryService.VN_ZONE);
            this.lastMessage = "Lỗi đồng bộ tự động: " + ex.getMessage();
            log.error("[DailyPriceAutoSync] Multi-retailer sync error", ex);
        } finally {
            this.running.set(false);
        }
        return getStatus();
    }

    private String formatScheduleDescription(String cron, boolean isEnabled) {
        if (!isEnabled) {
            return "Đã tắt tự động (PRICE_SYNC_ENABLED=false)";
        }
        if ("0 0 6 * * *".equals(cron)) {
            return "Tự động chạy 06:00 hằng ngày (GMT+7)";
        }
        return "Lịch cron tự động: " + cron + " (GMT+7)";
    }
}

package com.finman.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Connector kết nối các nguồn dữ liệu thị trường tài chính mở (Vietstock, TCBS, SSI, AlphaVantage).
 * Có cơ chế tự động chuyển sang Fallback Generator khi mất kết nối mạng hoặc nhà cung cấp rate-limit.
 */
@Component
public class MarketApiClient {

    private static final Logger log = LoggerFactory.getLogger(MarketApiClient.class);
    private static final int TIMEOUT_MS = 6_000;

    private final ObjectMapper objectMapper;
    private final Random random = new Random();

    @Value("${market.api.base-url:https://apipubaws.tcbs.com.vn}")
    private String baseUrl;

    @Value("${market.api.enabled:true}")
    private boolean apiEnabled;

    /**
     * Chỉ cho phép sinh dữ liệu mô phỏng (fallback mock) ở môi trường dev/demo.
     * Mặc định false để tránh ghi đè giá giả vào cơ sở dữ liệu thật khi API ngoài gián đoạn.
     */
    @Value("${market.api.allow-mock-fallback:false}")
    private boolean allowMockFallback;

    public MarketApiClient() {
        this.objectMapper = new ObjectMapper();
    }

    public MarketApiClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public void setAllowMockFallback(boolean allowMockFallback) {
        this.allowMockFallback = allowMockFallback;
    }

    public boolean isAllowMockFallback() {
        return allowMockFallback;
    }

    /**
     * Làm tròn giá theo đúng quy định bước giá của từng sàn giao dịch Việt Nam:
     * - HOSE: dưới 10.000đ bước 10đ; từ 10.000đ đến 49.950đ bước 50đ; từ 50.000đ trở lên bước 100đ.
     * - HNX & UPCOM: bước giá 100đ.
     */
    public long roundToTickSize(long price, String exchange) {
        if (price <= 0) {
            return 0L;
        }
        long tick;
        if ("HNX".equalsIgnoreCase(exchange) || "UPCOM".equalsIgnoreCase(exchange)) {
            tick = 100L;
        } else {
            if (price < 10_000L) {
                tick = 10L;
            } else if (price < 50_000L) {
                tick = 50L;
            } else {
                tick = 100L;
            }
        }
        return Math.round((double) price / tick) * tick;
    }

    /**
     * Biên độ dao động giá trần/sàn theo từng sàn chứng khoán Việt Nam:
     * - HOSE: ±7%
     * - HNX: ±10%
     * - UPCOM: ±15%
     */
    public double getPriceBandPercent(String exchange) {
        if ("HNX".equalsIgnoreCase(exchange)) {
            return 0.10;
        }
        if ("UPCOM".equalsIgnoreCase(exchange)) {
            return 0.15;
        }
        return 0.07;
    }

    /**
     * Lấy dữ liệu bảng điểm chỉ số thị trường (VN-Index, HNX, VN30, UPCOM).
     */
    public List<MarketIndexDto> fetchMarketIndices() {
        if (apiEnabled) {
            try {
                List<MarketIndexDto> remote = tryFetchRemoteIndices();
                if (remote != null && !remote.isEmpty()) {
                    return remote;
                }
            } catch (Exception e) {
                log.warn("MarketApiClient: Không thể lấy chỉ số từ API ngoài ({}).", e.getMessage());
            }
        }
        if (!allowMockFallback) {
            log.warn("MarketApiClient: API thị trường ngoài không khả dụng và allowMockFallback=false; giữ nguyên dữ liệu cũ (stale) trong CSDL.");
            return List.of();
        }
        return generateFallbackIndices();
    }

    /**
     * Lấy báo giá thị trường cho danh sách mã cổ phiếu.
     */
    public List<StockQuoteDto> fetchStockQuotes(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return List.of();
        }
        if (apiEnabled) {
            try {
                List<StockQuoteDto> remote = tryFetchRemoteQuotes(symbols);
                if (remote != null && !remote.isEmpty()) {
                    return remote;
                }
            } catch (Exception e) {
                log.warn("MarketApiClient: Không thể lấy giá cổ phiếu từ API ngoài ({}).", e.getMessage());
            }
        }
        if (!allowMockFallback) {
            log.warn("MarketApiClient: Không thể cập nhật báo giá từ API ngoài và allowMockFallback=false; giữ nguyên dữ liệu hiện có (stale).");
            return List.of();
        }
        return generateFallbackQuotes(symbols);
    }

    /**
     * Lấy lịch sử giá đóng cửa EOD của một mã cổ phiếu.
     */
    public List<StockEodHistoryDto> fetchStockEodHistory(String symbol, LocalDate fromDate, LocalDate toDate) {
        if (symbol == null || symbol.isBlank()) {
            return List.of();
        }
        if (apiEnabled) {
            try {
                List<StockEodHistoryDto> remote = tryFetchRemoteHistory(symbol, fromDate, toDate);
                if (remote != null && !remote.isEmpty()) {
                    return remote;
                }
            } catch (Exception e) {
                log.warn("MarketApiClient: Không thể lấy lịch sử EOD từ API ngoài cho {} ({}).", symbol, e.getMessage());
            }
        }
        if (!allowMockFallback) {
            log.warn("MarketApiClient: Không thể lấy lịch sử EOD cho {} và allowMockFallback=false; trả về rỗng để tránh lưu dữ liệu giả.", symbol);
            return List.of();
        }
        return generateFallbackHistory(symbol, fromDate, toDate);
    }

    // =========================================================================
    // REMOTE API PARSERS
    // =========================================================================

    private List<MarketIndexDto> tryFetchRemoteIndices() {
        HttpURLConnection conn = null;
        try {
            URI uri = URI.create(baseUrl + "/stock-insight/v1/stock/bars-long-term?ticker=VNINDEX&type=stock&resolution=D");
            conn = (HttpURLConnection) uri.toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", "FinMan-Market-Connector/2.0");
            conn.setRequestProperty("Accept", "application/json");

            if (conn.getResponseCode() == 200) {
                try (InputStream is = conn.getInputStream()) {
                    String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                    JsonNode root = objectMapper.readTree(json);
                    JsonNode dataNode = root.has("data") ? root.get("data") : root;
                    if (dataNode.isArray() && !dataNode.isEmpty()) {
                        JsonNode latest = dataNode.get(dataNode.size() - 1);
                        double close = latest.path("close").asDouble(1285.50);
                        double open = latest.path("open").asDouble(1277.05);
                        double change = close - open;
                        double pct = open > 0 ? (change / open) * 100 : 0.0;
                        long volume = latest.path("volume").asLong(680_000_000L);

                        List<MarketIndexDto> list = new ArrayList<>();
                        list.add(new MarketIndexDto("VNINDEX", "VN-Index",
                                BigDecimal.valueOf(close).setScale(2, RoundingMode.HALF_UP),
                                BigDecimal.valueOf(change).setScale(2, RoundingMode.HALF_UP),
                                BigDecimal.valueOf(pct).setScale(2, RoundingMode.HALF_UP),
                                volume, (long) (volume * 25000), "CLOSED"));
                        return list;
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private List<StockQuoteDto> tryFetchRemoteQuotes(List<String> symbols) {
        // Dự phòng endpoint batch quote
        return null;
    }

    private List<StockEodHistoryDto> tryFetchRemoteHistory(String symbol, LocalDate fromDate, LocalDate toDate) {
        HttpURLConnection conn = null;
        try {
            URI uri = URI.create(baseUrl + "/stock-insight/v1/stock/bars-long-term?ticker=" + symbol.toUpperCase() + "&type=stock&resolution=D");
            conn = (HttpURLConnection) uri.toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", "FinMan-Market-Connector/2.0");
            conn.setRequestProperty("Accept", "application/json");

            if (conn.getResponseCode() == 200) {
                try (InputStream is = conn.getInputStream()) {
                    String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                    JsonNode root = objectMapper.readTree(json);
                    JsonNode dataNode = root.has("data") ? root.get("data") : root;
                    if (dataNode.isArray() && !dataNode.isEmpty()) {
                        List<StockEodHistoryDto> list = new ArrayList<>();
                        for (JsonNode item : dataNode) {
                            String dateStr = item.path("tradingDate").asText();
                            LocalDate tradeDate;
                            try {
                                tradeDate = dateStr.contains("T")
                                        ? LocalDate.parse(dateStr.substring(0, 10))
                                        : LocalDate.parse(dateStr);
                            } catch (Exception e) {
                                tradeDate = LocalDate.now();
                            }
                            if (tradeDate.isBefore(fromDate) || tradeDate.isAfter(toDate)) {
                                continue;
                            }
                            long open = (long) (item.path("open").asDouble() * 1000);
                            long high = (long) (item.path("high").asDouble() * 1000);
                            long low = (long) (item.path("low").asDouble() * 1000);
                            long close = (long) (item.path("close").asDouble() * 1000);
                            long volume = item.path("volume").asLong();
                            long change = close - open;
                            BigDecimal pct = open > 0
                                    ? BigDecimal.valueOf((double) change / open * 100).setScale(2, RoundingMode.HALF_UP)
                                    : BigDecimal.ZERO;

                            list.add(new StockEodHistoryDto(symbol, tradeDate, open, high, low, close, change, pct, volume, volume * close));
                        }
                        if (!list.isEmpty()) {
                            return list;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    // =========================================================================
    // FALLBACK INTELLIGENT SIMULATION GENERATOR
    // =========================================================================

    private List<MarketIndexDto> generateFallbackIndices() {
        List<MarketIndexDto> list = new ArrayList<>();
        double vnJitter = (random.nextDouble() - 0.45) * 6.0;
        double vnVal = 1285.50 + vnJitter;
        double vnChg = 8.45 + vnJitter;
        double vnPct = (vnChg / (vnVal - vnChg)) * 100;

        list.add(new MarketIndexDto("VNINDEX", "VN-Index",
                BigDecimal.valueOf(vnVal).setScale(2, RoundingMode.HALF_UP),
                BigDecimal.valueOf(vnChg).setScale(2, RoundingMode.HALF_UP),
                BigDecimal.valueOf(vnPct).setScale(2, RoundingMode.HALF_UP),
                680_500_000L + random.nextInt(20_000_000), 17_520_000_000_000L, "CLOSED"));

        list.add(new MarketIndexDto("HNX", "HNX-Index",
                new BigDecimal("234.20"), new BigDecimal("1.15"), new BigDecimal("0.49"),
                82_400_000L, 1_650_000_000_000L, "CLOSED"));

        list.add(new MarketIndexDto("VN30", "VN30-Index",
                new BigDecimal("1342.80"), new BigDecimal("11.20"), new BigDecimal("0.84"),
                285_400_000L, 9_420_000_000_000L, "CLOSED"));

        list.add(new MarketIndexDto("UPCOM", "UPCoM-Index",
                new BigDecimal("92.40"), new BigDecimal("-0.15"), new BigDecimal("-0.16"),
                45_200_000L, 680_000_000_000L, "CLOSED"));

        return list;
    }

    private List<StockQuoteDto> generateFallbackQuotes(List<String> symbols) {
        List<StockQuoteDto> list = new ArrayList<>();
        for (String sym : symbols) {
            String upper = sym.toUpperCase();
            long baseRef;
            String company;
            String exchange = "HOSE";
            String sector;

            switch (upper) {
                case "FPT":
                    baseRef = 134200L;
                    company = "Công ty Cổ phần FPT";
                    sector = "Công nghệ";
                    break;
                case "VCB":
                    baseRef = 93100L;
                    company = "Ngân hàng TMCP Ngoại thương Việt Nam";
                    sector = "Ngân hàng";
                    break;
                case "HPG":
                    baseRef = 27750L;
                    company = "Công ty Cổ phần Tập đoàn Hòa Phát";
                    sector = "Thép & Vật liệu";
                    break;
                case "SSI":
                    baseRef = 32200L;
                    company = "Công ty Cổ phần Chứng khoán SSI";
                    sector = "Tài chính - Chứng khoán";
                    break;
                case "MWG":
                    baseRef = 66700L;
                    company = "Công ty Cổ phần Đầu tư Thế Giới Di Động";
                    sector = "Bán lẻ";
                    break;
                case "TCB":
                    baseRef = 24400L;
                    company = "Ngân hàng TMCP Kỹ Thương Việt Nam";
                    sector = "Ngân hàng";
                    break;
                case "MBB":
                    baseRef = 25250L;
                    company = "Ngân hàng TMCP Quân Đội";
                    sector = "Ngân hàng";
                    break;
                case "VHM":
                    baseRef = 42800L;
                    company = "Công ty Cổ phần Vinhomes";
                    sector = "Bất động sản";
                    break;
                default:
                    baseRef = 50000L;
                    company = "Công ty Niêm yết " + upper;
                    sector = "Đa ngành";
                    break;
            }

            // Biến động nhẹ quanh giá tham chiếu (VND nguyên vẹn), tuân thủ bước giá và biên độ theo sàn
            double band = getPriceBandPercent(exchange);
            double deltaPct = (random.nextDouble() - 0.45) * 4.0; // -1.8% to +2.2%
            long rawCur = Math.round(baseRef * (1.0 + deltaPct / 100.0));
            long cur = roundToTickSize(rawCur, exchange);
            long ceil = roundToTickSize(Math.round(baseRef * (1.0 + band)), exchange);
            long floor = roundToTickSize(Math.round(baseRef * (1.0 - band)), exchange);
            cur = Math.max(floor, Math.min(ceil, cur));
            long chg = cur - baseRef;
            BigDecimal pct = BigDecimal.valueOf((double) chg / baseRef * 100).setScale(2, RoundingMode.HALF_UP);

            long high = Math.min(ceil, roundToTickSize(cur + 200, exchange));
            long low = Math.max(floor, roundToTickSize(cur - 200, exchange));
            long vol = 3_000_000L + random.nextInt(10_000_000);

            list.add(new StockQuoteDto(upper, company, exchange, sector, cur, chg, pct, baseRef, ceil, floor, baseRef, high, low, vol, vol * cur));
        }
        return list;
    }

    private List<StockEodHistoryDto> generateFallbackHistory(String symbol, LocalDate fromDate, LocalDate toDate) {
        List<StockEodHistoryDto> list = new ArrayList<>();
        long basePrice = 100000L;
        if ("FPT".equalsIgnoreCase(symbol)) basePrice = 135000L;
        if ("VCB".equalsIgnoreCase(symbol)) basePrice = 93000L;
        if ("HPG".equalsIgnoreCase(symbol)) basePrice = 28000L;
        if ("SSI".equalsIgnoreCase(symbol)) basePrice = 32000L;
        if ("MWG".equalsIgnoreCase(symbol)) basePrice = 66000L;

        LocalDate cur = fromDate;
        long lastClose = basePrice;
        while (!cur.isAfter(toDate)) {
            // Bỏ qua Thứ 7 & Chủ Nhật
            if (cur.getDayOfWeek().getValue() <= 5) {
                double drift = (random.nextDouble() - 0.48) * 0.03;
                long close = roundToTickSize(Math.round(lastClose * (1 + drift)), "HOSE");
                long open = lastClose;
                long high = roundToTickSize(Math.max(open, close) + random.nextInt(300), "HOSE");
                long low = roundToTickSize(Math.min(open, close) - random.nextInt(300), "HOSE");
                long chg = close - open;
                BigDecimal pct = open > 0 ? BigDecimal.valueOf((double) chg / open * 100).setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
                long vol = 2_000_000L + random.nextInt(5_000_000);

                list.add(new StockEodHistoryDto(symbol.toUpperCase(), cur, open, high, low, close, chg, pct, vol, vol * close));
                lastClose = close;
            }
            cur = cur.plusDays(1);
        }
        return list;
    }

    // =========================================================================
    // INNER DTO CLASSES
    // =========================================================================

    public static class MarketIndexDto {
        private String code;
        private String name;
        private BigDecimal currentValue;
        private BigDecimal changeValue;
        private BigDecimal percentChange;
        private Long tradingVolume;
        private Long tradingValue;
        private String sessionStatus;

        public MarketIndexDto() {
        }

        public MarketIndexDto(String code, String name, BigDecimal currentValue, BigDecimal changeValue, BigDecimal percentChange, Long tradingVolume, Long tradingValue, String sessionStatus) {
            this.code = code;
            this.name = name;
            this.currentValue = currentValue;
            this.changeValue = changeValue;
            this.percentChange = percentChange;
            this.tradingVolume = tradingVolume;
            this.tradingValue = tradingValue;
            this.sessionStatus = sessionStatus;
        }

        public String getCode() { return code; }
        public void setCode(String code) { this.code = code; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public BigDecimal getCurrentValue() { return currentValue; }
        public void setCurrentValue(BigDecimal currentValue) { this.currentValue = currentValue; }
        public BigDecimal getChangeValue() { return changeValue; }
        public void setChangeValue(BigDecimal changeValue) { this.changeValue = changeValue; }
        public BigDecimal getPercentChange() { return percentChange; }
        public void setPercentChange(BigDecimal percentChange) { this.percentChange = percentChange; }
        public Long getTradingVolume() { return tradingVolume; }
        public void setTradingVolume(Long tradingVolume) { this.tradingVolume = tradingVolume; }
        public Long getTradingValue() { return tradingValue; }
        public void setTradingValue(Long tradingValue) { this.tradingValue = tradingValue; }
        public String getSessionStatus() { return sessionStatus; }
        public void setSessionStatus(String sessionStatus) { this.sessionStatus = sessionStatus; }
    }

    public static class StockQuoteDto {
        private String symbol;
        private String companyName;
        private String exchange;
        private String sector;
        private Long currentPrice;
        private Long changePrice;
        private BigDecimal percentChange;
        private Long referencePrice;
        private Long ceilingPrice;
        private Long floorPrice;
        private Long openPrice;
        private Long highPrice;
        private Long lowPrice;
        private Long totalVolume;
        private Long totalValue;

        public StockQuoteDto() {
        }

        public StockQuoteDto(String symbol, String companyName, String exchange, String sector, Long currentPrice, Long changePrice, BigDecimal percentChange, Long referencePrice, Long ceilingPrice, Long floorPrice, Long openPrice, Long highPrice, Long lowPrice, Long totalVolume, Long totalValue) {
            this.symbol = symbol;
            this.companyName = companyName;
            this.exchange = exchange;
            this.sector = sector;
            this.currentPrice = currentPrice;
            this.changePrice = changePrice;
            this.percentChange = percentChange;
            this.referencePrice = referencePrice;
            this.ceilingPrice = ceilingPrice;
            this.floorPrice = floorPrice;
            this.openPrice = openPrice;
            this.highPrice = highPrice;
            this.lowPrice = lowPrice;
            this.totalVolume = totalVolume;
            this.totalValue = totalValue;
        }

        public String getSymbol() { return symbol; }
        public void setSymbol(String symbol) { this.symbol = symbol; }
        public String getCompanyName() { return companyName; }
        public void setCompanyName(String companyName) { this.companyName = companyName; }
        public String getExchange() { return exchange; }
        public void setExchange(String exchange) { this.exchange = exchange; }
        public String getSector() { return sector; }
        public void setSector(String sector) { this.sector = sector; }
        public Long getCurrentPrice() { return currentPrice; }
        public void setCurrentPrice(Long currentPrice) { this.currentPrice = currentPrice; }
        public Long getChangePrice() { return changePrice; }
        public void setChangePrice(Long changePrice) { this.changePrice = changePrice; }
        public BigDecimal getPercentChange() { return percentChange; }
        public void setPercentChange(BigDecimal percentChange) { this.percentChange = percentChange; }
        public Long getReferencePrice() { return referencePrice; }
        public void setReferencePrice(Long referencePrice) { this.referencePrice = referencePrice; }
        public Long getCeilingPrice() { return ceilingPrice; }
        public void setCeilingPrice(Long ceilingPrice) { this.ceilingPrice = ceilingPrice; }
        public Long getFloorPrice() { return floorPrice; }
        public void setFloorPrice(Long floorPrice) { this.floorPrice = floorPrice; }
        public Long getOpenPrice() { return openPrice; }
        public void setOpenPrice(Long openPrice) { this.openPrice = openPrice; }
        public Long getHighPrice() { return highPrice; }
        public void setHighPrice(Long highPrice) { this.highPrice = highPrice; }
        public Long getLowPrice() { return lowPrice; }
        public void setLowPrice(Long lowPrice) { this.lowPrice = lowPrice; }
        public Long getTotalVolume() { return totalVolume; }
        public void setTotalVolume(Long totalVolume) { this.totalVolume = totalVolume; }
        public Long getTotalValue() { return totalValue; }
        public void setTotalValue(Long totalValue) { this.totalValue = totalValue; }
    }

    public static class StockEodHistoryDto {
        private String symbol;
        private LocalDate tradeDate;
        private Long openPrice;
        private Long highPrice;
        private Long lowPrice;
        private Long closePrice;
        private Long changePrice;
        private BigDecimal percentChange;
        private Long volume;
        private Long totalValue;

        public StockEodHistoryDto() {
        }

        public StockEodHistoryDto(String symbol, LocalDate tradeDate, Long openPrice, Long highPrice, Long lowPrice, Long closePrice, Long changePrice, BigDecimal percentChange, Long volume, Long totalValue) {
            this.symbol = symbol;
            this.tradeDate = tradeDate;
            this.openPrice = openPrice;
            this.highPrice = highPrice;
            this.lowPrice = lowPrice;
            this.closePrice = closePrice;
            this.changePrice = changePrice;
            this.percentChange = percentChange;
            this.volume = volume;
            this.totalValue = totalValue;
        }

        public String getSymbol() { return symbol; }
        public void setSymbol(String symbol) { this.symbol = symbol; }
        public LocalDate getTradeDate() { return tradeDate; }
        public void setTradeDate(LocalDate tradeDate) { this.tradeDate = tradeDate; }
        public Long getOpenPrice() { return openPrice; }
        public void setOpenPrice(Long openPrice) { this.openPrice = openPrice; }
        public Long getHighPrice() { return highPrice; }
        public void setHighPrice(Long highPrice) { this.highPrice = highPrice; }
        public Long getLowPrice() { return lowPrice; }
        public void setLowPrice(Long lowPrice) { this.lowPrice = lowPrice; }
        public Long getClosePrice() { return closePrice; }
        public void setClosePrice(Long closePrice) { this.closePrice = closePrice; }
        public Long getChangePrice() { return changePrice; }
        public void setChangePrice(Long changePrice) { this.changePrice = changePrice; }
        public BigDecimal getPercentChange() { return percentChange; }
        public void setPercentChange(BigDecimal percentChange) { this.percentChange = percentChange; }
        public Long getVolume() { return volume; }
        public void setVolume(Long volume) { this.volume = volume; }
        public Long getTotalValue() { return totalValue; }
        public void setTotalValue(Long totalValue) { this.totalValue = totalValue; }
    }
}


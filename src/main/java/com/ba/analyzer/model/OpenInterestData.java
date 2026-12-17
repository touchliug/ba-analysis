package com.ba.analyzer.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * 持仓量数据模型
 * 对应币安/fapi/v1/openInterest接口返回的数据
 * 包含交易对名称、当前持仓量、时间戳
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class OpenInterestData {

    private String symbol;
    private String openInterest;
    private long time;
    private String sumOpenInterest;
    private String sumOpenInterestValue;
    private long timestamp;

    public double getOpenInterestValue() {
        double v = parseSafe(openInterest);
        if (v > 0) return v;
        return parseSafe(sumOpenInterest);
    }

    public double getOpenInterestNotionalValue() {
        return parseSafe(sumOpenInterestValue);
    }

    private static double parseSafe(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        try {
            double v = Double.parseDouble(raw.trim());
            return Double.isFinite(v) ? v : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}

package com.examhelper.billing;

/** 统一计量口径：总量、缓存命中率、节省率；处理除零并保留 4 位小数。 */
public final class TokenMath {

    private TokenMath() {
    }

    public static int total(int promptTokens, int completionTokens) {
        return Math.max(0, promptTokens) + Math.max(0, completionTokens);
    }

    public static double cacheRate(int promptTokens, int cacheHitTokens) {
        if (promptTokens <= 0) {
            return 0.0;
        }
        return round4(Math.min(1.0, cacheHitTokens * 1.0 / promptTokens));
    }

    public static double savingRate(int baselineTokens, int actualTokens) {
        if (baselineTokens <= 0) {
            return 0.0;
        }
        return round4(Math.max(0.0, 1.0 - actualTokens * 1.0 / baselineTokens));
    }

    public static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }
}
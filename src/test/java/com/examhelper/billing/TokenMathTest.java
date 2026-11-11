package com.examhelper.billing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class TokenMathTest {

    @Test
    void totalIsPromptPlusCompletion() {
        assertEquals(120, TokenMath.total(100, 20));
        assertEquals(0, TokenMath.total(-1, -1));
    }

    @Test
    void cacheRateHandlesZeroAndRounds() {
        assertEquals(0.0, TokenMath.cacheRate(0, 10));
        assertEquals(0.6, TokenMath.cacheRate(100, 60));
        assertEquals(1.0, TokenMath.cacheRate(100, 200));
        assertEquals(0.3333, TokenMath.cacheRate(3, 1));
    }

    @Test
    void savingRateHandlesZeroBaseline() {
        assertEquals(0.0, TokenMath.savingRate(0, 100));
        assertEquals(0.75, TokenMath.savingRate(1000, 250));
        assertEquals(0.0, TokenMath.savingRate(1000, 1200));
    }
}
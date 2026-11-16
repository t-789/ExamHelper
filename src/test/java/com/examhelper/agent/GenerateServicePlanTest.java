package com.examhelper.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class GenerateServicePlanTest {

    @Test
    void scalesMaxChunksByDepth() {
        assertEquals(4, GenerateService.maxChunksForDepth(8, "brief"));
        assertEquals(8, GenerateService.maxChunksForDepth(8, "standard"));
        assertEquals(24, GenerateService.maxChunksForDepth(8, "deep"));
    }

    @Test
    void keepsAtLeastOneChunkForTinyBase() {
        assertEquals(1, GenerateService.maxChunksForDepth(1, "brief"));
        assertEquals(3, GenerateService.maxChunksForDepth(1, "deep"));
        assertEquals(1, GenerateService.maxChunksForDepth(0, "standard"));
    }
}
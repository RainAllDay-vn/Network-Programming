package com.fileshare.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GuiFontsTest {

    @Test
    void parseScaleUsesDefaultForMissingOrInvalidValuesAndClampsTheRest() {
        assertEquals(GuiFonts.DEFAULT_SCALE, GuiFonts.parseScale(null));
        assertEquals(GuiFonts.DEFAULT_SCALE, GuiFonts.parseScale(" "));
        assertEquals(GuiFonts.DEFAULT_SCALE, GuiFonts.parseScale("big"));
        assertEquals(GuiFonts.DEFAULT_SCALE, GuiFonts.parseScale("NaN"));
        assertEquals(1.8f, GuiFonts.parseScale("1.8"));
        assertEquals(1f, GuiFonts.parseScale("0.2"));
        assertEquals(3f, GuiFonts.parseScale("99"));
    }
}

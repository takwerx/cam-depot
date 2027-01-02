// SPDX-License-Identifier: AGPL-3.0-or-later
// Cam Depot — an ATAK plugin
// Copyright (C) 2026 Andreas Johansson (TAKWERX)
package com.atakmap.android.camdepot.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class WallLayoutTest {

    private static final int MAX_COLS = 4;
    private static final int MIN_W = 150;

    // ---- the tile cap -----------------------------------------------------

    @Test
    public void noFavoritesShowsNoTiles() {
        assertEquals(0, WallLayout.visibleTiles(0));
        assertEquals(0, WallLayout.visibleTiles(-3));
    }

    @Test
    public void smallWallShowsEveryFavorite() {
        assertEquals(1, WallLayout.visibleTiles(1));
        assertEquals(6, WallLayout.visibleTiles(6));
        assertEquals(WallLayout.MAX_TILES,
                WallLayout.visibleTiles(WallLayout.MAX_TILES));
    }

    @Test
    public void bigWallIsCappedAtSixteen() {
        assertEquals(16, WallLayout.MAX_TILES);
        assertEquals(16, WallLayout.visibleTiles(17));
        assertEquals(16, WallLayout.visibleTiles(20));
        assertEquals(16, WallLayout.visibleTiles(5000));
    }

    // ---- the column count -------------------------------------------------

    @Test
    public void oneTileIsOneColumn() {
        assertEquals(1, WallLayout.chooseColumns(1000, 600, 1, MAX_COLS, MIN_W));
    }

    @Test
    public void emptyOrUnmeasuredGridFallsBackToOneColumn() {
        assertEquals(1, WallLayout.chooseColumns(1000, 600, 0, MAX_COLS, MIN_W));
        assertEquals(1, WallLayout.chooseColumns(0, 600, 6, MAX_COLS, MIN_W));
    }

    @Test
    public void neverMoreColumnsThanTiles() {
        // A short box makes the wall want many columns, but there are two tiles.
        assertEquals(2, WallLayout.chooseColumns(2000, 100, 2, MAX_COLS, MIN_W));
    }

    @Test
    public void neverMoreThanMaxColumns() {
        for (int n = 1; n <= WallLayout.MAX_TILES; n++) {
            final int c = WallLayout.chooseColumns(4000, 200, n, MAX_COLS, MIN_W);
            assertTrue("n=" + n + " gave " + c, c >= 1 && c <= MAX_COLS);
        }
    }

    @Test
    public void narrowPaneKeepsTilesLegible() {
        // 320 px wide: two columns would be 160 px each (ok), three would be 106.
        assertEquals(2, WallLayout.chooseColumns(320, 100, 9, MAX_COLS, MIN_W));
        // 200 px wide: even two columns is under the floor, so stay at one.
        assertEquals(1, WallLayout.chooseColumns(200, 100, 9, MAX_COLS, MIN_W));
    }

    @Test
    public void tallPaneUsesFewColumnsForBiggerTiles() {
        // 600 x 1600 box, 4 tiles: one column of 600 px wide = 337 px tall,
        // four of them is 1348 px, which fits, so one column wins.
        assertEquals(1, WallLayout.chooseColumns(600, 1600, 4, MAX_COLS, MIN_W));
    }

    @Test
    public void shortPaneAddsColumnsUntilTheRowsFit() {
        // 1200 x 400 box, 4 tiles: one column does not fit, two columns of
        // 600 px = 337 px tall, two rows = 674 px, still too tall; three
        // columns of 400 px = 225 px tall, two rows = 450 px, too tall;
        // four columns of 300 px = 168 px tall, one row fits.
        assertEquals(4, WallLayout.chooseColumns(1200, 400, 4, MAX_COLS, MIN_W));
    }

    @Test
    public void wallThatCannotFitStillStopsAtLegibleFloor() {
        // 16 tiles in a very short box: the wall scrolls, and the answer is
        // the widest count whose tiles are still at least the floor wide.
        assertEquals(4, WallLayout.chooseColumns(1000, 50, 16, MAX_COLS, MIN_W));
    }

    @Test
    public void unmeasuredHeightTakesTheFirstLegibleCount() {
        // h == 0 means the grid has not been laid out yet.
        assertEquals(1, WallLayout.chooseColumns(1000, 0, 16, MAX_COLS, MIN_W));
    }
}

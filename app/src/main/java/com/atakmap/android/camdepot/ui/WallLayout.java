// SPDX-License-Identifier: AGPL-3.0-or-later
// Cam Depot — an ATAK plugin
// Copyright (C) 2026 Andreas Johansson (TAKWERX)
package com.atakmap.android.camdepot.ui;

/**
 * Pure arithmetic for the Wall: how many tiles to show and how many columns to
 * lay them in. It has no Android types so a plain JVM unit test can run it.
 */
final class WallLayout {

    /** Most tiles the Wall shows. Each live tile is a timer and a fetch. */
    static final int MAX_TILES = 16;

    static final int TILE_ASPECT_W = 16;
    static final int TILE_ASPECT_H = 9;

    private WallLayout() {
    }

    /** How many of {@code favorites} the Wall draws. */
    static int visibleTiles(int favorites) {
        if (favorites <= 0)
            return 0;
        return Math.min(favorites, MAX_TILES);
    }

    /**
     * Pick the column count that makes the tiles as large as possible while the
     * whole wall still fits without scrolling.
     *
     * <p>Fewer columns means bigger tiles, so walk up from one and stop at the
     * first count whose rows fit the box. If none fit the wall scrolls, and the
     * right answer is then the count that keeps tiles above a legible floor.
     *
     * @param w         grid width in px
     * @param h         grid height in px, or 0 if not measured yet
     * @param n         number of tiles
     * @param maxCols   most columns allowed
     * @param minTileW  narrowest legible tile in px
     */
    static int chooseColumns(int w, int h, int n, int maxCols, int minTileW) {
        if (n <= 0 || w <= 0)
            return 1;
        final int max = Math.min(n, maxCols);
        int best = max;
        for (int c = 1; c <= max; c++) {
            final int cell = w / c;
            if (cell < minTileW) {
                // Too narrow to read; the previous count was the last usable one.
                best = Math.max(1, c - 1);
                break;
            }
            best = c;
            final int rows = (n + c - 1) / c;
            if (h <= 0 || rows * (cell * TILE_ASPECT_H / TILE_ASPECT_W) <= h)
                break;
        }
        return best;
    }
}

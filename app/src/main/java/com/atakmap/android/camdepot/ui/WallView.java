// SPDX-License-Identifier: AGPL-3.0-or-later
// Cam Depot — an ATAK plugin
// Copyright (C) 2026 Andreas Johansson (TAKWERX)
//
// This program is free software: you can redistribute it and/or modify it under
// the terms of the GNU Affero General Public License as published by the Free
// Software Foundation, either version 3 of the License, or (at your option) any
// later version, with the additional permission in LICENSE-EXCEPTION.md.
//
// This program is distributed in the hope that it will be useful, but WITHOUT ANY
// WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
// PARTICULAR PURPOSE. See the GNU Affero General Public License for more details.

package com.atakmap.android.camdepot.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.TextView;

import com.atak.plugins.impl.PluginLayoutInflater;
import com.atakmap.android.camdepot.data.CameraStore;
import com.atakmap.android.camdepot.data.Favorites;
import com.atakmap.android.camdepot.model.Camera;
import com.atakmap.android.camdepot.net.StillFetcher;
import com.atakmap.android.camdepot.plugin.R;
import com.atakmap.coremap.log.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A grid of camera stills, refreshed on a stagger.
 *
 * <p><b>Why stills and not video.</b> Three quarters of one agency publishes HLS;
 * the other thirteen thousand cameras in the catalog publish a JPEG and nothing
 * else. A video wall reaches the former. This reaches the rest, which is most of
 * what Cam Depot actually has.
 *
 * <p><b>Why it lives in the pane.</b> It is a page inside the existing drop-down,
 * swapped in where the settings page goes. ATAK's right side holds one drop-down
 * at a time, and handing that slot back and forth is what broke video playback
 * twice: broadcasting while the pane held the slot got the pane evicted mid-show
 * and nothing ever rendered. A page inside the drop-down Cam Depot already owns
 * never does a handoff, so that whole class of bug cannot occur here.
 *
 * <p><b>Why the refresh is not the pane's 3 s tick.</b> Agencies rewrite a still
 * every 15 s at best and every few minutes typically. Nine tiles on a 3 s tick is
 * roughly 10,800 requests an hour at a handful of state DOTs, which is not
 * monitoring, it is a nuisance that ends with Cam Depot's traffic blocked. So:
 * 30 s by default, each tile offset by its own slice of the period so the grid
 * never fetches in one burst, and nothing fetches while the page is closed.
 *
 * <p>Anonymous classes rather than lambdas: release proguard breaks lambdas.
 */
public final class WallView {

    private static final String TAG = "CamDepotWall";

    /** Downsample for a tile. The pane uses 2 for a full-width picture; a tile is
     *  a quarter the width, so 4 decodes a sixteenth of the pixels. */
    private static final int TILE_SAMPLE = 4;

    /** Default seconds between refreshes of any one tile. */
    private static final long DEFAULT_PERIOD_MS = 30_000;

    /** Never more than this many across, however wide the pane gets. Past four
     *  a still is too small to read a lane from, which is the only reason to
     *  look at one. */
    private static final int MAX_COLUMNS = 4;

    /** Never shrink a tile below this, even if that means the grid scrolls. */
    private static final int MIN_TILE_W_DP = 150;

    /** A tile is stale, and says so, once its picture is older than this. */
    private static final long STALE_AFTER_MS = 150_000;

    /**
     * Tile picture shape, width : height.
     *
     * <p>The height is driven off the measured column width rather than fixed in
     * the layout. A fixed height squashes the picture to whatever ratio happens to
     * fall out of the pane width -- on a 1200px pane at two columns that came out
     * 2.14:1 against a 4:3 source, throwing away a third of every frame. Agency
     * stills are 4:3 or 16:9; 16:9 is the compromise that keeps the roadway and
     * still fits two rows in a side pane.
     */
    private static final int TILE_ASPECT_W = 16;
    private static final int TILE_ASPECT_H = 9;

    /** Per-tile margin, matched to the LayoutParams below. */
    private static final int TILE_MARGIN_PX = 3;

    public interface Host {
        /** Operator tapped a tile: show that camera the usual way. */
        void onTileTapped(Camera c);

        /** Operator asked for the whole screen, or for the map back. */
        void onWideToggled(boolean wide);
    }

    private final Context pluginContext;
    private final CameraStore store;
    private final Favorites favorites;
    private final Host host;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final View page;
    private final GridLayout grid;
    private final TextView empty;
    private final TextView subtitle;

    private final List<Tile> tiles = new ArrayList<>();
    private final StillFetcher fetcher;

    private boolean open;
    private long periodMs = DEFAULT_PERIOD_MS;

    /** Columns in use right now. Recomputed from the pane's real width, never
     *  from the device: the same pane is half the screen or all of it. */
    private int columns = 2;
    /** Last measured grid box, so a rebuild can lay out without waiting for a pass. */
    private int gridW, gridH;
    private final float density;
    private final Button wideButton;
    /** True while the pane has been widened to the whole screen. */
    private boolean wide;

    public WallView(Context pluginContext, Context uiContext, CameraStore store,
            Favorites favorites, Host host) {
        this.pluginContext = pluginContext;
        this.store = store;
        this.favorites = favorites;
        this.host = host;

        this.page = PluginLayoutInflater.inflate(pluginContext,
                R.layout.wall_page, null);
        this.grid = page.findViewById(
                R.id.wall_grid);
        this.empty = page.findViewById(
                R.id.wall_empty);
        this.subtitle = page.findViewById(
                R.id.wall_subtitle);

        this.density = uiContext.getResources().getDisplayMetrics().density;

        // Width is a property of the Pane, which this view does not own, so the
        // button only reports the operator's wish and lets the plugin rebuild.
        this.wideButton = page.findViewById(R.id.btn_wall_wide);
        this.wideButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                wide = !wide;
                wideButton.setText(wide
                        ? R.string.wall_collapse : R.string.wall_expand);
                host.onWideToggled(wide);
            }
        });

        // Room for the largest grid plus a couple, so a tile is never evicted
        // while it is still on screen -- that would flash it back to blank on
        // every refresh.
        this.fetcher = new StillFetcher(MAX_COLUMNS * MAX_COLUMNS + 3);

        // The column width is only known once the grid has been measured, and it
        // changes when the operator drags the pane edge, so size the pictures from
        // the real width every layout pass instead of guessing in the XML.
        this.grid.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                    int ol, int ot, int or, int ob) {
                final View box = (View) grid.getParent();
                final int w = r - l;
                final int h = box != null ? box.getHeight() : b - t;
                if (w == gridW && h == gridH)
                    return;
                gridW = w;
                gridH = h;
                if (!open || tiles.isEmpty())
                    return;
                // Not inline: adding children during a layout pass leaves them
                // unmeasured, and the grid's own bounds do not change, so no
                // second pass ever comes and the wall stays blank. Rebuild once
                // this pass has finished instead.
                grid.post(new Runnable() {
                    @Override
                    public void run() {
                        if (open)
                            rebuild();
                    }
                });
            }
        });
    }

    /**
     * Pick the column count that makes the tiles as large as possible while the
     * whole wall still fits without scrolling.
     *
     * <p>Fewer columns means bigger tiles, so walk up from one and stop at the
     * first count whose rows fit the box. If none fit the wall scrolls, and the
     * right answer is then the count that keeps tiles above a legible floor.
     *
     * <p>This is measured from the grid, not from the device. The previous rule
     * read {@code smallestScreenWidthDp} once in the constructor, which is a
     * property of the handset and not of the pane -- so a pane widened to the
     * full screen still drew two columns and two enormous tiles.
     */
    private int chooseColumns(int w, int h, int n) {
        if (n <= 0 || w <= 0)
            return 1;
        final int max = Math.min(n, MAX_COLUMNS);
        final int floor = (int) (MIN_TILE_W_DP * density);
        int best = max;
        for (int c = 1; c <= max; c++) {
            final int cell = w / c;
            if (cell < floor) {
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

    /**
     * Place one tile and size its picture.
     *
     * <p>A short last row spans the leftover columns rather than leaving holes:
     * three favourites on a two-wide grid is two across and one full width, not
     * two and a gap. The row height stays the same as every other row, so a
     * spanning tile shows more of the scene rather than becoming a billboard --
     * centerCrop does the rest.
     *
     * <p>Spans need a common base, so the grid is built with
     * {@code columns * lastRowCount} columns and each tile claims its share.
     */
    private GridLayout.LayoutParams cell(int index, int n, int base, int rowH) {
        final int full = n / columns;            // rows that are completely filled
        final int rem = n % columns;             // tiles in the short last row
        final int row, col, span;
        if (rem == 0 || index < full * columns) {
            row = index / columns;
            span = base / columns;
            col = (index % columns) * span;
        } else {
            row = full;
            span = base / rem;
            col = (index - full * columns) * span;
        }
        final GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                GridLayout.spec(row), GridLayout.spec(col, span, span));
        lp.width = 0;
        lp.height = rowH;
        lp.setMargins(TILE_MARGIN_PX, TILE_MARGIN_PX,
                TILE_MARGIN_PX, TILE_MARGIN_PX);
        return lp;
    }

    public View page() {
        return page;
    }

    public boolean isOpen() {
        return open;
    }

    /** Build tiles from the current favourites and start their timers. */
    public void open() {
        if (open)
            return;
        open = true;
        rebuild();
    }

    /**
     * Stop every timer and drop every frame.
     *
     * <p>Called when the page is closed or the drop-down goes away. The timers are
     * owned here and not by a Tool on purpose: ATAK ends the active tool whenever
     * another starts or a pane opens, and a wall that stops refreshing because the
     * operator tapped something else on the map is not a wall.
     */
    public void close() {
        open = false;
        for (int i = 0; i < tiles.size(); i++)
            tiles.get(i).stop();
        tiles.clear();
        grid.removeAllViews();
        fetcher.clear();
    }

    /** Favourites changed while the page is open. */
    public void refreshMembership() {
        if (open)
            rebuild();
    }

    private void rebuild() {
        for (int i = 0; i < tiles.size(); i++)
            tiles.get(i).stop();
        tiles.clear();
        grid.removeAllViews();

        final List<Camera> chosen = resolveFavorites();
        if (chosen.isEmpty()) {
            empty.setVisibility(View.VISIBLE);
            grid.setVisibility(View.GONE);
            subtitle.setText(pluginContext.getString(
                    R.string.wall_subtitle_empty));
            return;
        }
        empty.setVisibility(View.GONE);
        grid.setVisibility(View.VISIBLE);
        subtitle.setText(pluginContext.getString(
                R.string.wall_subtitle,
                chosen.size(), periodMs / 1000));

        final int n = chosen.size();

        // Width first, then how many rows that implies, then one row height for
        // the lot. Sizing every picture here rather than in the layout is what
        // lets the wall reflow when the pane changes width.
        columns = chooseColumns(gridW, gridH, n);
        final int rem = n % columns;
        final int base = columns * (rem == 0 ? 1 : rem);
        grid.setColumnCount(base);

        // The first rebuild runs before the grid has ever been measured, so fall
        // back to a legible tile rather than WRAP_CONTENT: the tile's picture is
        // match_parent, which collapses to nothing inside a wrap_content cell and
        // leaves the operator a blank wall. The layout listener corrects this as
        // soon as a real width exists.
        final int cellW = gridW > 0
                ? gridW / columns
                : (int) (MIN_TILE_W_DP * density);
        final int rowH = (cellW - TILE_MARGIN_PX * 2)
                * TILE_ASPECT_H / TILE_ASPECT_W;

        for (int i = 0; i < n; i++) {
            final Camera c = chosen.get(i);
            final View v = PluginLayoutInflater.inflate(pluginContext,
                    R.layout.wall_tile, null);

            v.setLayoutParams(cell(i, n, base, rowH));

            final Tile t = new Tile(c, v);
            tiles.add(t);
            grid.addView(v);

            // Each tile gets its own slice of the period, so N tiles spread their
            // requests across the whole window instead of hitting the agency in
            // one burst every time the clock comes round.
            t.start((periodMs / n) * i);
        }
    }

    /**
     * Favourites are stored as bare ids and deliberately span states, so resolve
     * them against every state currently loaded. An id whose state is not loaded
     * simply does not appear -- better a short wall than a grid of placeholders
     * for cameras we cannot describe.
     */
    private List<Camera> resolveFavorites() {
        final List<Camera> out = new ArrayList<>();
        final Set<String> ids = favorites.ids();
        if (ids.isEmpty())
            return out;
        final List<Camera> everywhere = store.everywhere();
        for (int i = 0; i < everywhere.size(); i++) {
            final Camera c = everywhere.get(i);
            if (ids.contains(c.id))
                out.add(c);
        }
        return out;
    }

    /** One cell: its camera, its views, and its own repeating timer. */
    private final class Tile {
        private final Camera camera;
        private final View view;
        private final ImageView image;
        private final TextView label;
        private final TextView badge;

        private long lastGoodAt;
        private boolean running;

        private final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (!running || !open)
                    return;
                fetchOnce();
                handler.postDelayed(this, periodMs);
            }
        };

        Tile(Camera c, View v) {
            this.camera = c;
            this.view = v;
            this.image = v.findViewById(
                    R.id.tile_image);
            this.label = v.findViewById(
                    R.id.tile_label);
            this.badge = v.findViewById(
                    R.id.tile_badge);

            label.setText(c.label());
            // Tagged so a slow answer for a camera that has since been replaced in
            // this cell cannot paint over the camera that replaced it.
            image.setTag(c.id);

            v.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View ignored) {
                    host.onTileTapped(camera);
                }
            });

            final Bitmap warm = fetcher.cached(c.id);
            if (warm != null)
                image.setImageBitmap(warm);
        }

        void start(long initialDelayMs) {
            running = true;
            handler.postDelayed(tick, initialDelayMs);
        }

        void stop() {
            running = false;
            handler.removeCallbacks(tick);
            image.setImageDrawable(null);
        }

        /**
         * One refresh.
         *
         * <p>An offline camera is not fetched at all. The dynamic shard already
         * carries that flag and the pane already polls it every few seconds, so the
         * wall gets liveness for free and skips the request -- no probe, no timeout,
         * no waiting on a camera the publisher has already told us is down.
         */
        private void fetchOnce() {
            if (camera.offline) {
                badge.setVisibility(View.VISIBLE);
                badge.setText(R.string.wall_offline);
                return;
            }
            store.liveImageUrl(camera, new CameraStore.UrlCallback() {
                @Override
                public void onUrl(String url) {
                    if (!running || !open)
                        return;
                    if (url == null || url.isEmpty()) {
                        markStale("no picture");
                        return;
                    }
                    fetcher.fetch(url, camera.id, TILE_SAMPLE, new StillFetcher.Callback() {
                        @Override
                        public void onBitmap(String key, Bitmap bm) {
                            if (!running || !open)
                                return;
                            // The cell may have been rebuilt onto another camera
                            // while this was in flight.
                            if (!key.equals(image.getTag()))
                                return;
                            image.setImageBitmap(bm);
                            lastGoodAt = System.currentTimeMillis();
                            badge.setVisibility(View.GONE);
                        }

                        @Override
                        public void onError(String key, String error) {
                            if (!running || !open)
                                return;
                            if (!key.equals(image.getTag()))
                                return;
                            Log.d(TAG, "tile " + key + ": " + error);
                            markStale(error);
                        }
                    });
                }
            });
        }

        /**
         * Keep the last good picture and say how old it is.
         *
         * <p>Roadside cameras drop frames constantly. Blanking the tile on a failed
         * refresh reads as "the plugin is broken"; a picture with an age on it reads
         * as what it is.
         */
        private void markStale(String why) {
            badge.setVisibility(View.VISIBLE);
            if (lastGoodAt == 0) {
                badge.setText(R.string.wall_no_picture);
                return;
            }
            final long ageMs = System.currentTimeMillis() - lastGoodAt;
            if (ageMs < STALE_AFTER_MS) {
                badge.setVisibility(View.GONE);
                return;
            }
            badge.setText(pluginContext.getString(
                    R.string.wall_stale,
                    ageMs / 60_000));
        }
    }
}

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

    /** Below this smallest-width the grid is 2 columns, at or above it 3. */
    private static final int THREE_COLUMN_DP = 600;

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
    private final int columns;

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

        // Decided once from the device, not re-measured per layout pass: a wall
        // that reflows while the operator is reading it is worse than one that
        // picks a sensible width and holds it.
        final int widthDp = uiContext.getResources()
                .getConfiguration().smallestScreenWidthDp;
        this.columns = widthDp >= THREE_COLUMN_DP ? 3 : 2;
        this.grid.setColumnCount(columns);

        // Room for a full grid plus a couple, so a tile is never evicted while it
        // is still on screen -- that would flash it back to blank on every refresh.
        this.fetcher = new StillFetcher(columns * columns + 3);

        // The column width is only known once the grid has been measured, and it
        // changes when the operator drags the pane edge, so size the pictures from
        // the real width every layout pass instead of guessing in the XML.
        this.grid.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                    int ol, int ot, int or, int ob) {
                if (r - l != or - ol)
                    applyTileHeight(r - l);
            }
        });
    }

    /**
     * Give every tile picture a height that matches its real width.
     *
     * <p>Setting the height instead of using adjustViewBounds keeps the cells a
     * uniform size whatever each agency happens to serve, so the grid does not
     * jitter as frames with different native shapes arrive.
     */
    private void applyTileHeight(int gridWidthPx) {
        if (gridWidthPx <= 0)
            return;
        final int cell = gridWidthPx / columns - (TILE_MARGIN_PX * 2);
        if (cell <= 0)
            return;
        final int h = cell * TILE_ASPECT_H / TILE_ASPECT_W;
        for (int i = 0; i < tiles.size(); i++)
            tiles.get(i).setImageHeight(h);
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
        for (int i = 0; i < n; i++) {
            final Camera c = chosen.get(i);
            final View v = PluginLayoutInflater.inflate(pluginContext,
                    R.layout.wall_tile, null);

            final GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                    GridLayout.spec(i / columns),
                    GridLayout.spec(i % columns, 1f));
            lp.width = 0;
            lp.setMargins(3, 3, 3, 3);
            v.setLayoutParams(lp);

            final Tile t = new Tile(c, v);
            tiles.add(t);
            grid.addView(v);

            // Each tile gets its own slice of the period, so N tiles spread their
            // requests across the whole window instead of hitting the agency in
            // one burst every time the clock comes round.
            t.start((periodMs / n) * i);
        }

        // A rebuild replaces every tile, so re-apply the height the grid already
        // knows rather than waiting for a layout pass that may not change width.
        applyTileHeight(grid.getWidth());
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

        /** Resize this cell's picture; a no-op if nothing changed. */
        void setImageHeight(int px) {
            final android.view.ViewGroup.LayoutParams lp = image.getLayoutParams();
            if (lp == null || lp.height == px)
                return;
            lp.height = px;
            image.setLayoutParams(lp);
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

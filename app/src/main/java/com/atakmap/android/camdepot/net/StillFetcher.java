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

package com.atakmap.android.camdepot.net;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import com.atakmap.coremap.log.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Fetch a camera still and hand back a decoded, downsampled {@link Bitmap}.
 *
 * <p>This is the detail pane's {@code fetchInto} logic lifted out so the wall can
 * use it too, and it is a lift rather than a copy on purpose. The pane had the
 * three things that make this safe already worked out -- decode off the main
 * thread, keep the last good frame, and tag the request so a slow answer cannot
 * land somewhere the operator has moved on from -- and a wall that reimplemented
 * them would have reimplemented the bugs.
 *
 * <p>Sharing one instance also shares one decode queue. Nine tiles each with their
 * own decoder thread is nine 1920x1080 JPEGs in flight at once, which is how you
 * OOM a phone; serialised through two threads they cost one or two frames each.
 *
 * <p>Anonymous classes rather than lambdas throughout: the ATAK SDK documents
 * lambdas breaking under release proguard, and this ships in release builds.
 */
public final class StillFetcher {

    private static final String TAG = "CamDepotStill";

    /** Two, not one: the wall wants throughput, the pane wants its turn. */
    private static final int DECODE_THREADS = 2;

    private final ExecutorService decoder = Executors.newFixedThreadPool(
            DECODE_THREADS, new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    final Thread t = new Thread(r, "camdepot-decode");
                    t.setDaemon(true);
                    return t;
                }
            });

    private final Handler main = new Handler(Looper.getMainLooper());

    /**
     * Last good frame per camera id.
     *
     * <p>Sized for a full wall plus a few, not as an image store. A 3x3 wall needs
     * nine live at once; the pane's old cache of six would have evicted a tile
     * while it was still on screen and made it flicker back to blank on refresh.
     */
    private final LruCache<String, Bitmap> frames;

    public interface Callback {
        /** @param key the camera id the caller passed in, so it can check staleness */
        void onBitmap(String key, Bitmap bm);

        /** @param error already phrased for the operator, not a stack trace */
        void onError(String key, String error);
    }

    public StillFetcher(int cacheEntries) {
        this.frames = new LruCache<>(Math.max(4, cacheEntries));
    }

    /** The last frame seen for this camera, or null. Safe on the main thread. */
    public Bitmap cached(String key) {
        return key == null ? null : frames.get(key);
    }

    /**
     * GET {@code url}, decode it at {@code 1/sampleSize} scale, deliver on main.
     *
     * @param key        camera id; echoed back so the caller can drop a late answer
     * @param sampleSize power-of-two downsample. The pane uses 2 for a full-width
     *                   picture; a wall tile is a quarter of that, so it uses 4 and
     *                   decodes a sixteenth of the pixels.
     */
    public void fetch(final String url, final String key, final int sampleSize,
            final Callback cb) {
        if (url == null || url.isEmpty()) {
            cb.onError(key, "no picture URL for this camera");
            return;
        }
        Http.get(url, new Http.Callback() {
            @Override
            public void onSuccess(final byte[] body) {
                decoder.execute(new Runnable() {
                    @Override
                    public void run() {
                        Bitmap bm = null;
                        try {
                            final BitmapFactory.Options o = new BitmapFactory.Options();
                            o.inSampleSize = sampleSize < 1 ? 1 : sampleSize;
                            bm = BitmapFactory.decodeByteArray(body, 0, body.length, o);
                        } catch (OutOfMemoryError e) {
                            // A wall is the one place this is plausible. Drop the
                            // frame and keep the plugin up; the tile keeps its last
                            // good picture and tries again next tick.
                            Log.w(TAG, "out of memory decoding " + key);
                            frames.evictAll();
                        } catch (RuntimeException e) {
                            Log.w(TAG, "could not decode " + key, e);
                        }
                        final Bitmap decoded = bm;
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                if (decoded == null) {
                                    cb.onError(key, "the picture did not decode");
                                    return;
                                }
                                if (key != null)
                                    frames.put(key, decoded);
                                cb.onBitmap(key, decoded);
                            }
                        });
                    }
                });
            }

            @Override
            public void onFailure(final String error) {
                cb.onError(key, error);
            }
        });
    }

    /** Drop every cached frame. Called when the wall closes. */
    public void clear() {
        frames.evictAll();
    }
}

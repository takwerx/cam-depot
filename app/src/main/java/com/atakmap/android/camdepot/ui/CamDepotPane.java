package com.atakmap.android.camdepot.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.atak.plugins.impl.PluginLayoutInflater;
import com.atakmap.android.camdepot.data.CameraStore;
import com.atakmap.android.camdepot.data.Favorites;
import com.atakmap.android.cot.detail.SensorDetailHandler;
import com.atakmap.android.camdepot.data.ScaleBar;
import com.atakmap.android.camdepot.data.Units;
import com.atakmap.android.camdepot.map.CameraLayer;
import com.atakmap.android.camdepot.model.Camera;
import com.atakmap.android.camdepot.model.Catalog;
import com.atakmap.android.camdepot.net.Http;
import com.atakmap.android.camdepot.plugin.R;
import com.atakmap.android.maps.MapView;
import com.atakmap.coremap.log.Log;
import com.atakmap.coremap.maps.coords.GeoPoint;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The side panel. It is the primary control: the map shows exactly what the filters
 * here select, never the whole catalog.
 *
 * <p>Anonymous inner classes rather than lambdas throughout — the SDK documents
 * lambdas breaking under release proguard, and this ships in release builds.
 *
 * <p>Every dialog and toast is built on the <em>MapView</em> context, not the plugin
 * context. A dialog on the plugin context throws {@code BadTokenException} and takes
 * ATAK down with it.
 */
public final class CamDepotPane implements CameraStore.Listener {

    private static final String TAG = "CamDepotPane";

    /** How often the dynamic shard is re-read. Upstream moves on ~15s; this is polite. */
    /**
     * How often the moving half of the catalog is re-read.
     *
     * <p>Matched to the proxy's own upstream poll (METADATA_INTERVAL, 15 s) because
     * there is nothing to gain by asking faster: the proxy would hand back the same
     * numbers until its next fetch. 15 s is also the floor worth having upstream --
     * ALERT's only endpoint returns the whole 6.4 MB catalog, so polling it every
     * 15 s is already ~36 GB a day taken from a wildfire nonprofit, and one poll is
     * shared by every EUD. Going faster than this is not a tuning decision, it is a
     * different data source.
     *
     * <p>Costs the EUD 22 bytes on a tick where nothing moved, which is nearly all of
     * them -- the feed answers with a delta, not the whole state.
     */
    private static final long REFRESH_MS = 3_000;

    private final Context pluginContext;
    private final MapView mapView;
    private final CameraStore store;
    private final CameraLayer layer;
    private final View root;

    private final TextView status;
    /**
     * Buttons, not Spinners. A Spinner's dropdown is an {@link android.app.Dialog}
     * built from the context its view was inflated with — the plugin context, which
     * has no window token — so opening one throws {@code BadTokenException} and takes
     * ATAK down. Confirmed on device 2026-08-25 at Spinner$DialogPopup.show.
     * A button that opens an AlertDialog on the MapView context is the safe path.
     */
    private final Button stateButton, providerButton, countyButton;
    /**
     * Turns the whole panel into the favorites list. Its own control rather than a
     * fourth checkbox beside Video / Still / Fire, because it is not the same kind of
     * filter: those narrow the selected state, this one leaves the state behind.
     */
    private final Button favoritesButton;
    private Button radiusFromButton;
    private Button radiusPresetButton;
    private final Button bearingsOffButton;
    /**
     * The pinned ON / OFF toggle at the top right of the pane, beside the status
     * line. Outside the list, so it never scrolls out of view the way the header
     * controls do.
     *
     * <p>ON draws the cameras the filters select; OFF takes every one of them off
     * the map and leaves the pane alone -- the filters, the list and the bearing
     * requests all stay, so ON puts back exactly what was there. It is the map's
     * switch, not the pane's, the same as Traffic's ON / OFF for its overlay.
     */
    private final Button toggle;
    /** Remembered across restarts, and on by default so nothing changes for anyone. */
    private boolean toggleOn = true;
    private final EditText search;
    /**
     * Clears the search box, and is disabled while it is empty.
     *
     * <p>So it is the indicator as much as the control: a live Clear button is the
     * only thing on the panel that says a search is narrowing the list. An operator
     * lost time to a search left in the box from earlier and had to open the
     * keyboard to find out.
     */
    private final Button searchClear;
    private final CheckBox fireOnly, liveOnly, stillOnly;
    /**
     * Narrows the list to the map's current extent, and follows it.
     *
     * <p>The map layer has always drawn by viewport; the list was the half that did
     * not follow. ATAK's own Overlay Manager has the same toggle, so this is the
     * behavior an operator already expects rather than a new idea.
     */
    private final CheckBox inView;
    private final SeekBar radius;
    private final TextView radiusLabel, zoomLabel;
    private final ListView list;
    /** The main screen's controls; they are the list's header view. */
    private final View controls;
    /** The Settings page's rows, inflated into the page's scroller. */
    private final View settings;
    /** The Settings page itself, shown in the list's place while it is open. */
    private final View settingsPage;
    /** Kept so the wall can hide it; it describes the list, not the wall. */
    private View legendView;
    /** The wall page and its controller. Null until the operator first opens it:
     *  most sessions never do, and building a grid nobody asked for costs memory. */
    private final View wallPage;
    private WallView wall;
    private Fold whereFold, showFold, distanceFold, reachFold, gateFold;

    /**
     * One Settings row: a head naming the setting and its value, an arrow, a body
     * of controls. Open or closed is remembered per row and everything starts
     * closed, so a closed page reads as a summary of every setting. The
     * plugin-ui drop-down, as IPAWS and Feature Layer have it.
     */
    private final class Fold {
        final Button head;
        final android.widget.ImageButton chevron;
        final View body;
        final String pref;
        boolean open;

        Fold(View page, int headId, int chevronId, int bodyId, String pref) {
            head = page.findViewById(headId);
            chevron = page.findViewById(chevronId);
            body = page.findViewById(bodyId);
            this.pref = pref;
            final android.content.SharedPreferences p = prefs();
            open = p != null && p.getBoolean(pref, false);
            final View.OnClickListener flip = new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    open = !open;
                    final android.content.SharedPreferences p = prefs();
                    if (p != null)
                        p.edit().putBoolean(Fold.this.pref, open).apply();
                    show();
                }
            };
            head.setOnClickListener(flip);
            chevron.setOnClickListener(flip);
            show();
        }

        void label(String name, String value) {
            head.setText(value == null ? name : name + ": " + value);
        }

        void show() {
            chevron.setRotation(open ? 180f : 0f);
            body.setVisibility(open ? View.VISIBLE : View.GONE);
        }
    }
    private final CameraAdapter adapter;

    /**
     * The operator's marked cameras, and the one piece of state in this panel that is
     * <em>not</em> scoped to {@link #currentState}. See {@link Favorites}.
     */
    private final Favorites favorites;
    /**
     * True while favorites are pinned above the ordinary list.
     *
     * <p>Not a mode that <em>replaces</em> the list. An operator wants their own
     * cameras to hand and the rest of the catalog underneath them in the same
     * scroller, so Go to is one tap away from either.
     */
    private boolean favoritesFirst;
    /**
     * The status line's resting color, captured before anything recolors it.
     *
     * <p>Read from the view rather than hardcoded so the busy line goes back to
     * whatever ATAK's theme actually uses, not to a guess at it.
     */
    private final int statusColor;

    private String currentState = "CA";
    private final List<String> stateCodes = new ArrayList<>();
    private final List<String> providerNames = new ArrayList<>();
    private final List<String> countyNames = new ArrayList<>();
    /** null means "all". */
    private String selectedProvider;
    /**
     * The counties in play. Empty means every county in the state.
     *
     * <p>A set rather than one value because an operating area is rarely one
     * county: a fire runs across three, a district covers five. Picking them one
     * at a time meant filtering to a county, looking, then filtering to the next
     * and losing the first -- so the panel could never show the area an operator
     * was actually working.
     */
    private final java.util.Set<String> selectedCounties =
            new java.util.LinkedHashSet<>();
    /** Radius in the operator's own unit (miles / km / NM). 0 means no filter. */
    private double radiusBig = 0;
    private GeoPoint center;                  // null means "use my location"
    /**
     * The spot the operator wants covered, or null when the filter is off.
     *
     * <p>A fire report is a point on the map. With five cameras on one tower the
     * only way to learn which of them looked at it was to switch each bearing on
     * and off in turn. While this is set, the list and the map narrow to the
     * cameras whose reported pan and FOV cover the point, best match first, plus
     * two groups of maybes: PTZ cameras in range that someone could turn to it,
     * and cameras in range that report no bearing at all.
     *
     * <p>Unlike {@link #center}, the coordinate itself is saved: "Map Center" is a
     * reference that moves with the map, but this is a place, and a fire does not
     * move because ATAK restarted.
     */
    private GeoPoint lookAt;
    /**
     * Degrees added to each side of a camera's reported wedge before it counts.
     * Zero: it was 10, and a camera 39 degrees off its center got in on the slack
     * alone, which the operator read as "not even close" (2026-10-11). Inside the
     * reported lens or not at all.
     */
    private static final double LOOK_AT_SLACK_DEG = 0;
    private Button lookAtButton, lookAtBearingsButton, lookReachButton;
    /**
     * True while the next tap on the map is the point. The map's "center" was
     * tried first and is wrong with the pane open: ATAK's focus point is the
     * center of the whole screen, under the pane, not the crosshair on the half
     * the operator can see, so the point landed miles from the fire they had
     * framed (2026-10-11). ATAK's own tools take a tap: push the dispatcher's
     * listeners, own MAP_CLICK and ITEM_CLICK, pop them when done
     * (RangeAndBearingEndpointMoveTool is the reference).
     */
    private boolean picking;
    private final com.atakmap.android.maps.MapEventDispatcher.MapEventDispatchListener
            pickListener = new com.atakmap.android.maps.MapEventDispatcher
                    .MapEventDispatchListener() {
        @Override
        public void onMapEvent(com.atakmap.android.maps.MapEvent event) {
            GeoPoint gp = null;
            if (com.atakmap.android.maps.MapEvent.MAP_CLICK.equals(event.getType())) {
                final android.graphics.PointF pf = event.getPointF();
                if (pf != null)
                    gp = mapView.inverseWithElevation(pf.x, pf.y).get();
            } else if (com.atakmap.android.maps.MapEvent.ITEM_CLICK
                    .equals(event.getType())) {
                // A tap on a marker takes the marker's own point.
                final com.atakmap.android.maps.MapItem item = event.getItem();
                if (item instanceof com.atakmap.android.maps.PointMapItem)
                    gp = ((com.atakmap.android.maps.PointMapItem) item).getPoint();
                else if (item instanceof com.atakmap.android.maps.Shape)
                    gp = ((com.atakmap.android.maps.Shape) item).getClickPoint();
                // Let the dispatcher treat an unhandled item tap as a map tap.
                event.getExtras().putBoolean("eventNotHandled", gp == null);
            }
            if (gp == null)
                return;
            final GeoPoint chosen = gp;
            handler.post(new Runnable() {
                @Override
                public void run() {
                    endPick();
                    lookAt = chosen;
                    layer.showLookAtMarker(lookAt);
                    updateLookAtControls();
                    apply();
                }
            });
        }
    };

    private void beginPick() {
        if (picking)
            return;
        picking = true;
        try {
            final com.atakmap.android.maps.MapEventDispatcher d =
                    mapView.getMapEventDispatcher();
            d.pushListeners();
            d.clearListeners(com.atakmap.android.maps.MapEvent.MAP_CLICK);
            d.clearListeners(com.atakmap.android.maps.MapEvent.ITEM_CLICK);
            d.clearListeners(com.atakmap.android.maps.MapEvent.ITEM_LONG_PRESS);
            d.addMapEventListener(com.atakmap.android.maps.MapEvent.MAP_CLICK,
                    pickListener);
            d.addMapEventListener(com.atakmap.android.maps.MapEvent.ITEM_CLICK,
                    pickListener);
            mapView.getMapTouchController().setToolActive(true);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not take the map for a tap", e);
            picking = false;
            return;
        }
        Toast.makeText(mapView.getContext(), "Tap a point on the map",
                Toast.LENGTH_SHORT).show();
        updateLookAtControls();
    }

    private void endPick() {
        if (!picking)
            return;
        picking = false;
        try {
            mapView.getMapEventDispatcher().popListeners();
            mapView.getMapTouchController().setToolActive(false);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not give the map back", e);
        }
        updateLookAtControls();
    }
    /**
     * How far a camera is trusted to see the point, in the operator's big unit.
     * 0 means the bearing line's length. The first cut used the bearing line (37
     * mi) and a point near Keller Peak got 33 cameras "seeing" it, most of them
     * 20-30 mi out with a wide lens: true, and useless. 10 mi is the operator's
     * number (2026-10-11, after a day at 20: "20 miles too far").
     */
    private double lookReachBig = 10;
    private static final int[] LOOK_REACH_PRESETS = { 2, 5, 10, 20, 40, 0 };
    private TextView lookAtLabel;
    /** The cameras the last apply() judged to see {@link #lookAt}; for Show Bearings. */
    private final List<Camera> lastSees = new ArrayList<>();
    private int lastPtzCould, lastNoBearing;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refreshTick = new Runnable() {
        @Override
        public void run() {
            if (store.isLoaded(currentState)) {
                // Every loaded state, not just the selected one: search puts other
                // states' cameras on the map and they must track too.
                store.setCurrentState(currentState);
                store.refreshAllLive();
            }
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    /**
     * Keeps the zoom readout honest as the operator moves the map.
     *
     * <p><strong>Runs on the GL render thread.</strong> ATAK dispatches this from
     * {@code GLMapView.dispatchCameraChanged} over JNI, so touching a View here is a
     * native SIGSEGV with no Java stack trace — it killed ATAK twice on 2026-08-25.
     * Post to the main looper, and coalesce: during a pinch it fires every frame.
     */
    private final com.atakmap.map.AtakMapView.OnMapMovedListener zoomWatch =
            new com.atakmap.map.AtakMapView.OnMapMovedListener() {
                @Override
                public void onMapMoved(com.atakmap.map.AtakMapView v, boolean animate) {
                    handler.removeCallbacks(labelTick);
                    handler.postDelayed(labelTick, 150);
                }
            };

    /**
     * Map-move follow-up. Deliberately does <em>not</em> re-run {@link #apply()}: the
     * filters have not changed, only the viewport, and re-filtering and re-sorting
     * thousands of cameras on every pan is work for nothing. The layer already redraws
     * itself from the new viewport.
     */
    private final Runnable labelTick = new Runnable() {
        @Override
        public void run() {
            updateZoomLabel();
            // Only when the operator asked the list to follow the map. Without the
            // toggle this stays what it was -- re-filtering and re-sorting thousands
            // of cameras on every pan is work for nothing, and the comment above is
            // still true for that case.
            // "Map Center" means where the map is NOW, not where it was when the
            // button was pressed. It used to capture the point once, so panning
            // left the circle behind and the operator had to re-press to catch it
            // up -- a control named for the map centre that ignored the map moving.
            if (center != null && radiusBig > 0) {
                center = mapView.getPoint().get();
                setRadiusFromProgress(radius.getProgress());
                apply();
            } else if (inView.isChecked()) {
                apply();
            } else {
                updateStatus();
            }
        }
    };

    public CamDepotPane(Context pluginContext, MapView mapView, String baseUrl) {
        this.pluginContext = pluginContext;
        this.mapView = mapView;
        this.layer = new CameraLayer(mapView, pluginContext);
        this.store = new CameraStore(baseUrl, this);
        // MapView context: these have to survive the plugin being reloaded.
        this.favorites = new Favorites(mapView.getContext());

        root = PluginLayoutInflater.inflate(pluginContext, R.layout.main_layout, null);
        status = root.findViewById(R.id.status);
        statusColor = status.getCurrentTextColor();
        list = root.findViewById(R.id.cameras);
        final TextView legendText = root.findViewById(R.id.legend);
        legendView = legendText;
        legend(legendText);

        // The filters ride as a header of the list so the panel has exactly one
        // scroller. See the comment in controls_header.xml.
        controls = PluginLayoutInflater.inflate(pluginContext,
                R.layout.controls_header, null);
        list.addHeaderView(controls, null, false);
        settings = PluginLayoutInflater.inflate(pluginContext,
                R.layout.settings_controls, null);
        settingsPage = root.findViewById(R.id.settings_page);
        wallPage = root.findViewById(R.id.wall_page);
        ((ViewGroup) root.findViewById(R.id.settings_container)).addView(settings);
        toggle = find(R.id.toggle);
        favoritesButton = find(R.id.favorites);
        bearingsOffButton = find(R.id.bearings_off);
        stateButton = find(R.id.state);
        providerButton = find(R.id.provider);
        countyButton = find(R.id.county);
        search = find(R.id.search);
        searchClear = find(R.id.search_clear);
        inView = find(R.id.in_view);
        fireOnly = find(R.id.fire_only);
        liveOnly = find(R.id.live_only);
        stillOnly = find(R.id.still_only);
        radius = find(R.id.radius);
        radiusLabel = find(R.id.radius_label);
        zoomLabel = find(R.id.zoom_label);
        lookAtLabel = find(R.id.look_at_label);
        lookAtButton = find(R.id.look_at);
        lookAtBearingsButton = find(R.id.look_at_bearings);

        // A ListView blocks focus to its children by default, which means an EditText
        // living in a header view never receives a keystroke -- the search box looked
        // present and did nothing. These two lines are what let a focusable widget
        // inside the list actually be typed into.
        list.setItemsCanFocus(true);
        list.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);

        adapter = new CameraAdapter();
        list.setAdapter(adapter);

        // Before wire(), so restoring a checkbox does not fire its own listener and
        // run apply() against a panel that is not built yet.
        restoreUi();

        wire();
        whereFold = new Fold(settings, R.id.fold_where_head, R.id.fold_where_chev,
                R.id.fold_where_body, "camdepot.fold.where");
        showFold = new Fold(settings, R.id.fold_show_head, R.id.fold_show_chev,
                R.id.fold_show_body, "camdepot.fold.show");
        distanceFold = new Fold(settings, R.id.fold_distance_head,
                R.id.fold_distance_chev, R.id.fold_distance_body,
                "camdepot.fold.distance");
        reachFold = new Fold(settings, R.id.fold_reach_head, R.id.fold_reach_chev,
                R.id.fold_reach_body, "camdepot.fold.reach");
        gateFold = new Fold(settings, R.id.fold_gate_head, R.id.fold_gate_chev,
                R.id.fold_gate_body, "camdepot.fold.gate");
        find(R.id.btn_settings).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSettings(true);
            }
        });
        find(R.id.btn_wall).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showWall(true);
            }
        });
        root.findViewById(R.id.btn_settings_back).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showSettings(false);
                    }
                });
        updateFavoritesButton();
        updateBearingsOffButton();
        updateToggleButton();
        // Before any camera arrives, so a pane restored OFF never draws and then
        // erases.
        layer.setMapOn(toggleOn);
        // From the bar, not from zero. restoreUi() has already put the saved radius
        // on the slider; hard-coding 0 here set the VALUE back to off while leaving
        // the bar where it was, so the panel came back showing a slider at 11 miles
        // above a label reading "off — the whole state".
        setRadiusFromProgress(radius.getProgress());
        mapView.addOnMapMovedListener(zoomWatch);
        attachSelfWatch();
        layer.setMaxResolution(savedThreshold());
        updateZoomLabel();
        store.loadCatalog();
        handler.postDelayed(refreshTick, REFRESH_MS);
    }

    public View getView() {
        return root;
    }

    /** A control by id, wherever it lives: the main screen's header or Settings. */
    private <T extends View> T find(int id) {
        final T v = controls.findViewById(id);
        return v != null ? v : (T) settings.findViewById(id);
    }

    /** The settings page in place of the list, or the list back. */
    private void showSettings(boolean open) {
        if (open)
            showWall(false);
        settingsPage.setVisibility(open ? View.VISIBLE : View.GONE);
        list.setVisibility(open ? View.GONE : View.VISIBLE);
        if (open)
            updateFoldHeads();
    }

    /**
     * The wall page in place of the list, or the list back.
     *
     * <p>Built on first open and torn down on close rather than kept warm. The wall
     * holds a decoded bitmap per tile; leaving nine of them alive behind a page the
     * operator has left is the kind of thing that gets a plugin blamed for ATAK's
     * memory. Closing it stops every timer too, so a backgrounded wall makes no
     * requests at all.
     */
    private void showWall(boolean open) {
        // The status line and the map key above this page describe the list --
        // how many cameras matched, what the marker colours mean. On the wall
        // they are four lines of chrome about something the operator is not
        // looking at, and on a half-height pane that is a tile's worth of space.
        status.setVisibility(open ? View.GONE : View.VISIBLE);
        if (legendView != null)
            legendView.setVisibility(open ? View.GONE : View.VISIBLE);
        if (open) {
            settingsPage.setVisibility(View.GONE);
            if (wall == null) {
                wall = new WallView(pluginContext, mapView.getContext(), store,
                        favorites, new WallView.Host() {
                            @Override
                            public void onTileTapped(Camera c) {
                                showDetail(c);
                            }

                            @Override
                            public void onWideToggled(boolean wide) {
                                if (detailHost != null)
                                    detailHost.setWide(wide);
                            }
                        });
                // wall_page is inflated with no parent, which drops its root's size.
                ((ViewGroup) wallPage).addView(wall.page(),
                        new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT));
                wall.page().findViewById(R.id.btn_wall_back).setOnClickListener(
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                showWall(false);
                            }
                        });
            }
            wall.open();
        } else if (wall != null) {
            // Leaving the wall gives the map its half back; the list and the
            // detail never needed the whole screen.
            final boolean wasWide = wall.isWide();
            wall.close();
            if (wasWide && detailHost != null)
                detailHost.setWide(false);
        }
        wallPage.setVisibility(open ? View.VISIBLE : View.GONE);
        list.setVisibility(open ? View.GONE : View.VISIBLE);
    }

    /** The pane opens on the main screen every time, never on Settings or the wall. */
    public void showMain() {
        showWall(false);
        showSettings(false);
    }

    /**
     * Each Settings row's head says what it is set to, so the closed page is a
     * summary. Re-read after anything that changes a setting.
     */
    private void updateFoldHeads() {
        if (whereFold == null)
            return;
        whereFold.label("Where", stateButton.getText() + ", "
                + providerButton.getText() + ", " + countyButton.getText());
        final List<String> kinds = new ArrayList<>();
        if (liveOnly.isChecked())
            kinds.add("Video");
        if (stillOnly.isChecked())
            kinds.add("Still");
        if (fireOnly.isChecked())
            kinds.add("Fire");
        showFold.label("Show", kinds.isEmpty() ? "Everything"
                : android.text.TextUtils.join(", ", kinds));
        distanceFold.label("Distance", radiusBig <= 0 ? "Off, the whole state"
                : String.format(Locale.US, "Within %.0f %s of %s", radiusBig,
                        Units.bigLabel(), center == null ? "My Location" : "Map Center"));
        reachFold.label("Suggest reach", lookReachLabel(lookReachBig));
        lookReachButton.setText("Within " + lookReachLabel(lookReachBig).toLowerCase(Locale.US));
        final double limit = layer.getMaxResolution();
        gateFold.label("Zoom gate", limit == Double.MAX_VALUE ? "Always drawn"
                : ScaleBar.describe(limit * scaleBarPixels()) + " or closer");
    }

    /**
     * The pane was closed, by the toolbar, the back key or ATAK. The wall must
     * stop: its timers belong to this view, not to the pane, so nothing else
     * will end them.
     */
    public void onPaneClosed() {
        if (wall != null)
            wall.close();
    }

    public void dispose() {
        if (wall != null)
            wall.close();
        endPick();
        handler.removeCallbacks(refreshTick);
        handler.removeCallbacks(labelTick);
        mapView.removeOnMapMovedListener(zoomWatch);
        detachSelfWatch();
        layer.dispose();
    }

    // ---- wiring -----------------------------------------------------------

    /**
     * Somewhere to put the camera detail so the map stays usable behind it.
     *
     * <p>The detail used to be an AlertDialog, which blocks the map: you could look at
     * the picture or move the map, not both. ATAK's own KML feature details open in a
     * side pane for exactly this reason — the operator wants to scroll around with the
     * image still up. The plugin supplies the host because {@code PaneBuilder} and the
     * UI service live there.
     */
    public interface DetailHost {
        void showDetailPane(android.view.View v);
        void hideDetailPane();

        /**
         * The next close of the detail pane is ATAK taking the slot for itself, so
         * do not put the camera list back over the top of it.
         *
         * <p>Launching the video player closes our pane from underneath us, which is
         * indistinguishable from the operator pressing Close. Restoring the list
         * there covered the video the instant it opened, and read as "play sends me
         * back to the list".
         *
         * <p>Showing the list first instead, so the video would stack above it and
         * the back key could unwind to it, was tried and is worse: the restore is
         * delivered asynchronously and landed after the player had opened, so the
         * video did not play at all. The slot goes to the player, and nothing else
         * touches it.
         */
        void keepListClosedOnce();

        /**
         * Ask for the whole screen, or give the map its half back.
         *
         * <p>For the wall. A Pane's width is fixed when it is built and ATAK's
         * pane edge does not drag, so "make it bigger" has to be a button, and
         * the plugin class is the only thing holding the Pane to rebuild.
         */
        void setWide(boolean wide);
    }

    private DetailHost detailHost;

    public void setDetailHost(DetailHost h) {
        this.detailHost = h;
    }

    private void wire() {
        // Press for ON, press again for OFF. The button is the whole indicator.
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleOn = !toggleOn;
                updateToggleButton();
                layer.setMapOn(toggleOn);
                rememberUi();
                updateStatus();
            }
        });

        // The Suggest marker dragged to a new spot: the suggestion follows it.
        layer.setOnLookAtMoved(new CameraLayer.OnLookAtMoved() {
            @Override
            public void onLookAtMoved(final GeoPoint p) {
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (lookAt != null)
                            moveSuggestion(p);
                    }
                });
            }
        });

        // Tapping a stills camera on the map opens the same picture the panel shows.
        layer.setOnStillTapped(new CameraLayer.OnStillTapped() {
            @Override
            public void onStillTapped(final Camera c) {
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        showDetail(c);
                    }
                });
            }
        });

        final TextWatcher tw = new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable e) {
                searchClear.setEnabled(search.getText().length() > 0);
                if (search.getText().length() > 0 && !loadedAll) {
                    loadedAll = true;
                    busy("Building the camera list for every state…");
                    store.loadAllStates(new Runnable() {
                        @Override
                        public void run() {
                            apply();
                        }
                    });
                }
                apply();
            }
        };
        search.addTextChangedListener(tw);
        searchClear.setEnabled(search.getText().length() > 0);
        searchClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                search.setText("");
                // Put the keyboard away too. Clearing a search and then having to
                // dismiss a keyboard by hand is half a fix.
                try {
                    final android.view.inputmethod.InputMethodManager imm =
                            (android.view.inputmethod.InputMethodManager)
                                    mapView.getContext().getSystemService(
                                            Context.INPUT_METHOD_SERVICE);
                    if (imm != null)
                        imm.hideSoftInputFromWindow(search.getWindowToken(), 0);
                } catch (RuntimeException ignored) {
                    // The list is cleared either way; the keyboard is a courtesy.
                }
                search.clearFocus();
            }
        });

        final CompoundButton.OnCheckedChangeListener cc =
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        apply();
                    }
                };
        inView.setOnCheckedChangeListener(cc);
        fireOnly.setOnCheckedChangeListener(cc);
        liveOnly.setOnCheckedChangeListener(cc);
        stillOnly.setOnCheckedChangeListener(cc);

        bearingsOffButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final int n = layer.fovCount();
                layer.hideAllFovs();
                updateBearingsOffButton();
                toast(n == 1 ? "Bearing line off"
                        : String.format(Locale.US, "%d bearing lines off", n));
            }
        });

        find(R.id.resync).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        // Everything, from the catalog down.
                        //
                        // The shards are cached hard and keyed to the catalog's
                        // publish time, which is correct until the catalog changes
                        // under a running plugin -- a camera's video address moving,
                        // an agency being added. Nothing re-read the catalog within a
                        // session, so the only cure was to force-stop ATAK. That is
                        // not something to ask of someone in the field, and it is the
                        // first thing anyone tries when the panel looks wrong.
                        busy("Syncing with the camera service\u2026");
                        layer.clear();
                        // Also drop the video entries registered from the OLD
                        // catalog. Without this a sync reloads every camera and
                        // still plays the previous stream URL, because both
                        // registration paths short-circuit on an entry ATAK still
                        // holds -- which is precisely what happened when the live
                        // host moved and only an ATAK restart fixed it.
                        layer.forgetVideoEntries();
                        loadedAll = false;
                        store.reset();
                        store.loadCatalog();
                    }
                });

        favoritesButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                favoritesFirst = !favoritesFirst;
                // A favorite in a state that has never been selected has no name and
                // no position until its static shard is in. Same fetch global search
                // makes, and it only ever happens once a session.
                if (favoritesFirst && !loadedAll) {
                    loadedAll = true;
                    busy("Building the camera list so favorites outside "
                            + currentState + " can be listed\u2026");
                    store.loadAllStates(new Runnable() {
                        @Override
                        public void run() {
                            apply();
                        }
                    });
                }
                updateFavoritesButton();
                apply();
            }
        });

        stateButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                choose("State", stateCodes, currentState, new Chosen() {
                    @Override
                    public void onChosen(String value) {
                        if (value.equals(currentState) && store.isLoaded(value))
                            return;
                        currentState = value;
                        selectedCounties.clear();
                        layer.clear();
                        stateButton.setText(value);
                        countyButton.setText("All counties");
                        busy(String.format(Locale.US,
                                "Building camera list for %s…", value));
                        store.loadState(value);
                    }
                });
            }
        });

        providerButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                choose("Provider", providerNames, selectedProvider, new Chosen() {
                    @Override
                    public void onChosen(String value) {
                        // Strip the count back off before it becomes a filter.
                        //
                        // The list shows "CALTRANS (2917)" so a filter states what it
                        // will cost before it is used, but the camera's provider is
                        // just "CALTRANS". Storing the label made every provider
                        // filter match nothing, and the map went empty until the next
                        // refresh quietly reset it -- self-healing, and so easy to
                        // miss that it survived until an operator sat and watched it.
                        selectedProvider = ALL.equals(value) ? null : stripCount(value);
                        providerButton.setText(value);
                        apply();
                    }
                });
            }
        });

        countyButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                chooseCounties();
            }
        });

        radius.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean user) {
                setRadiusFromProgress(progress);
                if (user)
                    apply();
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });

        find(R.id.zoom_set).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        // Whatever the operator is looking at right now becomes the
                        // threshold. No scale to interpret: they set it by example.
                        setThreshold(mapView.getMapResolution());
                    }
                });

        find(R.id.zoom_preset).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        final List<String> names = new ArrayList<>();
                        for (int i = 0; i < PRESET_BAR_BIG.length; i++)
                            names.add(presetLabel(i));
                        names.add(ALWAYS);
                        choose("Draw cameras when the scale bar reads", names, null,
                                new Chosen() {
                                    @Override
                                    public void onChosen(String value) {
                                        if (ALWAYS.equals(value)) {
                                            setThreshold(Double.MAX_VALUE);
                                            return;
                                        }
                                        for (int i = 0; i < PRESET_BAR_BIG.length; i++) {
                                            if (presetLabel(i).equals(value)) {
                                                setThreshold(presetMeters(i)
                                                        / scaleBarPixels());
                                                return;
                                            }
                                        }
                                    }
                                });
                    }
                });

        radiusFromButton = find(R.id.pick_point);
        radiusFromButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // Rotates. It only ever went one way before -- once the radius was
                // measured from the map there was no way back to the operator
                // without restarting the panel.
                center = center == null ? mapView.getPoint().get() : null;
                updateRadiusFromButton();
                setRadiusFromProgress(radius.getProgress());
                apply();
            }
        });

        radiusPresetButton = find(R.id.radius_preset);
        radiusPresetButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final List<String> names = new ArrayList<>();
                String current = null;
                for (int r : RADIUS_PRESETS) {
                    final String label = radiusPresetLabel(r);
                    names.add(label);
                    // Opens with the current one ticked, so the dialog answers
                    // "what am I on" as well as "what can I pick".
                    if (Math.round(radiusBig) == r)
                        current = label;
                }
                choose("Show cameras within", names, current, new Chosen() {
                    @Override
                    public void onChosen(String value) {
                        for (int r : RADIUS_PRESETS) {
                            if (radiusPresetLabel(r).equals(value)) {
                                setRadiusBig(r);
                                return;
                            }
                        }
                    }
                });
            }
        });

        find(R.id.radius_extent).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        // "What I am looking at", as a radius. Measured centre to
                        // corner so the whole visible rectangle is inside the
                        // circle -- centre to edge would exclude the corners of the
                        // very view the operator is pointing at.
                        final com.atakmap.coremap.maps.coords.GeoBounds b =
                                mapView.getBounds();
                        final GeoPoint c = mapView.getPoint().get();
                        if (b == null || c == null) {
                            toast("The map has no extent yet");
                            return;
                        }
                        final double metres = haversine(
                                c.getLatitude(), c.getLongitude(),
                                b.getNorth(), b.getEast());
                        final double big = metres / Units.bigToMeters(1);
                        if (big > radius.getMax()) {
                            toast(String.format(Locale.US,
                                    "That view is wider than %d %s — radius set to "
                                    + "the maximum", radius.getMax(),
                                    Units.bigLabel()));
                        }
                        center = c;
                        updateRadiusFromButton();
                        setRadiusBig(Math.max(1, big));
                    }
                });

        lookAtButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // Three states: off (tap to start picking), picking (tap to
                // cancel), on (tap to clear).
                if (picking) {
                    endPick();
                    return;
                }
                if (lookAt != null) {
                    lookAt = null;
                    layer.hideLookAtMarker();
                    updateLookAtControls();
                    apply();
                    return;
                }
                beginPick();
            }
        });

        lookReachButton = find(R.id.look_reach);
        lookReachButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final List<String> names = new ArrayList<>();
                int checked = -1;
                for (int i = 0; i < LOOK_REACH_PRESETS.length; i++) {
                    names.add(lookReachLabel(LOOK_REACH_PRESETS[i]));
                    if (Math.round(lookReachBig) == LOOK_REACH_PRESETS[i])
                        checked = i;
                }
                final String[] arr = names.toArray(new String[0]);
                new AlertDialog.Builder(mapView.getContext())
                        .setTitle("Suggest cameras within")
                        .setSingleChoiceItems(arr, checked,
                                new android.content.DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(
                                            android.content.DialogInterface d, int w) {
                                        d.dismiss();
                                        lookReachBig = LOOK_REACH_PRESETS[w];
                                        updateFoldHeads();
                                        apply();
                                    }
                                })
                        .setNegativeButton("Cancel", null)
                        .show();
            }
        });

        lookAtBearingsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // A switch for the lines of every camera that sees the point:
                // the label says what IS (Bearings ON / OFF), the tap flips it.
                // It read "Show 5 Bearings" before and after the tap, so nothing
                // on the pane said the lines were on (operator, 2026-10-11).
                final boolean allOn = lookAtBearingsOn();
                for (Camera c : new ArrayList<>(lastSees)) {
                    if (allOn)
                        layer.hideFov(c.id);
                    else
                        layer.showFov(c);
                }
                updateBearingsOffButton();
                updateLookAtControls();
                rememberUi();
            }
        });

        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                // Position includes the header view, so shift back into the adapter.
                final int i = pos - list.getHeaderViewsCount();
                if (i < 0 || i >= adapter.getCount())
                    return;
                final Object row = adapter.getItem(i);
                if (row instanceof Camera)
                    showDetail((Camera) row);
            }
        });
    }

    /**
     * Quote the scale bar, because it is already on screen.
     *
     * <p>Earlier versions of this readout invented their own vocabulary — meters per
     * pixel, then named bands like "county level" — and both made the operator
     * translate between the panel and the map. The bar in the lower left is the
     * reference they already have, so the threshold is expressed in the same terms.
     */
    static final String ALWAYS = "Always draw them";
    static final String PREF_ZOOM = "camdepot_zoom_threshold";
    /**
     * What the panel looked like last time, so opening the plugin does not mean
     * setting it all up again.
     *
     * <p>The search box and the radius are deliberately NOT among these. Both are
     * per-task rather than per-operator: coming back to a search you typed
     * yesterday, or to a radius measured from where you were standing then, is a
     * filter you did not choose and would have to notice before you could clear it.
     * Everything here is a standing preference -- where you work and what you care
     * to see.
     */
    private static final String PREF_STATE = "camdepot_state";
    private static final String PREF_PROVIDER = "camdepot_provider";
    private static final String PREF_COUNTY = "camdepot_county";
    private static final String PREF_FIRE = "camdepot_fire_only";
    private static final String PREF_VIDEO = "camdepot_video_only";
    private static final String PREF_STILL = "camdepot_still_only";
    private static final String PREF_FAV_FIRST = "camdepot_favorites_first";
    private static final String PREF_IN_VIEW = "camdepot_in_view";
    private static final String PREF_RADIUS = "camdepot_radius_big";
    // The MODE, not the point. "Map Center" means wherever the map is now, so a
    // saved coordinate would restore a radius drawn around somewhere the operator
    // has since left.
    private static final String PREF_FROM_MAP = "camdepot_radius_from_map";
    private static final String PREF_MAP_ON = "camdepot_map_on";
    // The POINT, as text so nothing is lost to a float. Empty means off.
    private static final String PREF_LOOK_AT = "camdepot_look_at";
    private static final String PREF_LOOK_REACH = "camdepot_look_reach_big";
    /** The Look At bearings switch was ON when the pane was last used. */
    private static final String PREF_LOOK_LINES = "camdepot_look_lines_on";
    /**
     * Set at start from the pref and consumed by the first apply() that has
     * cameras for the point: the lines come back on as they were (operator,
     * 2026-10-11: "have it restart as it was last on"). The cameras arrive
     * after the pane is built, so the restore cannot happen in restoreUi().
     */
    private boolean restoreLookLines;
    /** Bumped when the default changes, so a phone still on the old default moves. */
    private static final String PREF_LOOK_REACH_GEN = "camdepot_look_reach_gen";
    private static final int LOOK_REACH_GEN = 3;

    /**
     * Starting points, expressed as what the scale bar would read — the same
     * vocabulary the readout uses. Presets exist so the plugin is useful before the
     * operator has tuned anything; "Use this zoom" is what they reach for once they
     * know what they want, and it overrides any preset.
     */
    /**
     * Preset scale-bar distances, in the operator's <em>own</em> large unit rather
     * than in meters.
     *
     * <p>Round meters are not round miles: a 1600 m preset labels itself "1.0 mi",
     * and 400 m becomes "0.2 mi". Defining them in the display unit keeps every entry
     * a clean number in whatever system ATAK is set to.
     */
    private static final double[] PRESET_BAR_BIG = {
            0.25, 1, 5, 15, 50
    };

    /**
     * What each preset is <em>for</em>, in the operator's terms. The distance alone
     * is a number to be decoded; the descriptor is what makes the list scannable.
     */
    private static final String[] PRESET_NAMES = {
            "city block", "neighborhood", "town", "county", "region"
    };

    private static double presetMeters(int i) {
        return Units.bigToMeters(PRESET_BAR_BIG[i]);
    }

    private static String presetLabel(int i) {
        final double n = PRESET_BAR_BIG[i];
        final String num = n == Math.floor(n)
                ? String.format(Locale.US, "%.0f", n)
                : String.format(Locale.US, "%.2f", n);
        return num + " " + Units.bigLabel() + "  —  " + PRESET_NAMES[i];
    }

    /** Set the threshold, remember it, and redraw. The one path all controls use. */
    private void setThreshold(double metersPerPixel) {
        layer.setMaxResolution(metersPerPixel);
        try {
            android.preference.PreferenceManager
                    .getDefaultSharedPreferences(mapView.getContext())
                    .edit().putFloat(PREF_ZOOM, (float) metersPerPixel).apply();
        } catch (RuntimeException e) {
            Log.w(TAG, "could not remember the zoom threshold", e);
        }
        updateZoomLabel();
        apply();
    }

    private android.content.SharedPreferences prefs() {
        try {
            return android.preference.PreferenceManager
                    .getDefaultSharedPreferences(mapView.getContext());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Put the panel back the way it was left. */
    private void restoreUi() {
        final android.content.SharedPreferences p = prefs();
        if (p == null)
            return;
        try {
            currentState = p.getString(PREF_STATE, currentState);
            final String pr = p.getString(PREF_PROVIDER, "");
            final String co = p.getString(PREF_COUNTY, "");
            // Empty means "all", which is what null means to the filters. These are
            // validated again in onCameras once the state is loaded, so a provider
            // that no longer exists here quietly falls back to all rather than
            // matching nothing.
            selectedProvider = pr.isEmpty() ? null : pr;
            selectedCounties.clear();
            for (String one : co.split("\u001f")) {
                if (!one.isEmpty())
                    selectedCounties.add(one);
            }
            fireOnly.setChecked(p.getBoolean(PREF_FIRE, false));
            liveOnly.setChecked(p.getBoolean(PREF_VIDEO, false));
            stillOnly.setChecked(p.getBoolean(PREF_STILL, false));
            inView.setChecked(p.getBoolean(PREF_IN_VIEW, false));
            favoritesFirst = p.getBoolean(PREF_FAV_FIRST, false);
            toggleOn = p.getBoolean(PREF_MAP_ON, true);
            final int savedRadius = p.getInt(PREF_RADIUS, 0);
            radius.setProgress(savedRadius);
            if (p.getBoolean(PREF_FROM_MAP, false))
                center = mapView.getPoint().get();
            setRadiusFromProgress(savedRadius);
            lookReachBig = p.getFloat(PREF_LOOK_REACH, 10f);
            // The default was 10, then 20 for an afternoon, and is 10 again. A
            // phone still carrying the 20 default moves back once; a value the
            // operator picked themselves is any other number.
            if (p.getInt(PREF_LOOK_REACH_GEN, 1) < LOOK_REACH_GEN) {
                if (Math.round(lookReachBig) == 20)
                    lookReachBig = 10;
                p.edit().putInt(PREF_LOOK_REACH_GEN, LOOK_REACH_GEN).apply();
            }
            final String la = p.getString(PREF_LOOK_AT, "");
            if (!la.isEmpty()) {
                final String[] parts = la.split(",");
                lookAt = new GeoPoint(Double.parseDouble(parts[0]),
                        Double.parseDouble(parts[1]));
                layer.showLookAtMarker(lookAt);
                restoreLookLines = p.getBoolean(PREF_LOOK_LINES, false);
            }
            updateLookAtControls();
        } catch (RuntimeException e) {
            Log.w(TAG, "could not restore the panel; starting fresh", e);
        }
    }

    /** The panel's current shape, as one string, so a write only happens on change. */
    private String uiSignature() {
        return currentState + "|" + (selectedProvider == null ? "" : selectedProvider)
                + "|" + joinCounties()
                + "|" + fireOnly.isChecked() + liveOnly.isChecked()
                + stillOnly.isChecked() + inView.isChecked() + favoritesFirst
                + toggleOn
                + "|" + radius.getProgress() + (center != null)
                + "|" + lookAtPref() + "|" + lookReachBig
                + "|" + (lookAt != null && lookAtBearingsOn());
    }

    /** The reach in meters: the preset, or the bearing line's length for 0. */
    private double lookReachMeters() {
        return lookReachBig > 0 ? Units.bigToMeters(lookReachBig)
                : layer.getRangeMeters();
    }

    private String lookReachLabel(double big) {
        return big <= 0 ? "The bearing line's length"
                : String.format(Locale.US, "%.0f %s", big, Units.bigLabel());
    }

    private String lookAtPref() {
        return lookAt == null ? "" : String.format(Locale.US, "%.6f,%.6f",
                lookAt.getLatitude(), lookAt.getLongitude());
    }

    private String savedUi = "";

    /**
     * Remember the panel, but only when it actually changed.
     *
     * <p>apply() runs on every live refresh, which is every few seconds; writing
     * preferences on that cadence would be a disk write for nothing nearly every
     * time. Comparing a short signature first makes it a write per operator action.
     */
    private void rememberUi() {
        final String now = uiSignature();
        if (now.equals(savedUi))
            return;
        savedUi = now;
        final android.content.SharedPreferences p = prefs();
        if (p == null)
            return;
        try {
            p.edit()
                    .putString(PREF_STATE, currentState)
                    .putString(PREF_PROVIDER,
                            selectedProvider == null ? "" : selectedProvider)
                    .putString(PREF_COUNTY, joinCounties())
                    .putBoolean(PREF_FIRE, fireOnly.isChecked())
                    .putBoolean(PREF_VIDEO, liveOnly.isChecked())
                    .putBoolean(PREF_STILL, stillOnly.isChecked())
                    .putBoolean(PREF_IN_VIEW, inView.isChecked())
                    .putBoolean(PREF_FAV_FIRST, favoritesFirst)
                    .putBoolean(PREF_MAP_ON, toggleOn)
                    .putInt(PREF_RADIUS, radius.getProgress())
                    .putBoolean(PREF_FROM_MAP, center != null)
                    .putString(PREF_LOOK_AT, lookAtPref())
                    .putFloat(PREF_LOOK_REACH, (float) lookReachBig)
                    .putBoolean(PREF_LOOK_LINES, lookAt != null && lookAtBearingsOn())
                    .apply();
        } catch (RuntimeException e) {
            Log.w(TAG, "could not remember the panel", e);
        }
    }

    /** Restore the operator's threshold, or a sensible default on first run. */
    private double savedThreshold() {
        try {
            return android.preference.PreferenceManager
                    .getDefaultSharedPreferences(mapView.getContext())
                    .getFloat(PREF_ZOOM, 500f);
        } catch (RuntimeException e) {
            return 500;
        }
    }

    /**
     * The marker colors, spelled out. They were previously discoverable only by
     * asking, which is the definition of a legend that does not exist. Pinned above
     * the list rather than inside the scrolling filter block, so it is readable
     * whenever a marker is.
     */
    private static void legend(TextView v) {
        final android.text.SpannableStringBuilder b =
                new android.text.SpannableStringBuilder();
        swatch(b, 0xFFFF6600, "Fire");
        b.append("   ");
        swatch(b, 0xFF33B5E5, "DOT / FAA");
        v.setText(b);
    }

    private static void swatch(android.text.SpannableStringBuilder b, int color,
            String label) {
        final int at = b.length();
        b.append("\u25cf");
        b.setSpan(new android.text.style.ForegroundColorSpan(color), at, b.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.append(" ").append(label);
    }

    /**
     * Star or hollow star, and the count. The count is on the control for the same
     * reason the provider and Video/Still/Fire filters carry theirs: a filter should
     * say what it will cost before it is used.
     */
    private void updateFavoritesButton() {
        final int n = favorites.size();
        if (!favoritesFirst) {
            favoritesButton.setText(String.format(Locale.US,
                    "\u2606 Favorites (%d)", n));
            return;
        }
        // Gold star, the same gold the starred rows wear. The button is a filter that
        // stays on across everything else the operator does, so it has to read as ON
        // from across the panel rather than by being read word by word.
        // No "First" in the label: it clipped to "Favorites F..." in the weighted third
        // beside Settings. The gold star and the status line say it is pinned.
        final String text = String.format(Locale.US, "\u2605 Favorites (%d)", n);
        final android.text.SpannableString styled =
                new android.text.SpannableString(text);
        styled.setSpan(new android.text.style.ForegroundColorSpan(STAR_ON), 0, 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        favoritesButton.setText(styled);
    }

    /**
     * The count of drawn bearing lines, and disabled at zero.
     *
     * <p>Disabled rather than hidden: a control that appears and disappears is one
     * the operator has to hunt for, and the greyed-out button is itself the answer
     * to "is anything still drawn out there".
     */
    private void updateBearingsOffButton() {
        if (lookAtLabel != null && lastSees != null)
            updateLookAtControls();
        final int n = layer.fovCount();
        bearingsOffButton.setEnabled(n > 0);
        bearingsOffButton.setText(n == 0 ? "No bearings shown"
                : String.format(Locale.US, "Turn off %d bearing%s",
                        n, n == 1 ? "" : "s"));
    }

    /**
     * ON in green, OFF in red, on ATAK's ordinary dark button. The same treatment
     * as Traffic's on/off buttons, so the two plugins read the same way. What it
     * does to the map is {@link CameraLayer#setMapOn}.
     */
    private void updateToggleButton() {
        toggle.setText(toggleOn ? "Cameras ON" : "Cameras OFF");
        toggle.setTextColor(pluginContext.getResources().getColor(
                toggleOn ? R.color.state_on : R.color.state_off));
    }

    // ---- following the operator -------------------------------------------

    /**
     * Re-filter when the operator moves, but only when their position is what the
     * radius is measured from.
     *
     * <p>A radius "within 5 mi of my location" that was computed once is a circle
     * around where the vehicle used to be. Nothing watched the self marker, so it
     * only caught up when some other control was touched.
     *
     * <p>Two independent limits, because one is not enough:
     *
     * <ul>
     *   <li><b>Distance.</b> A re-filter is only worth doing once the operator has
     *       actually gone somewhere, so it waits for movement of about a tenth of
     *       the current radius. At 70 mph inside a 5 mile radius that is roughly
     *       every 26 seconds; the gate does all the work at vehicle speed.</li>
     *   <li><b>Rate.</b> A hard floor of {@link #SELF_MIN_GAP_MS} between runs,
     *       whatever the distance gate says. At 500 mph inside a 2 mile radius the
     *       distance gate would open every 1.4 seconds, and re-filtering thirty
     *       thousand cameras at that rate is the shape of the ANR this plugin has
     *       already had once.</li>
     * </ul>
     *
     * <p>The rate limit is a FLOOR, not a debounce, and that distinction is the
     * whole point. A debounce -- removeCallbacks then postDelayed on every event --
     * looks equivalent and is worse than useless here: when events arrive faster
     * than the window, each one pushes the run further out and it never fires at
     * all. Following would have quietly stopped at exactly the speed it was written
     * to survive. So a run that is already scheduled is left alone.
     */
    private static final long SELF_MIN_GAP_MS = 3000;
    private boolean selfPending;
    private com.atakmap.android.maps.PointMapItem selfWatched;
    private GeoPoint lastSelfApplied;

    private final com.atakmap.android.maps.PointMapItem.OnPointChangedListener
            selfWatch = new com.atakmap.android.maps.PointMapItem
                    .OnPointChangedListener() {
        @Override
        public void onPointChanged(com.atakmap.android.maps.PointMapItem item) {
            if (center != null || radiusBig <= 0)
                return;                     // measured from the map, or off
            final GeoPoint now = item.getPoint();
            if (now == null)
                return;
            if (lastSelfApplied != null) {
                final double moved = haversine(
                        lastSelfApplied.getLatitude(), lastSelfApplied.getLongitude(),
                        now.getLatitude(), now.getLongitude());
                if (moved < Units.bigToMeters(radiusBig) * 0.1)
                    return;                 // not far enough to change the answer
            }
            lastSelfApplied = now;
            if (selfPending)
                return;                     // already scheduled; do not push it out
            selfPending = true;
            handler.postDelayed(selfTick, SELF_MIN_GAP_MS);
        }
    };

    private final Runnable selfTick = new Runnable() {
        @Override
        public void run() {
            selfPending = false;
            setRadiusFromProgress(radius.getProgress());
            apply();
        }
    };

    private void attachSelfWatch() {
        try {
            final com.atakmap.android.maps.Marker self = mapView.getSelfMarker();
            if (self != null) {
                selfWatched = self;
                self.addOnPointChangedListener(selfWatch);
            }
        } catch (LinkageError | RuntimeException e) {
            Log.w(TAG, "could not follow the self marker", e);
        }
    }

    private void detachSelfWatch() {
        try {
            if (selfWatched != null)
                selfWatched.removeOnPointChangedListener(selfWatch);
        } catch (LinkageError | RuntimeException e) {
            Log.w(TAG, "could not stop following the self marker", e);
        } finally {
            selfWatched = null;
            handler.removeCallbacks(selfTick);
            selfPending = false;
        }
    }

    /** Great-circle metres between two points. */
    private static double haversine(double lat1, double lon1,
                                    double lat2, double lon2) {
        final double R = 6371008.8;
        final double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        final double dp = p2 - p1, dl = Math.toRadians(lon2 - lon1);
        final double a = Math.sin(dp / 2) * Math.sin(dp / 2)
                + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * R * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** Marked. The one gold in the plugin, so a star is a star wherever it appears. */
    private static final int STAR_ON = 0xFFFFC107;
    /** Unmarked: present enough to be found, quiet enough not to be a row of stars. */
    private static final int STAR_OFF = 0x66FFFFFF;

    /** Paint one star, wherever it lives. */
    private void styleStar(TextView star, String id) {
        final boolean on = favorites.contains(id);
        star.setText(on ? "\u2605" : "\u2606");
        star.setTextColor(on ? STAR_ON : STAR_OFF);
    }

    /**
     * Mark or unmark, then make every view that shows it agree.
     *
     * <p>The same camera can be starred in the row and in the detail pane at the same
     * moment, and the count sits on a third control.
     */
    private void toggleFavorite(Camera c, TextView star) {
        favorites.toggle(c.id);
        styleStar(star, c.id);
        updateFavoritesButton();
        adapter.notifyDataSetChanged();
        if (favoritesFirst)
            apply();
    }

    /**
     * Say, in color, that the plugin is working.
     *
     * <p>Switching state fetches a shard and parses it off the main thread, which on
     * New York is a couple of seconds of a stale list sitting there looking finished.
     * The message existed already and read as part of the furniture; green separates
     * "I am doing something" from the ordinary count line without adding a spinner.
     * Green rather than blue on purpose -- blue is already the DOT/FAA swatch in the
     * legend directly above, and a second meaning for the same color in the same
     * panel is how a legend stops being one.
     */
    private static final int STATUS_BUSY = 0xFF4CAF50;

    private void busy(String message) {
        status.setTextColor(STATUS_BUSY);
        status.setText(message);
    }

    private void updateZoomLabel() {
        final String bar = ScaleBar.text(mapView);
        final double limit = layer.getMaxResolution();
        if (limit == Double.MAX_VALUE) {
            zoomLabel.setText("Always drawn  ·  scale bar: " + bar);
            return;
        }
        final String at = ScaleBar.describe(limit * scaleBarPixels());
        zoomLabel.setText(String.format(Locale.US,
                "Drawn at %s or closer  ·  scale bar now: %s%s",
                at, bar,
                mapView.getMapResolution() <= limit ? "" : "  — hidden"));
        updateFoldHeads();
    }

    /** Pixels the scale bar spans, derived so the quoted threshold matches its text. */
    private double scaleBarPixels() {
        final double res = mapView.getMapResolution();
        if (res <= 0)
            return 200;
        final double m = ScaleBar.meters(mapView);
        return m > 0 ? m / res : 200;
    }

    /**
     * One unit per step, to 100.
     *
     * <p>It was two units per step to 400. Across a phone pane that put roughly two
     * miles under every pixel, so choosing 5 was a fight and the useful end of the
     * range -- under 25 -- lived in the first eighth of the track. Nothing in this
     * catalog needs 400: past about 100 the state filter is what is actually
     * selecting, and Presets covers the rest.
     */
    private void setRadiusFromProgress(int progress) {
        radiusBig = progress;
        radiusLabel.setText(radiusBig <= 0
                ? "Radius: off — the whole state"
                : String.format(Locale.US, "Within %.0f %s of %s", radiusBig,
                        Units.bigLabel(),
                        center == null ? "My Location" : "Map Center"));
        updateRadiusFromButton();
        updateRadiusPresetButton();
        updateFoldHeads();
    }

    /**
     * The From button says which point it measures from, not just what it will do.
     *
     * <p>It read "From me" in both states, so the one thing it could not tell you
     * was the state it was in -- and the radius label is above the slider, easy to
     * miss on a control you are dragging. Now it names the current point and the tap
     * rotates between them.
     */
    private void updateRadiusFromButton() {
        if (radiusFromButton == null)
            return;
        radiusFromButton.setText(center == null
                ? "Measuring from: My Location"
                : "Measuring from: Map Center");
    }

    /** Radius choices, in the operator's own big unit. 0 is off. */
    // Stops where the slider stops. A preset the slider cannot reach would be
    // silently clamped, so the panel would show 50 after the operator picked 100.
    private static final int[] RADIUS_PRESETS = { 0, 2, 5, 10, 25, 50 };

    /** The dialog's own wording for a preset, so button and list cannot drift. */
    private static String radiusPresetLabel(int r) {
        return r == 0 ? "Off — the whole state"
                : String.format(Locale.US, "%d %s", r, Units.bigLabel());
    }

    /**
     * The Presets button says which preset is in force, or nothing when none is.
     *
     * <p>It read "Presets" in every state, so it could not tell you what was
     * selected and the dialog opened with nothing ticked -- the operator had to
     * read the radius label above the slider and do the comparison themselves.
     *
     * <p>Dragging the slider to a value between presets drops it back to plain
     * "Presets", which is the honest answer: no preset is active, the radius is
     * whatever the slider says.
     */
    private void updateRadiusPresetButton() {
        if (radiusPresetButton == null)
            return;
        for (int r : RADIUS_PRESETS) {
            if (Math.round(radiusBig) == r) {
                radiusPresetButton.setText(r == 0 ? "Preset: Off"
                        : String.format(Locale.US, "Preset: %d %s", r,
                                Units.bigLabel()));
                return;
            }
        }
        radiusPresetButton.setText("Presets");
    }

    private void setRadiusBig(double big) {
        final int p = (int) Math.max(0, Math.min(radius.getMax(), Math.round(big)));
        radius.setProgress(p);
        setRadiusFromProgress(p);
        apply();
    }

    // ---- store callbacks --------------------------------------------------

    @Override
    public void onCatalog(Catalog catalog) {
        stateCodes.clear();
        for (Catalog.State st : catalog.states)
            stateCodes.add(st.code);
        // Alphabetical, not publisher order. Forty entries in whatever sequence the
        // catalog happened to be generated in is a list you have to read rather than
        // scan, and the operator already knows which state they want.
        Collections.sort(stateCodes, String.CASE_INSENSITIVE_ORDER);


        stateButton.setText(currentState);
        providerButton.setText(selectedProvider == null ? ALL : selectedProvider);
        updateCountyButton();

        status.setText(String.format(Locale.US, "%,d cameras, %d states — %s",
                catalog.totalCameras, catalog.states.size(), catalog.generated));

        store.loadState(currentState);
    }

    @Override
    public void onCameras(String state, List<Camera> cameras) {
        if (!state.equals(currentState))
            return;
        // Label the filters with what they would cost, so their effect is visible
        // before they are used rather than inferred from a changing total.
        // Providers are rebuilt from the cameras actually loaded, so Utah does not
        // offer Caltrans. A global list invites a filter that can only ever return
        // nothing, which reads as a broken plugin rather than an empty intersection.
        final java.util.TreeMap<String, Integer> present = new java.util.TreeMap<>();
        for (Camera c : cameras) {
            final Integer n = present.get(c.provider);
            present.put(c.provider, n == null ? 1 : n + 1);
        }
        providerNames.clear();
        providerNames.add(ALL);
        for (java.util.Map.Entry<String, Integer> e : present.entrySet())
            providerNames.add(e.getKey() + " (" + e.getValue() + ")");
        if (selectedProvider != null && !present.containsKey(selectedProvider)) {
            selectedProvider = null;
            providerButton.setText(ALL);
        }

        int fire = 0, streams = 0, stills = 0;
        for (Camera c : cameras) {
            if (c.offline)
                continue;               // down cameras are not shown at all
            if (c.fire)
                fire++;
            if (c.hasStream())
                streams++;
            else
                stills++;
        }
        liveOnly.setText(String.format(Locale.US, "Video (%,d)", streams));
        liveOnly.setEnabled(streams > 0);
        stillOnly.setText(String.format(Locale.US, "Still (%,d)", stills));
        fireOnly.setText(String.format(Locale.US, "Fire (%,d)", fire));
        final Catalog.State s = store.catalog() == null ? null
                : store.catalog().state(state);
        countyNames.clear();
        countyNames.add(ALL_COUNTIES);
        if (s != null)
            countyNames.addAll(s.counties);
        // Keep only what this state actually has. A county remembered from
        // somewhere else would filter to nothing and look like a broken panel.
        if (selectedCounties.retainAll(countyNames))
            updateCountyButton();
        // Favorites are cross-state, so a saved one is very often in a state this
        // session has never selected -- and an id with no static record has no name
        // and nowhere to go to. Fetch the rest now, once the first state is in, so
        // the Favorites button is instant when it is pressed. Deferred to here rather
        // than run from onCatalog because loadAllStates skips states already loaded,
        // and at onCatalog time the selected one has not arrived yet: starting both
        // there fetches it twice.
        if (!loadedAll && !favorites.isEmpty()) {
            loadedAll = true;
            store.loadAllStates(new Runnable() {
                @Override
                public void run() {
                    apply();
                }
            });
        }
        apply();
    }

    @Override
    public void onError(String message) {
        status.setText(message);
        Log.w(TAG, message);
    }

    // ---- filtering --------------------------------------------------------

    /** Run every filter and push the result to both the list and the map. */
    private void apply() {
        // ATAK's radial can turn a bearing on or off without the panel hearing about
        // it, so the count is re-read here rather than only where the panel itself
        // toggles one. apply() runs on every filter change and on a settled map move.
        updateBearingsOffButton();
        final String query = search.getText().toString().trim();
        // A name search looks at every state, not just the loaded one. Typing "Moses"
        // while on California found nothing because Moses is in Nevada and Washington,
        // and no one types a camera name expecting it to only search where they happen
        // to be standing. Without a query, behavior is unchanged: the selected state.
        final List<Camera> all = query.isEmpty()
                ? store.cameras(currentState)
                : store.everywhere();
        final String q = query.toLowerCase(Locale.US);
        final String provider = selectedProvider;
        final java.util.Set<String> counties =
                new java.util.HashSet<>(selectedCounties);

        // The map's current extent, read once rather than per camera. Compared as
        // bare doubles instead of GeoBounds.contains(GeoPoint) so a pan does not
        // allocate a GeoPoint per camera across a 30,000-camera catalog.
        final boolean onScreen = inView.isChecked();
        final com.atakmap.coremap.maps.coords.GeoBounds view =
                onScreen ? mapView.getBounds() : null;
        final double vN = view == null ? 0 : view.getNorth();
        final double vS = view == null ? 0 : view.getSouth();
        final double vW = view == null ? 0 : view.getWest();
        final double vE = view == null ? 0 : view.getEast();
        final boolean idl = view != null && view.crossesIDL();

        final boolean fire = fireOnly.isChecked();
        final boolean live = liveOnly.isChecked();
        final boolean still = stillOnly.isChecked();

        GeoPoint from = center;
        final double radiusMeters = radiusBig > 0 ? Units.bigToMeters(radiusBig) : 0;
        if (from == null) {
            final com.atakmap.android.maps.Marker self = mapView.getSelfMarker();
            if (self != null && self.getPoint() != null)
                from = self.getPoint();
            else
                from = mapView.getPoint().get();
        }

        final List<Camera> out = new ArrayList<>();
        for (Camera c : all) {
            // A camera that is down has nothing to show, so it is never drawn and
            // never listed. It was a filter; that only ever produced a map full of
            // markers with no picture behind them.
            if (c.offline)
                continue;
            // Video / Still / Fire are INCLUSIVE: ticking more shows more. They were
            // written as three independent requirements, which made Video and Still
            // contradictory -- a camera cannot both have and not have a stream, so
            // ticking both returned nothing at all. Ticking none means no restriction.
            if (live || still || fire) {
                boolean keep = false;
                if (live && c.hasStream())
                    keep = true;
                if (still && !c.hasStream())
                    keep = true;
                if (fire && c.fire)
                    keep = true;
                if (!keep)
                    continue;
            }
            // County belongs to a state; applying the current state's county to a
            // cross-state search result would drop every hit from elsewhere.
            if (provider != null && !provider.equals(c.provider))
                continue;
            // County belongs to a state, so it is not applied to a cross-state
            // search result -- that would drop every hit from elsewhere.
            if (q.isEmpty() && !counties.isEmpty() && !counties.contains(c.county))
                continue;
            if (!q.isEmpty() && !matchesQuery(c, q))
                continue;
            if (radiusMeters > 0 && from != null
                    && c.metersFrom(from.getLatitude(), from.getLongitude())
                            > radiusMeters)
                continue;
            if (onScreen && !inside(c, vN, vS, vW, vE, idl))
                continue;
            out.add(c);
        }

        final GeoPoint sortFrom = from;

        // The favorites section is gathered separately and from everywhere(), never
        // from the filtered result. Favorites are cross-state by nature, so anything
        // that reads them out of cameras(currentState) -- or out of a list the state,
        // county, radius and Show filters have already been over -- lists only the
        // ones that happen to match the panel right now. That assumption is what
        // caused five separate bugs on 2026-08-27; it does not get to come back in
        // through the favorites list of all places.
        //
        // Only the search box narrows this section, because that is the operator
        // typing this second rather than a filter left set an hour ago.
        final List<Camera> favs = new ArrayList<>();
        if (favoritesFirst && !favorites.isEmpty()) {
            for (Camera c : store.everywhere()) {
                if (c.offline || !favorites.contains(c.id))
                    continue;
                if (!q.isEmpty() && !matchesQuery(c, q))
                    continue;
                favs.add(c);
            }
            // A favorite in the current state would otherwise appear twice, once in
            // each section.
            final java.util.Set<String> pinned = new java.util.HashSet<>();
            for (Camera c : favs)
                pinned.add(c.id);
            for (java.util.Iterator<Camera> it = out.iterator(); it.hasNext(); ) {
                if (pinned.contains(it.next().id))
                    it.remove();
            }
        }

        // Looking At: three groups in the LIST. Everything the filters above kept
        // is judged against the point: a camera that sees it, a PTZ in range that
        // could be turned to it, a camera in range that reports no bearing; the
        // rest leave the list. The MAP keeps all of them: the operator wants the
        // other cameras on the map and the list to say which might be in view
        // (2026-10-11). `everyone` is what the map draws.
        final List<Camera> everyone = new ArrayList<>(out);
        lastSees.clear();
        lastPtzCould = 0;
        lastNoBearing = 0;
        List<String> heads = null;
        List<List<Camera>> groups = null;
        java.util.Map<String, String> notes = null;
        GeoPoint listFrom = sortFrom;
        if (lookAt != null) {
            final double la = lookAt.getLatitude(), lo = lookAt.getLongitude();
            final double range = lookReachMeters();
            final List<Camera> ptz = new ArrayList<>();
            final List<Camera> blind = new ArrayList<>();
            notes = new java.util.HashMap<>();
            for (Camera c : out) {
                if (c.metersFrom(la, lo) > range)
                    continue;
                if (c.sees(la, lo, LOOK_AT_SLACK_DEG)) {
                    lastSees.add(c);
                    notes.put(c.id, offCenterNote(c.offCenter(la, lo)));
                } else if (c.hasFov() && c.ptz) {
                    ptz.add(c);
                } else if (!c.hasFov()) {
                    blind.add(c);
                }
            }
            // Nearest first. The best angle is not the best picture: a camera 2 mi
            // out at the edge of its lens beats one dead center 25 mi away.
            sortForList(lastSees, lookAt);
            sortForList(ptz, lookAt);
            sortForList(blind, lookAt);
            lastPtzCould = ptz.size();
            lastNoBearing = blind.size();
            heads = new ArrayList<>();
            groups = new ArrayList<>();
            heads.add(String.format(Locale.US, "Suggested (%,d)", lastSees.size()));
            groups.add(new ArrayList<>(lastSees));
            heads.add(String.format(Locale.US,
                    "Could be turned to it (%,d)", ptz.size()));
            groups.add(ptz);
            heads.add(String.format(Locale.US,
                    "No bearing reported (%,d)", blind.size()));
            groups.add(blind);
            out.clear();
            out.addAll(lastSees);
            out.addAll(ptz);
            out.addAll(blind);
            // Distances in the rows measure from the point, not from the operator:
            // the question is how far the camera is from the fire.
            listFrom = lookAt;
        }

        sortForList(favs, listFrom);
        if (groups == null)
            sortForList(out, listFrom);

        // The count belongs on the control: a filter says what it will cost before
        // it is used, and this one's cost changes every time the map moves.
        //
        // Pinned favorites are counted too, and that is a correction. `out` has them
        // removed so they are not listed twice, so counting `out` alone answered
        // "how many matched the filter" while the operator was reading it as "how
        // many are on screen". Zoomed in on two starred cameras it said (0) with
        // both of them plainly drawn on the map -- the panel and the map
        // contradicting each other, which is the one thing this panel must never do.
        int onScreenFavs = 0;
        if (onScreen) {
            for (Camera c : favs) {
                if (inside(c, vN, vS, vW, vE, idl))
                    onScreenFavs++;
            }
        }
        inView.setText(onScreen
                ? String.format(Locale.US, "On screen only (%,d)",
                        out.size() + onScreenFavs)
                : "On screen only");

        if (restoreLookLines && !lastSees.isEmpty()) {
            restoreLookLines = false;
            for (Camera c : new ArrayList<>(lastSees))
                layer.showFov(c);
            updateBearingsOffButton();
        }
        if (groups != null)
            adapter.setSections(favs, heads, groups, listFrom, notes, true);
        else
            adapter.setSections(favs, out, listFrom, currentState, query);
        updateLookAtControls();

        // The layer takes the whole selection and decides what to draw from the
        // current viewport, so zooming in reveals cameras rather than keeping a set
        // chosen when the map was somewhere else. Favorites go in too, or a Go to
        // from the pinned section arrives at empty ground.
        final List<Camera> drawn = new ArrayList<>(favs);
        drawn.addAll(everyone);
        layer.show(drawn);

        rememberUi();
        updateFoldHeads();

        lastFavorites = favs.size();
        lastMatched = everyone.size();
        lastTotal = all.size();
        updateStatus();
    }

    /** Nearest first when there is somewhere to measure from, by name otherwise. */
    /** "8° left of center", or "dead center" inside a degree. */
    private static String offCenterNote(double off) {
        final long deg = Math.round(Math.abs(off));
        if (deg == 0)
            return "dead center";
        return String.format(Locale.US, "%d\u00b0 %s of center", deg,
                off < 0 ? "left" : "right");
    }

    /**
     * The Looking At label and buttons say the state they are in, not only what a
     * tap would do. Off: how to use it. On: what the point costs, in the three
     * groups the list shows, so the operator can read the answer without
     * scrolling to it.
     */
    private void updateLookAtControls() {
        if (lookAtLabel == null)
            return;
        if (lookAt == null) {
            lookAtLabel.setVisibility(View.GONE);
            lookAtButton.setText(picking ? "Tap the Map\u2026 (Cancel)"
                    : "Suggest Cameras");
            // Gone, not greyed: a grey "Show Bearings" above a grey "No bearings
            // shown" read as two switches saying no (operator, 2026-10-11).
            lookAtBearingsButton.setVisibility(View.GONE);
            return;
        }
        lookAtBearingsButton.setVisibility(View.VISIBLE);
        lookAtLabel.setVisibility(View.VISIBLE);
        lookAtLabel.setText(String.format(Locale.US,
                "%,d suggested, %,d could be turned to it, %,d in range report no "
                        + "bearing", lastSees.size(), lastPtzCould, lastNoBearing));
        lookAtButton.setText("Clear Suggestion");
        final int n = lastSees.size();
        lookAtBearingsButton.setEnabled(n > 0);
        if (n == 0) {
            lookAtBearingsButton.setText("None to Suggest");
            lookAtBearingsButton.setTextColor(0xFFFFFFFF);
            return;
        }
        final boolean on = lookAtBearingsOn();
        lookAtBearingsButton.setText(String.format(Locale.US, "%,d Bearing%s %s",
                n, n == 1 ? "" : "s", on ? "ON" : "OFF"));
        lookAtBearingsButton.setTextColor(pluginContext.getResources().getColor(
                on ? R.color.state_on : R.color.state_off));
    }

    /**
     * The point moved: recompute, and if the bearing lines were on, move them
     * too, off the cameras that no longer suggest and on to the ones that now
     * do (operator, 2026-10-11). Lines the operator turned on by hand on other
     * cameras are left alone.
     */
    private void moveSuggestion(GeoPoint p) {
        final boolean wasOn = lookAtBearingsOn();
        final List<Camera> before = new ArrayList<>(lastSees);
        lookAt = p;
        layer.showLookAtMarker(p);
        apply();
        if (!wasOn)
            return;
        final java.util.Set<String> now = new java.util.HashSet<>();
        for (Camera c : lastSees)
            now.add(c.id);
        for (Camera c : before) {
            if (!now.contains(c.id))
                layer.hideFov(c.id);
        }
        for (Camera c : new ArrayList<>(lastSees))
            layer.showFov(c);
        updateBearingsOffButton();
        updateLookAtControls();
        rememberUi();
    }

    /** True when every camera that sees the point has its line on. */
    private boolean lookAtBearingsOn() {
        if (lastSees.isEmpty())
            return false;
        for (Camera c : lastSees) {
            if (!layer.isFovShowing(c.id))
                return false;
        }
        return true;
    }

    private static void sortForList(List<Camera> cameras, final GeoPoint from) {
        if (from != null) {
            Collections.sort(cameras, new Comparator<Camera>() {
                @Override
                public int compare(Camera a, Camera b) {
                    return Double.compare(
                            a.metersFrom(from.getLatitude(), from.getLongitude()),
                            b.metersFrom(from.getLatitude(), from.getLongitude()));
                }
            });
        } else {
            Collections.sort(cameras, new Comparator<Camera>() {
                @Override
                public int compare(Camera a, Camera b) {
                    return a.label().compareToIgnoreCase(b.label());
                }
            });
        }
    }

    /**
     * Is this camera inside the map's current extent?
     *
     * <p>The longitude test flips when the view straddles the antimeridian: west is
     * then numerically greater than east, so "outside" becomes an AND rather than an
     * OR. Nothing in the catalog is near the line today, and a filter that silently
     * empties itself over the Pacific is the kind of thing found much later.
     */
    private static boolean inside(Camera c, double n, double s, double w, double e,
            boolean idl) {
        if (c.lat > n || c.lat < s)
            return false;
        return idl ? !(c.lon < w && c.lon > e) : !(c.lon < w || c.lon > e);
    }

    /** @param q the search box, already trimmed and lower-cased */
    private static boolean matchesQuery(Camera c, String q) {
        return c.label().toLowerCase(Locale.US).contains(q) || c.id.contains(q);
    }

    private int lastMatched, lastTotal, lastFavorites;
    private boolean loadedAll;

    private void updateStatus() {
        // Three separate facts, and cramming them into one sentence made the panel
        // unreadable: how many cameras exist, how many the filters kept, and how many
        // of those actually got drawn. One line each, in that order.
        // Back to the resting color: whatever was being built has been.
        status.setTextColor(statusColor);
        final StringBuilder msg = new StringBuilder();
        msg.append(String.format(Locale.US, "%,d of %,d %s cameras up and matching",
                lastMatched, lastTotal, currentState));
        // Name the search in the status line. The list being short because of a
        // filter the operator forgot is exactly the confusion this panel is supposed
        // to prevent, and the box itself is easy to scroll past.
        final String q = search.getText().toString().trim();
        if (!q.isEmpty())
            msg.append(String.format(Locale.US, "  \u00b7  search: \u201c%s\u201d", q));
        // Name the filter and its reach. The cutoff is the bearing line's own
        // length, so what is counted is what a drawn bearing would show; a camera
        // that can see further than that is not listed, and this says so.
        if (lookAt != null)
            msg.append(String.format(Locale.US,
                    "\nSuggesting cameras within %s of the point, aim as of the "
                            + "last refresh", Units.format(lookReachMeters())));
        if (favoritesFirst) {
            // A favorites list that is quietly shorter than its own count reads as
            // favorites having been lost.
            final int gone = favorites.size() - lastFavorites;
            // Says they IGNORE the filters, not just where they sit in the list.
            // An operator set a 4 mile radius from the map centre and still had
            // cameras 167 miles away on the map -- all of them starred, all of them
            // behaving exactly as designed, with nothing on screen saying so.
            msg.append(String.format(Locale.US,
                    "\nFavorites: %,d pinned above, shown whatever the filters say",
                    lastFavorites));
            if (gone > 0)
                msg.append(String.format(Locale.US,
                        ", %,d not listed \u2014 offline, still loading, or not "
                                + "matching the search", gone));
        }
        // OFF first: it overrides the zoom gate and the cap, and the count line
        // above still reads "up and matching", which is true of the list.
        if (!toggleOn)
            msg.append("\nMap: off — press ON to draw the cameras");
        else if (!layer.isWithinZoom())
            msg.append("\nMap: none drawn — zoom in past your threshold");
        else if (layer.getOmitted() > 0)
            msg.append(String.format(Locale.US,
                    "\nMap: too many on screen — %,d not drawn, zoom in",
                    layer.getOmitted()));
        else
            msg.append("\nMap: everything on screen is drawn");
        status.setText(msg.toString());
    }

    /**
     * The chosen counties as one string for preferences.
     *
     * <p>Unit separator, not a comma: county names contain commas about as often
     * as they contain anything else, and a delimiter that can appear in the data
     * is a bug waiting for the right county name.
     */
    private String joinCounties() {
        final StringBuilder b = new StringBuilder();
        for (String c : selectedCounties) {
            if (b.length() > 0)
                b.append('\u001f');
            b.append(c);
        }
        return b.toString();
    }

    /** "CALTRANS (2917)" -> "CALTRANS". Labels carry counts; filters must not. */
    private static String stripCount(String label) {
        if (label == null)
            return null;
        final int i = label.lastIndexOf(" (");
        return i > 0 && label.endsWith(")") ? label.substring(0, i) : label;
    }

    static final String ALL = "All providers";
    static final String ALL_COUNTIES = "All counties";

    private interface Chosen {
        void onChosen(String value);
    }

    /**
     * A single-choice list on the <em>MapView</em> context.
     *
     * <p>This exists because a Spinner cannot be used here at all: its dropdown is a
     * Dialog created from the plugin context, which has no window token, and it
     * crashes ATAK outright. See the field comment on {@link #stateButton}.
     */
    /**
     * Pick any number of counties, on the MapView context.
     *
     * <p>Nothing is applied until OK, so half-made selections never reach the map,
     * and Clear is its own button because emptying a set by unticking a dozen
     * boxes is not a thing to ask of anyone.
     */
    private void chooseCounties() {
        final List<String> names = new ArrayList<>();
        for (String c : countyNames) {
            if (!ALL_COUNTIES.equals(c))
                names.add(c);
        }
        if (names.isEmpty()) {
            toast("This state publishes no counties");
            return;
        }
        final String[] arr = names.toArray(new String[0]);
        final boolean[] ticked = new boolean[arr.length];
        for (int i = 0; i < arr.length; i++)
            ticked[i] = selectedCounties.contains(arr[i]);

        new AlertDialog.Builder(mapView.getContext())
                .setTitle("Counties")
                .setMultiChoiceItems(arr, ticked,
                        new android.content.DialogInterface
                                .OnMultiChoiceClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d,
                                    int which, boolean isChecked) {
                                ticked[which] = isChecked;
                            }
                        })
                .setPositiveButton("OK",
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d,
                                    int w) {
                                selectedCounties.clear();
                                for (int i = 0; i < arr.length; i++) {
                                    if (ticked[i])
                                        selectedCounties.add(arr[i]);
                                }
                                updateCountyButton();
                                apply();
                            }
                        })
                .setNeutralButton("Clear",
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d,
                                    int w) {
                                selectedCounties.clear();
                                updateCountyButton();
                                apply();
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** One county by name, several by count, none as "All counties". */
    private void updateCountyButton() {
        final int n = selectedCounties.size();
        if (n == 0)
            countyButton.setText(ALL_COUNTIES);
        else if (n == 1)
            countyButton.setText(selectedCounties.iterator().next());
        else
            countyButton.setText(String.format(Locale.US, "%d counties", n));
    }

    private void choose(String title, final List<String> items, String current,
            final Chosen cb) {
        if (items.isEmpty()) {
            toast("Nothing to choose from yet");
            return;
        }
        final String[] arr = items.toArray(new String[0]);
        int checked = -1;
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equals(current)) {
                checked = i;
                break;
            }
        }
        new AlertDialog.Builder(mapView.getContext())
                .setTitle(title)
                .setSingleChoiceItems(arr, checked,
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
                                d.dismiss();
                                cb.onChosen(arr[w]);
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---- camera detail ----------------------------------------------------

    private void showDetail(final Camera c) {
        if (c == null)
            return;
        // A map marker opens a camera too. The wall must not stay behind it: its
        // tiles would be blank or miss a star change when the detail closes.
        if (wallPage.getVisibility() == View.VISIBLE)
            showWall(false);
        // MapView context, not plugin context — see the class comment.
        final Context ui = mapView.getContext();
        final View v = PluginLayoutInflater.inflate(pluginContext,
                R.layout.camera_detail, null);
        final TextView info = v.findViewById(R.id.info);
        final ImageView image = v.findViewById(R.id.image);
        final Button play = v.findViewById(R.id.play);
        final Button refresh = v.findViewById(R.id.refresh);

        info.setText(describe(c));

        final TextView star = v.findViewById(R.id.star);
        styleStar(star, c.id);
        star.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View b) {
                toggleFavorite(c, (TextView) b);
            }
        });

        // A stills camera shows its bearing for as long as its picture is open.
        //
        // Cameras that stream wear a directional arrow and carry their aim in the
        // icon. A stills camera cannot: it is an oblique fixed camera wearing a
        // camera body, and a camera body has no nose to point. So the direction is
        // answered the moment the operator actually wants it -- while they are
        // looking at the picture and asking "what am I looking at?" -- and then gets
        // out of the way again. 1,595 Caltrans cameras would otherwise be permanent
        // lines across the map, which is the soup the whole fov=0 design avoids.
        //
        // Only what this opened is closed again: a bearing the operator had already
        // switched on, here or from ATAK's radial, is left exactly as they left it.
        final boolean autoFov = !c.hasStream() && c.hasFov()
                && !layer.isFovShowing(c.id);
        if (autoFov)
            layer.showFov(c);

        play.setText(layer.isFovShowing(c.id) ? "Hide bearing" : "Show bearing");
        if (!c.hasFov()) {
            play.setEnabled(false);
            play.setText("No bearing reported");
        }

        // No bearing-length slider here, deliberately.
        //
        // It read as broken because on a stills camera it WAS: CameraLayer draws
        // those with a fixed 1 km line and never consults the slider, so on the FAA
        // cameras -- the first stills in the catalog with a real bearing -- it moved
        // and nothing happened. It did work on cameras that stream. Removed rather
        // than fixed at the operator's call: a per-camera length control is a knob
        // for a line whose job is to say which way the camera points, not how far it
        // sees. If it comes back it belongs in the panel as one setting, not in
        // every camera's pane.

        play.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View b) {
                if (layer.isFovShowing(c.id)) {
                    layer.hideFov(c.id);
                    ((Button) b).setText("Show bearing");
                } else {
                    layer.showFov(c);
                    ((Button) b).setText("Hide bearing");
                    layer.goTo(c);
                }
                updateBearingsOffButton();
            }
        });

        warmStream(c);

        final Button video = v.findViewById(R.id.video);
        // Say up front whether this camera can stream. Only Caltrans publishes HLS;
        // the rest are stills, and offering "Video" on those promises something ATAK
        // cannot deliver.
        video.setText(c.hasStream() ? "\u25b6 Live video" : "Video (still only)");
        video.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View b) {
                playVideo(c);
            }
        });

        final Runnable load = new Runnable() {
            @Override
            public void run() {
                loadImage(c, image, info);
            }
        };
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View b) {
                load.run();
            }
        });

        if (detailHost != null) {
            v.findViewById(R.id.goto_cam).setVisibility(View.VISIBLE);
            v.findViewById(R.id.close_pane).setVisibility(View.VISIBLE);

            // Every control in the pane earns its place or is not there.
            //
            // The bearing controls are gated on the camera REPORTING a bearing, and
            // on nothing else. Those are different questions from whether it
            // streams, and conflating them broke it twice in opposite directions:
            // first a range slider reading "37.28 mi" under a video camera whose own
            // button said "No bearing reported", then no controls at all on a stills
            // camera that does have one.
            //
            // The second is the worse of the two. Opening a stills camera turns its
            // bearing on automatically -- that is the point, it answers "what am I
            // looking at?" while the picture is up -- so a stills camera with no
            // toggle is a bearing the operator can switch on and not off. ATAK's
            // radial is no escape either: on these markers it flashes and closes.
            // The FAA cameras are the first stills in the catalog to publish a real
            // bearing, which is what surfaced it.
            final boolean bearing = c.hasFov();
            final View videoButton = v.findViewById(R.id.video);
            play.setVisibility(bearing ? View.VISIBLE : View.GONE);
            videoButton.setVisibility(c.hasStream() ? View.VISIBLE : View.GONE);
            // The whole row when nothing is left in it: an emptied row still carries
            // its own padding, and the pinned buttons below it are the one thing that
            // must not drift down the pane.
            v.findViewById(R.id.stream_actions).setVisibility(
                    bearing || c.hasStream() ? View.VISIBLE : View.GONE);
            v.findViewById(R.id.goto_cam).setOnClickListener(
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View b) {
                            layer.goTo(c);
                        }
                    });
            v.findViewById(R.id.close_pane).setOnClickListener(
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View b) {
                            if (autoFov)
                                layer.hideFov(c.id);
                            detailHost.hideDetailPane();
                        }
                    });
            detailHost.showDetailPane(v);
            load.run();
            return;
        }

        new AlertDialog.Builder(ui)
                .setTitle(c.label())
                .setView(v)
                .setPositiveButton("Go to", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        layer.goTo(c);
                    }
                })
                .setNegativeButton("Close", null)
                .setOnDismissListener(
                        new android.content.DialogInterface.OnDismissListener() {
                            @Override
                            public void onDismiss(android.content.DialogInterface d) {
                                if (autoFov)
                                    layer.hideFov(c.id);
                            }
                        })
                .show();

        load.run();
    }

    /**
     * Hand the camera's image URL to ATAK's video player.
     *
     * <p>ALERT publishes stills, not a stream, and ATAK's player is libVLC — so a
     * single JPEG may well not play. This is wired so that can be <em>tested</em>
     * rather than argued about: if it fails, the fix is an MJPEG endpoint on our
     * proxy that re-fetches the still, which is what the previous developer built.
     */
    /**
     * Play a camera, through the one entry the layer builds.
     *
     * <p>There used to be a fallback here that built a second ConnectionEntry with
     * {@code StreamManagementUtils.createConnectionEntryFromUrl}. It is gone, for
     * three reasons that all point the same way. It could not work: that shape is
     * the one CameraLayer records as not playing, which is why video played from
     * the radial and not from this button. It could not be reached: the video
     * control is hidden on a camera with no stream. And it could not be compiled
     * against every ATAK the fleet runs -- the method returns
     * {@code com.atakmap.android.video.ConnectionEntry} on 5.6 and
     * {@code gov.tak.api.video.ConnectionEntry} on 5.8, so it breaks a build for
     * an older target, which is exactly what a submission has to produce.
     */
    /**
     * Ask for a Texas camera's playlist as its details open, and ignore the answer.
     *
     * <p>Texas cameras are pulled on demand: a cold one answers its first playlist
     * after about 14 s, ATAK's player gives up at 12 s, so the first Live video tap
     * failed and the second played. The relay waits and caches, so one request made
     * while the operator reads the pane has the camera warm by the time they tap.
     * Only the catalog's own https stream URL is requested, the same one the player
     * would open, and nothing is shown or kept from the reply.
     */
    private void warmStream(Camera c) {
        if (!"TX".equalsIgnoreCase(c.state) || !c.hasStream()
                || !c.stream.startsWith("https://"))
            return;
        Http.get(c.stream, new Http.Callback() {
            @Override
            public void onSuccess(byte[] body) {
            }

            @Override
            public void onFailure(String error) {
            }
        });
    }

    private void playVideo(Camera c) {
        launchVideo(c);
    }

    private void launchVideo(Camera c) {
        try {
            // Raw protocol, whole URL as the address -- the shape confirmed playing
            // on device, and the one the radial menu hands the player. videoEntry
            // returns null for a camera with no stream, or one whose published URL
            // is not https.
            final gov.tak.api.video.ConnectionEntry ce = layer.videoEntry(c);
            if (ce == null) {
                toast("This camera has no playable stream");
                return;
            }
            // Hand the player an EMPTY right-hand slot, then broadcast.
            //
            // ATAK's video player is a right-side dropdown, and our camera pane is
            // sitting in that slot. Broadcasting with it still open made ATAK log
            // "right side in use and the new drop down is not switchable" and evict
            // our pane in the middle of the player's own show sequence: the video
            // surface was never created, no track was discovered, and nothing
            // played. From the radial the same camera, with a byte-identical
            // ConnectionEntry, logged "right side is empty" and played every time.
            // The entry was never the difference; the occupied slot was.
            //
            // keepListClosedOnce() first, or closing the pane brings the camera list
            // back into the slot we are trying to empty -- which is the same failure
            // wearing a different hat, and is what an earlier attempt at this did.
            //
            // The delay lets the close actually land. closePane posts its own work,
            // so broadcasting in the same turn races it for the slot.
            if (detailHost != null) {
                detailHost.keepListClosedOnce();
                detailHost.hideDetailPane();
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        broadcastVideo(c, ce);
                    }
                }, 250);
                return;
            }
            broadcastVideo(c, ce);
        } catch (LinkageError | RuntimeException e) {
            Log.w(TAG, "video launch failed", e);
            toast("Could not open the video player");
        }
    }

    /** The broadcast itself, once the pane slot is clear. */
    private void broadcastVideo(Camera c, gov.tak.api.video.ConnectionEntry ce) {
        try {
            // Send the UID and let ATAK fetch its own entry -- exactly what the
            // radial does.
            //
            // ATAK's own actions/video.xml broadcasts videoUID and videoUrl as
            // STRINGS and never passes an entry. We were passing the whole
            // ConnectionEntry as a Parcelable, and on ATAK 5.6 that does not
            // survive the Intent round-trip: the radial played a camera while the
            // pane failed the same camera with "invalid video format", because the
            // entry ATAK holds in memory was fine and the one it unparcelled was
            // not. Sending the uid means both paths hand the player the identical
            // object -- the one VideoManager already holds.
            final android.content.Intent i =
                    new android.content.Intent("com.atakmap.maps.video.DISPLAY");
            i.putExtra("videoUID", ce.getUID());
            i.putExtra("videoUrl", ce.getAddress());
            i.putExtra("cancelClose", "true");
            com.atakmap.android.ipc.AtakBroadcast.getInstance().sendBroadcast(i);
        } catch (LinkageError | RuntimeException e) {
            Log.w(TAG, "video launch failed for " + c.id, e);
            toast("Could not open the video player");
        }
    }

    /**
     * The pane's own header.
     *
     * <p>The camera's name leads, because the pane did not say which camera it was
     * showing: it opened straight into the agency and the county, and an operator
     * with two panes' worth of Bear Mtn had nothing to tell them apart.
     *
     * <p>The pointing line is written to match the label ATAK draws on the bearing
     * itself -- {@code 113°T} in both places -- so the number in the pane and the
     * line on the map read as the same fact. {@code pan} is that bearing and was
     * never called one. {@code fov} is how wide the camera sees and is deliberately
     * NOT drawn on the map ({@code CameraLayer.attachSensor} sets fov=0: sixteen
     * hundred wedges is soup), so it is spelled out here in words rather than left
     * as a bare number beside a line that does not represent it.
     */
    private String describe(Camera c) {
        final StringBuilder b = new StringBuilder();
        b.append(c.label()).append('\n');
        b.append(c.provider);
        if (c.sponsor != null && !c.sponsor.isEmpty())
            b.append(" / ").append(c.sponsor);
        b.append(c.offline ? "   OFFLINE" : "   online");
        b.append(c.ptz ? "   PTZ" : "   fixed");
        if (c.hasStream())
            b.append("   live stream");
        if (!c.county.isEmpty())
            b.append('\n').append(c.county).append(", ").append(c.state);
        if (!Double.isNaN(c.pan)) {
            b.append(String.format(Locale.US, "\nBearing %.0f°T", c.pan));
            // Only when the agency published one. A camera can report where it is
            // pointing without saying how wide it sees, and "Field of View 0.0°"
            // would be a worse answer than saying nothing.
            if (!Double.isNaN(c.fov) && c.fov > 0)
                b.append(String.format(Locale.US, "   Field of View %.1f°", c.fov));
        }
        return b.toString();
    }

    /** Ask for the camera's current frame, then fetch it. */
    private void loadImage(final Camera c, final ImageView into, final TextView info) {
        // Live lookup first: the published shard is only as fresh as the last
        // publisher run, and that is by hand. liveImageUrl falls back to the shard
        // on its own when there is no proxy or the call fails.
        store.liveImageUrl(c, new CameraStore.UrlCallback() {
            @Override
            public void onUrl(String url) {
                if (url != null) {
                    fetchInto(url, into, c.id, info);
                    return;
                }
                loadImageFromShard(c, into, info);
            }
        });
    }

    /** Last resort: the state's images shard, which may not be loaded yet. */
    private void loadImageFromShard(final Camera c, final ImageView into,
            final TextView info) {
        final String url = store.imageUrl(c);
        if (url == null) {
            store.loadImages(currentState, new Runnable() {
                @Override
                public void run() {
                    final String u = store.imageUrl(c);
                    if (u == null) {
                        // Say which of the two it is. "No image available" reads as
                        // a broken camera on the 552 Maryland cameras that publish
                        // live video and no still at all -- there is nothing wrong
                        // with them, they simply never send a picture, and the
                        // button that does work is right there.
                        info.append(c.hasStream()
                                ? "\nNo still from this camera \u2014 tap Live video"
                                : "\nNo picture available from this camera");
                    } else {
                        fetchInto(u, into, c.id, info);
                    }
                }
            });
            return;
        }
        fetchInto(url, into, c.id, info);
    }

    /**
     * Decoder thread. JPEG decode is not main-thread work.
     *
     * <p>{@link Http} delivers on the main thread so callers can touch views, which is
     * right for the bytes and wrong for what came in them: these frames are 1920x1080,
     * and decoding one on the UI thread is a visible stall every time a camera opens.
     * Same mistake as the marker churn that ANR'd ATAK, in a smaller place.
     */
    private static final java.util.concurrent.ExecutorService DECODER =
            java.util.concurrent.Executors.newSingleThreadExecutor(
                    new java.util.concurrent.ThreadFactory() {
                        @Override
                        public Thread newThread(Runnable r) {
                            final Thread t = new Thread(r, "camdepot-decode");
                            t.setDaemon(true);
                            return t;
                        }
                    });

    /**
     * The last frame seen per camera, so reopening one paints immediately.
     *
     * <p>Small on purpose. It exists to cover the switch back and forth between two or
     * three cameras, not to be an image store — and a stale frame is only ever shown
     * while a fresh one is already on its way.
     */
    private final android.util.LruCache<String, Bitmap> frames =
            new android.util.LruCache<>(6);

    private void fetchInto(String url, final ImageView into) {
        fetchInto(url, into, null);
    }

    /**
     * @param key camera id; the view is tagged with it so a slow response cannot
     *            land in a pane the operator has already moved on from
     */
    private void fetchInto(String url, final ImageView into, final String key) {
        fetchInto(url, into, key, null);
    }

    /**
     * @param info where to say what went wrong, or null
     *
     * <p>A blank pane used to be the outcome of three different things -- a failed
     * fetch, a decode that returned null, and a camera that simply had no picture --
     * and none of them said so. An operator reported a black pane on Georgia and
     * there was nothing in the log to tell the three apart, because a fetch that
     * succeeds is silent and a null decode returned without a word. The panel says
     * what it is not showing everywhere else; this is the one place it did not.
     */
    private void fetchInto(String url, final ImageView into, final String key,
            final TextView info) {
        if (key != null) {
            into.setTag(key);
            final Bitmap had = frames.get(key);
            if (had != null)
                into.setImageBitmap(had);   // something to look at while we fetch
        }
        // Say it is working. A camera can take five seconds to answer -- SAV-0038
        // on the Georgia network does -- and a pane that sits blank for five
        // seconds reads as broken, which is how a slow camera got reported as a
        // black screen. The line is removed the moment the picture lands.
        final CharSequence base = info == null ? null : info.getText();
        say(info, "\nFetching the latest picture\u2026");
        Http.get(url, new Http.Callback() {
            @Override
            public void onSuccess(final byte[] body) {
                DECODER.execute(new Runnable() {
                    @Override
                    public void run() {
                        // Half size is still larger than the view and decodes in a
                        // quarter of the pixels.
                        final BitmapFactory.Options o = new BitmapFactory.Options();
                        o.inSampleSize = 2;
                        final Bitmap bm = BitmapFactory.decodeByteArray(
                                body, 0, body.length, o);
                        if (bm == null) {
                            Log.w(TAG, "image did not decode for " + key + " ("
                                    + body.length + " bytes)");
                            restore(info, base);
                            say(info, "\nThe agency sent something this could not "
                                    + "display");
                            return;
                        }
                        if (key != null)
                            frames.put(key, bm);
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (key != null && !key.equals(into.getTag()))
                                    return;     // the operator moved on
                                into.setImageBitmap(bm);
                                if (info != null && base != null)
                                    info.setText(base);
                            }
                        });
                    }
                });
            }

            @Override
            public void onFailure(String error) {
                Log.w(TAG, "image fetch failed: " + error);
                restore(info, base);
                say(info, "\nCould not reach this camera's picture");
            }
        });
    }

    /** Put the detail text back as it was, dropping any progress line. */
    private void restore(final TextView info, final CharSequence base) {
        if (info == null || base == null)
            return;
        handler.post(new Runnable() {
            @Override
            public void run() {
                info.setText(base);
            }
        });
    }

    /** Append a line to the detail text, on the main thread, if there is one. */
    private void say(final TextView info, final String line) {
        if (info == null)
            return;
        handler.post(new Runnable() {
            @Override
            public void run() {
                info.append(line);
            }
        });
    }

    private void toast(String s) {
        Toast.makeText(mapView.getContext(), s, Toast.LENGTH_SHORT).show();
    }

    // ---- list -------------------------------------------------------------

    private final class CameraAdapter extends BaseAdapter {

        /** Each entry is either a heading {@link String} or a {@link Camera}. */
        private List<Object> rows = new ArrayList<>();
        private GeoPoint from;

        private static final int TYPE_HEADING = 0;
        private static final int TYPE_CAMERA = 1;

        /**
         * Two sections in one scroller: the operator's own cameras, then everything
         * the filters matched.
         *
         * <p>Headings only appear when there is something above <em>and</em> below to
         * separate. An unpinned list is exactly what it was before this existed.
         */
        void setSections(List<Camera> favorites, List<Camera> rest, GeoPoint from,
                String state, String query) {
            // Name the second section for what is actually in it. With a search
            // running it spans every state, so calling it "CA cameras" would be
            // a lie the operator can see on the rows themselves.
            final List<String> heads = new ArrayList<>();
            heads.add(query.isEmpty()
                    ? String.format(Locale.US, "%s cameras (%,d)", state, rest.size())
                    : String.format(Locale.US, "Search results (%,d)", rest.size()));
            final List<List<Camera>> groups = new ArrayList<>();
            groups.add(rest);
            setSections(favorites, heads, groups, from, null, false);
        }

        /** A line under the row's usual detail, keyed by camera id. */
        private java.util.Map<String, String> notes;

        /**
         * Favorites, then any number of named groups.
         *
         * <p>Group headings appear when {@code alwaysHead} says so or when there
         * are favorites above them to separate from; a plain unpinned list has
         * none, exactly as it was before groups existed. An empty group keeps its
         * heading only under {@code alwaysHead}, because then the count of zero
         * is the answer ("no PTZ in range") rather than clutter.
         */
        void setSections(List<Camera> favorites, List<String> heads,
                List<List<Camera>> groups, GeoPoint from,
                java.util.Map<String, String> notes, boolean alwaysHead) {
            final List<Object> next = new ArrayList<>();
            if (!favorites.isEmpty()) {
                next.add(String.format(Locale.US, "Favorites (%,d)",
                        favorites.size()));
                next.addAll(favorites);
            }
            final boolean head = alwaysHead || !favorites.isEmpty();
            for (int i = 0; i < groups.size(); i++) {
                final List<Camera> g = groups.get(i);
                if (g.isEmpty() && !alwaysHead)
                    continue;
                if (head)
                    next.add(heads.get(i));
                next.addAll(g);
            }
            this.rows = next;
            this.from = from;
            this.notes = notes;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int i) {
            return rows.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int i) {
            return rows.get(i) instanceof Camera ? TYPE_CAMERA : TYPE_HEADING;
        }

        /** A heading is not a camera; it must not highlight or open anything. */
        @Override
        public boolean areAllItemsEnabled() {
            return false;
        }

        @Override
        public boolean isEnabled(int i) {
            return rows.get(i) instanceof Camera;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (getItemViewType(position) == TYPE_HEADING) {
                View h = convertView;
                if (h == null)
                    h = PluginLayoutInflater.inflate(pluginContext,
                            R.layout.list_section, null);
                ((TextView) h.findViewById(R.id.section))
                        .setText((String) rows.get(position));
                return h;
            }
            View v = convertView;
            if (v == null)
                v = PluginLayoutInflater.inflate(pluginContext,
                        R.layout.camera_row, null);
            final Camera c = (Camera) rows.get(position);

            final TextView name = v.findViewById(R.id.name);
            final TextView detail = v.findViewById(R.id.detail);
            final View dot = v.findViewById(R.id.dot);

            name.setText(c.label());
            final StringBuilder d = new StringBuilder();
            d.append(c.state).append("  ").append(c.provider);
            if (!c.county.isEmpty())
                d.append("  ").append(c.county);
            if (from != null) {
                d.append("  ").append(Units.format(
                        c.metersFrom(from.getLatitude(), from.getLongitude())));
            }
            if (c.hasStream())
                d.append("  \u25b6 live");
            if (c.offline)
                d.append("  OFFLINE");
            final String note = notes == null ? null : notes.get(c.id);
            if (note != null)
                d.append("  \u00b7  ").append(note);
            detail.setText(d.toString());

            final GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(c.offline ? 0xFF808080
                    : (c.fire ? 0xFFFF6600 : 0xFF33B5E5));
            dot.setBackground(g);

            final TextView star = v.findViewById(R.id.star);
            styleStar(star, c.id);
            star.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View b) {
                    toggleFavorite(c, (TextView) b);
                }
            });

            final Button go = v.findViewById(R.id.goto_btn);
            go.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View b) {
                    layer.goTo(c);
                }
            });

            // The row opens the camera, and it has to do it itself.
            //
            // The list runs with setItemsCanFocus(true), which the search box needs --
            // it lives in a header view and a ListView otherwise refuses focus to its
            // children, so the box could not be typed into at all. The cost is that
            // rows containing a focusable child stop delivering
            // OnItemClickListener: the "Go to" Button takes the touch and the row
            // click never fires. That silently made the camera detail, and with it
            // "Show bearing", unreachable from the panel -- the only way left to a
            // bearing was ATAK's radial.
            //
            // Setting the listener on the row itself keeps both: the box still takes
            // focus, and the row is still a click target.
            v.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View b) {
                    showDetail(c);
                }
            });
            return v;
        }
    }
}

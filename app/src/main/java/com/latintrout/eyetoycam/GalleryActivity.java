package com.latintrout.eyetoycam;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.app.RecoverableSecurityException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The app's own gallery: every photo, video and time-lapse EyeToy Cam saved
 * (Pictures/EyeToyCam and Movies/EyeToyCam), newest first. Tap to open in the
 * phone's viewer; hold to select, then share or delete.
 */
public class GalleryActivity extends Activity {
    private static final int REQ_DELETE = 41;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int SHOW_ALL = 0, SHOW_PHOTOS = 1, SHOW_VIDEOS = 2;

    /** One saved photo or video. */
    static final class Item {
        final Uri uri;
        final long id;
        final boolean video;
        final String name;
        final long addedSec, bytes, durationMs;

        Item(Uri uri, long id, boolean video, String name, long addedSec, long bytes, long durationMs) {
            this.uri = uri;
            this.id = id;
            this.video = video;
            this.name = name;
            this.addedSec = addedSec;
            this.bytes = bytes;
            this.durationMs = durationMs;
        }

        String mime() { return video ? "video/mp4" : "image/jpeg"; }
    }

    /** Everything the app saved, newest first. Any thread but the UI one. */
    static List<Item> query(ContentResolver cr) {
        List<Item> out = new ArrayList<>();
        addAll(cr, out, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false,
                Environment.DIRECTORY_PICTURES + "/EyeToyCam");
        addAll(cr, out, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true,
                Environment.DIRECTORY_MOVIES + "/EyeToyCam");
        Collections.sort(out, (a, b) -> a.addedSec != b.addedSec ? Long.compare(b.addedSec, a.addedSec)
                : Long.compare(b.id, a.id));
        return out;
    }

    private static void addAll(ContentResolver cr, List<Item> out, Uri base, boolean video, String path) {
        String[] cols = video
                ? new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.SIZE, MediaStore.Video.Media.DURATION}
                : new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.SIZE};
        try (Cursor c = cr.query(base, cols, MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                new String[]{path + "%"}, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                out.add(new Item(ContentUris.withAppendedId(base, id), id, video, c.getString(1),
                        c.getLong(2), c.getLong(3), video ? c.getLong(4) : 0));
            }
        } catch (Exception ignored) {
            // no storage access on this phone: the gallery is just empty
        }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newFixedThreadPool(2);
    private final ExecutorService lister = Executors.newSingleThreadExecutor();
    private final LruCache<Long, Bitmap> thumbs = new LruCache<Long, Bitmap>(
            (int) Math.min(48L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8)) {
        @Override protected int sizeOf(Long key, Bitmap b) { return b.getByteCount(); }
    };

    private List<Item> all = new ArrayList<>();
    private final List<Item> shown = new ArrayList<>();
    private final Set<Long> selected = new LinkedHashSet<>();
    private int filter = SHOW_ALL;

    private Prefs prefs;
    private Adapter adapter;
    private TextView title, sub, empty;
    private final TextView[] filterChips = new TextView[3];
    private LinearLayout actionBar;
    private int cellPx;

    private int dp(float v) { return Ps2Ui.dp(this, v); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        Ps2Ui.apply(Theme.byId(prefs.s("theme", Theme.DEFAULT)));
        filter = Math.max(0, Math.min(2, prefs.i("gallery_filter", SHOW_ALL)));
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();   // something may have been deleted or added elsewhere
    }

    @Override
    protected void onDestroy() {
        loader.shutdownNow();
        lister.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (!selected.isEmpty()) {
            clearSelection();
            return;
        }
        super.onBackPressed();
    }

    // ------------------------------------------------------------------ UI

    private void buildUi() {
        boolean light = Ps2Ui.theme.light;
        if (Build.VERSION.SDK_INT >= 30 && getWindow().getInsetsController() != null) {
            int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            getWindow().getInsetsController().setSystemBarsAppearance(light ? mask : 0, mask);
        }
        getWindow().getDecorView().setBackgroundColor(Ps2Ui.theme.bgBottom);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ps2Ui.theme.bgBottom);
        View bg = light ? new RetroBackground(this) : new NeonBackground(this);
        root.addView(bg, new FrameLayout.LayoutParams(MATCH, MATCH));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets in = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                l = in.left; t = in.top; r = in.right; b = in.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft(); t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight(); b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(dp(14) + l, t + dp(6), dp(14) + r, b + dp(10));
            return insets;
        });
        root.addView(content, new FrameLayout.LayoutParams(MATCH, MATCH));

        // header: back, title, count
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = button("\u2039 BACK");
        back.setOnClickListener(v -> {
            if (!selected.isEmpty()) clearSelection(); else finish();
        });
        head.addView(back, new LinearLayout.LayoutParams(WRAP, WRAP));
        LinearLayout tcol = new LinearLayout(this);
        tcol.setOrientation(LinearLayout.VERTICAL);
        title = Ps2Ui.text(this, "GALLERY", 17, Ps2Ui.WHITE, true);
        title.setLetterSpacing(0.1f);
        if (!light) Ps2Ui.glow(title, 0x806FB5FF);
        tcol.addView(title);
        sub = Ps2Ui.text(this, "", 12, Ps2Ui.DIM, false);
        tcol.addView(sub);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, WRAP, 1f);
        tl.leftMargin = dp(14);
        head.addView(tcol, tl);
        content.addView(head, new LinearLayout.LayoutParams(MATCH, WRAP));

        // filter: all / photos / videos
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"ALL", "PHOTOS", "VIDEOS"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView t = button(names[i]);
            t.setOnClickListener(v -> setFilter(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1f);
            lp.leftMargin = i == 0 ? 0 : dp(3);
            lp.rightMargin = i == 2 ? 0 : dp(3);
            chips.addView(t, lp);
            filterChips[i] = t;
        }
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(MATCH, WRAP);
        cl.topMargin = dp(10);
        content.addView(chips, cl);
        paintFilter();

        // grid
        FrameLayout gridBox = new FrameLayout(this);
        GridView grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(dp(6));
        grid.setVerticalSpacing(dp(6));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        grid.setClipToPadding(false);
        grid.setPadding(0, dp(4), 0, dp(4));
        adapter = new Adapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> onTap(shown.get(pos)));
        grid.setOnItemLongClickListener((p, v, pos, id) -> {
            toggle(shown.get(pos));
            return true;
        });
        grid.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = (r - l - dp(12)) / 3;
            if (w > 0 && w != cellPx) {
                cellPx = w;
                adapter.notifyDataSetChanged();
            }
        });
        gridBox.addView(grid, new FrameLayout.LayoutParams(MATCH, MATCH));
        empty = Ps2Ui.text(this, "", 14, Ps2Ui.DIM, false);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(24), 0, dp(24), 0);
        gridBox.addView(empty, new FrameLayout.LayoutParams(MATCH, MATCH));
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(MATCH, 0, 1f);
        gl.topMargin = dp(10);
        content.addView(gridBox, gl);

        // actions for the selection
        actionBar = new LinearLayout(this);
        actionBar.setOrientation(LinearLayout.HORIZONTAL);
        TextView share = button("SHARE");
        share.setOnClickListener(v -> shareSelected());
        TextView del = button("DELETE");
        del.setTextColor(Ps2Ui.RED);
        del.setOnClickListener(v -> deleteSelected());
        TextView cancel = button("CANCEL");
        cancel.setOnClickListener(v -> clearSelection());
        TextView[] acts = {share, del, cancel};
        for (int i = 0; i < 3; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1f);
            lp.leftMargin = i == 0 ? 0 : dp(3);
            lp.rightMargin = i == 2 ? 0 : dp(3);
            actionBar.addView(acts[i], lp);
        }
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(MATCH, WRAP);
        al.topMargin = dp(8);
        content.addView(actionBar, al);
        actionBar.setVisibility(View.GONE);

        setContentView(root);
    }

    private TextView button(String s) {
        TextView t = Ps2Ui.text(this, s, 13, Ps2Ui.WHITE, true);
        t.setLetterSpacing(0.08f);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setPadding(dp(12), dp(10), dp(12), dp(10));
        t.setBackground(Ps2Ui.idle(this, 8));
        return t;
    }

    private void paintFilter() {
        for (int i = 0; i < 3; i++) {
            boolean on = i == filter;
            filterChips[i].setTextColor(on ? Ps2Ui.SEL_TEXT : Ps2Ui.DIM);
            filterChips[i].setBackground(on ? Ps2Ui.selected(this, 8) : Ps2Ui.idle(this, 8));
        }
    }

    private void setFilter(int f) {
        filter = f;
        prefs.putI("gallery_filter", f);
        paintFilter();
        applyFilter();
    }

    // ------------------------------------------------------------------ data

    private void reload() {
        lister.execute(() -> {
            final List<Item> items = query(getContentResolver());
            ui.post(() -> {
                if (isDestroyed()) return;
                all = items;
                // forget selections of things that are gone
                Set<Long> ids = new java.util.HashSet<>();
                for (Item it : items) ids.add(it.id * 2 + (it.video ? 1 : 0));
                selected.retainAll(ids);
                applyFilter();
            });
        });
    }

    private static long key(Item it) { return it.id * 2 + (it.video ? 1 : 0); }

    private void applyFilter() {
        shown.clear();
        int photos = 0, videos = 0;
        long bytes = 0;
        for (Item it : all) {
            if (it.video) videos++; else photos++;
            bytes += it.bytes;
            if (filter == SHOW_ALL || (filter == SHOW_VIDEOS) == it.video) shown.add(it);
        }
        adapter.notifyDataSetChanged();
        if (all.isEmpty()) {
            empty.setText("Nothing saved yet.\n\nPhotos, videos and time-lapses you take with EyeToy Cam show up here.");
        } else if (shown.isEmpty()) {
            empty.setText(filter == SHOW_PHOTOS ? "No photos yet." : "No videos yet.");
        }
        empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        sub.setText(String.format(Locale.US, "%d photo%s \u00B7 %d video%s \u00B7 %s",
                photos, photos == 1 ? "" : "s", videos, videos == 1 ? "" : "s",
                Formatter.formatShortFileSize(this, bytes)));
        updateSelectionUi();
    }

    // ------------------------------------------------------------------ actions

    private void onTap(Item it) {
        if (!selected.isEmpty()) {
            toggle(it);
            return;
        }
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(it.uri, it.mime())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "No app found to open it.", Toast.LENGTH_SHORT).show();
        }
    }

    private void toggle(Item it) {
        long k = key(it);
        if (!selected.remove(k)) selected.add(k);
        adapter.notifyDataSetChanged();
        updateSelectionUi();
    }

    private void clearSelection() {
        selected.clear();
        adapter.notifyDataSetChanged();
        updateSelectionUi();
    }

    private void updateSelectionUi() {
        boolean sel = !selected.isEmpty();
        actionBar.setVisibility(sel ? View.VISIBLE : View.GONE);
        title.setText(sel ? selected.size() + " SELECTED" : "GALLERY");
    }

    private List<Item> selectedItems() {
        List<Item> out = new ArrayList<>();
        for (Item it : all) if (selected.contains(key(it))) out.add(it);
        return out;
    }

    private void shareSelected() {
        List<Item> items = selectedItems();
        if (items.isEmpty()) return;
        Intent send;
        if (items.size() == 1) {
            send = new Intent(Intent.ACTION_SEND)
                    .setType(items.get(0).mime())
                    .putExtra(Intent.EXTRA_STREAM, items.get(0).uri);
        } else {
            ArrayList<Uri> uris = new ArrayList<>();
            boolean anyVideo = false, anyPhoto = false;
            for (Item it : items) {
                uris.add(it.uri);
                if (it.video) anyVideo = true; else anyPhoto = true;
            }
            send = new Intent(Intent.ACTION_SEND_MULTIPLE)
                    .setType(anyVideo && anyPhoto ? "*/*" : anyVideo ? "video/mp4" : "image/jpeg")
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }
        // lets the receiving app read every file, not just the first
        ClipData clip = ClipData.newRawUri(null, items.get(0).uri);
        for (int i = 1; i < items.size(); i++) clip.addItem(new ClipData.Item(items.get(i).uri));
        send.setClipData(clip);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(send, items.size() == 1 ? "Share" : "Share " + items.size() + " files"));
        } catch (Exception e) {
            Toast.makeText(this, "No app found to share with.", Toast.LENGTH_SHORT).show();
        }
    }

    private void deleteSelected() {
        final List<Item> items = selectedItems();
        if (items.isEmpty()) return;
        if (Build.VERSION.SDK_INT >= 30) {
            // Android asks "Allow EyeToy Cam to delete ...?" itself
            List<Uri> uris = new ArrayList<>();
            for (Item it : items) uris.add(it.uri);
            try {
                PendingIntent pi = MediaStore.createDeleteRequest(getContentResolver(), uris);
                startIntentSenderForResult(pi.getIntentSender(), REQ_DELETE, null, 0, 0, 0);
            } catch (Exception e) {
                Toast.makeText(this, "Couldn't delete: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
            return;
        }
        String what = items.size() == 1 ? (items.get(0).video ? "this video" : "this photo") : items.size() + " files";
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Delete " + what + "?")
                .setMessage("It's removed from the phone for good.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (d, w) -> lister.execute(() -> deleteOld(items)))
                .show();
    }

    /** Android 10: delete our own files directly; ask for one the app no longer owns. */
    private void deleteOld(List<Item> items) {
        int n = 0;
        for (Item it : items) {
            try {
                n += getContentResolver().delete(it.uri, null, null);
            } catch (RecoverableSecurityException e) {
                final android.content.IntentSender is = e.getUserAction().getActionIntent().getIntentSender();
                ui.post(() -> {
                    try { startIntentSenderForResult(is, REQ_DELETE, null, 0, 0, 0); } catch (Exception ignored) { }
                });
                break;
            } catch (Exception ignored) { }
        }
        final int deleted = n;
        ui.post(() -> {
            if (deleted > 0) Toast.makeText(this, "Deleted " + deleted + ".", Toast.LENGTH_SHORT).show();
            clearSelection();
            reload();
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_DELETE) return;
        if (resultCode == RESULT_OK) {
            Toast.makeText(this, "Deleted.", Toast.LENGTH_SHORT).show();
            selected.clear();
        }
        reload();
    }

    // ------------------------------------------------------------------ grid cells

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int p) { return shown.get(p); }
        @Override public long getItemId(int p) { return key(shown.get(p)); }
        @Override public boolean hasStableIds() { return true; }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            Cell cell = convert instanceof Cell ? (Cell) convert : new Cell(GalleryActivity.this);
            int side = cellPx > 0 ? cellPx : dp(110);
            cell.setLayoutParams(new AbsListView.LayoutParams(MATCH, side));
            cell.bind(shown.get(pos), selected.contains(key(shown.get(pos))));
            return cell;
        }
    }

    /** One square tile: the thumbnail, a play badge with the length for videos, and a tick when selected. */
    private final class Cell extends FrameLayout {
        final ImageView img;
        final TextView badge, date, tick;
        long boundKey = -1;

        Cell(Context c) {
            super(c);
            img = new ImageView(c);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            addView(img, new LayoutParams(MATCH, MATCH));
            badge = Ps2Ui.hud(c, "", 11, Ps2Ui.HUD);
            badge.setBackground(Ps2Ui.panel(c, 0x99000000, 0, 4));
            badge.setPadding(dp(5), dp(1), dp(5), dp(1));
            LayoutParams bl = new LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.START);
            bl.setMargins(dp(4), 0, 0, dp(4));
            addView(badge, bl);
            date = Ps2Ui.hud(c, "", 10, Ps2Ui.HUD_DIM);
            LayoutParams dl = new LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.START);
            dl.setMargins(dp(5), dp(3), 0, 0);
            addView(date, dl);
            tick = Ps2Ui.text(c, "\u2713", 14, Ps2Ui.SEL_TEXT, true);
            tick.setGravity(Gravity.CENTER);
            tick.setBackground(Ps2Ui.circle(Ps2Ui.CYAN, Color.WHITE, dp(2)));
            LayoutParams tl = new LayoutParams(dp(24), dp(24), Gravity.TOP | Gravity.END);
            tl.setMargins(0, dp(4), dp(4), 0);
            addView(tick, tl);
            setPadding(dp(2), dp(2), dp(2), dp(2));
        }

        void bind(Item it, boolean sel) {
            setBackground(sel ? Ps2Ui.selected(getContext(), 6) : Ps2Ui.idle(getContext(), 6));
            img.setAlpha(sel ? 0.7f : 1f);
            tick.setVisibility(sel ? VISIBLE : GONE);
            if (it.video) {
                long s = Math.round(it.durationMs / 1000.0);
                badge.setText(String.format(Locale.US, "\u25B6 %d:%02d", s / 60, s % 60));
                badge.setVisibility(VISIBLE);
            } else {
                badge.setVisibility(GONE);
            }
            date.setText(DateFormat.format("d MMM", new Date(it.addedSec * 1000)));
            long k = key(it);
            if (k == boundKey && img.getDrawable() != null) return;
            boundKey = k;
            Bitmap b = thumbs.get(k);
            img.setImageBitmap(b);
            if (b != null) return;
            final ContentResolver cr = getContentResolver();
            try {
                loader.execute(() -> {
                    Bitmap t = null;
                    try { t = cr.loadThumbnail(it.uri, new Size(320, 320), null); } catch (Exception ignored) { }
                    if (t == null) return;
                    thumbs.put(k, t);
                    final Bitmap tt = t;
                    ui.post(() -> {
                        if (boundKey == k) img.setImageBitmap(tt);
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) { }
        }
    }
}

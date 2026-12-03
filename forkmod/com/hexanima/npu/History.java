package com.hexanima.npu;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** History of generated pictures: tabs All / Favourites / Trash, a thumbnail grid, long-press (or "Select") for multi-select with bulk actions.
 *  Tap = viewer with download / share / favourite / "use these settings". Result: RESULT_OK with prompt, seed, w, h extras. */
public class History extends Base {
    int mode = Gallery.ALL;
    boolean selecting;
    final Set<File> sel = new LinkedHashSet<>();
    File[] cur = new File[0];
    LinearLayout grid, tabs, bar;
    TextView count;
    Button selBtn;
    LinearLayout barBtns;
    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService io = Executors.newFixedThreadPool(3);   // mod: one thread queued every thumbnail behind slow decodes
    final LruCache<String, Bitmap> cache = new LruCache<>(60);
    int cell;
    private volatile int fillGen;   // mod: 每次 fill() 换代，旧任务直接丢掉，不再排队
    String fModel = "", fLora = "", fText = "";   // filters (empty = all)
    LinearLayout filters; Button modelF, loraF;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        cell = (getResources().getDisplayMetrics().widthPixels - dp(32)) / 3;
        selBtn = button(L.s("Выбрать", "Select"), CARD, TXT); selBtn.setTextSize(13);
        selBtn.setOnClickListener(v -> setSelecting(!selecting));
        LinearLayout col = screen(L.s("История", "History"), selBtn);
        tabs = new LinearLayout(this); tabs.setPadding(0, 0, 0, dp(6));
        col.addView(tabs);
        // filters: model, LoRA, words of the prompt
        filters = new LinearLayout(this); filters.setGravity(Gravity.CENTER_VERTICAL); filters.setPadding(0, 0, 0, dp(8));
        modelF = button("", CARD, TXT); modelF.setTextSize(12); modelF.setOnClickListener(v -> pickFilter(true));
        filters.addView(modelF, new LinearLayout.LayoutParams(0, dp(38), 1));
        loraF = button("", CARD, TXT); loraF.setTextSize(12); loraF.setOnClickListener(v -> pickFilter(false));
        LinearLayout.LayoutParams lfl = new LinearLayout.LayoutParams(0, dp(38), 1); lfl.leftMargin = dp(6); filters.addView(loraF, lfl);
        col.addView(filters);
        EditText search = field(L.s("Искать в промптах…", "Search the prompts…")); search.setSingleLine(true); search.setTextSize(14); search.setBackground(bg(CARD, 12));
        search.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence q, int a, int b2, int c) { } public void onTextChanged(CharSequence q, int a, int b2, int c) { }
            public void afterTextChanged(android.text.Editable q) { fText = q.toString().trim().toLowerCase(java.util.Locale.ROOT); fill(); }
        });
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-1, -2); sl.bottomMargin = dp(8); col.addView(search, sl);
        grid = new LinearLayout(this); grid.setOrientation(LinearLayout.VERTICAL);
        col.addView(grid);

        // bulk-action bar, shown while selecting; it is added under the scroll view
        bar = new LinearLayout(this); bar.setOrientation(LinearLayout.VERTICAL); bar.setBackgroundColor(CARD); bar.setPadding(dp(16), dp(10), dp(16), dp(10)); bar.setVisibility(View.GONE);
        LinearLayout top = new LinearLayout(this); top.setGravity(Gravity.CENTER_VERTICAL);
        count = text("", 14, TXT, true);
        top.addView(count, new LinearLayout.LayoutParams(0, -2, 1));
        Button all = button(L.s("Выбрать все", "Select all"), FIELD, TXT); all.setTextSize(12);
        all.setOnClickListener(v -> { if (sel.size() == cur.length) sel.clear(); else sel.addAll(Arrays.asList(cur)); refreshSel(); });
        top.addView(all, new LinearLayout.LayoutParams(-2, dp(36)));
        bar.addView(top);
        barBtns = new LinearLayout(this); barBtns.setPadding(0, dp(8), 0, 0);
        bar.addView(barBtns);
        ((LinearLayout) ((android.view.ViewGroup) col.getParent().getParent())).addView(bar);
    }

    @Override protected void onResume() { super.onResume(); fill(); }
    @Override protected void onDestroy() { super.onDestroy(); io.shutdownNow(); }
    @Override public void onBackPressed() { if (selecting) setSelecting(false); else super.onBackPressed(); }

    void setSelecting(boolean on) { selecting = on; sel.clear(); selBtn.setText(on ? L.s("Готово", "Done") : L.s("Выбрать", "Select")); bar.setVisibility(on ? View.VISIBLE : View.GONE); fill(); }

    void refreshSel() { updateBar(); for (int i = 0; i < grid.getChildCount(); i++) { LinearLayout row = (LinearLayout) grid.getChildAt(i); for (int j = 0; j < row.getChildCount(); j++) paintCell((FrameLayout) row.getChildAt(j)); } }

    void updateBar() {
        count.setText(L.f("Выбрано: %d", "Selected: %d", sel.size()));
        barBtns.removeAllViews();
        boolean en = !sel.isEmpty();
        addIcon("ic_star_off", () -> { boolean allFav = true; for (File f : sel) allFav &= Gallery.fav(f); for (File f : sel) Gallery.setFav(f, !allFav); setSelecting(false); });
        addIcon("ic_download", () -> { int n = 0; for (File f : sel) try { Gallery.export(this, f); n++; } catch (Exception ignored) { } Toast.makeText(this, L.f("Сохранено в галерею: %d", "Saved to gallery: %d", n), Toast.LENGTH_SHORT).show(); });
        addIcon("ic_share", () -> Gallery.share(this, new ArrayList<>(sel)));
        addBar("ZIP", 1, this::packZip);
        addIcon("ic_delete", () -> {
            final boolean protect = mode != Gallery.FAV;   // 「全部」页不动收藏的图，避免误删
            int skip = 0;
            for (File f : sel) if (protect && Gallery.fav(f)) skip++;
            int del = sel.size() - skip;
            if (del <= 0) {
                Toast.makeText(this, Tr.s(this, "The selected pictures are favourites - delete them on the Favourites tab",
                        "选中的都是收藏图片，请到「收藏」页删除"), Toast.LENGTH_LONG).show();
                return;
            }
            String msg = skip > 0
                    ? Tr.f(this, "Delete %1$d picture(s)? %2$d favourite(s) will be skipped.", "删除 %1$d 张？（其中 %2$d 张收藏会跳过）", del, skip)
                    : Tr.f(this, "Delete %d picture(s)? This cannot be undone.", "删除 %d 张？删了就找不回来了。", del);
            confirm(msg, () -> {
                for (File f : sel) if (!(protect && Gallery.fav(f))) Gallery.delete(f);
                setSelecting(false);
            });
        });
        for (int i = 0; i < barBtns.getChildCount(); i++) { barBtns.getChildAt(i).setEnabled(en); barBtns.getChildAt(i).setAlpha(en ? 1f : .4f); }
    }

    /** the selected pictures (and their settings) in one ZIP in Downloads/HexAnima; the name is asked each time; PNG is already compressed, so the entries are stored */
    void packZip() {
        final List<File> files = new ArrayList<>(sel); if (files.isEmpty()) return;
        final EditText name = field("HexAnima"); name.setSingleLine(true);
        name.setText("HexAnima_" + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date()));
        LinearLayout box = new LinearLayout(this); box.setPadding(dp(20), dp(8), dp(20), 0); box.addView(name, new LinearLayout.LayoutParams(-1, -2));
        builder().setTitle(L.f("ZIP con %d imágenes", "ZIP with %d pictures", files.size())).setView(box).setNegativeButton(L.s("Отмена", "Cancel"), null)
            .setPositiveButton("OK", (d, w) -> {
                String n = name.getText().toString().trim().replaceAll("[\\/:*?\"<>|]", "_"); if (n.isEmpty()) n = "HexAnima"; if (!n.toLowerCase(Locale.ROOT).endsWith(".zip")) n += ".zip";
                final String fn = n; final java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
                final ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); pb.setMax(files.size());
                LinearLayout pv = new LinearLayout(this); pv.setPadding(dp(20), dp(12), dp(20), 0); pv.addView(pb, new LinearLayout.LayoutParams(-1, -2));
                final AlertDialog prog = builder().setTitle(L.s("Creando ZIP…", "Making the ZIP…")).setView(pv).setCancelable(false).setNegativeButton(L.s("Остановить", "Stop"), (x, y) -> stop.set(true)).show();
                io.submit(() -> {
                    android.net.Uri u = null;
                    try {
                        android.content.ContentValues cv = new android.content.ContentValues();
                        cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fn); cv.put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/zip");
                        cv.put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/HexAnima");
                        u = getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(new java.io.BufferedOutputStream(getContentResolver().openOutputStream(u)))) {
                            z.setLevel(java.util.zip.Deflater.NO_COMPRESSION);
                            byte[] buf = new byte[1 << 16]; int k = 0;
                            for (File f : files) {
                                if (stop.get()) throw new java.io.InterruptedIOException("stopped");
                                for (File part : new File[]{f, Gallery.json(f)}) {
                                    if (!part.isFile()) continue;
                                    z.putNextEntry(new java.util.zip.ZipEntry(part.getName()));
                                    try (java.io.InputStream in = new java.io.FileInputStream(part)) { for (int r; (r = in.read(buf)) > 0; ) z.write(buf, 0, r); }
                                    z.closeEntry();
                                }
                                final int done = ++k; ui.post(() -> pb.setProgress(done));
                            }
                        }
                        final android.net.Uri out = u;
                        ui.post(() -> { prog.dismiss(); setSelecting(false);
                            builder().setMessage(L.f("Guardado en Descargas/HexAnima/%s", "Saved to Downloads/HexAnima/%s", fn)).setPositiveButton("OK", null)
                                .setNeutralButton(L.s("Поделиться", "Share"), (x, y) -> startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, out).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "ZIP"))).show(); });
                    } catch (Exception e) {
                        if (u != null) try { getContentResolver().delete(u, null, null); } catch (Exception ignored) { }   // no half-written archive is left behind
                        final boolean stopped = stop.get();
                        ui.post(() -> { prog.dismiss(); if (!stopped) Toast.makeText(this, "ZIP: " + e.getMessage(), Toast.LENGTH_LONG).show(); });
                    }
                });
            }).show();
    }

    void addIcon(String name, Runnable r) {
        ImageButton b = icon(name, FIELD); b.setOnClickListener(v -> r.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(46), 1); lp.rightMargin = dp(6);
        barBtns.addView(b, lp);
    }

    void addBar(String s, float w, Runnable r) {
        Button b = button(s, FIELD, TXT); b.setTextSize(13); b.setOnClickListener(v -> r.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), w); lp.rightMargin = dp(6);
        barBtns.addView(b, lp);
    }

    void confirm(String msg, Runnable ok) { builder().setMessage(msg).setPositiveButton(L.s("Да", "Yes"), (x, y) -> ok.run()).setNegativeButton(L.s("Отмена", "Cancel"), null).show(); }

    void fill() {
        fillGen++;
        // tabs with counts
        int[] n = new int[2]; for (int m = 0; m < 2; m++) n[m] = Gallery.list(this, m).length;
        String[] nm = {L.s("Все", "All"), L.s("★ Избранное", "★ Favourites")};
        tabs.removeAllViews();
        for (int m = 0; m < 2; m++) {
            final int mm = m;
            TextView t = text(nm[m] + (n[m] > 0 ? "  " + n[m] : ""), 12, mm == mode ? ON_ACC : TXT, true);
            t.setPadding(dp(12), dp(9), dp(12), dp(9)); t.setBackground(bg(mm == mode ? ACC : CARD, 18));
            t.setOnClickListener(v -> { mode = mm; setSelecting(false); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2); lp.rightMargin = dp(6);
            tabs.addView(t, lp);
        }
        cur = Gallery.list(this, mode);
        modelF.setText((fModel.isEmpty() ? L.s("Все модели", "All models") : fModel) + "  ▾"); modelF.setTextColor(fModel.isEmpty() ? TXT : ACC);
        loraF.setText((fLora.isEmpty() ? L.s("Все LoRA", "All LoRAs") : fLora) + "  ▾"); loraF.setTextColor(fLora.isEmpty() ? TXT : ACC);
        if (!fModel.isEmpty() || !fLora.isEmpty() || !fText.isEmpty()) {
            List<File> keep = new ArrayList<>();
            for (File f : cur) {
                JSONObject m = Gallery.meta(f);
                if (!fModel.isEmpty() && !fModel.equals(m.optString("model"))) continue;
                if (!fLora.isEmpty() && !loras(m).contains(fLora)) continue;
                if (!fText.isEmpty() && !m.optString("prompt").toLowerCase(java.util.Locale.ROOT).contains(fText)) continue;
                keep.add(f);
            }
            cur = keep.toArray(new File[0]);
        }
        grid.removeAllViews();
        if (cur.length == 0) {
            String[] em = {L.s("Пока пусто.\nКартинки появятся здесь, а в галерею телефона попадают только после «Скачать».", "Nothing here yet.\nPictures appear here; they reach the phone gallery only after Download."),
                L.s("Нет избранного.\nОтметьте картинку звёздочкой.", "No favourites.\nStar a picture to keep it here.")};
            TextView e = text(em[mode], 14, DIM, false); e.setGravity(Gravity.CENTER); e.setPadding(dp(32), dp(70), dp(32), 0);
            grid.addView(e);
        }
        LinearLayout row = null;
        for (int i = 0; i < cur.length; i++) {
            if (i % 3 == 0) { row = new LinearLayout(this); grid.addView(row); }
            row.addView(makeCell(cur[i]));
        }
        sel.retainAll(Arrays.asList(cur));
        if (selecting) updateBar();
    }

    /** the LoRA names a picture was made with: the file LoRA and the prompt's <lora:...> ones */
    static List<String> loras(JSONObject m) {
        List<String> r = new ArrayList<>();
        if (!m.optString("lora").isEmpty()) r.add(m.optString("lora"));
        for (String x : m.optString("prompt_loras").split(",\\s*")) { x = x.replaceAll(":[0-9.]+$", "").trim(); if (!x.isEmpty() && !r.contains(x)) r.add(x); }
        return r;
    }
    void pickFilter(boolean model) {
        java.util.TreeSet<String> opts = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (File f : Gallery.list(this, mode)) { JSONObject m = Gallery.meta(f); if (model) { if (!m.optString("model").isEmpty()) opts.add(m.optString("model")); } else opts.addAll(loras(m)); }
        final List<String> o = new ArrayList<>(); o.add(model ? L.s("Все модели", "All models") : L.s("Все LoRA", "All LoRAs")); o.addAll(opts);
        builder().setTitle(model ? L.s("Модель", "Model") : "LoRA").setItems(o.toArray(new String[0]), (d, i) -> {
            String v = i == 0 ? "" : o.get(i); if (model) fModel = v; else fLora = v; fill();
        }).show();
    }

    FrameLayout makeCell(final File f) {
        final int gen = fillGen;
        FrameLayout fl = new FrameLayout(this); fl.setTag(f);
        ImageView iv = new ImageView(this); iv.setScaleType(ImageView.ScaleType.CENTER_CROP); iv.setBackground(bg(CARD, 12)); iv.setClipToOutline(true);
        fl.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        TextView star = text("★", 16, WARN, true); star.setShadowLayer(4, 0, 0, 0xFF000000);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END); sp.setMargins(0, dp(4), dp(8), 0);
        fl.addView(star, sp);
        TextView chk = text("✓", 16, ON_ACC, true); chk.setGravity(Gravity.CENTER); chk.setBackground(bg(ACC, 12));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP | Gravity.START); cp.setMargins(dp(8), dp(8), 0, 0);
        fl.addView(chk, cp);
        TextView ba = text("⇆", 15, TXT, true); ba.setGravity(Gravity.CENTER); ba.setBackground(bg(0xB0000000, 14)); ba.setContentDescription(L.s("Antes/después", "Before/after"));
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(dp(40), dp(32), Gravity.BOTTOM | Gravity.END); bp.setMargins(0, 0, dp(6), dp(6));
        fl.addView(ba, bp); ba.setVisibility(View.GONE);
        ba.setOnClickListener(v -> { if (selecting) fl.performClick(); else showBeforeAfter(f); });
        io.submit(() -> { if (gen != fillGen) return; boolean has = originalOf(f) != null; if (has && gen == fillGen) ui.post(() -> ba.setVisibility(View.VISIBLE)); });   // edits, enlarged and corrected pictures
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cell - dp(6), (int) ((cell - dp(6)) * 1.3f)); lp.setMargins(dp(3), dp(3), dp(3), dp(3));
        fl.setLayoutParams(lp);
        fl.setOnClickListener(v -> { if (selecting) { if (!sel.remove(f)) sel.add(f); refreshSel(); } else { int k = Arrays.asList(cur).indexOf(f); Viewer.open(this, cur, Math.max(0, k), mode, true); } });
        fl.setOnLongClickListener(v -> { if (!selecting) { setSelecting(true); sel.add(f); refreshSel(); } return true; });
        paintCell(fl);
        Bitmap bm = cache.get(f.getName());
        if (bm != null) iv.setImageBitmap(bm);
        else io.submit(() -> {
            if (gen != fillGen) return;                       // 这一代已经被新的 fill() 取代
            Bitmap t = thumb(f, cell);
            if (t == null || gen != fillGen) return;
            cache.put(f.getName(), t);
            ui.post(() -> iv.setImageBitmap(t));
        });
        return fl;
    }

    /** the viewer returns "reuse settings" (pass it on to the main screen) or just closes; its delete / favourite changes show in the grid */
    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == Viewer.REQ && res == RESULT_OK && data != null) { setResult(RESULT_OK, data); finish(); return; }
        fill();
    }

    void paintCell(FrameLayout fl) {
        File f = (File) fl.getTag();
        boolean s = sel.contains(f);
        fl.getChildAt(1).setVisibility(Gallery.fav(f) ? View.VISIBLE : View.GONE);
        fl.getChildAt(2).setVisibility(selecting && s ? View.VISIBLE : View.GONE);
        fl.getChildAt(0).setAlpha(selecting && !s ? .55f : 1f);
    }

    static Bitmap thumb(File f, int target) {
        BitmapFactory.Options o = new BitmapFactory.Options(); o.inJustDecodeBounds = true; BitmapFactory.decodeFile(f.getPath(), o);
        int s = 1; while (o.outWidth / (s * 2) >= target) s *= 2;
        o = new BitmapFactory.Options(); o.inSampleSize = s; return BitmapFactory.decodeFile(f.getPath(), o);
    }

    void show(final File f) {
        final JSONObject m = Gallery.meta(f);
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(dp(16), dp(8), dp(16), dp(8));
        ImageView iv = new ImageView(this); iv.setAdjustViewBounds(true); iv.setImageBitmap(thumb(f, 1200));
        iv.setOnClickListener(v -> Gallery.view(this, f));
        box.addView(iv, new LinearLayout.LayoutParams(-1, -2));
        String when = new SimpleDateFormat("d MMM yyyy, HH:mm").format(new Date(Long.parseLong(f.getName().replace(".png", ""))));
        TextView info = text(m.optString("model", "") + "  ·  " + m.optInt("w") + "×" + m.optInt("h") + "  ·  seed " + m.optString("seed") + "\n" + when + (m.has("sec") ? L.f("  ·  %.1f с", "  ·  %.1f s", m.optDouble("sec")) : ""), 12, DIM, false);
        info.setPadding(0, dp(10), 0, dp(4)); box.addView(info);
        TextView pr = text(m.optString("prompt"), 14, TXT, false); pr.setTextIsSelectable(true); box.addView(pr);
        final AlertDialog[] d = new AlertDialog[1];
        row(box, btn(L.s("Скачать", "Download"), ACC, ON_ACC, () -> { try { Gallery.export(this, f); Toast.makeText(this, L.s("Сохранено в галерею: Pictures/Anima", "Saved to gallery: Pictures/Anima"), Toast.LENGTH_SHORT).show(); } catch (Exception e) { Toast.makeText(this, e.toString(), Toast.LENGTH_LONG).show(); } }),
            btn(L.s("Поделиться", "Share"), CARD, TXT, () -> Gallery.share(this, f)));
        final Button favB = btn(Gallery.fav(f) ? "★ " + L.s("В избранном", "Favourite") : "☆ " + L.s("В избранное", "Favourite"), CARD, TXT, null);
        favB.setOnClickListener(v -> { boolean nv = !Gallery.fav(f); Gallery.setFav(f, nv); favB.setText(nv ? "★ " + L.s("В избранном", "Favourite") : "☆ " + L.s("В избранное", "Favourite")); fill(); });
        row(box, favB, btn(L.s("Взять настройки", "Reuse settings"), CARD, TXT, () -> {
            Intent r = new Intent().putExtra("prompt", m.optString("prompt")).putExtra("seed", m.optString("seed")).putExtra("w", m.optInt("w", 512)).putExtra("h", m.optInt("h", 768));
            for (String k : new String[]{"steps", "cfg", "sampler", "scheduler", "negative", "id"}) if (m.has(k)) r.putExtra(k, m.optString(k));
            setResult(RESULT_OK, r); d[0].dismiss(); finish(); }));
        row(box, btn(L.s("Удалить", "Delete"), CARD, BAD, () ->
            confirm(Tr.f(this, "Delete this picture? This cannot be undone.", "删除这张图？删了就找不回来了。"),
                    () -> { Gallery.delete(f); d[0].dismiss(); fill(); })), null);
        ScrollView sv = new ScrollView(this); sv.addView(box);
        d[0] = dialog(sv);
    }

    Button btn(String s, int color, int tc, Runnable r) { Button b = button(s, color, tc); b.setTextSize(13); if (r != null) b.setOnClickListener(v -> r.run()); return b; }

    void row(LinearLayout box, Button a, Button b) {
        LinearLayout r = new LinearLayout(this); r.setPadding(0, dp(8), 0, 0);
        LinearLayout.LayoutParams la = new LinearLayout.LayoutParams(0, dp(42), 1); la.rightMargin = b != null ? dp(8) : 0;
        r.addView(a, la);
        if (b != null) r.addView(b, new LinearLayout.LayoutParams(0, dp(42), 1));
        box.addView(r);
    }
}

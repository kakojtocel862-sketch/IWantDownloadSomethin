package dev.margyt.acdownload;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.TextView;
import cat.narezany.margyt.plugin.MargyPlugin;
import cat.narezany.margyt.plugin.PluginContext;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Скачивание видео с открытого профиля TikTok.
 * Кнопка «⬇ Видео» появляется на экране профиля. По нажатию плагин
 * пролистывает вкладку с публикациями, собирает ролики, даёт выбрать
 * нужные и сохраняет их в Movies/MargyT/<ник>.
 */
public final class Plugin extends MargyPlugin {

    private static final int MAX_VIDEOS = 500;
    private static final long TICK_MS = 400L;

    private View fab;
    private ViewGroup fabParent;

    private Activity scanActivity;
    private View gridRv;
    private Object gridAdapter;
    private final LinkedHashMap<String, Object> videos = new LinkedHashMap<String, Object>();
    private boolean scanning;
    private boolean downloading;

    private Handler ui;
    private int stallTicks;
    private int triggersWithoutGrowth;
    private int lastDataSize = -1;
    private int savedFirstVisible;
    private int tickCount;

    @Override
    public void onStart(Context context) {
        try {
            margyt().addSettingsRow(
                    "Скачивание видео с аккаунта",
                    "Откройте чужой профиль, нажмите красную кнопку «⬇ Видео» справа. Затем выберите ролики — они сохранятся в Movies/MargyT/<ник>.",
                    new PluginContext.Tapped() {
                        @Override
                        public void tapped() {
                            margyt().showWindow("Скачивание видео с аккаунта",
                                    "1. Откройте профиль нужного человека.\n2. Нажмите кнопку «⬇ Видео» у правого края экрана.\n3. Подождите, пока плагин пролистает публикации.\n4. Отметьте нужные ролики и нажмите «Скачать».\n\nВидео сохраняются в папку Movies/MargyT/<имя аккаунта> и появляются в галерее.");
                        }
                    });
        } catch (Throwable t) {
            margyt().log("settings row err: " + t);
        }
    }

    @Override
    public void onScreen(final Activity activity, final String name) {
        margyt().onUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (activity == null) return;
                    String an = activity.getClass().getName();
                    boolean profile = (name != null && name.contains("Profile")) || an.contains("Profile");
                    if (!profile) {
                        removeFab();
                        return;
                    }
                    if (fabParent != null && fabParent == activity.getWindow().getDecorView()
                            && fab != null && fab.getParent() != null) {
                        return;
                    }
                    attachFab(activity);
                } catch (Throwable t) {
                    margyt().log("screen hook err: " + t);
                }
            }
        });
    }

    @Override
    public void onStop() {
        try {
            scanning = false;
            removeFab();
        } catch (Throwable t) {
        }
    }

    private void removeFab() {
        try {
            if (fab != null && fab.getParent() instanceof ViewGroup) {
                ((ViewGroup) fab.getParent()).removeView(fab);
            }
        } catch (Throwable t) {
        }
        fab = null;
        fabParent = null;
    }

    private void attachFab(final Activity a) {
        removeFab();
        ViewGroup decor = (ViewGroup) a.getWindow().getDecorView();
        TextView tv = new TextView(a);
        tv.setText("⬇ Видео");
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(15f);
        tv.setGravity(Gravity.CENTER);
        float d = a.getResources().getDisplayMetrics().density;
        int padH = (int) (18 * d);
        int padV = (int) (10 * d);
        tv.setPadding(padH, padV, padH, padV);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFE2C55);
        bg.setCornerRadius(100 * d);
        tv.setBackground(bg);
        tv.setElevation(8 * d);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    onFabClicked(a);
                } catch (Throwable t) {
                    scanning = false;
                    downloading = false;
                    margyt().log("fab err: " + t);
                    try { margyt().progressGone(); } catch (Throwable ignored) {}
                }
            }
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        lp.rightMargin = (int) (10 * d);
        decor.addView(tv, lp);
        fab = tv;
        fabParent = decor;
    }

    // ---------------------------------------------------------------- scanning

    private void onFabClicked(final Activity a) {
        if (scanning) {
            margyt().showWindow("Подождите", "Список видео ещё собирается…");
            return;
        }
        if (downloading) {
            margyt().showWindow("Идёт скачивание", "Дождитесь окончания загрузки выбранных видео.");
            return;
        }
        List<View> rs = new ArrayList<View>();
        findRecyclers(a.getWindow().getDecorView(), rs);
        View chosenRv = null;
        Object chosenAd = null;
        for (int pass = 0; pass < 2 && chosenRv == null; pass++) {
            for (int i = 0; i < rs.size(); i++) {
                View rv = rs.get(i);
                if (pass == 0 && !rv.isShown()) continue;
                Object ad = call(rv, "getAdapter");
                if (ad == null) continue;
                Object data = adapterData(ad);
                if (data instanceof List && !((List<?>) data).isEmpty()) {
                    Object first = ((List<?>) data).get(0);
                    if (first != null && first.getClass().getName().equals("com.ss.android.ugc.aweme.feed.model.Aweme")) {
                        chosenRv = rv;
                        chosenAd = ad;
                        break;
                    }
                }
            }
        }
        if (chosenRv == null) {
            margyt().showWindow("Видео не найдены",
                    "Откройте вкладку «Видео» в профиле (не «Репосты») и нажмите кнопку ещё раз.");
            return;
        }
        scanActivity = a;
        gridRv = chosenRv;
        gridAdapter = chosenAd;
        videos.clear();
        scanDownloadUiInit();
        scanning = true;
        stallTicks = 0;
        triggersWithoutGrowth = 0;
        tickCount = 0;
        savedFirstVisible = firstVisible(chosenRv);
        lastDataSize = -1;
        collectFromAdapter(chosenAd);
        if (videos.isEmpty()) {
            scanning = false;
            margyt().showWindow("Нет видео", "В профиле не нашлось видео для скачивания.");
            return;
        }
        updateScanProgress();
        triggerLoadMore();
        ui.postDelayed(scanTick, TICK_MS);
    }

    private void scanDownloadUiInit() {
        if (ui == null) ui = new Handler(Looper.getMainLooper());
    }

    private final Runnable scanTick = new Runnable() {
        @Override
        public void run() {
            if (!scanning) return;
            try {
                tickCount++;
                Object ad = gridRv != null ? call(gridRv, "getAdapter") : null;
                if (ad != null) gridAdapter = ad;
                int before = videos.size();
                boolean reset = false;
                if (gridAdapter != null) {
                    Object d = adapterData(gridAdapter);
                    if (d instanceof List) {
                        List<?> list = (List<?>) d;
                        if (lastDataSize >= 0 && list.size() < lastDataSize) reset = true;
                        lastDataSize = list.size();
                    }
                    collectFromAdapter(gridAdapter);
                }
                int now = videos.size();
                if (now > before) {
                    stallTicks = 0;
                    triggersWithoutGrowth = 0;
                    updateScanProgress();
                } else if (reset) {
                    stallTicks = 0;
                } else {
                    stallTicks++;
                }

                boolean full = now >= MAX_VIDEOS;
                boolean stalledTooLong = stallTicks >= 25; // ~10 seconds without new videos
                if (full || stalledTooLong) {
                    finishScan();
                    return;
                }

                if (stallTicks >= 2) {
                    triggerLoadMore();
                    triggersWithoutGrowth++;
                }
                if (tickCount % 3 == 0) updateScanProgress();
                ui.postDelayed(this, TICK_MS);
            } catch (Throwable t) {
                margyt().log("scan tick err: " + t);
                finishScan();
            }
        }
    };

    private void updateScanProgress() {
        int total = videos.size();
        int pct = Math.min(90, 5 + total / 4);
        try {
            margyt().progress("Сбор видео из профиля: " + total, pct);
        } catch (Throwable t) {
        }
    }

    private void collectFromAdapter(Object adapter) {
        if (adapter == null) return;
        Object d = adapterData(adapter);
        if (!(d instanceof List)) return;
        List<?> list = (List<?>) d;
        for (int i = 0; i < list.size(); i++) {
            Object it = list.get(i);
            if (it == null) continue;
            List<Object> aws = new ArrayList<Object>();
            collectAwemes(it, 3, new IdentityHashMap<Object, Boolean>(), aws);
            for (int j = 0; j < aws.size(); j++) {
                Object aw = aws.get(j);
                String aid = str(call(aw, "getAid"));
                if (aid == null || aid.length() == 0) aid = str(call(aw, "getAwemeId"));
                if (aid == null || aid.length() == 0) continue;
                if (!videos.containsKey(aid)) {
                    if (bestUrl(aw) == null) continue; // пропускаем то, что нельзя скачать (например, фото-посты)
                    videos.put(aid, aw);
                    if (videos.size() >= MAX_VIDEOS) return;
                }
            }
        }
    }

    private void triggerLoadMore() {
        if (gridRv == null || gridAdapter == null) return;
        try {
            Object cnt = call(gridAdapter, "getItemCount");
            int c = cnt instanceof Number ? ((Number) cnt).intValue() : 0;
            if (c <= 0) return;
            invoke(gridRv, "scrollToPosition", new Class<?>[]{ int.class }, new Object[]{ c - 1 });
            int h = gridRv.getHeight();
            if (h <= 0) h = 1200;
            // прокрутка чуть вверх и снова до низа: слушатель списка видит прокрутку вниз и просит следующую страницу
            invoke(gridRv, "scrollBy", new Class<?>[]{ int.class, int.class }, new Object[]{ 0, -h / 2 });
            invoke(gridRv, "scrollBy", new Class<?>[]{ int.class, int.class }, new Object[]{ 0, h });
        } catch (Throwable t) {
            margyt().log("scroll err: " + t);
        }
    }

    private void finishScan() {
        scanning = false;
        margyt().log("scan done videos=" + videos.size() + " ticks=" + tickCount + " stall=" + stallTicks);
        try { margyt().progressGone(); } catch (Throwable t) {}
        try {
            if (gridRv != null) invoke(gridRv, "scrollToPosition", new Class<?>[]{ int.class }, new Object[]{ Math.max(0, savedFirstVisible) });
        } catch (Throwable t) {}
        final Activity a = scanActivity != null ? scanActivity : margyt().screen();
        if (a == null) return;
        final List<Map.Entry<String, Object>> list = new ArrayList<Map.Entry<String, Object>>(videos.entrySet());
        if (list.isEmpty()) {
            margyt().showWindow("Нет видео", "В профиле не нашлось видео для скачивания.");
            return;
        }
        showChooser(a, list, new boolean[list.size()], list.size() >= MAX_VIDEOS);
    }

    // -------------------------------------------------------------- choosing

    private void showChooser(final Activity a, final List<Map.Entry<String, Object>> list,
                             final boolean[] checked, boolean hitLimit) {
        final String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) labels[i] = label(list.get(i).getValue(), i);
        AlertDialog.Builder b = new AlertDialog.Builder(a);
        String title = "Выберите видео (" + list.size() + ")";
        if (hitLimit) title = "Выберите видео (первые " + MAX_VIDEOS + ")";
        b.setTitle(title);
        b.setMultiChoiceItems(labels, checked, new DialogInterface.OnMultiChoiceClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which, boolean isChecked) {
                checked[which] = isChecked;
            }
        });
        b.setPositiveButton("Скачать", null);
        b.setNegativeButton("Отмена", null);
        b.setNeutralButton("Выбрать все", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
            }
        });
        final AlertDialog dlg = b.create();
        dlg.setCanceledOnTouchOutside(true);
        dlg.show();
        final android.widget.Button positive = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        if (positive != null) {
            positive.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    List<Object> selected = new ArrayList<Object>();
                    for (int i = 0; i < checked.length; i++) {
                        if (checked[i]) selected.add(list.get(i).getValue());
                    }
                    if (selected.isEmpty()) {
                        // не закрываем диалог, чтобы выбор можно было продолжить
                        margyt().showWindow("Ничего не выбрано", "Отметьте хотя бы одно видео.");
                        return;
                    }
                    dlg.dismiss();
                    startDownloads(selected);
                }
            });
        }
        final ListView lv = dlg.getListView();
        final android.widget.Button neutral = dlg.getButton(AlertDialog.BUTTON_NEUTRAL);
        if (neutral != null) {
            neutral.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean all = true;
                    for (int i = 0; i < checked.length; i++) {
                        if (!checked[i]) { all = false; break; }
                    }
                    boolean target = !all;
                    for (int i = 0; i < checked.length; i++) {
                        checked[i] = target;
                        if (lv != null) lv.setItemChecked(i, target);
                    }
                    neutral.setText(target ? "Снять все" : "Выбрать все");
                }
            });
            neutral.setText(isAllChecked(checked) ? "Снять все" : "Выбрать все");
        }
    }

    private static boolean isAllChecked(boolean[] arr) {
        if (arr.length == 0) return false;
        for (boolean b : arr) if (!b) return false;
        return true;
    }

    private String label(Object aweme, int index) {
        String desc = str(call(aweme, "getDesc"));
        if (desc == null) desc = "";
        desc = desc.replace('\n', ' ').replace('\r', ' ').trim();
        Object ct = call(aweme, "getCreateTime");
        String date = "";
        if (ct instanceof Number) {
            long ms = ((Number) ct).longValue() * 1000L;
            if (ms > 0) date = new SimpleDateFormat("dd.MM.yy", Locale.US).format(new Date(ms));
        }
        if (desc.length() == 0) desc = "Видео " + (index + 1);
        if (desc.length() > 80) desc = desc.substring(0, 79) + "…";
        return date.length() > 0 ? date + " • " + desc : desc;
    }

    // ------------------------------------------------------------- downloading

    private void startDownloads(final List<Object> selected) {
        if (downloading) return;
        final List<String[]> queue = new ArrayList<String[]>();
        for (int i = 0; i < selected.size(); i++) {
            Object aw = selected.get(i);
            String aid = str(call(aw, "getAid"));
            String url = bestUrl(aw);
            if (aid == null || url == null) continue;
            String user = userName(aw);
            queue.add(new String[]{ aid, url, user });
        }
        if (queue.isEmpty()) {
            margyt().showWindow("Ошибка", "Не удалось получить ссылки на видео.");
            return;
        }
        downloading = true;
        final int[] st = new int[]{ 0, 0, 0 }; // index, saved, failed
        runNextDownload(queue, st);
    }

    private void runNextDownload(final List<String[]> queue, final int[] st) {
        if (st[0] >= queue.size()) {
            downloading = false;
            try { margyt().progressGone(); } catch (Throwable t) {}
            String folderName = queue.get(0)[2];
            margyt().showWindow("Скачивание завершено",
                    "Сохранено: " + st[1] + " из " + queue.size()
                            + (st[2] > 0 ? ("\nНе удалось: " + st[2]) : "")
                            + "\n\nПапка: Movies/MargyT/" + folderName + "\nВидео также видны в галерее.");
            return;
        }
        final int total = queue.size();
        final String[] item = queue.get(st[0]);
        final String aid = item[0];
        final String url = item[1];
        final String user = item[2];
        try {
            margyt().progress("Скачивание " + (st[0] + 1) + " из " + total, (int) (st[0] * 100L / total));
        } catch (Throwable t) {}
        final String tmpName = "v_" + aid + ".mp4";
        try {
            margyt().download(url, tmpName, new PluginContext.Downloaded() {
                @Override
                public void finished(final File file, final boolean ok) {
                    if (ok && file != null) {
                        margyt().away("сохранение видео", new Runnable() {
                            @Override
                            public void run() {
                                boolean saved = false;
                                try {
                                    saved = copyToGallery(file, user, aid + ".mp4");
                                } catch (Throwable t) {
                                    margyt().log("save err " + aid + ": " + t);
                                }
                                try { file.delete(); } catch (Throwable t) {}
                                if (saved) st[1]++; else { st[2]++; margyt().log("save failed " + aid); }
                                margyt().onUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        st[0]++;
                                        runNextDownload(queue, st);
                                    }
                                });
                            }
                        });
                    } else {
                        st[2]++;
                        margyt().log("download failed " + aid);
                        st[0]++;
                        runNextDownload(queue, st);
                    }
                }
            });
        } catch (Throwable t) {
            st[2]++;
            margyt().log("download threw " + aid + ": " + t);
            st[0]++;
            ui.post(new Runnable() {
                @Override
                public void run() {
                    runNextDownload(queue, st);
                }
            });
        }
    }

    private boolean copyToGallery(File src, String userFolder, String displayName) {
        Context ctx = margyt().context();
        ContentResolver cr = ctx.getContentResolver();
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        String rel = "Movies/MargyT/" + userFolder;
        if (Build.VERSION.SDK_INT >= 29) {
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, rel);
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        }
        Uri uri = null;
        OutputStream out = null;
        InputStream in = null;
        boolean success = false;
        try {
            uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) {
                // запасной вариaнт для старых прошивок: просто файл в общей папке Movies
                File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_MOVIES), "MargyT/" + userFolder);
                if (!dir.exists()) dir.mkdirs();
                File dst = new File(dir, displayName);
                in = new FileInputStream(src);
                out = new java.io.FileOutputStream(dst);
                copy(in, out);
                return true;
            }
            in = new FileInputStream(src);
            out = cr.openOutputStream(uri);
            if (out == null) throw new IllegalStateException("openOutputStream returned null");
            copy(in, out);
            out.flush();
            out.close();
            out = null;
            in.close();
            in = null;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(uri, done, null, null);
            }
            success = true;
            return true;
        } catch (Throwable t) {
            margyt().log("gallery copy err: " + t);
            if (uri != null) {
                try { cr.delete(uri, null, null); } catch (Throwable ignored) {}
            }
            return false;
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) {}
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private static void copy(InputStream in, OutputStream out) throws java.io.IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private String userName(Object aweme) {
        Object author = call(aweme, "getAuthor");
        String uid = str(call(author, "getUniqueId"));
        String s = sanitize(uid);
        if (s.length() == 0) {
            String id = str(call(author, "getUid"));
            s = "user_" + sanitize(id);
        }
        if (s.length() == 0) s = "account";
        if (s.length() > 40) s = s.substring(0, 40);
        return s;
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-') sb.append(c);
        }
        return sb.toString().replace("..", "_");
    }

    // ------------------------------------------------------------- reflection

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static boolean isRecycler(View v) {
        Class<?> c = v.getClass();
        while (c != null) {
            if (c.getName().equals("androidx.recyclerview.widget.RecyclerView")) return true;
            c = c.getSuperclass();
        }
        return false;
    }

    private static void findRecyclers(View v, List<View> out) {
        if (v == null) return;
        if (isRecycler(v)) out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) findRecyclers(g.getChildAt(i), out);
        }
    }

    private static Object adapterData(Object adapter) {
        Object d = call(adapter, "getData");
        if (d == null) d = call(adapter, "getMmItems");
        return d;
    }

    private static int firstVisible(View rv) {
        try {
            Object lm = call(rv, "getLayoutManager");
            Object pos = call(lm, "findFirstVisibleItemPosition");
            if (pos instanceof Number) return ((Number) pos).intValue();
        } catch (Throwable t) {}
        return 0;
    }

    private static Object call(Object o, String name) {
        if (o == null) return null;
        try {
            Method m = findMethod(o.getClass(), name, 0);
            if (m == null) return null;
            m.setAccessible(true);
            return m.invoke(o);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object invoke(Object o, String name, Class<?>[] types, Object[] args) {
        if (o == null) return null;
        try {
            Method m = findMethod(o.getClass(), name, types.length);
            if (m == null) return null;
            m.setAccessible(true);
            return m.invoke(o, args);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method findMethod(Class<?> c, String name, int argc) {
        while (c != null) {
            try {
                Method[] ms = c.getDeclaredMethods();
                for (Method m : ms) {
                    if (m.getName().equals(name) && m.getParameterTypes().length == argc) return m;
                }
            } catch (Throwable t) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static String firstUrl(Object urlModel) {
        if (urlModel == null) return null;
        Object urls = call(urlModel, "getUrlList");
        if (urls instanceof List) {
            List<?> l = (List<?>) urls;
            for (int i = 0; i < l.size(); i++) {
                Object u = l.get(i);
                if (u instanceof String && ((String) u).startsWith("http")) return (String) u;
            }
        }
        return null;
    }

    private static String bestUrl(Object aweme) {
        Object video = call(aweme, "getVideo");
        if (video == null) {
            try {
                Field f = aweme.getClass().getDeclaredField("_video");
                f.setAccessible(true);
                video = f.get(aweme);
            } catch (Throwable t) {
            }
        }
        if (video == null) return null;
        String u = firstUrl(call(video, "getPlayAddrH264"));
        if (u == null) u = firstUrl(call(video, "getPlayAddr"));
        if (u == null) u = firstUrl(call(video, "getDownloadNoWatermarkAddr"));
        if (u == null) u = firstUrl(call(video, "getDownloadAddr"));
        if (u == null) {
            Object rates = call(video, "getBitRate");
            if (rates instanceof List) {
                List<?> rl = (List<?>) rates;
                for (int i = 0; i < rl.size(); i++) {
                    u = firstUrl(call(rl.get(i), "getPlayAddr"));
                    if (u != null) break;
                }
            }
        }
        return u;
    }

    private static void collectAwemes(Object o, int depth, IdentityHashMap<Object, Boolean> seen, List<Object> out) {
        if (o == null || depth < 0) return;
        Class<?> c = o.getClass();
        String cn = c.getName();
        if (cn.equals("com.ss.android.ugc.aweme.feed.model.Aweme")) {
            if (seen.put(o, Boolean.TRUE) == null) out.add(o);
            return;
        }
        if (cn.startsWith("android.") || cn.startsWith("java.") || cn.startsWith("kotlin.") || c.isPrimitive()) return;
        if (seen.put(o, Boolean.TRUE) != null) return;
        if (o instanceof Iterable) {
            for (Object x : (Iterable<?>) o) collectAwemes(x, depth - 1, seen, out);
            return;
        }
        if (o instanceof Map) {
            for (Object x : ((Map<?, ?>) o).values()) collectAwemes(x, depth - 1, seen, out);
            return;
        }
        Class<?> k = c;
        while (k != null && k != Object.class) {
            try {
                Field[] fs = k.getDeclaredFields();
                for (int i = 0; i < fs.length; i++) {
                    Field f = fs[i];
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    if (f.getType().isPrimitive()) continue;
                    try {
                        f.setAccessible(true);
                        Object v = f.get(o);
                        if (v != null) collectAwemes(v, depth - 1, seen, out);
                    } catch (Throwable t) {
                    }
                }
            } catch (Throwable t) {
            }
            k = k.getSuperclass();
        }
    }
}

package com.google.android.youtube.app.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.Context;
import android.content.DialogInterface;
import android.database.Cursor;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TabHost;
import android.widget.TabWidget;
import android.widget.TextView;

import com.google.android.youtube.app.a.d;
import com.google.android.youtube.core.model.Comment;
import com.google.android.youtube.core.model.Video;
import com.google.android.youtube.core.utils.Util;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * UI polish & real-time live chat + viewer XP leaderboard controller for YouTube 3.5.5:
 * 1. Replaces duration 0 with "● LIVE", -1 with "АНОНС" (upcoming), <= -2 with "ОФЛАЙН" (ended).
 * 2. Multi-color styling for live chat roles ([Автор], [Мод], ★) and viewer XP ranks ([#1 • 105 XP]).
 * 3. Dynamically turns Comments tab into "● ЧАТ" on live streams, polls chat_<id>.json every 4s,
 *    and renders an interactive Holo XP Leaderboard bar (tap to open full viewer XP dialog!).
 * 4. Async MediaPlayer release off the UI thread so Back-to-Home never blocks on mediaserver.
 */
public final class HoloStreamUi {
    private static final String TAG = "HoloStreamUi";
    private static final String XP_BAR_TAG = "holo_xp_bar";
    private static final int R_STRING_COMMENTS = 0x7f0a009d;
    private static final int R_STRING_COMMENT_HINT = 0x7f0a0173;
    private static final int MAX_CHAT_ROWS = 80;
    private static final long POLL_VISIBLE_MS = 4000L;
    private static final long POLL_HIDDEN_MS = 1500L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static int activeGen = 0;
    private static boolean pollInFlight = false;
    private static final Set<String> SEEN_IDS = new HashSet<String>();
    private static List<LbItem> latestLeaderboard = new ArrayList<LbItem>();

    private HoloStreamUi() {}

    /**
     * Converts Android 4.4+ Storage Access Framework (DocumentsUI) URIs
     * (e.g. content://com.android.providers.media.documents/document/video%3A643,
     * externalstorage.documents, downloads.documents, file://) into legacy
     * content://media/external/video/media/<id> URIs that YouTube 3.5.5 UploadActivity accepts.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void normalizeUploadUris(Context ctx, List uris) {
        if (ctx == null || uris == null || uris.isEmpty()) return;
        for (int i = 0; i < uris.size(); i++) {
            Object item = uris.get(i);
            if (!(item instanceof Uri)) continue;
            Uri orig = (Uri) item;
            String s = orig.toString();
            if (s.startsWith("content://media/")) continue;
            try {
                Uri resolved = resolveToMediaUri(ctx, orig);
                if (resolved != null && resolved.toString().startsWith("content://media/")) {
                    Log.i(TAG, "Normalized upload URI: " + orig + " -> " + resolved);
                    uris.set(i, resolved);
                }
            } catch (Throwable t) {
                Log.w(TAG, "normalizeUploadUris failed for " + orig + ": " + t);
            }
        }
    }

    private static Uri resolveToMediaUri(Context ctx, Uri uri) {
        String scheme = uri.getScheme();
        String auth = uri.getAuthority();
        if ("file".equalsIgnoreCase(scheme)) {
            return lookupVideoMediaUriByPath(ctx, uri.getPath());
        }
        if (!"content".equalsIgnoreCase(scheme)) return null;

        // 1. com.android.providers.media.documents -> /document/video%3A643
        if ("com.android.providers.media.documents".equals(auth)) {
            String docId = extractDocId(uri);
            if (docId != null) {
                int colon = docId.indexOf(':');
                String idStr = colon >= 0 ? docId.substring(colon + 1) : docId;
                try {
                    long id = Long.parseLong(idStr.trim());
                    return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                } catch (Exception ignored) {}
            }
        }

        // 2. com.android.externalstorage.documents -> /document/primary%3AMovies/foo.mp4
        if ("com.android.externalstorage.documents".equals(auth)) {
            String docId = extractDocId(uri);
            if (docId != null) {
                int colon = docId.indexOf(':');
                if (colon > 0) {
                    String vol = docId.substring(0, colon);
                    String rel = docId.substring(colon + 1);
                    String path = "primary".equalsIgnoreCase(vol)
                            ? (Environment.getExternalStorageDirectory().getAbsolutePath() + "/" + rel)
                            : ("/storage/" + vol + "/" + rel);
                    Uri m = lookupVideoMediaUriByPath(ctx, path);
                    if (m != null) return m;
                }
            }
        }

        // 3. com.android.providers.downloads.documents
        if ("com.android.providers.downloads.documents".equals(auth)) {
            String docId = extractDocId(uri);
            if (docId != null) {
                if (docId.startsWith("raw:")) {
                    Uri m = lookupVideoMediaUriByPath(ctx, docId.substring(4));
                    if (m != null) return m;
                } else if (docId.startsWith("msf:") || docId.startsWith("msv:")) {
                    try {
                        long id = Long.parseLong(docId.substring(4).trim());
                        return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                    } catch (Exception ignored) {}
                } else {
                    try {
                        long id = Long.parseLong(docId.trim());
                        Uri dl = ContentUris.withAppendedId(Uri.parse("content://downloads/public_downloads"), id);
                        String path = queryDataColumn(ctx, dl);
                        if (path != null) {
                            Uri m = lookupVideoMediaUriByPath(ctx, path);
                            if (m != null) return m;
                        }
                    } catch (Exception ignored) {}
                }
            }
        }

        // 4. Generic fallback: query _data column
        String path = queryDataColumn(ctx, uri);
        if (path != null) {
            return lookupVideoMediaUriByPath(ctx, path);
        }
        return null;
    }

    private static String extractDocId(Uri uri) {
        try {
            String encPath = uri.getEncodedPath();
            if (encPath == null) return null;
            int idx = encPath.indexOf("/document/");
            if (idx >= 0) {
                return URLDecoder.decode(encPath.substring(idx + "/document/".length()), "UTF-8");
            }
            String last = uri.getLastPathSegment();
            return last != null ? URLDecoder.decode(last, "UTF-8") : null;
        } catch (Throwable t) {
            return uri.getLastPathSegment();
        }
    }

    private static String queryDataColumn(Context ctx, Uri uri) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(uri, new String[]{"_data"}, null, null, null);
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Uri lookupVideoMediaUriByPath(Context ctx, String path) {
        if (path == null || path.trim().isEmpty()) return null;
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{"_id"},
                    "_data=?",
                    new String[]{path},
                    null);
            if (c != null && c.moveToFirst()) {
                long id = c.getLong(0);
                return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return null;
    }

    /**
     * Releases MediaPlayer off the UI thread so WatchActivity.onPause() never blocks
     * waiting on NuPlayer/AwesomePlayer mediaserver IPC (fixes Back-to-Home freeze/ANR!).
     */
    public static void releaseMediaPlayerAsync(final MediaPlayer mp) {
        if (mp == null) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try { mp.setOnPreparedListener(null); } catch (Throwable ignored) {}
                try { mp.setOnCompletionListener(null); } catch (Throwable ignored) {}
                try { mp.setOnErrorListener(null); } catch (Throwable ignored) {}
                try { mp.setOnBufferingUpdateListener(null); } catch (Throwable ignored) {}
                try { mp.setOnVideoSizeChangedListener(null); } catch (Throwable ignored) {}
                try { mp.setOnInfoListener(null); } catch (Throwable ignored) {}
                try { mp.release(); } catch (Throwable ignored) {}
            }
        }, "HoloMpRelease").start();
    }

    private static boolean isRu() {
        String lang = Locale.getDefault().getLanguage();
        return lang != null && lang.toLowerCase(Locale.US).startsWith("ru");
    }

    /**
     * Replaces duration 0 with "● LIVE", -1 with "АНОНС"/"UPCOMING", <= -2 with "ОФЛАЙН"/"OFFLINE".
     */
    public static void bindDuration(TextView tv, int durationSec) {
        if (tv == null) return;
        if (durationSec == 0) {
            SpannableString sp = new SpannableString("\u25CF LIVE");
            sp.setSpan(new ForegroundColorSpan(0xFFFF2B2B), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sp.setSpan(new ForegroundColorSpan(0xFFFFFFFF), 1, sp.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sp.setSpan(new StyleSpan(Typeface.BOLD), 0, sp.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            tv.setText(sp);
        } else if (durationSec == -1) {
            SpannableString sp = new SpannableString(isRu() ? "\u0410\u041D\u041E\u041D\u0421" : "UPCOMING");
            sp.setSpan(new ForegroundColorSpan(0xFF33B5E5), 0, sp.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sp.setSpan(new StyleSpan(Typeface.BOLD), 0, sp.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            tv.setText(sp);
        } else if (durationSec <= -2) {
            SpannableString sp = new SpannableString(isRu() ? "\u041E\u0424\u041B\u0410\u0419\u041D" : "OFFLINE");
            sp.setSpan(new ForegroundColorSpan(0xFFB0B0B0), 0, sp.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            tv.setText(sp);
        } else {
            tv.setText(Util.a(durationSec));
        }
    }

    private static boolean isDarkUi(View v) {
        if (v == null) return true;
        try {
            return v.getResources().getConfiguration().smallestScreenWidthDp >= 600;
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * Multi-color styling for Broadcaster / Moderator / Sponsor / SuperChat AND Viewer XP tags
     * (e.g. "[Автор] [#1 • 105 XP] @user" or "[30 XP] @user").
     * Automatically adapts palette between tablet dark theme (sw600dp) and phone light theme!
     */
    public static void styleCommentAuthor(TextView tv, String author) {
        if (tv == null) return;
        boolean dark = isDarkUi(tv);
        int defaultColor = dark ? 0xFFFFFFFF : 0xFF222222;
        if (author == null || author.isEmpty()) {
            tv.setText("");
            tv.setTextColor(defaultColor);
            return;
        }
        int colOwner = dark ? 0xFFFFD54F : 0xFFB87300;
        int colMod   = dark ? 0xFF5CA4FF : 0xFF1565C0;
        int colStar  = dark ? 0xFFFFB74D : 0xFFC76D00;
        int colR1    = dark ? 0xFFFFBB33 : 0xFFC67C00;
        int colR2    = dark ? 0xFF99CCFF : 0xFF1E6EB8;
        int colR3    = dark ? 0xFFFF9E66 : 0xFFB8531E;
        int colXp    = dark ? 0xFF33B5E5 : 0xFF0077AA;

        int baseColor = defaultColor;
        if (author.startsWith("[\u0410\u0432\u0442\u043E\u0440]") || author.startsWith("[Owner]") || author.startsWith("[Host]")) {
            baseColor = colOwner;
        } else if (author.startsWith("[\u041C\u043E\u0434]") || author.startsWith("[Mod]")) {
            baseColor = colMod;
        } else if (author.startsWith("\u2605")) {
            baseColor = colStar;
        }
        tv.setTextColor(baseColor);

        if (!author.contains("[")) {
            tv.setText(author);
            return;
        }

        SpannableString sp = new SpannableString(author);
        int idx = 0;
        int len = author.length();
        while (idx < len) {
            int open = author.indexOf('[', idx);
            if (open < 0) break;
            int close = author.indexOf(']', open + 1);
            if (close < 0) break;
            String tag = author.substring(open, close + 1);
            int color = 0;
            if ("[\u0410\u0432\u0442\u043E\u0440]".equals(tag) || "[Owner]".equals(tag) || "[Host]".equals(tag)) {
                color = colOwner;
            } else if ("[\u041C\u043E\u0434]".equals(tag) || "[Mod]".equals(tag)) {
                color = colMod;
            } else if (tag.startsWith("[#1")) {
                color = colR1;
            } else if (tag.startsWith("[#2")) {
                color = colR2;
            } else if (tag.startsWith("[#3")) {
                color = colR3;
            } else if (tag.contains("XP") || tag.startsWith("[#")) {
                color = colXp;
            }
            if (color != 0) {
                sp.setSpan(new ForegroundColorSpan(color), open, close + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sp.setSpan(new StyleSpan(Typeface.BOLD), open, close + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            idx = close + 1;
        }
        tv.setText(sp);
    }

    /**
     * Updates WatchActivity TabHost tab #1 label between "● ЧАТ" (live) and "Комментарии" (VOD/upcoming/offline).
     */
    public static void updateWatchTab(TabHost tabHost, Video video) {
        if (tabHost == null) return;
        try {
            TabWidget tw = tabHost.getTabWidget();
            if (tw == null || tw.getTabCount() < 2) return;
            View tab1 = tw.getChildTabViewAt(1);
            if (!(tab1 instanceof TextView)) return;
            TextView tv = (TextView) tab1;
            boolean isLive = video != null && video.duration == 0;
            if (isLive) {
                SpannableString sp = new SpannableString(isRu() ? "\u25CF \u0427\u0410\u0422" : "\u25CF CHAT");
                sp.setSpan(new ForegroundColorSpan(0xFFFF3030), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                tv.setText(sp);
            } else {
                tv.setText(tabHost.getContext().getString(R_STRING_COMMENTS));
            }
        } catch (Throwable t) {
            Log.w(TAG, "updateWatchTab error: " + t);
        }
    }

    /**
     * Updates phone WatchActivity TabRow tab label between "● ЧАТ" (live) and "Комментарии" (VOD).
     */
    public static void updatePhoneWatchTab(ViewGroup tabRow, Video video) {
        if (tabRow == null) return;
        try {
            String commentsStr = tabRow.getContext().getString(R_STRING_COMMENTS);
            boolean isLive = video != null && video.duration == 0;
            updateTabTextRecursive(tabRow, commentsStr, isLive);
        } catch (Throwable t) {
            Log.w(TAG, "updatePhoneWatchTab error: " + t);
        }
    }

    private static void updateTabTextRecursive(ViewGroup vg, String commentsStr, boolean isLive) {
        int n = vg.getChildCount();
        for (int i = 0; i < n; i++) {
            View child = vg.getChildAt(i);
            if (child instanceof TextView) {
                TextView tv = (TextView) child;
                CharSequence cur = tv.getText();
                String s = cur != null ? cur.toString() : "";
                if (s.equalsIgnoreCase(commentsStr) || s.contains("\u0427\u0410\u0422") || s.contains("CHAT")) {
                    if (isLive) {
                        SpannableString sp = new SpannableString(isRu() ? "\u25CF \u0427\u0410\u0422" : "\u25CF CHAT");
                        sp.setSpan(new ForegroundColorSpan(0xFFFF3030), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        tv.setTransformationMethod(null);
                        tv.setText(sp);
                    } else {
                        tv.setText(commentsStr.toUpperCase());
                    }
                    return;
                }
            } else if (child instanceof ViewGroup) {
                updateTabTextRecursive((ViewGroup) child, commentsStr, isLive);
            }
        }
    }

    /**
     * Called from CommentsHelper (da.a(Video)): updates input hint, manages real-time live chat polling,
     * and attaches/hides the interactive Holo Live XP Leaderboard bar.
     */
    public static CharSequence onCommentsVideoChanged(
            Activity act, View listView, EditText editText, d adapter, Video video) {
        final int gen = ++activeGen;
        MAIN.removeCallbacksAndMessages(null);
        pollInFlight = false;
        SEEN_IDS.clear();
        latestLeaderboard = new ArrayList<LbItem>();

        CharSequence defaultHint = "";
        if (act != null) {
            try { defaultHint = act.getString(R_STRING_COMMENT_HINT); } catch (Throwable ignored) {}
        }

        final TextView xpBar = ensureXpBar(act, editText);
        if (xpBar != null) {
            xpBar.setVisibility(View.GONE);
        }

        boolean isLive = video != null && video.duration == 0 && video.id != null && !video.id.isEmpty();
        if (!isLive) {
            if (editText != null && defaultHint.length() > 0) {
                editText.setHint(defaultHint);
            }
            return defaultHint;
        }

        CharSequence chatHint = isRu() ? "\u041D\u0430\u043F\u0438\u0441\u0430\u0442\u044C \u0432 \u0447\u0430\u0442..." : "Say something...";
        if (editText != null) {
            editText.setHint(chatHint);
            editText.setImeOptions(EditorInfo.IME_ACTION_SEND);
        }

        final String videoId = video.id;
        final WeakReference<Activity> actRef = new WeakReference<Activity>(act);
        final WeakReference<View> listRef = new WeakReference<View>(listView);
        final WeakReference<d> adapterRef = new WeakReference<d>(adapter);
        final WeakReference<TextView> xpBarRef = new WeakReference<TextView>(xpBar);
        final WeakReference<EditText> editRef = new WeakReference<EditText>(editText);

        schedulePoll(gen, videoId, actRef, listRef, adapterRef, xpBarRef, editRef, 1200L);
        return chatHint;
    }

    private static TextView ensureXpBar(final Activity act, EditText editText) {
        if (act == null || editText == null) return null;
        try {
            ViewParent p = editText.getParent();
            if (!(p instanceof LinearLayout)) return null;
            LinearLayout parent = (LinearLayout) p;
            View existing = parent.findViewWithTag(XP_BAR_TAG);
            if (existing instanceof TextView) {
                return (TextView) existing;
            }
            boolean dark = isDarkUi(editText);
            float dp = act.getResources().getDisplayMetrics().density;
            TextView tv = new TextView(act);
            tv.setTag(XP_BAR_TAG);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, dark ? 13.0f : 12.0f);
            tv.setTextColor(dark ? 0xFFE0E0E0 : 0xFF222222);
            tv.setBackgroundColor(dark ? 0xFF1F1F1F : 0xFFE0E0E0);
            int padH = (int) ((dark ? 10 : 8) * dp + 0.5f);
            int padV = (int) ((dark ? 7 : 6) * dp + 0.5f);
            tv.setPadding(padH, padV, padH, padV);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setClickable(true);
            tv.setFocusable(false);
            tv.setVisibility(View.GONE);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = (int) (6 * dp + 0.5f);
            parent.addView(tv, 0, lp);

            final WeakReference<Activity> actRef = new WeakReference<Activity>(act);
            tv.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Activity a = actRef.get();
                    if (a != null && !a.isFinishing()) {
                        showLeaderboardDialog(a, latestLeaderboard);
                    }
                }
            });
            return tv;
        } catch (Throwable t) {
            Log.w(TAG, "ensureXpBar failed: " + t);
            return null;
        }
    }

    private static void updateXpBar(TextView bar, List<LbItem> lb) {
        if (bar == null) return;
        if (lb == null || lb.isEmpty()) {
            bar.setVisibility(View.GONE);
            return;
        }
        latestLeaderboard = lb;
        boolean dark = isDarkUi(bar);
        int colPrefix = dark ? 0xFFFFBB33 : 0xFFC67C00;
        int colR1     = dark ? 0xFFFFBB33 : 0xFFC67C00;
        int colR2     = dark ? 0xFF99CCFF : 0xFF1E6EB8;
        int colR3     = dark ? 0xFFFF9E66 : 0xFFB8531E;
        int colXp     = dark ? 0xFF33B5E5 : 0xFF0077AA;
        int colMore   = dark ? 0xFF9E9E9E : 0xFF666666;

        SpannableStringBuilder sb = new SpannableStringBuilder();
        int prefixStart = 0;
        sb.append(isRu() ? "\u2605 \u0422\u043E\u043F XP: " : "\u2605 Top XP: ");
        sb.setSpan(new ForegroundColorSpan(colPrefix), prefixStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new StyleSpan(Typeface.BOLD), prefixStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        int shown = Math.min(3, lb.size());
        for (int i = 0; i < shown; i++) {
            LbItem e = lb.get(i);
            if (i > 0) sb.append("  \u00B7  ");
            int rStart = sb.length();
            sb.append("#").append(String.valueOf(e.rank)).append(" ");
            int rColor = e.rank == 1 ? colR1 : (e.rank == 2 ? colR2 : colR3);
            sb.setSpan(new ForegroundColorSpan(rColor), rStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new StyleSpan(Typeface.BOLD), rStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

            sb.append(e.name).append(" ");
            int xStart = sb.length();
            sb.append(e.xp);
            sb.setSpan(new ForegroundColorSpan(colXp), xStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new StyleSpan(Typeface.BOLD), xStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (lb.size() > 3) {
            int moreStart = sb.length();
            sb.append("  (+" + (lb.size() - 3) + " \u25B8)");
            sb.setSpan(new ForegroundColorSpan(colMore), moreStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        bar.setText(sb);
        bar.setVisibility(View.VISIBLE);
    }

    private static void showLeaderboardDialog(Activity act, List<LbItem> lb) {
        if (lb == null || lb.isEmpty()) return;
        try {
            float dp = act.getResources().getDisplayMetrics().density;
            ScrollView sv = new ScrollView(act);
            LinearLayout box = new LinearLayout(act);
            box.setOrientation(LinearLayout.VERTICAL);
            int pad = (int) (14 * dp + 0.5f);
            box.setPadding(pad, pad / 2, pad, pad / 2);

            for (int i = 0; i < lb.size(); i++) {
                LbItem e = lb.get(i);
                TextView row = new TextView(act);
                row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.0f);
                row.setTextColor(0xFFCCCCCC);
                row.setGravity(Gravity.LEFT);
                row.setPadding(0, (int) (6 * dp), 0, (int) (6 * dp));

                SpannableStringBuilder line = new SpannableStringBuilder();
                line.append("\u200E");
                String rTxt = (e.rank <= 3 ? "\u2605 " : "") + "#" + e.rank + "  ";
                int rStart = line.length();
                line.append(rTxt);
                int rColor = e.rank == 1 ? 0xFFFFBB33 : (e.rank == 2 ? 0xFF99CCFF : (e.rank == 3 ? 0xFFFF9E66 : 0xFFB0B0B0));
                line.setSpan(new ForegroundColorSpan(rColor), rStart, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                line.setSpan(new StyleSpan(Typeface.BOLD), rStart, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

                int nStart = line.length();
                line.append("\u200E").append(e.name).append("\u200E");
                line.setSpan(new ForegroundColorSpan(0xFFFFFFFF), nStart, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

                line.append("  \u2014  ");
                int xStart = line.length();
                line.append(e.xp);
                line.setSpan(new ForegroundColorSpan(0xFF33B5E5), xStart, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                line.setSpan(new StyleSpan(Typeface.BOLD), xStart, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

                row.setText(line);
                box.addView(row);
            }
            sv.addView(box);

            new AlertDialog.Builder(act, AlertDialog.THEME_HOLO_DARK)
                    .setTitle((isRu() ? "\u2605 \u0420\u0435\u0439\u0442\u0438\u043D\u0433 XP \u0443\u0447\u0430\u0441\u0442\u043D\u0438\u043A\u043E\u0432 (" : "\u2605 Live XP Leaderboard (") + lb.size() + ")")
                    .setView(sv)
                    .setPositiveButton(isRu() ? "\u0417\u0430\u043A\u0440\u044B\u0442\u044C" : "Close", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) { dialog.dismiss(); }
                    })
                    .show();
        } catch (Throwable t) {
            Log.w(TAG, "showLeaderboardDialog failed: " + t);
        }
    }

    private static void schedulePoll(
            final int gen,
            final String videoId,
            final WeakReference<Activity> actRef,
            final WeakReference<View> listRef,
            final WeakReference<d> adapterRef,
            final WeakReference<TextView> xpBarRef,
            final WeakReference<EditText> editRef,
            long delayMs) {
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (gen != activeGen) return;
                Activity a = actRef.get();
                View lv = listRef.get();
                d ad = adapterRef.get();
                if (a == null || a.isFinishing() || lv == null || ad == null) return;
                if (lv.getWindowToken() == null) {
                    schedulePoll(gen, videoId, actRef, listRef, adapterRef, xpBarRef, editRef, POLL_HIDDEN_MS);
                    return;
                }
                if (!lv.isShown()) {
                    schedulePoll(gen, videoId, actRef, listRef, adapterRef, xpBarRef, editRef, POLL_HIDDEN_MS);
                    return;
                }
                if (pollInFlight) {
                    schedulePoll(gen, videoId, actRef, listRef, adapterRef, xpBarRef, editRef, POLL_VISIBLE_MS);
                    return;
                }
                pollInFlight = true;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final PollPayload payload = fetchChatPayload(videoId);
                        MAIN.post(new Runnable() {
                            @Override
                            public void run() {
                                pollInFlight = false;
                                if (gen != activeGen) return;
                                d adNow = adapterRef.get();
                                TextView barNow = xpBarRef.get();
                                EditText edNow = editRef.get();
                                if (payload != null) {
                                    if (payload.leaderboard != null && !payload.leaderboard.isEmpty()) {
                                        updateXpBar(barNow, payload.leaderboard);
                                    }
                                    if (edNow != null) {
                                        if (!payload.canSend) {
                                            String r = payload.restrictReason;
                                            if (r != null && !r.isEmpty()) {
                                                edNow.setHint(r);
                                            } else {
                                                edNow.setHint(isRu()
                                                        ? "\u0427\u0430\u0442 \u043E\u0433\u0440\u0430\u043D\u0438\u0447\u0435\u043D (\u0442\u043E\u043B\u044C\u043A\u043E \u0447\u0442\u0435\u043D\u0438\u0435)"
                                                        : "Chat restricted (read-only)");
                                            }
                                        } else {
                                            edNow.setHint(isRu() ? "\u041D\u0430\u043F\u0438\u0441\u0430\u0442\u044C \u0432 \u0447\u0430\u0442..." : "Say something...");
                                        }
                                    }
                                    if (adNow != null && payload.messages != null && !payload.messages.isEmpty()) {
                                        applyNewMessages(adNow, payload.messages);
                                    }
                                }
                                schedulePoll(gen, videoId, actRef, listRef, adapterRef, xpBarRef, editRef, POLL_VISIBLE_MS);
                            }
                        });
                    }
                }, "HoloChatPoll").start();
            }
        }, delayMs);
    }

    private static void applyNewMessages(d adapter, List<ChatItem> newestFirst) {
        Set<String> existingKeys = new HashSet<String>();
        int count = adapter.getCount();
        for (int i = 0; i < count; i++) {
            Object obj = adapter.getItem(i);
            if (obj instanceof Comment) {
                Comment c = (Comment) obj;
                existingKeys.add((c.author != null ? c.author : "") + "\u0001" + (c.content != null ? c.content : ""));
            }
        }

        for (int i = newestFirst.size() - 1; i >= 0; i--) {
            ChatItem item = newestFirst.get(i);
            if (SEEN_IDS.contains(item.id)) continue;
            String dedupKey = item.author + "\u0001" + item.text;
            SEEN_IDS.add(item.id);
            if (existingKeys.contains(dedupKey)) continue;
            existingKeys.add(dedupKey);
            Comment c = new Comment(item.author, item.text, item.author, new Date(item.tsMs));
            adapter.b(0, c);
        }

        while (adapter.getCount() > MAX_CHAT_ROWS) {
            Object tail = adapter.getItem(adapter.getCount() - 1);
            if (!adapter.b(tail)) break;
        }
    }

    private static final class LbItem {
        final int rank;
        final String name;
        final String xp;
        LbItem(int rank, String name, String xp) {
            this.rank = rank;
            this.name = name;
            this.xp = xp;
        }
    }

    private static final class ChatItem {
        final String id;
        final String author;
        final String text;
        final long tsMs;
        ChatItem(String id, String author, String text, long tsMs) {
            this.id = id;
            this.author = author;
            this.text = text;
            this.tsMs = tsMs;
        }
    }

    private static final class PollPayload {
        final List<ChatItem> messages;
        final List<LbItem> leaderboard;
        final boolean canSend;
        final String restrictReason;
        PollPayload(List<ChatItem> messages, List<LbItem> leaderboard, boolean canSend, String restrictReason) {
            this.messages = messages;
            this.leaderboard = leaderboard;
            this.canSend = canSend;
            this.restrictReason = restrictReason;
        }
    }

    private static PollPayload fetchChatPayload(String videoId) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL("http://127.0.0.1:8080/proxy/icon/chat_" + videoId + ".json");
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(10000);
            int rc = conn.getResponseCode();
            if (rc != 200) return null;
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
            is.close();
            JSONObject root = new JSONObject(new String(out.toByteArray(), "UTF-8"));

            List<LbItem> lb = new ArrayList<LbItem>();
            JSONArray lbArr = root.optJSONArray("leaderboard");
            if (lbArr != null) {
                for (int i = 0; i < lbArr.length(); i++) {
                    JSONObject o = lbArr.optJSONObject(i);
                    if (o == null) continue;
                    int rank = o.optInt("rank", i + 1);
                    String name = o.optString("name", "").trim();
                    String xp = o.optString("xp", "").trim();
                    if (!name.isEmpty() && !xp.isEmpty()) {
                        lb.add(new LbItem(rank, name, xp));
                    }
                }
            }

            List<ChatItem> list = new ArrayList<ChatItem>();
            JSONArray arr = root.optJSONArray("messages");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = o.optString("id", "");
                    String author = o.optString("author", "");
                    String text = o.optString("text", "");
                    long ts = o.optLong("ts", System.currentTimeMillis());
                    if (!text.isEmpty()) {
                        list.add(new ChatItem(id, author, text, ts));
                    }
                }
            }
            boolean canSend = root.optBoolean("canSend", true);
            String restrictReason = root.optString("restrictReason", "").trim();
            return new PollPayload(list, lb, canSend, restrictReason);
        } catch (Throwable t) {
            Log.w(TAG, "fetchChatPayload failed: " + t);
            return null;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }
}

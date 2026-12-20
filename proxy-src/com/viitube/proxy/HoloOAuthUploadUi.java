package com.viitube.proxy;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * Native Settings -> Data UI section inside YouTubeProxy for configuring
 * official YouTube Data API v3 OAuth 2.0 video upload (Device Flow + Web Setup).
 * Automatically localized in English and Russian based on device locale.
 */
public final class HoloOAuthUploadUi {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private HoloOAuthUploadUi() {}

    private static boolean ru() {
        return HoloCategoriesEndpoint.isRu();
    }

    public static void appendSettings(final Activity act, LinearLayout parent) {
        if (act == null || parent == null) return;
        HoloUploader.init(act);
        final boolean isRu = ru();

        float dp = act.getResources().getDisplayMetrics().density;
        int mTop = (int) (18 * dp + 0.5f);
        int mSmall = (int) (6 * dp + 0.5f);

        TextView header = new TextView(act);
        header.setText(isRu
                ? "\u041F\u0443\u0431\u043B\u0438\u043A\u0430\u0446\u0438\u044F \u0432\u0438\u0434\u0435\u043E (YouTube Data API v3 OAuth)"
                : "Video Upload (YouTube Data API v3 OAuth)");
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.0f);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = mTop;
        parent.addView(header, hlp);

        final TextView statusTv = new TextView(act);
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.0f);
        updateStatusText(statusTv);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = mSmall;
        slp.bottomMargin = mSmall;
        parent.addView(statusTv, slp);

        final EditText cidEt = new EditText(act);
        cidEt.setSingleLine(true);
        cidEt.setHint("OAuth Client ID (...apps.googleusercontent.com)");
        cidEt.setText(HoloUploader.getClientId());
        parent.addView(cidEt);

        final EditText csecEt = new EditText(act);
        csecEt.setSingleLine(true);
        csecEt.setHint("OAuth Client Secret (GOCSPX-...)");
        csecEt.setText(HoloUploader.getClientSecret());
        parent.addView(csecEt);

        Button btnDevice = new Button(act);
        btnDevice.setText(isRu
                ? "\u0412\u043E\u0439\u0442\u0438 \u043F\u043E \u043A\u043E\u0434\u0443 (google.com/device)"
                : "Sign in with code (google.com/device)");
        btnDevice.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                HoloUploader.saveClientCredentials(
                        cidEt.getText().toString(), csecEt.getText().toString());
                startDeviceFlowDialog(act, statusTv);
            }
        });
        parent.addView(btnDevice);

        Button btnWeb = new Button(act);
        btnWeb.setText(isRu
                ? "\u0412\u0435\u0431-\u043D\u0430\u0441\u0442\u0440\u043E\u0439\u043A\u0430 (\u0441 \u041F\u041A / \u0431\u0440\u0430\u0443\u0437\u0435\u0440\u0430)"
                : "Web setup (from PC / browser)");
        btnWeb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                HoloUploader.saveClientCredentials(
                        cidEt.getText().toString(), csecEt.getText().toString());
                String lanUrl = "http://" + HoloUploader.getLanIp() + ":8080/resumable/setup";
                new AlertDialog.Builder(act)
                        .setTitle(isRu
                                ? "\u041D\u0430\u0441\u0442\u0440\u043E\u0439\u043A\u0430 \u043F\u0443\u0431\u043B\u0438\u043A\u0430\u0446\u0438\u0438"
                                : "Video Upload Setup")
                        .setMessage(isRu
                                ? ("\u041E\u0442\u043A\u0440\u043E\u0439\u0442\u0435 \u044D\u0442\u043E\u0442 \u0430\u0434\u0440\u0435\u0441 \u0432 \u0431\u0440\u0430\u0443\u0437\u0435\u0440\u0435 \u043D\u0430 \u041F\u041A \u0438\u043B\u0438 \u0442\u0435\u043B\u0435\u0444\u043E\u043D\u0435 (\u0432 \u0442\u043E\u0439 \u0436\u0435 Wi-Fi \u0441\u0435\u0442\u0438), \u0447\u0442\u043E\u0431\u044B \u0443\u0434\u043E\u0431\u043D\u043E \u0432\u0441\u0442\u0430\u0432\u0438\u0442\u044C \u043A\u043B\u044E\u0447\u0438:\n\n"
                                        + lanUrl + "\n\n\u041B\u0438\u0431\u043E \u043E\u0442\u043A\u0440\u043E\u0439\u0442\u0435 \u043F\u0440\u044F\u043C\u043E \u043D\u0430 \u044D\u0442\u043E\u043C \u0443\u0441\u0442\u0440\u043E\u0439\u0441\u0442\u0432\u0435.")
                                : ("Open this address in a browser on your PC or phone (on the same Wi-Fi network) to easily paste your keys:\n\n"
                                        + lanUrl + "\n\nOr open it directly on this device."))
                        .setPositiveButton(isRu
                                ? "\u041E\u0442\u043A\u0440\u044B\u0442\u044C \u0437\u0434\u0435\u0441\u044C"
                                : "Open here", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                try {
                                    act.startActivity(new Intent(Intent.ACTION_VIEW,
                                            Uri.parse("http://127.0.0.1:8080/resumable/setup")));
                                } catch (Throwable t) {
                                    Toast.makeText(act, (isRu ? "\u041D\u0435\u0442 \u0431\u0440\u0430\u0443\u0437\u0435\u0440\u0430: " : "No browser: ") + t.getMessage(), Toast.LENGTH_LONG).show();
                                }
                            }
                        })
                        .setNegativeButton(isRu ? "\u0417\u0430\u043A\u0440\u044B\u0442\u044C" : "Close", null)
                        .show();
            }
        });
        parent.addView(btnWeb);

        Button btnReset = new Button(act);
        btnReset.setText(isRu
                ? "\u0421\u0431\u0440\u043E\u0441\u0438\u0442\u044C OAuth-\u0442\u043E\u043A\u0435\u043D"
                : "Reset OAuth token");
        btnReset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                HoloUploader.clearOAuth(false);
                updateStatusText(statusTv);
                Toast.makeText(act,
                        isRu ? "OAuth \u0442\u043E\u043A\u0435\u043D \u0441\u0431\u0440\u043E\u0448\u0435\u043D" : "OAuth token cleared",
                        Toast.LENGTH_SHORT).show();
            }
        });
        parent.addView(btnReset);

        TextView hint = new TextView(act);
        hint.setText(isRu
                ? "\u041D\u0443\u0436\u043D\u043E \u0442\u043E\u043B\u044C\u043A\u043E \u0434\u043B\u044F \u043A\u043D\u043E\u043F\u043A\u0438 \u00AB\u041E\u043F\u0443\u0431\u043B\u0438\u043A\u043E\u0432\u0430\u0442\u044C\u00BB \u0432 YouTube 3.5.5. \u0421\u043E\u0437\u0434\u0430\u0439\u0442\u0435 OAuth Client ID (\u0442\u0438\u043F TVs and Limited Input devices \u0438\u043B\u0438 Desktop app) \u0432 Google Cloud Console \u0441 \u0432\u043A\u043B\u044E\u0447\u0451\u043D\u043D\u044B\u043C YouTube Data API v3. \u041A\u043B\u044E\u0447\u0438 \u0445\u0440\u0430\u043D\u044F\u0442\u0441\u044F \u0442\u043E\u043B\u044C\u043A\u043E \u043D\u0430 \u044D\u0442\u043E\u043C \u0443\u0441\u0442\u0440\u043E\u0439\u0441\u0442\u0432\u0435."
                : "Only needed for the Upload button in YouTube 3.5.5. Create an OAuth Client ID (TVs and Limited Input devices or Desktop app) in Google Cloud Console with YouTube Data API v3 enabled. Keys are stored locally on this device only.");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.0f);
        hint.setTextColor(0xFF999999);
        LinearLayout.LayoutParams hntLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hntLp.topMargin = mSmall;
        hntLp.bottomMargin = mTop;
        parent.addView(hint, hntLp);
    }

    private static void updateStatusText(TextView tv) {
        boolean isRu = ru();
        if (HoloUploader.isAuthorized()) {
            String ch = HoloUploader.getChannelTitle();
            if (isRu) {
                tv.setText("\u2713 \u0410\u0432\u0442\u043E\u0440\u0438\u0437\u043E\u0432\u0430\u043D\u043E"
                        + (ch.isEmpty() ? "" : (" (" + ch + ")"))
                        + " \u2014 \u043F\u0443\u0431\u043B\u0438\u043A\u0430\u0446\u0438\u044F \u0433\u043E\u0442\u043E\u0432\u0430!");
            } else {
                tv.setText("\u2713 Authorized"
                        + (ch.isEmpty() ? "" : (" (" + ch + ")"))
                        + " \u2014 upload ready!");
            }
            tv.setTextColor(0xFF66DD66);
        } else {
            if (isRu) {
                tv.setText("\u2022 \u041D\u0435 \u0430\u0432\u0442\u043E\u0440\u0438\u0437\u043E\u0432\u0430\u043D\u043E (\u0432\u0435\u0431-\u043D\u0430\u0441\u0442\u0440\u043E\u0439\u043A\u0430: http://"
                        + HoloUploader.getLanIp() + ":8080/resumable/setup)");
            } else {
                tv.setText("\u2022 Not authorized (web setup: http://"
                        + HoloUploader.getLanIp() + ":8080/resumable/setup)");
            }
            tv.setTextColor(0xFFFFBB33);
        }
    }

    private static void startDeviceFlowDialog(final Activity act, final TextView statusTv) {
        final boolean isRu = ru();
        Toast.makeText(act,
                isRu ? "\u0417\u0430\u043F\u0440\u043E\u0441 \u043A\u043E\u0434\u0430 Google..." : "Requesting Google device code...",
                Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject r = HoloUploader.startDeviceFlow();
                    final String uCode = r.optString("user_code", "");
                    final String vUrl = r.optString("verification_url", "https://www.google.com/device");
                    final int intervalMs = Math.max(3, r.optInt("interval", 5)) * 1000;
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            if (act.isFinishing()) return;
                            final boolean[] cancelled = new boolean[]{false};
                            final AlertDialog dlg = new AlertDialog.Builder(act)
                                    .setTitle(isRu ? "\u0412\u0445\u043E\u0434 Google Device Flow" : "Google Device Flow Sign-in")
                                    .setMessage(isRu
                                            ? ("\u041E\u0442\u043A\u0440\u043E\u0439\u0442\u0435 \u043D\u0430 \u0442\u0435\u043B\u0435\u0444\u043E\u043D\u0435 \u0438\u043B\u0438 \u041F\u041A:\n"
                                                    + vUrl + "\n\n\u0412\u0432\u0435\u0434\u0438\u0442\u0435 \u043A\u043E\u0434:\n\n    " + uCode
                                                    + "\n\n\u041E\u0436\u0438\u0434\u0430\u043D\u0438\u0435 \u043F\u043E\u0434\u0442\u0432\u0435\u0440\u0436\u0434\u0435\u043D\u0438\u044F...")
                                            : ("Open on your phone or PC:\n"
                                                    + vUrl + "\n\nEnter code:\n\n    " + uCode
                                                    + "\n\nWaiting for confirmation..."))
                                    .setNegativeButton(isRu ? "\u041E\u0442\u043C\u0435\u043D\u0430" : "Cancel", new DialogInterface.OnClickListener() {
                                        @Override public void onClick(DialogInterface d, int w) { cancelled[0] = true; }
                                    })
                                    .setOnCancelListener(new DialogInterface.OnCancelListener() {
                                        @Override public void onCancel(DialogInterface d) { cancelled[0] = true; }
                                    })
                                    .show();

                            new Thread(new Runnable() {
                                @Override
                                public void run() {
                                    while (!cancelled[0]) {
                                        try { Thread.sleep(intervalMs); } catch (InterruptedException e) { break; }
                                        if (cancelled[0]) break;
                                        try {
                                            final JSONObject pr = HoloUploader.pollDeviceFlowOnce();
                                            final String st = pr.optString("status", "");
                                            if ("authorized".equals(st)) {
                                                MAIN.post(new Runnable() {
                                                    @Override
                                                    public void run() {
                                                        try { dlg.dismiss(); } catch (Throwable ignored) {}
                                                        updateStatusText(statusTv);
                                                        Toast.makeText(act,
                                                                isRu ? "\u2713 \u0417\u0430\u0433\u0440\u0443\u0437\u043A\u0430 \u0432\u0438\u0434\u0435\u043E \u0430\u0432\u0442\u043E\u0440\u0438\u0437\u043E\u0432\u0430\u043D\u0430!" : "\u2713 Video upload authorized!",
                                                                Toast.LENGTH_LONG).show();
                                                    }
                                                });
                                                return;
                                            } else if (!"pending".equals(st)) {
                                                final String err = pr.optString("error", st);
                                                MAIN.post(new Runnable() {
                                                    @Override
                                                    public void run() {
                                                        try { dlg.dismiss(); } catch (Throwable ignored) {}
                                                        Toast.makeText(act, (isRu ? "\u041E\u0448\u0438\u0431\u043A\u0430: " : "Error: ") + err, Toast.LENGTH_LONG).show();
                                                    }
                                                });
                                                return;
                                            }
                                        } catch (Throwable ignored) {}
                                    }
                                }
                            }, "HoloOAuthPoll").start();
                        }
                    });
                } catch (final Throwable t) {
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(act, (isRu ? "\u041E\u0448\u0438\u0431\u043A\u0430: " : "Error: ") + t.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }, "HoloOAuthStart").start();
    }
}

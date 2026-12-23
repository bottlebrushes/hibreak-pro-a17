package local.eink.shade;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.Notification;
import android.app.RemoteInput;
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * Lightweight inline-reply screen launched from the notification shade.
 * Runs as a regular Activity (below TYPE_INPUT_METHOD) so the soft keyboard always appears on top.
 */
public final class ReplyActivity extends Activity {

    static final class Pending {
        final StatusBarNotification sbn;
        final Notification.Action action;
        final RemoteInput remoteInput;
        final String header;
        final List<CharSequence> lines;

        Pending(StatusBarNotification sbn, Notification.Action action, RemoteInput remoteInput,
                String header, List<CharSequence> lines) {
            this.sbn = sbn;
            this.action = action;
            this.remoteInput = remoteInput;
            this.header = header;
            this.lines = lines;
        }
    }

    static volatile Pending pending;

    private EditText input;
    private boolean sent;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);

        final Pending p = pending;
        if (p == null || p.action == null || p.action.actionIntent == null || p.remoteInput == null) {
            finish();
            return;
        }

        getWindow().setStatusBarColor(Ui.PAPER);
        getWindow().setNavigationBarColor(Ui.PAPER);
        WindowInsetsController ctrl = getWindow().getDecorView().getWindowInsetsController(); // creates the decor view
        if (ctrl != null) {
            ctrl.setSystemBarsAppearance(
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.PAPER);
        final int pad = Ui.dp(this, 14);
        final int vpad = Ui.dp(this, 12);
        root.setPadding(pad, vpad, pad, vpad);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            v.setPadding(pad + sys.left, vpad + sys.top, pad + sys.right, vpad + sys.bottom);
            return WindowInsets.CONSUMED;
        });

        // Top bar: small icon + header + Cancel
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        try {
            android.graphics.drawable.Icon small = p.sbn.getNotification().getSmallIcon();
            Drawable d = small != null ? small.loadDrawable(createPackageContext(p.sbn.getPackageName(), 0)) : null;
            if (d != null) { d.mutate().setTint(Ui.INK); icon.setImageDrawable(d); }
        } catch (Exception ignored) {}
        top.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20)));

        TextView head = Ui.text(this, p.header, 16, Ui.INK);
        head.setSingleLine(true);
        head.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, -2, 1f);
        hlp.leftMargin = Ui.dp(this, 10);
        top.addView(head, hlp);

        TextView cancel = Ui.text(this, "Cancel", 15, Ui.MUTED);
        cancel.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
        cancel.setOnClickListener(v -> finishNow());
        top.addView(cancel);
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        // Message context card (scrollable so long messages never push the input off screen)
        if (p.lines != null && !p.lines.isEmpty()) {
            ScrollView sv = new ScrollView(this);
            sv.setVerticalScrollBarEnabled(false);
            sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackground(Ui.box(this, 12, false));
            box.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
            for (int i = 0; i < p.lines.size(); i++) {
                TextView line = Ui.text(this, p.lines.get(i), 16, Ui.INK);
                if (i > 0) {
                    LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(-1, -2);
                    llp.topMargin = Ui.dp(this, 6);
                    box.addView(line, llp);
                } else {
                    box.addView(line, new LinearLayout.LayoutParams(-1, -2));
                }
            }
            sv.addView(box, new ScrollView.LayoutParams(-1, -2));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, 0, 1f);
            slp.topMargin = Ui.dp(this, 12);
            slp.bottomMargin = Ui.dp(this, 10);
            root.addView(sv, slp);
        } else {
            root.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1f));
        }

        // Optional quick-reply choices supplied by the app
        CharSequence[] choices = p.remoteInput.getChoices();
        if (choices != null && choices.length > 0) {
            HorizontalScrollView hsv = new HorizontalScrollView(this);
            hsv.setHorizontalScrollBarEnabled(false);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (final CharSequence ch : choices) {
                if (TextUtils.isEmpty(ch)) continue;
                TextView chip = Ui.text(this, ch, 15, Ui.INK);
                chip.setPadding(Ui.dp(this, 12), Ui.dp(this, 7), Ui.dp(this, 12), Ui.dp(this, 7));
                chip.setBackground(Ui.box(this, 16, false));
                chip.setOnClickListener(v -> submit(p, ch, RemoteInput.SOURCE_CHOICE));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
                clp.rightMargin = Ui.dp(this, 8);
                row.addView(chip, clp);
            }
            hsv.addView(row);
            LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(-1, -2);
            qlp.bottomMargin = Ui.dp(this, 10);
            root.addView(hsv, qlp);
        }

        // Input row: EditText + Send button
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.BOTTOM);

        input = new EditText(this);
        input.setTextColor(Ui.INK);
        input.setHintTextColor(Ui.MUTED);
        CharSequence label = p.remoteInput.getLabel();
        input.setHint(!TextUtils.isEmpty(label) ? label : "Type a reply\u2026");
        input.setTextSize(16);
        input.setBackground(Ui.box(this, 10, false));
        input.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT);
        input.setHorizontallyScrolling(false);
        input.setMaxLines(4);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                CharSequence text = input.getText();
                if (!TextUtils.isEmpty(text) && !TextUtils.isEmpty(text.toString().trim())) {
                    submit(p, text.toString(), RemoteInput.SOURCE_FREE_FORM_INPUT);
                }
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, -2, 1f);
        ilp.rightMargin = Ui.dp(this, 8);
        bar.addView(input, ilp);

        TextView sendBtn = Ui.text(this, "Send", 15, Ui.PAPER);
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setPadding(Ui.dp(this, 16), Ui.dp(this, 11), Ui.dp(this, 16), Ui.dp(this, 11));
        sendBtn.setBackground(Ui.box(this, 10, true));
        sendBtn.setOnClickListener(v -> {
            CharSequence text = input.getText();
            if (!TextUtils.isEmpty(text) && !TextUtils.isEmpty(text.toString().trim())) {
                submit(p, text.toString(), RemoteInput.SOURCE_FREE_FORM_INPUT);
            }
        });
        bar.addView(sendBtn, new LinearLayout.LayoutParams(-2, -2));
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);

        input.requestFocus();
        input.postDelayed(() -> {
            if (isFinishing() || input == null) return;
            input.requestFocus();
            WindowInsetsController ic = input.getWindowInsetsController();
            if (ic != null) ic.show(WindowInsets.Type.ime());
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        }, 60);
    }

    private void submit(Pending p, CharSequence replyText, int source) {
        if (sent) return;
        sent = true;
        Intent fillIn = new Intent();
        Bundle results = new Bundle();
        results.putCharSequence(p.remoteInput.getResultKey(), replyText);
        RemoteInput.addResultsToIntent(new RemoteInput[]{p.remoteInput}, fillIn, results);
        RemoteInput.setResultsSource(fillIn, source);
        try {
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
            p.action.actionIntent.send(this, 0, fillIn, null, null, null, o.toBundle());
        } catch (Exception e) {
            try {
                p.action.actionIntent.send(this, 0, fillIn);
            } catch (Exception ex) {
                Log.w("EinkShade", "inline reply send failed", ex);
            }
        }
        finishNow();
    }

    private void finishNow() {
        pending = null;
        if (input != null) {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        }
        finish();
        overridePendingTransition(0, 0);
    }

    @Override protected void onPause() {
        super.onPause();
        if (isFinishing()) overridePendingTransition(0, 0);
    }
}
